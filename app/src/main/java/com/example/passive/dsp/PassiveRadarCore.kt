package com.example.passive.dsp

import com.example.passive.geo.CoordinateMath
import com.example.passive.geo.UtmCoordinate
import com.example.passive.ml.ExperientialBrainSnapshot
import com.example.passive.model.AnomalyCategory
import com.example.passive.model.AntennaProfile
import com.example.passive.model.AutoCalibStage
import com.example.passive.model.CrossScanStage
import com.example.passive.model.ForwardReturnPhase
import com.example.passive.model.PassiveSettings
import com.example.passive.model.ScanMetrics
import com.example.passive.model.ShapeType
import com.example.passive.model.SoilType
import com.example.passive.model.SpatialGridSnapshot
import com.example.passive.model.SweepDirection
import com.example.passive.model.TargetClass
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

data class AlarmLockTrigger(
    val gridX: Int,
    val gridY: Int,
    val targetClass: TargetClass,
    val shapeType: ShapeType,
    val estDepthCm: Float,
    val peakMahal: Float,
    val starCrossVerified: Boolean,
    val axesCompleted: Int
)

/**
 * 12-Step Pre-STFT -> Complex STFT -> Post-STFT Passive VLF Geophysical DSP Core:
 *
 * Pre-STFT Time-Domain Cleaning:
 *  1. Subsonic / DC settling High-Pass + Cable microphonic slew-rate de-glitcher
 *  2. Hardware & Mains notches (50/60 Hz, 100/120 Hz, 15.6 kHz battery ripple, 20..64 kHz self-RFI)
 *  3. Passband shaping (HP, LP, BP, BS, 4th-order Steep Cutoff, Gain)
 *
 * Complex STFT:
 *  4. 2048-pt / 256-hop Radix-2 STFT extracting BOTH magnitude + bounded phase quadrature Re/Im
 *
 * Post-STFT Smart DSP & Offline Self-Experiential ML (Zero 4x4 matrix inversion):
 *  5. Bidirectional Savitzky-Golay zero-phase spectral & temporal smoothing
 *  6. Adaptive SM-X115 Jack Passband Profiler & Band Equalizer
 *  7. Non-feedback Wiener soil-floor subtraction & 48-bin live vs soil baseline spectrum
 *  8. 5-Feature Post-STFT vector -> ExperientialMlEngine (Conductive / Ferrous / Void / Soil)
 *     guarded by IMU Jerk Anti-Shake Veto, Anti-Chirp/Speech Guard, and Anti-Area-Jump Continuity.
 */
class PassiveRadarCore(
    initialWindowSize: Int = 2048,
    private val overlapDivisor: Int = 8
) {
    private var windowSize: Int = validateWindowSize(initialWindowSize)
    private var hopSize: Int = max(128, windowSize / overlapDivisor)
    private var fft = FftProcessor(windowSize)
    private val mainsDetector = MainsHumDetector(600)
    private val temporalSg = BidirectionalFeatureSmoother()
    private val depthEstimator = VlfDepthEstimator()
    val experientialMl = ExperientialMlEngine()

    // Pre-allocated primitive DSP buffers
    private var ringBuffer = FloatArray(windowSize)
    private var realBuf = FloatArray(windowSize)
    private var imagBuf = FloatArray(windowSize)
    private var rawMagBuf = FloatArray(windowSize / 2)
    private var magBuf = FloatArray(windowSize / 2)
    private var phaseBuf = FloatArray(windowSize / 2)
    private var scratchMag = FloatArray(windowSize / 2)
    private var prevUnitRe = Array(4) { FloatArray(windowSize / 2) }
    private var prevUnitIm = Array(4) { FloatArray(windowSize / 2) }
    private var prevStepRe = Array(4) { FloatArray(windowSize / 2) }
    private var prevStepIm = Array(4) { FloatArray(windowSize / 2) }
    private var plvHistoryCount = 0
    private var stationaryCarrierMask = BooleanArray(windowSize / 2)
    private val previewBuf = FloatArray(48)
    private val soilPreviewBuf = FloatArray(48)
    private val rawFeat4Buf = FloatArray(4)
    private val feat4Buf = FloatArray(4)
    private val feat5Buf = FloatArray(5)

    // Calibrated ambient soil spectrum for non-feedback Wiener subtraction
    private var ambientSpectrum = FloatArray(windowSize / 2)
    private var ambientFramesCount = 0

    // Adaptive SM-X115 jack passband profiler accumulators
    private val bandAccum = DoubleArray(4)
    private var passbandScanCount = 0
    private var detectedJackCutoffHz = 82000f

    // Voice/Chirp centroid modulation tracker (300..4500 Hz)
    private var prevVoicePeakBin = -1
    private var emaVoiceModulation = 0f

    private var writeIndex = 0
    private var samplesSinceLastHop = 0
    private var sampleRate = 48000f

    // Pre-STFT IIR filter suite (Cutoff integrated directly inside LP & BP stages — zero duplicate cutoff stage)
    private val cableHp = BiquadFilter()
    private val hpFilter = BiquadFilter()
    private val lpFilter = BiquadFilter()
    private val bpHighEdge = BiquadFilter()
    private val bpLowEdge = BiquadFilter()
    private val bandStopCustom = BiquadFilter()

    // Mains & Battery/Charger ripple comb notches (including 3rd harmonics 150/180Hz)
    private val notch50 = BiquadFilter()
    private val notch60 = BiquadFilter()
    private val notch100 = BiquadFilter()
    private val notch120 = BiquadFilter()
    private val notch150 = BiquadFilter()
    private val notch180 = BiquadFilter()
    private val notchBat15k = BiquadFilter()

    // Phone Self-RFI & Clock Harmonic notches
    private val notch20k = BiquadFilter()
    private val notch24k = BiquadFilter()
    private val notch32k = BiquadFilter()
    private val notch40k = BiquadFilter()
    private val notch48k = BiquadFilter()
    private val notch64k = BiquadFilter()

    private var prevCableSample = 0f
    private var rmsTracker = 0.015f
    private var calibBaselineRms = 0.002f
    private var framePeakSample = 0f
    private var hopClipGlitchCount = 0

    // Hardware & IMU telemetry state
    private var currentMotionLevel = 0f
    private var currentJerkLevel = 0f
    private var currentHeadingRateDegPerSec = 0f
    private var isActivelyWalking = false
    private var isJackConnected = false
    private var isInternalMicRouted = false
    private var headingRad = 0f
    private var pitchDeg = 0f
    private var rollDeg = 0f
    private var currentMagFluxDeltaUt = 0f
    private var hasMagnetometer = false
    private var relElevationCm = 0f
    private var batteryPercent = 100
    private var isCharging = false
    private var ramUsagePercent = 0
    private var ramAutoTrimmed = false
    private var ringFillPercent = 0
    private var ringOverruns = 0L
    private var sweepDirection = SweepDirection.FORWARD
    private var currentUtm: UtmCoordinate? = null
    private var stepCount = 0
    private var gyroAvailable = false
    private var metersPerDegLat = 110950.0
    private var metersPerDegLon = 90540.0

    // Calibration & confidence state
    private var calibTarget = 80
    private var calibCount = 0
    private var warmUpRemaining = 8
    private var emaPhaseQuad = 0f
    private var emaPhaseLock = 0f
    private var emaFeatureVariance = 0f

    private var settings = PassiveSettings()

    // 20x20 Spatial Grid for 3D Tomography & +x intersection
    private val gridSize = 20
    private val gridIntensities = FloatArray(gridSize * gridSize)
    private val gridPolarities = FloatArray(gridSize * gridSize)
    private val gridDepths = FloatArray(gridSize * gridSize)
    private val gridTerrainOffsetsCm = FloatArray(gridSize * gridSize)
    private val gridClasses = IntArray(gridSize * gridSize)
    private val pass1Path = BooleanArray(gridSize * gridSize)
    private val pass2CrossPath = BooleanArray(gridSize * gridSize)
    private val starDiagPath = BooleanArray(gridSize * gridSize)
    private val alarmLockedCells = BooleanArray(gridSize * gridSize)

    private var cursorX = 10f
    private var cursorY = 10f
    private var sweepPhase = 0f

    private var crossScanStage = CrossScanStage.IDLE
    private var pass1HeadingRad = 0f
    private var hasPass1Heading = false
    private var axis1Done = false
    private var axis2Done = false
    private var axis3Done = false
    private var axis4Done = false
    private var lastAlarmLogMs = 0L
    private var lastAlarmCellIdx = -1

    // Forward -> Turnaround/Dip -> Return same-spot tracker for autonomous +x entry
    private var forwardReturnPhase = ForwardReturnPhase.SEARCHING
    private var forwardPeakUtm: UtmCoordinate? = null
    private var forwardPeakGridX = 10
    private var forwardPeakGridY = 10
    private var forwardPeakHeadingRad = 0f
    private var forwardPeakTimestampMs = 0L
    private var forwardDipFrames = 0

    init {
        configureSampleRate(48000f)
        resetGroundBalance()
    }

    @Synchronized
    fun updateSettings(newSettings: PassiveSettings) {
        val validStft = validateWindowSize(newSettings.stftWindowSize)
        if (validStft != windowSize) {
            reallocateStftWindow(validStft)
        }
        settings = newSettings
        calibTarget = newSettings.calibTargetFrames.coerceIn(20, 400)
        configureFiltersForSampleRate(sampleRate)
    }

    @Synchronized
    fun applyRuntimeAutoOptimize(newSettings: PassiveSettings) {
        val prev = settings
        settings = newSettings
        val freqShifted = abs(newSettings.highPassHz - prev.highPassHz) >= 3f ||
            abs(newSettings.lowPassHz - prev.lowPassHz) >= 500f ||
            abs(newSettings.cutoffFreqHz - prev.cutoffFreqHz) >= 500f ||
            newSettings.moistureSalinityFilterEnabled != prev.moistureSalinityFilterEnabled
        if (freqShifted) {
            configureFiltersForSampleRate(sampleRate)
        }
    }

    private fun reallocateStftWindow(newSize: Int) {
        windowSize = newSize
        hopSize = max(128, newSize / overlapDivisor)
        fft = FftProcessor(newSize)
        ringBuffer = FloatArray(newSize)
        realBuf = FloatArray(newSize)
        imagBuf = FloatArray(newSize)
        rawMagBuf = FloatArray(newSize / 2)
        magBuf = FloatArray(newSize / 2)
        phaseBuf = FloatArray(newSize / 2)
        scratchMag = FloatArray(newSize / 2)
        prevUnitRe = Array(4) { FloatArray(newSize / 2) }
        prevUnitIm = Array(4) { FloatArray(newSize / 2) }
        prevStepRe = Array(4) { FloatArray(newSize / 2) }
        prevStepIm = Array(4) { FloatArray(newSize / 2) }
        plvHistoryCount = 0
        emaPhaseLock = 0f
        stationaryCarrierMask = BooleanArray(newSize / 2)
        ambientSpectrum = FloatArray(newSize / 2)
        ambientFramesCount = 0
        writeIndex = 0
        samplesSinceLastHop = 0
        temporalSg.reset()
    }

    @Synchronized
    fun configureSampleRate(sr: Float) {
        sampleRate = sr.coerceAtLeast(16000f)
        detectedJackCutoffHz = min(detectedJackCutoffHz, sampleRate * 0.45f)
        configureFiltersForSampleRate(sampleRate)
        mainsDetector.configure(sampleRate)
    }

    private fun configureFiltersForSampleRate(sr: Float) {
        val nyq = sr * 0.47f
        val isIronCoilProbe = settings.antennaProfile == AntennaProfile.IRON_ROD_70CM_FLAT_COIL

        if (settings.cableFilterEnabled) {
            cableHp.setHighPass(sr, if (isIronCoilProbe) 35f else 85f, 0.707f)
        } else {
            cableHp.enabled = false
        }

        if (settings.highPassEnabled) {
            hpFilter.setHighPass(sr, min(settings.highPassHz, nyq * 0.4f), 0.707f)
        } else {
            hpFilter.enabled = false
        }

        val effectiveUpperCutoff = if (settings.cutoffFilterEnabled) {
            min(settings.cutoffFreqHz, nyq)
        } else {
            nyq
        }

        if (settings.lowPassEnabled || settings.cutoffFilterEnabled) {
            val lpTarget = if (settings.lowPassEnabled) min(settings.lowPassHz, effectiveUpperCutoff) else effectiveUpperCutoff
            lpFilter.setLowPass(sr, lpTarget, 0.707f)
        } else {
            lpFilter.enabled = false
        }

        if (settings.bandPassEnabled) {
            val low = settings.bandPassLowHz
            val high = min(settings.bandPassHighHz, effectiveUpperCutoff)
            if (high > low + 100f) {
                bpHighEdge.setHighPass(sr, low, 0.85f)
                bpLowEdge.setLowPass(sr, high, 0.85f)
            } else {
                bpHighEdge.enabled = false
                bpLowEdge.enabled = false
            }
        } else {
            bpHighEdge.enabled = false
            bpLowEdge.enabled = false
        }

        if (settings.bandStopEnabled) {
            bandStopCustom.setNotch(sr, min(settings.bandStopCenterHz, nyq), settings.bandStopQ)
        } else {
            bandStopCustom.enabled = false
        }

        if (settings.enable50HzNotch || settings.batteryFilterEnabled) {
            notch50.setNotch(sr, 50f, 10f)
            notch60.setNotch(sr, 60f, 10f)
        } else {
            notch50.enabled = false
            notch60.enabled = false
        }

        if (settings.batteryFilterEnabled || settings.enable50HzNotch) {
            val rippleQ = if (isCharging) 8f else 14f
            notch100.setNotch(sr, 100f, rippleQ)
            notch120.setNotch(sr, 120f, rippleQ)
            notch150.setNotch(sr, 150f, 12f)
            notch180.setNotch(sr, 180f, 12f)
            notchBat15k.setNotch(sr, 15625f, 24f)
        } else {
            notch100.enabled = false
            notch120.enabled = false
            notch150.enabled = false
            notch180.enabled = false
            notchBat15k.enabled = false
        }

        if (settings.enableRfNotches) {
            notch20k.setNotch(sr, 20000f, 32f)
            notch24k.setNotch(sr, 24000f, 32f)
            notch32k.setNotch(sr, 32000f, 32f)
            notch40k.setNotch(sr, 40000f, 32f)
            notch48k.setNotch(sr, 48000f, 32f)
            notch64k.setNotch(sr, 64000f, 32f)
        } else {
            notch20k.enabled = false
            notch24k.enabled = false
            notch32k.enabled = false
            notch40k.enabled = false
            notch48k.enabled = false
            notch64k.enabled = false
        }
    }

    @Synchronized
    fun setFieldState(
        motion: Float,
        walking: Boolean,
        jackConnected: Boolean,
        headingRadians: Float,
        pitchDegrees: Float = 0f,
        rollDegrees: Float = 0f,
        jerkLevel: Float = 0f,
        headingRateDegPerSec: Float = 0f,
        internalMicRouted: Boolean = false,
        magFluxDeltaUt: Float = 0f,
        hasMagnetometer: Boolean = false,
        baroHpa: Float = 0f,
        elevationDeltaCm: Float = 0f,
        proximityNearSurface: Boolean = false,
        batteryPct: Int = 100,
        charging: Boolean = false,
        ramPct: Int = 0,
        ramTrimmedRecently: Boolean = false,
        ringFillPct: Int = 0,
        ringOverrunCount: Long = 0L,
        utm: UtmCoordinate? = null,
        steps: Int = 0,
        gyroPresent: Boolean = false
    ) {
        currentMotionLevel = 0.80f * currentMotionLevel + 0.20f * motion
        currentJerkLevel = jerkLevel
        currentHeadingRateDegPerSec = headingRateDegPerSec
        isActivelyWalking = walking
        isJackConnected = jackConnected
        isInternalMicRouted = internalMicRouted
        headingRad = headingRadians
        pitchDeg = pitchDegrees
        rollDeg = rollDegrees
        currentMagFluxDeltaUt = magFluxDeltaUt
        this.hasMagnetometer = hasMagnetometer
        relElevationCm = elevationDeltaCm
        batteryPercent = batteryPct
        ramUsagePercent = ramPct
        ramAutoTrimmed = ramTrimmedRecently
        ringFillPercent = ringFillPct
        ringOverruns = ringOverrunCount
        currentUtm = utm
        stepCount = steps
        gyroAvailable = gyroPresent
        if (utm != null) {
            metersPerDegLat = CoordinateMath.metersPerDegLat(utm.latitude)
            metersPerDegLon = CoordinateMath.metersPerDegLon(utm.latitude)
        }

        val chargingChanged = isCharging != charging
        isCharging = charging
        if (chargingChanged) {
            configureFiltersForSampleRate(sampleRate)
        }

        if (hasPass1Heading) {
            val diffDeg = abs((((headingRad - pass1HeadingRad) * 180f / PI.toFloat()) + 540f) % 360f - 180f)
            sweepDirection = if (diffDeg > 110f) SweepDirection.RETURN else SweepDirection.FORWARD
        } else {
            sweepDirection = SweepDirection.FORWARD
        }
    }

    @Synchronized
    fun resetForwardReturnTracker() {
        forwardReturnPhase = ForwardReturnPhase.SEARCHING
        forwardPeakUtm = null
        forwardPeakTimestampMs = 0L
        forwardDipFrames = 0
    }

    @Synchronized
    fun resetGroundBalance() {
        calibCount = 0
        warmUpRemaining = max(8, windowSize / hopSize)
        emaPhaseQuad = 0f
        emaPhaseLock = 0f
        plvHistoryCount = 0
        for (lane in 0 until 4) {
            prevUnitRe[lane].fill(0f)
            prevUnitIm[lane].fill(0f)
            prevStepRe[lane].fill(0f)
            prevStepIm[lane].fill(0f)
        }
        stationaryCarrierMask.fill(false)
        emaFeatureVariance = 0f
        rmsTracker = 0.002f
        calibBaselineRms = 0.002f
        hopClipGlitchCount = 0
        ambientSpectrum.fill(0f)
        ambientFramesCount = 0
        soilPreviewBuf.fill(0f)
        bandAccum.fill(0.0)
        passbandScanCount = 0
        prevVoicePeakBin = -1
        emaVoiceModulation = 0f
        temporalSg.reset()
        depthEstimator.reset()
        experientialMl.reset(keepExperienceWeights = true)
        resetFilterMemories()
    }

    @Synchronized
    fun importMlBrainSnapshot(snapshot: ExperientialBrainSnapshot) {
        experientialMl.importSnapshot(snapshot)
        detectedJackCutoffHz = snapshot.jackCutoffHz.coerceIn(14000f, sampleRate * 0.46f)
        if (snapshot.soilBaselinePreview.size == 48) {
            System.arraycopy(snapshot.soilBaselinePreview, 0, soilPreviewBuf, 0, 48)
        }
        if (snapshot.sampleCount >= 4) {
            // Preserve long-term ML experience weights, but re-anchor local ground mean &
            // run a 20-frame live ambient + RF-carrier lock on startup for current location/coil.
            experientialMl.resetSessionBaselineKeepExperience()
            val lockTail = min(20, calibTarget)
            calibCount = (calibTarget - lockTail).coerceAtLeast(0)
            ambientFramesCount = 0
            stationaryCarrierMask.fill(false)
            warmUpRemaining = max(4, windowSize / hopSize)
        }
    }

    @Synchronized
    fun exportMlBrainSnapshot(): ExperientialBrainSnapshot =
        experientialMl.exportSnapshot(soilPreviewBuf)

    @Synchronized
    fun resetMlBrain() {
        experientialMl.reset(keepExperienceWeights = false)
        detectedJackCutoffHz = (sampleRate * 0.44f).coerceIn(21000f, 82000f)
        resetGroundBalance()
    }

    @Synchronized
    fun reinforceMlFromPinpoint(category: AnomalyCategory) {
        experientialMl.reinforceConfirmedTarget(category)
    }

    fun getCalibratedExperienceScore(): Int = experientialMl.experienceScore

    fun getCalibrationSessionsCount(): Int = experientialMl.calibrationSessionsCount

    @Synchronized
    fun trimBuffers() {
        ringBuffer.fill(0f)
        realBuf.fill(0f)
        imagBuf.fill(0f)
        rawMagBuf.fill(0f)
        magBuf.fill(0f)
        phaseBuf.fill(0f)
        scratchMag.fill(0f)
        for (lane in 0 until 4) {
            prevUnitRe[lane].fill(0f)
            prevUnitIm[lane].fill(0f)
            prevStepRe[lane].fill(0f)
            prevStepIm[lane].fill(0f)
        }
        plvHistoryCount = 0
        emaPhaseLock = 0f
        previewBuf.fill(0f)
        writeIndex = 0
        samplesSinceLastHop = 0
        framePeakSample = 0f
        prevCableSample = 0f
        mainsDetector.reset()
        temporalSg.reset()
        depthEstimator.reset()
        resetFilterMemories()
    }

    @Synchronized
    fun trimTransientScratch() {
        realBuf.fill(0f)
        imagBuf.fill(0f)
        rawMagBuf.fill(0f)
        phaseBuf.fill(0f)
        scratchMag.fill(0f)
        for (lane in 0 until 4) {
            prevUnitRe[lane].fill(0f)
            prevUnitIm[lane].fill(0f)
            prevStepRe[lane].fill(0f)
            prevStepIm[lane].fill(0f)
        }
        plvHistoryCount = 0
        mainsDetector.reset()
    }

    private fun resetFilterMemories() {
        cableHp.reset()
        hpFilter.reset(); lpFilter.reset()
        bpHighEdge.reset(); bpLowEdge.reset()
        bandStopCustom.reset()
        notch50.reset(); notch60.reset(); notch100.reset(); notch120.reset(); notch150.reset(); notch180.reset(); notchBat15k.reset()
        notch20k.reset(); notch24k.reset(); notch32k.reset()
        notch40k.reset(); notch48k.reset(); notch64k.reset()
    }

    @Synchronized
    fun resetSpatialGrid() {
        gridIntensities.fill(0f)
        gridPolarities.fill(0f)
        gridDepths.fill(0f)
        gridTerrainOffsetsCm.fill(0f)
        gridClasses.fill(0)
        pass1Path.fill(false)
        pass2CrossPath.fill(false)
        starDiagPath.fill(false)
        alarmLockedCells.fill(false)
        cursorX = 10f
        cursorY = 10f
        sweepPhase = 0f
        crossScanStage = CrossScanStage.IDLE
        hasPass1Heading = false
        axis1Done = false
        axis2Done = false
        axis3Done = false
        axis4Done = false
        lastAlarmCellIdx = -1
    }

    @Synchronized
    fun getSpatialGridSnapshot(): SpatialGridSnapshot {
        var peak = 0f
        var activeCount = 0
        for (i in gridIntensities.indices) {
            val v = gridIntensities[i]
            if (v > peak) peak = v
            if (v > settings.baseMahalCutoff) activeCount++
        }
        return SpatialGridSnapshot(
            size = gridSize,
            intensities = gridIntensities.copyOf(),
            polarities = gridPolarities.copyOf(),
            depthsCm = gridDepths.copyOf(),
            terrainOffsetsCm = gridTerrainOffsetsCm.copyOf(),
            classes = gridClasses.copyOf(),
            pass1Path = pass1Path.copyOf(),
            pass2CrossPath = pass2CrossPath.copyOf(),
            starDiagPath = starDiagPath.copyOf(),
            alarmLockedCells = alarmLockedCells.copyOf(),
            cursorX = cursorX.toInt().coerceIn(0, gridSize - 1),
            cursorY = cursorY.toInt().coerceIn(0, gridSize - 1),
            peakMahal = peak,
            anomalyCellCount = activeCount
        )
    }

    @Synchronized
    fun pushSamples(
        samples: FloatArray,
        count: Int,
        onAlarmLock: ((AlarmLockTrigger) -> Unit)? = null
    ): ScanMetrics? {
        var latestMetrics: ScanMetrics? = null
        val activeSoftwareGain = if (sweepDirection == SweepDirection.RETURN) {
            settings.softwareGainReturn
        } else {
            settings.softwareGainForward
        }

        if (isInternalMicRouted || (settings.requireAntennaConnection && !isJackConnected)) {
            ringBuffer.fill(0f)
            samplesSinceLastHop = 0
            hopClipGlitchCount = 0
            return buildBlockedMetrics(
                stftLatencyMs = (hopSize * 1000f) / sampleRate,
                liveRms = 0f,
                humRatio = 0f,
                indoorHum = false,
                activeGain = activeSoftwareGain,
                internalMicBlocked = isInternalMicRouted
            )
        }

        for (i in 0 until count) {
            val raw = samples[i]
            if (abs(raw) > 0.96f) {
                hopClipGlitchCount++
            }
            mainsDetector.pushRawSample(raw)

            // Pre-STFT Stage 1: Cable microphonic slew-rate de-glitcher & subsonic DC bias HP
            var s = if (settings.cableFilterEnabled) {
                val hp = cableHp.process(raw)
                val maxDelta = max(0.08f, rmsTracker * 6.5f)
                val delta = hp - prevCableSample
                val deglitched = if (abs(delta) > maxDelta) {
                    prevCableSample + (if (delta > 0f) maxDelta else -maxDelta)
                } else hp
                prevCableSample = deglitched
                deglitched
            } else {
                raw
            }

            // Pre-STFT Stage 2: Passband shaping (HP -> LP [with cutoff] -> BP [with cutoff] -> BS)
            s = hpFilter.process(s)
            s = lpFilter.process(s)
            s = bpHighEdge.process(s)
            s = bpLowEdge.process(s)
            s = bandStopCustom.process(s)

            // Pre-STFT Stage 3: AC Mains 50/60Hz (incl. 2nd & 3rd harmonics), Battery ripple & Self-RFI notches
            s = notch50.process(s)
            s = notch60.process(s)
            s = notch100.process(s)
            s = notch120.process(s)
            s = notch150.process(s)
            s = notch180.process(s)
            s = notchBat15k.process(s)

            s = notch20k.process(s)
            s = notch24k.process(s)
            s = notch32k.process(s)
            s = notch40k.process(s)
            s = notch48k.process(s)
            s = notch64k.process(s)

            val absS = abs(s)
            rmsTracker = 0.996f * rmsTracker + 0.004f * absS
            if (absS > framePeakSample) framePeakSample = absS

            val gated = if (settings.cutoffFilterEnabled && absS < settings.cutoffNoiseGate * 0.04f) {
                s * 0.15f
            } else {
                s
            }
            val normalized = (gated * activeSoftwareGain).coerceIn(-12f, 12f)

            ringBuffer[writeIndex] = normalized
            writeIndex = (writeIndex + 1) % windowSize
            samplesSinceLastHop++

            if (samplesSinceLastHop >= hopSize) {
                samplesSinceLastHop = 0
                latestMetrics = processStftFrame(activeSoftwareGain, onAlarmLock)
                framePeakSample = 0f
                hopClipGlitchCount = 0
            }
        }
        return latestMetrics
    }

    private fun processStftFrame(
        activeGain: Float,
        onAlarmLock: ((AlarmLockTrigger) -> Unit)?
    ): ScanMetrics {
        val isCalibratingPass = calibCount < calibTarget
        val hardMicBlock = isInternalMicRouted
        val noJackBlock = settings.requireAntennaConnection && !isJackConnected
        val antennaBlocked = hardMicBlock || noJackBlock
        val stftLatencyMs = (hopSize * 1000f) / sampleRate
        val humRatio = mainsDetector.detectMainsRatio()
        val indoorHum = humRatio > 4.2f

        if (antennaBlocked) {
            rawMagBuf.fill(0f)
            magBuf.fill(0f)
            previewBuf.fill(0f)
            emaPhaseLock = 0f
            rmsTracker = 0f
            hopClipGlitchCount = 0
            return buildBlockedMetrics(
                stftLatencyMs = stftLatencyMs,
                liveRms = 0f,
                humRatio = 0f,
                indoorHum = false,
                activeGain = activeGain,
                internalMicBlocked = hardMicBlock
            )
        }

        var idx = writeIndex
        var sumSq = 0f
        for (i in 0 until windowSize) {
            val v = ringBuffer[idx] * fft.hannWindow[i]
            realBuf[i] = v
            imagBuf[i] = 0f
            sumSq += v * v
            idx = (idx + 1) % windowSize
        }
        val liveRms = sqrt(sumSq / windowSize).coerceIn(0f, 3f)

        // Complex STFT Stage 4: compute BOTH magnitude & phase quadrature Re/Im
        fft.computeMagnitudeAndPhase(realBuf, imagBuf, rawMagBuf, phaseBuf)

        // Post-STFT Stage 5: Bidirectional Savitzky-Golay spectral smoothing (zero phase shift)
        if (settings.savitzkyGolayBidirectional) {
            fft.applyBidirectionalSavitzkyGolay(rawMagBuf, scratchMag)
        }
        System.arraycopy(rawMagBuf, 0, magBuf, 0, magBuf.size)

        val freqPerBin = sampleRate / windowSize
        val minFreq = max(45f, settings.highPassHz)
        val maxFreq = min(
            sampleRate * 0.47f,
            min(settings.lowPassHz, settings.cutoffFreqHz)
        ).coerceAtLeast(minFreq + 500f)

        val minBin = (minFreq / freqPerBin).toInt().coerceIn(1, magBuf.size - 16)
        val maxBin = (maxFreq / freqPerBin).toInt().coerceIn(minBin + 12, magBuf.size - 1)

        val crestRatio = framePeakSample / rmsTracker.coerceAtLeast(1e-5f)

        // Populate 48-bin 4-band quasi-logarithmic live spectrum preview (12 bins per geophysical band)
        val totalSpan = (maxBin - minBin).coerceAtLeast(16)
        val bandRatios = floatArrayOf(0f, 0.03f, 0.16f, 0.45f, 1.0f)
        for (bandIdx in 0 until 4) {
            val bandStartBin = minBin + (totalSpan * bandRatios[bandIdx]).toInt()
            val bandEndBin = max(bandStartBin + 1, minBin + (totalSpan * bandRatios[bandIdx + 1]).toInt())
            val bandSpan = (bandEndBin - bandStartBin).coerceAtLeast(1)
            for (localIdx in 0 until 12) {
                val p = bandIdx * 12 + localIdx
                val bStart = (bandStartBin + (localIdx * bandSpan) / 12).coerceIn(minBin, maxBin)
                val bEnd = (bandStartBin + ((localIdx + 1) * bandSpan) / 12).coerceIn(bStart, maxBin)
                var peak = 0f
                var sum = 0f
                var cnt = 0
                for (b in bStart..bEnd) {
                    val v = rawMagBuf[b]
                    if (v > peak) peak = v
                    sum += v
                    cnt++
                }
                val blended = 0.65f * peak + 0.35f * (sum / cnt.coerceAtLeast(1))
                val coilPreviewGain = (1.25f / calibBaselineRms.coerceIn(0.00018f, 0.012f)).coerceIn(85f, 3000f)
                val norm = (ln(1f + blended * coilPreviewGain) / 4.6f).coerceIn(0f, 1f)
                previewBuf[p] = if (isCalibratingPass) norm else (0.35f * previewBuf[p] + 0.65f * norm)
            }
        }

        // Calibration warm-up skip so Hann buffer isn't half-zero
        if (warmUpRemaining > 0 && calibCount == 0) {
            warmUpRemaining--
            return buildWarmUpMetrics(
                stftLatencyMs = stftLatencyMs,
                liveRms = liveRms,
                humRatio = humRatio,
                indoorHum = indoorHum,
                activeGain = activeGain
            )
        }

        // Solder-joint / jack-flex clipping & micro-crackle guard
        val hasCableClipGlitch = hopClipGlitchCount >= 3

        val isCalibrating = calibCount < calibTarget
        if (isCalibrating && !hasCableClipGlitch) {
            val progressFrac = calibCount.toFloat() / calibTarget.coerceAtLeast(1)

            // Calibration Step 1 (0..25%): Profile SM-X115 jack passband cutoff & equalize band gain
            if (progressFrac <= 0.30f) {
                profileJackPassband(minBin, maxBin, freqPerBin)
            }

            // Accumulate baseline ambient spectrum strictly from rawMagBuf
            if (ambientFramesCount == 0) {
                calibBaselineRms = liveRms.coerceAtLeast(0.00015f)
                for (b in minBin until maxBin) {
                    ambientSpectrum[b] = rawMagBuf[b]
                }
                for (p in 0 until 48) {
                    soilPreviewBuf[p] = previewBuf[p]
                }
                ambientFramesCount = 1
            } else {
                ambientFramesCount++
                val alpha = 1f / ambientFramesCount.coerceAtMost(80)
                calibBaselineRms = calibBaselineRms * (1f - alpha) + liveRms.coerceAtLeast(0.00015f) * alpha
                for (b in minBin until maxBin) {
                    ambientSpectrum[b] = ambientSpectrum[b] * (1f - alpha) + rawMagBuf[b] * alpha
                }
                for (p in 0 until 48) {
                    soilPreviewBuf[p] = soilPreviewBuf[p] * (1f - alpha) + previewBuf[p] * alpha
                }
            }
        }

        // Post-STFT Stage 7: Non-feedback Wiener floor subtraction + stationary CW RF carrier blocker
        if (settings.ambientNoiseFilterEnabled && ambientFramesCount >= 1) {
            val floorScale = if (indoorHum) 0.88f else 0.72f
            for (b in minBin until maxBin) {
                val rawVal = rawMagBuf[b]
                if (stationaryCarrierMask[b]) {
                    val wingLo = ambientSpectrum[(b - 4).coerceAtLeast(minBin)]
                    val wingHi = ambientSpectrum[(b + 4).coerceAtMost(maxBin - 1)]
                    val localSoilFloor = ((wingLo + wingHi) * 0.5f) * (1f - floorScale)
                    val dampedExcess = rawVal - ambientSpectrum[b] * (floorScale + 0.85f)
                    magBuf[b] = max(localSoilFloor, dampedExcess)
                } else {
                    val sub = rawVal - ambientSpectrum[b] * floorScale
                    val minFloor = rawVal * 0.15f
                    magBuf[b] = if (sub > minFloor) sub else minFloor
                }
            }
        }

        // Extract 4 Post-STFT log-band magnitudes + weighted phase quadrature
        val instPhaseQuad = extract5Features(minBin, maxBin, rawFeat4Buf)
        temporalSg.pushAndSmooth(rawFeat4Buf, feat4Buf, settings.savitzkyGolayBidirectional)
        emaPhaseQuad = if (settings.savitzkyGolayBidirectional) {
            0.55f * emaPhaseQuad + 0.45f * instPhaseQuad
        } else {
            instPhaseQuad
        }
        System.arraycopy(feat4Buf, 0, feat5Buf, 0, 4)
        feat5Buf[4] = emaPhaseQuad

        // Post-STFT acoustic speech / bird-chirp ("چهچه") modulation check in 300..4500 Hz
        val acousticChirpRatio = computeVoiceChirpGuardRatio(freqPerBin, maxBin)

        // Post-STFT Temporal Phase-Lock Coherence (PLV) across consecutive hops (excluding stationary CW RF carriers & indoor AC harmonics)
        val plvMinBin = if (indoorHum) max(minBin, (190f / freqPerBin).toInt().coerceIn(minBin, maxBin - 4)) else minBin
        val instPlv = computePhaseLockCoherence(plvMinBin, maxBin)
        emaPhaseLock = if (plvHistoryCount <= 9) instPlv else (0.45f * emaPhaseLock + 0.55f * instPlv)

        if (isCalibrating) {
            if (!hasCableClipGlitch && liveRms >= 1e-6f) {
                calibCount++
                val maskLockPoint = (calibTarget - min(10, calibTarget / 2)).coerceAtLeast(1)
                if (calibCount == maskLockPoint && ambientFramesCount >= 4) {
                    updateStationaryRfCarrierMask(minBin, maxBin)
                    experientialMl.resetSessionBaselineKeepExperience()
                } else {
                    experientialMl.observeCalibrationSample(feat5Buf, currentMotionLevel)
                }
                if (calibCount >= calibTarget) {
                    updateStationaryRfCarrierMask(minBin, maxBin)
                    experientialMl.completeCalibrationSession()
                }
            }
            val stage = when {
                calibCount < (calibTarget * 0.25f) -> AutoCalibStage.PASSBAND_SCAN
                calibCount < (calibTarget * 0.80f) -> AutoCalibStage.SOIL_FINGERPRINT
                else -> AutoCalibStage.MOTION_LEARN
            }
            return buildCalibrationMetrics(
                stftLatencyMs = stftLatencyMs,
                liveRms = liveRms,
                humRatio = humRatio,
                indoorHum = indoorHum,
                activeGain = activeGain,
                autoCalibStage = stage
            )
        }

        // Dead/open input guard: never phase-lock or trigger alarms on pure quantization silence
        if (liveRms < 1e-6f) {
            emaPhaseLock = 0f
            return buildBlockedMetrics(
                stftLatencyMs = stftLatencyMs,
                liveRms = 0f,
                humRatio = 0f,
                indoorHum = false,
                activeGain = activeGain,
                internalMicBlocked = false
            ).copy(antennaBlocked = false, isJackConnected = isJackConnected)
        }

        // Effective detection threshold scaled for environment & indoor AC hum guard
        val batteryPenalty = if (settings.batteryFilterEnabled && (isCharging || batteryPercent < 18)) 0.35f else 0f
        val ambientPenalty = if (settings.ambientNoiseFilterEnabled && indoorHum) 1.55f else if (indoorHum) 0.85f else 0f
        val openMicMargin = if (!isJackConnected) 1.25f else 0f
        val effThresh = settings.baseMahalCutoff +
            ambientPenalty +
            batteryPenalty +
            openMicMargin +
            (if (isActivelyWalking) 0.30f else 0f)
        val radiusThresh = effThresh * 0.72f

        // Post-STFT Stage 8: Fast O(5) Experiential ML inference + Phase-Lock Coherence + 3 safety guards
        val salinityStr = if (settings.moistureSalinityFilterEnabled) settings.salinityRejectionStrength else 0f
        val effectiveAcousticGuard = if (hasCableClipGlitch) 9.9f else acousticChirpRatio
        val mlResult = experientialMl.inferAndLearn(
            rawFeat5 = feat5Buf,
            motionLevel = currentMotionLevel,
            jerkLevel = currentJerkLevel,
            headingRateDegPerSec = currentHeadingRateDegPerSec,
            salinityStrength = salinityStr,
            effectiveThreshold = effThresh,
            acousticChirpRatio = effectiveAcousticGuard,
            crestRatio = crestRatio,
            bilingualUi = settings.bilingualUi,
            phaseLockCoherence = emaPhaseLock
        )

        // Update Wiener ambient spectrum & preview gently ONLY when idle background is verified clean
        if (settings.autoFullCalibration &&
            !mlResult.motionFrozen &&
            !mlResult.areaJumpSuppressed &&
            !mlResult.acousticRejected &&
            mlResult.score < radiusThresh * 0.65f
        ) {
            for (b in minBin until maxBin) {
                ambientSpectrum[b] = ambientSpectrum[b] * 0.995f + rawMagBuf[b] * 0.005f
            }
            for (p in 0 until 48) {
                soilPreviewBuf[p] = soilPreviewBuf[p] * 0.995f + previewBuf[p] * 0.005f
            }
        }

        val score = mlResult.score
        // Indoor / Empty Noise-Floor Guard: never fire false targets on incoherent noise or indoor 50/60Hz EMI
        val indoorPlvBlocked = indoorHum && emaPhaseLock < 0.40f
        val emptyNoiseFloorBlocked = emaPhaseLock < 0.28f && liveRms < calibBaselineRms * 1.15f
        val isRealAnomaly = mlResult.anomalyCategory != AnomalyCategory.BASELINE &&
            !mlResult.motionFrozen &&
            !mlResult.areaJumpSuppressed &&
            !mlResult.acousticRejected &&
            !indoorPlvBlocked &&
            !emptyNoiseFloorBlocked

        val alarmActive = isRealAnomaly && score >= effThresh
        val radiusDetected = isRealAnomaly && score >= radiusThresh && !alarmActive

        val polarity = when (mlResult.anomalyCategory) {
            AnomalyCategory.VOID_DIELECTRIC -> if (mlResult.targetClass == TargetClass.SAROOJ) -0.55f else -1.0f
            AnomalyCategory.FERROUS -> 0.90f
            AnomalyCategory.CONDUCTIVE -> 1.0f
            AnomalyCategory.BASELINE -> 0f
        }

        val depthEstimate = depthEstimator.estimate(
            liveRms = liveRms,
            baselineRms = calibBaselineRms,
            mahalScore = score,
            effectiveThreshold = effThresh,
            feat5 = feat5Buf,
            category = mlResult.anomalyCategory,
            soilType = settings.soilType,
            relElevationCm = relElevationCm,
            isAnomalyActive = alarmActive || radiusDetected
        )
        val estDepthCm = depthEstimate.depthCm

        updateSpatialAndStarCrossScan(
            mahalDist = score,
            polarity = polarity,
            depthCm = estDepthCm,
            targetClass = mlResult.targetClass,
            radiusDetected = radiusDetected,
            alarmActive = alarmActive,
            onAlarmLock = onAlarmLock
        )

        val shapeType = if (!alarmActive && !radiusDetected) {
            ShapeType.SCANNING
        } else {
            classifyShapeFromGrid(effThresh)
        }

        val axesDone = listOf(axis1Done, axis2Done, axis3Done, axis4Done).count { it }

        // Track background spectral energy stability variance for AutoOptimizeController
        var varSum = 0f
        for (k in 0 until 4) {
            val d = rawFeat4Buf[k] - feat4Buf[k]
            varSum += d * d
        }
        val instVar = (varSum * 0.25f).coerceIn(0f, 4f)
        if (!alarmActive && !radiusDetected && !mlResult.motionFrozen) {
            emaFeatureVariance = if (emaFeatureVariance == 0f) instVar else 0.90f * emaFeatureVariance + 0.10f * instVar
        }

        val cxCell = cursorX.toInt().coerceIn(0, gridSize - 1)
        val cyCell = cursorY.toInt().coerceIn(0, gridSize - 1)
        updateForwardReturnTracker(
            nowMs = System.currentTimeMillis(),
            alarmActive = alarmActive,
            score = score,
            radiusThresh = radiusThresh,
            cellX = cxCell,
            cellY = cyCell
        )

        return ScanMetrics(
            mahalDistance = score,
            actualSampleRate = sampleRate.toInt(),
            stftWindowSize = windowSize,
            stftLatencyMs = stftLatencyMs,
            anomalyCategory = if (indoorPlvBlocked || emptyNoiseFloorBlocked) AnomalyCategory.BASELINE else mlResult.anomalyCategory,
            targetClass = if (indoorPlvBlocked || emptyNoiseFloorBlocked) TargetClass.NATURAL_GROUND else mlResult.targetClass,
            subHint = if (indoorPlvBlocked) {
                if (settings.bilingualUi) "نویز برق خانگی مهار شد" else "Indoor AC Hum Filtered"
            } else {
                mlResult.subHint
            },
            phaseShiftDeg = mlResult.phaseShiftDeg,
            phaseLockCoherence = emaPhaseLock,
            confidence = if (indoorPlvBlocked || emptyNoiseFloorBlocked) 0f else mlResult.confidence,
            estDepthCm = estDepthCm,
            signalExcessDb = depthEstimate.signalExcessDb,
            shapeType = shapeType,
            calibProgress = calibCount,
            calibTarget = calibTarget,
            autoCalibStage = AutoCalibStage.LOCKED,
            isCalibrated = true,
            effectiveThreshold = effThresh,
            radiusThreshold = radiusThresh,
            jackCutoffHz = detectedJackCutoffHz,
            liveSignalLevel = (liveRms * 100f).coerceIn(0f, 100f),
            ambientNoiseLevel = (rmsTracker * 100f).coerceIn(0f, 100f),
            indoorMainsNoise = indoorHum,
            mainsHumRatio = humRatio,
            isJackConnected = isJackConnected,
            internalMicBlocked = false,
            antennaBlocked = false,
            motionFrozen = mlResult.motionFrozen,
            areaJumpSuppressed = mlResult.areaJumpSuppressed,
            acousticRejected = mlResult.acousticRejected,
            radiusDetected = radiusDetected,
            alarmActive = alarmActive,
            sweepDirection = sweepDirection,
            activeSoftwareGain = activeGain,
            crossScanStage = crossScanStage,
            axesCompletedCount = axesDone,
            headingDeg = ((headingRad * 180f / PI.toFloat()) + 360f) % 360f,
            pitchDeg = pitchDeg,
            rollDeg = rollDeg,
            magFluxDeltaUt = currentMagFluxDeltaUt,
            hasMagnetometer = hasMagnetometer,
            batteryPercent = batteryPercent,
            isCharging = isCharging,
            ramUsagePercent = ramUsagePercent,
            ramAutoTrimmed = ramAutoTrimmed,
            ringFillPercent = ringFillPercent,
            ringOverruns = ringOverruns,
            polarity = polarity,
            sensorVariance = emaFeatureVariance,
            learnedExperienceCycles = experientialMl.experienceScore,
            calibrationSessionsCount = experientialMl.calibrationSessionsCount,
            forwardReturnPhase = forwardReturnPhase,
            altitudeMeters = currentUtm?.altitudeMeters ?: 0.0,
            metersPerDegLat = metersPerDegLat,
            metersPerDegLon = metersPerDegLon,
            stepCount = stepCount,
            gyroAvailable = gyroAvailable,
            bandEnergies = feat4Buf.copyOf(),
            spectrumPreview = previewBuf.copyOf(),
            soilBaselinePreview = soilPreviewBuf.copyOf()
        )
    }

    private fun updateForwardReturnTracker(
        nowMs: Long,
        alarmActive: Boolean,
        score: Float,
        radiusThresh: Float,
        cellX: Int,
        cellY: Int
    ) {
        if (forwardReturnPhase != ForwardReturnPhase.SEARCHING &&
            forwardPeakTimestampMs > 0L &&
            (nowMs - forwardPeakTimestampMs) > 45_000L
        ) {
            forwardReturnPhase = ForwardReturnPhase.SEARCHING
            forwardDipFrames = 0
        }

        when (forwardReturnPhase) {
            ForwardReturnPhase.SEARCHING -> {
                if (alarmActive) {
                    forwardPeakUtm = currentUtm
                    forwardPeakGridX = cellX
                    forwardPeakGridY = cellY
                    forwardPeakHeadingRad = headingRad
                    forwardPeakTimestampMs = nowMs
                    forwardDipFrames = 0
                    forwardReturnPhase = ForwardReturnPhase.FORWARD_BEEP
                }
            }
            ForwardReturnPhase.FORWARD_BEEP -> {
                val turnedAround = CoordinateMath.headingDifferenceDeg(headingRad, forwardPeakHeadingRad) >= 85f
                if (!alarmActive && score < radiusThresh * 0.90f) {
                    forwardDipFrames++
                } else if (!alarmActive) {
                    forwardDipFrames = max(0, forwardDipFrames)
                }
                if (forwardDipFrames >= 3 || (turnedAround && forwardDipFrames >= 2 && !alarmActive)) {
                    forwardReturnPhase = ForwardReturnPhase.READY_RETURN
                }
            }
            ForwardReturnPhase.READY_RETURN -> {
                if (alarmActive) {
                    val gpsValid = currentUtm != null && forwardPeakUtm != null &&
                        (currentUtm?.accuracyMeters ?: 99f) <= 15f &&
                        (forwardPeakUtm?.accuracyMeters ?: 99f) <= 15f
                    val sameSpot = if (gpsValid) {
                        CoordinateMath.distanceMeters(currentUtm, forwardPeakUtm) <= 3.0f
                    } else {
                        val dx = (cellX - forwardPeakGridX).toFloat()
                        val dy = (cellY - forwardPeakGridY).toFloat()
                        sqrt(dx * dx + dy * dy) <= 3.0f
                    }
                    if (sameSpot) {
                        forwardReturnPhase = ForwardReturnPhase.CROSS_PLUS_AUTO
                    } else {
                        // Treat as a fresh forward peak at the new location
                        forwardPeakUtm = currentUtm
                        forwardPeakGridX = cellX
                        forwardPeakGridY = cellY
                        forwardPeakHeadingRad = headingRad
                        forwardPeakTimestampMs = nowMs
                        forwardDipFrames = 0
                        forwardReturnPhase = ForwardReturnPhase.FORWARD_BEEP
                    }
                }
            }
            ForwardReturnPhase.CROSS_PLUS_AUTO -> {
                // Remains latched until ViewModel starts +x and calls resetForwardReturnTracker()
            }
        }
    }

    private fun profileJackPassband(minBin: Int, maxBin: Int, freqPerBin: Float) {
        val total = (maxBin - minBin).coerceAtLeast(8)
        val ratios = floatArrayOf(0f, 0.03f, 0.16f, 0.45f, 1.0f)
        passbandScanCount++
        for (b in 0 until 4) {
            val start = minBin + (total * ratios[b]).toInt()
            val end = max(start + 1, minBin + (total * ratios[b + 1]).toInt())
            var sum = 0.0
            for (k in start until min(end, rawMagBuf.size)) {
                sum += rawMagBuf[k]
            }
            bandAccum[b] += sum / (end - start).coerceAtLeast(1)
        }
        // Estimate effective passband ceiling of SM-X115 jack + 80-turn coil
        var highestActiveBin = minBin + 4
        var midRef = 0f
        val midEnd = min(maxBin, minBin + total / 3)
        for (k in minBin until midEnd) midRef = max(midRef, rawMagBuf[k])
        val rollFloor = midRef * 0.04f
        for (k in maxBin - 1 downTo minBin + 4) {
            if (rawMagBuf[k] > rollFloor) {
                highestActiveBin = k
                break
            }
        }
        val estCutoff = (highestActiveBin * freqPerBin).coerceIn(18000f, min(86000f, sampleRate * 0.45f))
        detectedJackCutoffHz = 0.85f * detectedJackCutoffHz + 0.15f * estCutoff

        val weights = FloatArray(4) { 1.0f }
        val b1Avg = (bandAccum[1] / passbandScanCount.coerceAtLeast(1)).coerceAtLeast(1e-7)
        for (b in 0 until 4) {
            val bAvg = (bandAccum[b] / passbandScanCount.coerceAtLeast(1)).coerceAtLeast(1e-7)
            weights[b] = sqrt((b1Avg / bAvg).toFloat()).coerceIn(0.72f, 1.35f)
        }
        experientialMl.updateJackPassbandProfile(detectedJackCutoffHz, weights)
    }

    private fun extract5Features(minBin: Int, maxBin: Int, out4: FloatArray): Float {
        val total = (maxBin - minBin).coerceAtLeast(8)
        val ratios = floatArrayOf(0f, 0.03f, 0.16f, 0.45f, 1.0f)
        for (b in 0 until 4) {
            val start = minBin + (total * ratios[b]).toInt()
            val end = max(start + 1, minBin + (total * ratios[b + 1]).toInt())
            var sumSq = 0.0
            for (k in start until min(end, magBuf.size)) {
                val m = magBuf[k].toDouble()
                sumSq += m * m
            }
            val meanPower = sumSq / (end - start).coerceAtLeast(1)
            // 1e-11 floor (-110 dBFS) preserves full dynamic range for unamplified hand-wound 75-turn coils
            out4[b] = ln(1e-11 + meanPower).toFloat()
        }

        // Energy-weighted Post-STFT phase quadrature across target bands
        var weightedPhase = 0.0
        var totalWeight = 0.0
        for (k in minBin until min(maxBin, magBuf.size)) {
            val w = magBuf[k].toDouble() * magBuf[k].toDouble()
            weightedPhase += phaseBuf[k].toDouble() * w
            totalWeight += w
        }
        return if (totalWeight > 1e-12) {
            (weightedPhase / totalWeight).toFloat().coerceIn(-1f, 1f)
        } else 0f
    }

    /**
     * Marks persistent narrowband CW interference spikes in the calibrated soil baseline
     * (display PWM, switching adapters, radio carriers) including their Hann mainlobe [k-2..k+2]
     * so they cannot pollute magBuf or PLV.
     */
    private fun updateStationaryRfCarrierMask(minBin: Int, maxBin: Int) {
        stationaryCarrierMask.fill(false)
        val lo = max(minBin + 4, 5)
        val hi = min(maxBin - 4, stationaryCarrierMask.size - 5)
        for (k in lo until hi) {
            val c = ambientSpectrum[k]
            if (c < 0.0025f) continue
            if (c < ambientSpectrum[k - 1] || c < ambientSpectrum[k + 1]) continue
            val outerWingAvg = (
                ambientSpectrum[k - 4] +
                    ambientSpectrum[k - 3] +
                    ambientSpectrum[k + 3] +
                    ambientSpectrum[k + 4]
                ) * 0.25f
            if (c > max(0.003f, outerWingAvg * 4.5f)) {
                for (m in (k - 2)..(k + 2)) {
                    if (m in minBin until maxBin) {
                        stationaryCarrierMask[m] = true
                    }
                }
            }
        }
    }

    /**
     * Hop-invariant 2nd-order Phase-Locking Value (PLV) in [0, 1].
     * Tracks whether the instantaneous frequency phase advance (Δφ_k) remains locked frame-to-frame.
     * Coherent EM/eddy resonances yield Δ²φ ≈ 0 (PLV -> 1.0); random soil/cable noise & masked CW RF averages toward 0.
     */
    private fun computePhaseLockCoherence(minBin: Int, maxBin: Int): Float {
        val lane = plvHistoryCount and 3
        val laneUpdates = plvHistoryCount ushr 2
        val uReArr = prevUnitRe[lane]
        val uImArr = prevUnitIm[lane]
        val sReArr = prevStepRe[lane]
        val sImArr = prevStepIm[lane]
        val limit = min(maxBin, min(magBuf.size, uReArr.size))
        var sumARe = 0.0
        var sumAIm = 0.0
        var sumW = 0.0
        val collectLock = laneUpdates >= 2

        for (k in minBin until limit) {
            val re = realBuf[k]
            val im = imagBuf[k]
            val rawM = sqrt(re * re + im * im)
            val uRe = if (rawM > 1e-9f) re / rawM else 0f
            val uIm = if (rawM > 1e-9f) im / rawM else 0f

            val pRe = uReArr[k]
            val pIm = uImArr[k]
            val sRe = uRe * pRe + uIm * pIm
            val sIm = uIm * pRe - uRe * pIm
            uReArr[k] = uRe
            uImArr[k] = uIm

            if (collectLock && !stationaryCarrierMask[k]) {
                val psRe = sReArr[k]
                val psIm = sImArr[k]
                val aRe = sRe * psRe + sIm * psIm
                val aIm = sIm * psRe - sRe * psIm
                val m = magBuf[k].toDouble()
                val w = m * m
                sumARe += w * aRe
                sumAIm += w * aIm
                sumW += w
            }
            sReArr[k] = sRe
            sImArr[k] = sIm
        }

        plvHistoryCount++
        if (!collectLock || sumW <= 1e-14) return 0f
        val resultant = (sqrt(sumARe * sumARe + sumAIm * sumAIm) / sumW).toFloat().coerceIn(0f, 1f)
        val forwardLock = (sumARe / sumW).toFloat().coerceIn(0f, 1f)
        return (0.55f * resultant + 0.45f * forwardLock).coerceIn(0f, 1f)
    }

    /**
     * Detects warbling bird chirps ("چهچه") and human voice syllables in 300..4500 Hz.
     * Stationary single/multi-tone VLF EM targets stay well below rejection threshold because they lack vocal pitch warble.
     */
    private fun computeVoiceChirpGuardRatio(freqPerBin: Float, maxBin: Int): Float {
        val lowVBin = (320f / freqPerBin).toInt().coerceIn(2, maxBin - 2)
        val highVBin = (4400f / freqPerBin).toInt().coerceIn(lowVBin + 4, maxBin)
        var peakVal = 0f
        var peakBin = lowVBin
        var sumV = 0f
        for (k in lowVBin until highVBin) {
            val m = magBuf[k]
            sumV += m
            if (m > peakVal) {
                peakVal = m
                peakBin = k
            }
        }
        val meanV = (sumV / (highVBin - lowVBin).coerceAtLeast(1)).coerceAtLeast(1e-7f)
        val sharpness = peakVal / meanV

        var totalHighSum = 0f
        for (k in highVBin until maxBin) totalHighSum += magBuf[k]
        val highMean = (totalHighSum / (maxBin - highVBin).coerceAtLeast(1)).coerceAtLeast(1e-7f)

        val binJumpHz = if (prevVoicePeakBin >= 0) abs(peakBin - prevVoicePeakBin) * freqPerBin else 0f
        prevVoicePeakBin = peakBin

        val isModulatingVoice = binJumpHz > 160f && sharpness > 3.2f && peakVal > highMean * 2.5f
        val instantMod = if (isModulatingVoice) (sharpness * (binJumpHz / 220f).coerceIn(1f, 2.5f)) else 0.5f
        emaVoiceModulation = 0.60f * emaVoiceModulation + 0.40f * instantMod
        return emaVoiceModulation
    }

    private fun updateSpatialAndStarCrossScan(
        mahalDist: Float,
        polarity: Float,
        depthCm: Float,
        targetClass: TargetClass,
        radiusDetected: Boolean,
        alarmActive: Boolean,
        onAlarmLock: ((AlarmLockTrigger) -> Unit)?
    ) {
        if (settings.autoCrossScanEnabled && crossScanStage == CrossScanStage.IDLE) {
            crossScanStage = CrossScanStage.PASS_1_BASE
            pass1HeadingRad = headingRad
            hasPass1Heading = true
        }

        if (settings.autoCrossScanEnabled && hasPass1Heading) {
            val signedDiffDeg = (((headingRad - pass1HeadingRad) * 180f / PI.toFloat()) + 540f) % 360f - 180f
            val folded = abs(signedDiffDeg) % 180f
            if (alarmActive || radiusDetected) {
                when {
                    folded < 22f || folded > 158f -> axis1Done = true
                    folded in 68f..112f -> {
                        axis2Done = true
                        crossScanStage = if (axis3Done && axis4Done) CrossScanStage.STAR_CROSS_LOCKED else CrossScanStage.PASS_2_CROSS
                    }
                    folded in 23f..67f -> {
                        axis3Done = true
                        crossScanStage = if (axis2Done && axis4Done) CrossScanStage.STAR_CROSS_LOCKED else CrossScanStage.PASS_3_STAR_A
                    }
                    folded in 113f..157f -> {
                        axis4Done = true
                        crossScanStage = if (axis2Done && axis3Done) CrossScanStage.STAR_CROSS_LOCKED else CrossScanStage.PASS_4_STAR_B
                    }
                }
                if (axis1Done && axis2Done && axis3Done && axis4Done) {
                    crossScanStage = CrossScanStage.STAR_CROSS_LOCKED
                }
            }
        }

        val step = if (isActivelyWalking) 0.35f + (currentMotionLevel * 0.12f).coerceAtMost(0.4f) else 0.06f
        sweepPhase += 0.05f
        val dx = if (isActivelyWalking) sin(headingRad) * step else cos(sweepPhase) * step
        val dy = if (isActivelyWalking) cos(headingRad) * step else sin(sweepPhase * 0.5f) * step

        cursorX = (cursorX + dx).let { x -> if (x < 0f) gridSize - 1f else if (x >= gridSize) 0f else x }
        cursorY = (cursorY + dy).let { y -> if (y < 0f) gridSize - 1f else if (y >= gridSize) 0f else y }

        val cx = cursorX.toInt().coerceIn(0, gridSize - 1)
        val cy = cursorY.toInt().coerceIn(0, gridSize - 1)
        val idx = cy * gridSize + cx

        when (crossScanStage) {
            CrossScanStage.PASS_1_BASE -> pass1Path[idx] = true
            CrossScanStage.PASS_2_CROSS -> pass2CrossPath[idx] = true
            CrossScanStage.PASS_3_STAR_A,
            CrossScanStage.PASS_4_STAR_B,
            CrossScanStage.STAR_CROSS_LOCKED -> starDiagPath[idx] = true
            CrossScanStage.IDLE -> {}
        }

        val prev = gridIntensities[idx]
        gridIntensities[idx] = max(prev * 0.92f, mahalDist)
        gridTerrainOffsetsCm[idx] = relElevationCm
        if (mahalDist >= prev * 0.85f) {
            gridPolarities[idx] = polarity
            gridDepths[idx] = depthCm
            gridClasses[idx] = targetClass.id
        }

        if (alarmActive) {
            alarmLockedCells[idx] = true
            val now = System.currentTimeMillis()
            val axesDone = listOf(axis1Done, axis2Done, axis3Done, axis4Done).count { it }
            val starVerified = axesDone >= 3 || (pass1Path[idx] && (pass2CrossPath[idx] || starDiagPath[idx]))

            if (idx != lastAlarmCellIdx && (now - lastAlarmLogMs) > 1200L) {
                lastAlarmCellIdx = idx
                lastAlarmLogMs = now
                val shape = classifyShapeFromGrid(settings.baseMahalCutoff)
                onAlarmLock?.invoke(
                    AlarmLockTrigger(
                        gridX = cx,
                        gridY = cy,
                        targetClass = targetClass,
                        shapeType = shape,
                        estDepthCm = depthCm,
                        peakMahal = mahalDist,
                        starCrossVerified = starVerified,
                        axesCompleted = axesDone
                    )
                )
            }
        }
    }

    private fun classifyShapeFromGrid(effThresh: Float): ShapeType {
        var minX = gridSize; var maxX = -1
        var minY = gridSize; var maxY = -1
        var count = 0

        val cx = cursorX.toInt().coerceIn(0, gridSize - 1)
        val cy = cursorY.toInt().coerceIn(0, gridSize - 1)

        for (y in max(0, cy - 4)..min(gridSize - 1, cy + 4)) {
            for (x in max(0, cx - 4)..min(gridSize - 1, cx + 4)) {
                if (gridIntensities[y * gridSize + x] >= effThresh * 0.72f) {
                    count++
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }

        if (count <= 2) return ShapeType.POINT_COMPACT
        val w = (maxX - minX + 1).toFloat()
        val h = (maxY - minY + 1).toFloat()
        val aspect = max(w, h) / min(w, h).coerceAtLeast(1f)

        return when {
            aspect >= 2.1f && max(w, h) >= 4f -> ShapeType.LINEAR_WALL
            count >= 13 -> ShapeType.ANGULAR_CHAMBER
            else -> ShapeType.POINT_COMPACT
        }
    }

    private fun buildBlockedMetrics(
        stftLatencyMs: Float,
        liveRms: Float,
        humRatio: Float,
        indoorHum: Boolean,
        activeGain: Float,
        internalMicBlocked: Boolean
    ): ScanMetrics = ScanMetrics(
        mahalDistance = 0f,
        actualSampleRate = sampleRate.toInt(),
        stftWindowSize = windowSize,
        stftLatencyMs = stftLatencyMs,
        anomalyCategory = AnomalyCategory.BASELINE,
        targetClass = TargetClass.NATURAL_GROUND,
        subHint = "",
        calibProgress = calibCount,
        calibTarget = calibTarget,
        autoCalibStage = if (calibCount >= calibTarget) AutoCalibStage.LOCKED else AutoCalibStage.IDLE,
        isCalibrated = calibCount >= calibTarget && calibTarget > 0,
        effectiveThreshold = settings.baseMahalCutoff,
        radiusThreshold = settings.baseMahalCutoff * 0.72f,
        jackCutoffHz = detectedJackCutoffHz,
        liveSignalLevel = (liveRms * 100f).coerceIn(0f, 100f),
        ambientNoiseLevel = (rmsTracker * 100f).coerceIn(0f, 100f),
        indoorMainsNoise = indoorHum,
        mainsHumRatio = humRatio,
        isJackConnected = isJackConnected,
        internalMicBlocked = internalMicBlocked,
        antennaBlocked = true,
        sweepDirection = sweepDirection,
        activeSoftwareGain = activeGain,
        headingDeg = ((headingRad * 180f / PI.toFloat()) + 360f) % 360f,
        pitchDeg = pitchDeg,
        rollDeg = rollDeg,
        magFluxDeltaUt = currentMagFluxDeltaUt,
        hasMagnetometer = hasMagnetometer,
        batteryPercent = batteryPercent,
        isCharging = isCharging,
        ramUsagePercent = ramUsagePercent,
        ramAutoTrimmed = ramAutoTrimmed,
        ringFillPercent = ringFillPercent,
        ringOverruns = ringOverruns,
        learnedExperienceCycles = experientialMl.experienceScore,
        calibrationSessionsCount = experientialMl.calibrationSessionsCount,
        forwardReturnPhase = forwardReturnPhase,
        altitudeMeters = currentUtm?.altitudeMeters ?: 0.0,
        metersPerDegLat = metersPerDegLat,
        metersPerDegLon = metersPerDegLon,
        stepCount = stepCount,
        gyroAvailable = gyroAvailable,
        spectrumPreview = previewBuf.copyOf(),
        soilBaselinePreview = soilPreviewBuf.copyOf()
    )

    private fun buildWarmUpMetrics(
        stftLatencyMs: Float,
        liveRms: Float,
        humRatio: Float,
        indoorHum: Boolean,
        activeGain: Float
    ): ScanMetrics = ScanMetrics(
        actualSampleRate = sampleRate.toInt(),
        stftWindowSize = windowSize,
        stftLatencyMs = stftLatencyMs,
        calibTarget = calibTarget,
        autoCalibStage = AutoCalibStage.PASSBAND_SCAN,
        effectiveThreshold = settings.baseMahalCutoff,
        radiusThreshold = settings.baseMahalCutoff * 0.72f,
        jackCutoffHz = detectedJackCutoffHz,
        liveSignalLevel = (liveRms * 100f).coerceIn(0f, 100f),
        ambientNoiseLevel = (rmsTracker * 100f).coerceIn(0f, 100f),
        indoorMainsNoise = indoorHum,
        mainsHumRatio = humRatio,
        isJackConnected = isJackConnected,
        sweepDirection = sweepDirection,
        activeSoftwareGain = activeGain,
        headingDeg = ((headingRad * 180f / PI.toFloat()) + 360f) % 360f,
        pitchDeg = pitchDeg,
        rollDeg = rollDeg,
        magFluxDeltaUt = currentMagFluxDeltaUt,
        hasMagnetometer = hasMagnetometer,
        batteryPercent = batteryPercent,
        isCharging = isCharging,
        ramUsagePercent = ramUsagePercent,
        ramAutoTrimmed = ramAutoTrimmed,
        ringFillPercent = ringFillPercent,
        ringOverruns = ringOverruns,
        learnedExperienceCycles = experientialMl.experienceScore,
        calibrationSessionsCount = experientialMl.calibrationSessionsCount,
        forwardReturnPhase = forwardReturnPhase,
        altitudeMeters = currentUtm?.altitudeMeters ?: 0.0,
        metersPerDegLat = metersPerDegLat,
        metersPerDegLon = metersPerDegLon,
        stepCount = stepCount,
        gyroAvailable = gyroAvailable,
        spectrumPreview = previewBuf.copyOf(),
        soilBaselinePreview = soilPreviewBuf.copyOf()
    )

    private fun buildCalibrationMetrics(
        stftLatencyMs: Float,
        liveRms: Float,
        humRatio: Float,
        indoorHum: Boolean,
        activeGain: Float,
        autoCalibStage: AutoCalibStage
    ): ScanMetrics = ScanMetrics(
        actualSampleRate = sampleRate.toInt(),
        stftWindowSize = windowSize,
        stftLatencyMs = stftLatencyMs,
        calibProgress = calibCount,
        calibTarget = calibTarget,
        autoCalibStage = autoCalibStage,
        isCalibrated = calibCount >= calibTarget,
        effectiveThreshold = settings.baseMahalCutoff,
        radiusThreshold = settings.baseMahalCutoff * 0.72f,
        jackCutoffHz = detectedJackCutoffHz,
        liveSignalLevel = (liveRms * 100f).coerceIn(0f, 100f),
        ambientNoiseLevel = (rmsTracker * 100f).coerceIn(0f, 100f),
        indoorMainsNoise = indoorHum,
        mainsHumRatio = humRatio,
        isJackConnected = isJackConnected,
        sweepDirection = sweepDirection,
        activeSoftwareGain = activeGain,
        headingDeg = ((headingRad * 180f / PI.toFloat()) + 360f) % 360f,
        pitchDeg = pitchDeg,
        rollDeg = rollDeg,
        magFluxDeltaUt = currentMagFluxDeltaUt,
        hasMagnetometer = hasMagnetometer,
        batteryPercent = batteryPercent,
        isCharging = isCharging,
        ramUsagePercent = ramUsagePercent,
        ramAutoTrimmed = ramAutoTrimmed,
        ringFillPercent = ringFillPercent,
        ringOverruns = ringOverruns,
        sensorVariance = emaFeatureVariance,
        learnedExperienceCycles = experientialMl.experienceScore,
        calibrationSessionsCount = experientialMl.calibrationSessionsCount,
        forwardReturnPhase = forwardReturnPhase,
        altitudeMeters = currentUtm?.altitudeMeters ?: 0.0,
        metersPerDegLat = metersPerDegLat,
        metersPerDegLon = metersPerDegLon,
        stepCount = stepCount,
        gyroAvailable = gyroAvailable,
        bandEnergies = feat4Buf.copyOf(),
        spectrumPreview = previewBuf.copyOf(),
        soilBaselinePreview = soilPreviewBuf.copyOf()
    )

    companion object {
        private fun validateWindowSize(req: Int): Int = when {
            req <= 1024 -> 1024
            req <= 2048 -> 2048
            req <= 4096 -> 4096
            else -> 8192
        }

        fun computeAutoTunedSettings(
            current: PassiveSettings,
            soilType: SoilType = current.soilType,
            actualSampleRate: Float = 192000f,
            indoorHum: Boolean = false
        ): PassiveSettings {
            val isIronCoil = current.antennaProfile == AntennaProfile.IRON_ROD_70CM_FLAT_COIL
            val nyqCap = (actualSampleRate * 0.44f).coerceIn(21000f, 84500f)

            val hp = when (soilType) {
                SoilType.DRY_SANDY -> if (isIronCoil) 65f else 90f
                SoilType.ALLUVIAL_LOAM -> if (isIronCoil) 75f else 100f
                SoilType.ROCKY_LIMESTONE -> if (isIronCoil) 85f else 115f
                SoilType.MOIST_CLAY -> if (isIronCoil) 95f else 125f
            }
            val bpLow = hp + (if (isIronCoil) 15f else 35f)
            val topSpan = when (soilType) {
                SoilType.DRY_SANDY -> min(84000f, nyqCap)
                SoilType.ALLUVIAL_LOAM -> min(80000f, nyqCap)
                SoilType.ROCKY_LIMESTONE -> min(76000f, nyqCap)
                SoilType.MOIST_CLAY -> min(68000f, nyqCap)
            }
            val bpHigh = (topSpan - 2000f).coerceAtLeast(bpLow + 1500f)
            val cutoffFreq = (topSpan - 500f).coerceAtLeast(bpLow + 1800f)
            val salinityStr = when (soilType) {
                SoilType.DRY_SANDY -> 0.35f
                SoilType.ALLUVIAL_LOAM -> 0.62f
                SoilType.ROCKY_LIMESTONE -> 0.55f
                SoilType.MOIST_CLAY -> 0.92f
            }
            val noiseGate = when (soilType) {
                SoilType.DRY_SANDY -> 0.018f
                SoilType.ALLUVIAL_LOAM -> 0.020f
                SoilType.ROCKY_LIMESTONE -> 0.024f
                SoilType.MOIST_CLAY -> 0.030f
            }
            val baseCutoff = when (soilType) {
                SoilType.DRY_SANDY -> 3.6f
                SoilType.ALLUVIAL_LOAM -> 3.8f
                SoilType.ROCKY_LIMESTONE -> 4.1f
                SoilType.MOIST_CLAY -> 4.5f
            } + (if (indoorHum) 0.4f else 0f)
            val gain = when (soilType) {
                SoilType.DRY_SANDY -> 3.1f
                SoilType.ALLUVIAL_LOAM -> 2.8f
                SoilType.ROCKY_LIMESTONE -> 2.7f
                SoilType.MOIST_CLAY -> 2.5f
            }
            val calibFrames = when (soilType) {
                SoilType.DRY_SANDY -> 72
                SoilType.ALLUVIAL_LOAM -> 80
                SoilType.ROCKY_LIMESTONE -> 88
                SoilType.MOIST_CLAY -> 96
            }

            return current.copy(
                soilType = soilType,
                autoSmartFiltersAndBalance = true,
                autoFullCalibration = true,
                stftWindowSize = 2048,
                savitzkyGolayBidirectional = true,
                baseMahalCutoff = baseCutoff,
                calibTargetFrames = calibFrames,
                softwareGainForward = gain,
                softwareGainReturn = gain,
                highPassEnabled = true,
                highPassHz = hp,
                lowPassEnabled = true,
                lowPassHz = topSpan,
                bandPassEnabled = true,
                bandPassLowHz = bpLow,
                bandPassHighHz = bpHigh,
                bandStopEnabled = true,
                bandStopCenterHz = if (indoorHum) 150f else 1000f,
                bandStopQ = 12f,
                cutoffFilterEnabled = true,
                cutoffFreqHz = cutoffFreq,
                cutoffNoiseGate = noiseGate,
                ambientNoiseFilterEnabled = true,
                moistureSalinityFilterEnabled = soilType != SoilType.DRY_SANDY,
                salinityRejectionStrength = salinityStr,
                batteryFilterEnabled = true,
                enableRfNotches = true,
                cableFilterEnabled = true,
                enable50HzNotch = true
            )
        }

        fun computeAutoOptimizedFromVariance(
            current: PassiveSettings,
            sensorVariance: Float,
            motionVariance: Float,
            actualSampleRate: Float = 192000f,
            indoorHum: Boolean = false
        ): PassiveSettings {
            val base = computeAutoTunedSettings(
                current = current,
                soilType = current.soilType,
                actualSampleRate = actualSampleRate,
                indoorHum = indoorHum
            )
            val varNorm = (sensorVariance / 0.25f).coerceIn(0f, 1.6f)
            val motNorm = (motionVariance / 2.0f).coerceIn(0f, 0.6f)

            val adaptedMahal = (base.baseMahalCutoff + varNorm * 0.55f + motNorm * 0.40f)
                .coerceIn(3.4f, 5.8f)
            val adaptedGate = (base.cutoffNoiseGate + varNorm * 0.010f + motNorm * 0.005f)
                .coerceIn(0.016f, 0.045f)
            val adaptedSalinity = (base.salinityRejectionStrength + varNorm * 0.16f)
                .coerceIn(0.32f, 0.96f)
            val adaptedHp = (base.highPassHz + motNorm * 30f + varNorm * 10f)
                .coerceIn(60f, 200f)
            val adaptedLp = (base.lowPassHz - varNorm * 4000f)
                .coerceIn(20000f, base.lowPassHz)
            val adaptedGain = (base.softwareGainForward - varNorm * 0.24f)
                .coerceIn(2.2f, 3.6f)

            return base.copy(
                baseMahalCutoff = adaptedMahal,
                cutoffNoiseGate = adaptedGate,
                moistureSalinityFilterEnabled = base.moistureSalinityFilterEnabled || varNorm > 0.35f,
                salinityRejectionStrength = adaptedSalinity,
                highPassHz = adaptedHp,
                lowPassHz = adaptedLp,
                bandPassLowHz = adaptedHp + 20f,
                bandPassHighHz = (adaptedLp - 2000f).coerceAtLeast(adaptedHp + 1600f),
                cutoffFreqHz = (adaptedLp - 500f).coerceAtLeast(adaptedHp + 1800f),
                softwareGainForward = adaptedGain,
                softwareGainReturn = adaptedGain
            )
        }
    }
}
