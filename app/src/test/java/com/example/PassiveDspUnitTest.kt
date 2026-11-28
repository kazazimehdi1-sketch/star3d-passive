package com.example

import com.example.passive.dsp.AutoOptimizeController
import com.example.passive.dsp.BiquadFilter
import com.example.passive.dsp.ExperientialMlEngine
import com.example.passive.dsp.FftProcessor
import com.example.passive.dsp.LockFreeAudioRingBuffer
import com.example.passive.dsp.PassiveRadarCore
import com.example.passive.dsp.PinpointScanEngine
import com.example.passive.dsp.SteepCutoffFilter4th
import com.example.passive.dsp.VlfDepthEstimator
import com.example.passive.geo.CoordinateMath
import com.example.passive.ml.ExperientialBrainSnapshot
import com.example.passive.model.AnomalyCategory
import com.example.passive.model.CalibrationState
import com.example.passive.model.ForwardReturnPhase
import com.example.passive.model.PassiveSettings
import com.example.passive.model.PinpointAxisStage
import com.example.passive.model.SampleRateMode
import com.example.passive.model.ScanMetrics
import com.example.passive.model.SoilType
import com.example.passive.model.SpatialGridSnapshot
import com.example.passive.model.TargetClass
import com.example.passive.model.ThermalPalette
import com.example.passive.sensor.PassiveHardwareManager
import com.example.ui.components.computeMetricGridSubdivisions
import com.example.ui.components.renderVlfHeatmapPixels
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class PassiveDspUnitTest {

    @Test
    fun utmProjection_tehranCoordinates_areAccurate() {
        val utm = CoordinateMath.latLonToUtm(35.6892, 51.3890)
        assertEquals(39, utm.zoneNumber)
        assertEquals('S', utm.hemisphereLetter)
        assertTrue(utm.easting in 534000.0..536000.0)
        assertTrue(utm.northing in 3948000.0..3951000.0)
    }

    @Test
    fun anomalyCategory_containsFourHonestPhysicalClasses() {
        assertEquals(4, AnomalyCategory.entries.size)
        assertEquals("COND · رسانای غیرآهنی", AnomalyCategory.CONDUCTIVE.displayLabel(bilingual = true))
        assertEquals("Conductive / Metal", AnomalyCategory.CONDUCTIVE.displayLabel(bilingual = false))
    }

    @Test
    fun filterSuite_andComplexStftPhaseAndSg_operateAccurately() {
        val bp = BiquadFilter()
        bp.setBandPass(48000f, 3000f, 1.5f)
        assertTrue(bp.enabled)
        var passEnergy = 0f
        for (i in 0 until 1000) {
            val x = sin(2.0 * PI * 3000.0 * i / 48000.0).toFloat()
            val y = bp.process(x)
            if (i > 400) passEnergy += y * y
        }
        assertTrue("Band-pass should pass target frequency", passEnergy > 50f)

        val cutoff4 = SteepCutoffFilter4th()
        cutoff4.configureLowPassCutoff(48000f, 2000f)
        var stopEnergy = 0f
        for (i in 0 until 1000) {
            val x = sin(2.0 * PI * 14000.0 * i / 48000.0).toFloat()
            val y = cutoff4.process(x)
            if (i > 400) stopEnergy += y * y
        }
        assertTrue("4th-order cutoff should strongly attenuate out-of-band energy", stopEnergy < 0.05f)

        val fft = FftProcessor(1024)
        val real = FloatArray(1024) { sin(2.0 * PI * 32.0 * it / 1024.0).toFloat() }
        val imag = FloatArray(1024)
        val mag = FloatArray(512)
        val phase = FloatArray(512)
        fft.computeMagnitudeAndPhase(real, imag, mag, phase)
        assertTrue("Bin 32 magnitude must peak", mag[32] > mag[10] * 10f)

        val sgMag = FloatArray(128) { if (it == 40) 5f else 0.1f }
        val scratch = FloatArray(128)
        fft.applyBidirectionalSavitzkyGolay(sgMag, scratch)
        assertTrue("Bidirectional SG should preserve smoothed center peak", sgMag[40] > sgMag[30])
    }

    @Test
    fun passiveCore_blocksInternalMicAndDisconnectedCoilFalseAlarms() {
        val core = PassiveRadarCore(initialWindowSize = 2048, overlapDivisor = 8)
        core.updateSettings(
            PassiveSettings(
                calibTargetFrames = 30,
                baseMahalCutoff = 3.5f,
                requireAntennaConnection = true
            )
        )
        core.configureSampleRate(48000f)
        core.setFieldState(
            motion = 0f,
            walking = false,
            jackConnected = false,
            headingRadians = 0f,
            internalMicRouted = true
        )

        val chunk = FloatArray(512)
        var alarmFired = false
        var lastMetrics = core.pushSamples(chunk, chunk.size)
        var sampleIdx = 0L
        for (frame in 0 until 45) {
            for (i in chunk.indices) {
                val t = (sampleIdx + i) / 48000.0
                chunk[i] = (0.35 * sin(2.0 * PI * 1200.0 * t) + 0.25 * sin(2.0 * PI * 8500.0 * t)).toFloat()
            }
            sampleIdx += chunk.size
            lastMetrics = core.pushSamples(chunk, chunk.size) { alarmFired = true } ?: lastMetrics
        }

        assertTrue("Antenna guard must block open-mic indoor scans", lastMetrics?.antennaBlocked == true)
        assertTrue("Internal mic must be explicitly flagged blocked", lastMetrics?.internalMicBlocked == true)
        assertFalse("No false alarm should ever fire without external coil", alarmFired)
        assertEquals(AnomalyCategory.BASELINE, lastMetrics?.anomalyCategory)
        core.trimBuffers()
    }

    @Test
    fun passiveCore_calibratesAndTriggersConductivePostStftAlarm() {
        val core = PassiveRadarCore(initialWindowSize = 2048, overlapDivisor = 8)
        core.updateSettings(
            PassiveSettings(
                stftWindowSize = 2048,
                calibTargetFrames = 36,
                baseMahalCutoff = 3.5f,
                requireAntennaConnection = true
            )
        )
        core.configureSampleRate(48000f)
        core.setFieldState(motion = 0.2f, walking = false, jackConnected = true, headingRadians = 0f)

        val sr = 48000.0
        val chunk = FloatArray(512)
        var lastMetrics = core.pushSamples(chunk, chunk.size)

        var sampleIdx = 0L
        for (frame in 0 until 32) {
            for (i in chunk.indices) {
                val t = (sampleIdx + i) / sr
                chunk[i] = (
                    0.02 * sin(2.0 * PI * 420.0 * t) +
                        0.015 * sin(2.0 * PI * 2400.0 * t) +
                        0.012 * sin(2.0 * PI * 7500.0 * t)
                    ).toFloat()
            }
            sampleIdx += chunk.size
            lastMetrics = core.pushSamples(chunk, chunk.size) ?: lastMetrics
        }

        assertTrue("Ground balance should be calibrated", lastMetrics?.isCalibrated == true)

        var alarmTriggered = false
        for (frame in 0 until 10) {
            for (i in chunk.indices) {
                val t = (sampleIdx + i) / sr
                chunk[i] = (
                    0.02 * sin(2.0 * PI * 420.0 * t) +
                        0.015 * sin(2.0 * PI * 2400.0 * t) +
                        0.012 * sin(2.0 * PI * 7500.0 * t) +
                        0.28 * sin(2.0 * PI * 10800.0 * t) +
                        0.22 * sin(2.0 * PI * 13800.0 * t)
                    ).toFloat()
            }
            sampleIdx += chunk.size
            lastMetrics = core.pushSamples(chunk, chunk.size) { alarmTriggered = true } ?: lastMetrics
        }

        assertTrue("Post-STFT score should spike on conductive anomaly", (lastMetrics?.mahalDistance ?: 0f) > 3.5f)
        assertTrue("Alarm callback must trigger for speaker tone / 3D lock", alarmTriggered)
        assertEquals(AnomalyCategory.CONDUCTIVE, lastMetrics?.anomalyCategory)
        assertNotEquals(TargetClass.NATURAL_GROUND, lastMetrics?.targetClass)
        core.trimBuffers()
    }

    @Test
    fun nyquist96k_at192kHzSampleRate_detects78kHzAnomaly() {
        val core = PassiveRadarCore(initialWindowSize = 2048, overlapDivisor = 8)
        core.updateSettings(
            PassiveSettings(
                calibTargetFrames = 30,
                baseMahalCutoff = 3.5f,
                requireAntennaConnection = true
            )
        )
        core.configureSampleRate(192000f)
        core.setFieldState(motion = 0.25f, walking = true, jackConnected = true, headingRadians = 0f)

        val sr = 192000.0
        val chunk = FloatArray(512)
        var lastMetrics = core.pushSamples(chunk, chunk.size)
        var sampleIdx = 0L

        for (frame in 0 until 26) {
            for (i in chunk.indices) {
                val t = (sampleIdx + i) / sr
                chunk[i] = (0.02 * sin(2.0 * PI * 320.0 * t) + 0.015 * sin(2.0 * PI * 6500.0 * t)).toFloat()
            }
            sampleIdx += chunk.size
            lastMetrics = core.pushSamples(chunk, chunk.size) ?: lastMetrics
        }
        assertTrue(lastMetrics?.isCalibrated == true)

        var alarmFired = false
        for (frame in 0 until 10) {
            for (i in chunk.indices) {
                val t = (sampleIdx + i) / sr
                chunk[i] = (0.02 * sin(2.0 * PI * 320.0 * t) + 0.30 * sin(2.0 * PI * 78000.0 * t)).toFloat()
            }
            sampleIdx += chunk.size
            lastMetrics = core.pushSamples(chunk, chunk.size) { alarmFired = true } ?: lastMetrics
        }

        assertTrue("192kHz capture (96kHz Nyquist) must detect 78kHz anomaly", alarmFired)
        core.trimBuffers()
    }

    @Test
    fun imuJerkAntiShakeVeto_blocksFalseIronWhenShakingTablet() {
        val ml = ExperientialMlEngine()
        for (i in 0 until 24) {
            ml.observeCalibrationSample(floatArrayOf(-8.0f, -8.1f, -8.2f, -8.3f, 0.0f), motionLevel = 0.05f)
        }
        // Violent hand shake with strong low-band cable spike that previously tricked IRON!
        val shakeSpikeFeat = floatArrayOf(-3.2f, -7.5f, -8.1f, -8.2f, -0.35f)
        val res = ml.inferAndLearn(
            rawFeat5 = shakeSpikeFeat,
            motionLevel = 1.9f,
            jerkLevel = 3.8f,
            headingRateDegPerSec = 10f,
            salinityStrength = 0.6f,
            effectiveThreshold = 3.8f,
            acousticChirpRatio = 0.5f,
            crestRatio = 2.0f,
            bilingualUi = true
        )
        assertTrue("High IMU jerk must freeze inference", res.motionFrozen)
        assertEquals("Shake must NEVER trigger false IRON", AnomalyCategory.BASELINE, res.anomalyCategory)
        assertEquals(TargetClass.NATURAL_GROUND, res.targetClass)
    }

    @Test
    fun antiChirpVoiceGuard_andNoAreaJumpGuard_preventFalseBeeps() {
        val ml = ExperientialMlEngine()
        for (i in 0 until 24) {
            ml.observeCalibrationSample(floatArrayOf(-8.0f, -8.0f, -8.0f, -8.0f, 0.0f), motionLevel = 0.05f)
        }

        // 1. Acoustic bird chirp / speech burst in 300-4500Hz
        val chirpRes = ml.inferAndLearn(
            rawFeat5 = floatArrayOf(-5.0f, -5.2f, -8.0f, -8.0f, 0.0f),
            motionLevel = 0.1f,
            jerkLevel = 0.1f,
            headingRateDegPerSec = 2f,
            salinityStrength = 0.5f,
            effectiveThreshold = 3.8f,
            acousticChirpRatio = 4.6f,
            crestRatio = 5.0f
        )
        assertTrue("Warbling chirp must be rejected cleanly", chirpRes.acousticRejected)
        assertEquals(AnomalyCategory.BASELINE, chirpRes.anomalyCategory)

        // 2. Sudden wideband soil-mineral boundary step + fast body turn (No-Area-Jump Guard)
        val areaJumpRes = ml.inferAndLearn(
            rawFeat5 = floatArrayOf(-7.1f, -7.1f, -7.1f, -7.1f, 0.02f),
            motionLevel = 0.25f,
            jerkLevel = 0.15f,
            headingRateDegPerSec = 110f,
            salinityStrength = 0.6f,
            effectiveThreshold = 3.8f,
            acousticChirpRatio = 0.5f,
            crestRatio = 1.8f
        )
        assertTrue("Sudden soil jump or fast turn must activate area-jump reanchor", areaJumpRes.areaJumpSuppressed)
        assertEquals(AnomalyCategory.BASELINE, areaJumpRes.anomalyCategory)
    }

    @Test
    fun pinpointScanEngine_autoLocksPolesOn1500msImuStillnessAndSolvesCenter() {
        val pinpoint = PinpointScanEngine()
        pinpoint.startPinpoint(
            initialCategory = AnomalyCategory.CONDUCTIVE,
            initialClass = TargetClass.GOLD,
            bilingualUi = true
        )
        var t = 1000L
        var completed = false
        var poleLocks = 0

        // Simulate 4 axes * 3 poles = 12 steady holds of 1.6s each (+ cooloffs)
        for (step in 0 until 220) {
            t += 160L
            val (state, locked, done) = pinpoint.onFrame(
                nowMs = t,
                score = 6.2f,
                category = AnomalyCategory.CONDUCTIVE,
                targetClass = TargetClass.GOLD,
                effectiveThreshold = 3.8f,
                motionLevel = 0.05f,
                headingDeg = (step % 4) * 45f,
                isHoldingSteady = true,
                bilingualUi = true
            )
            if (locked) poleLocks++
            if (done) {
                completed = true
                assertEquals(PinpointAxisStage.COMPLETED, state.stage)
                assertTrue("Multi-axis +x must confirm target", state.confirmedMultiAxis)
                assertEquals(AnomalyCategory.CONDUCTIVE, state.strongestCategory)
                break
            }
        }
        assertTrue("All 4 axes (12 poles) must auto-lock hands-free", completed)
        assertEquals(12, poleLocks)
    }

    @Test
    fun mlBrainSnapshot_importAndReinforcePersistsLearnedWeights() {
        val ml1 = ExperientialMlEngine()
        for (i in 0 until 20) {
            ml1.observeCalibrationSample(floatArrayOf(-8.0f, -8.1f, -8.2f, -8.3f, 0.0f), motionLevel = 0.1f)
        }
        ml1.updateJackPassbandProfile(76000f, floatArrayOf(0.95f, 1.0f, 1.08f, 1.15f))
        ml1.reinforceConfirmedTarget(AnomalyCategory.CONDUCTIVE, floatArrayOf(-8.0f, -7.8f, -5.2f, -4.9f, 0.45f))

        val snap: ExperientialBrainSnapshot = ml1.exportSnapshot(FloatArray(48) { 0.25f })
        assertEquals(76000f, snap.jackCutoffHz, 0.1f)
        assertEquals(1, snap.confirmedPinpoints)

        val ml2 = ExperientialMlEngine()
        ml2.importSnapshot(snap)
        assertEquals(76000f, ml2.learnedJackCutoffHz, 0.1f)
        assertEquals(1, ml2.confirmedPinpoints)
        assertTrue(ml2.experienceScore > 0)
    }

    @Test
    fun sampleRateSelector_prioritizes192kHz_for96kHzNyquistBandwidth() {
        val flexibleHalEmpty = IntArray(0)
        val tabA9Rates = intArrayOf(44100, 48000, 96000, 192000)

        assertArrayEquals(
            intArrayOf(192000, 96000, 48000, 44100),
            PassiveHardwareManager.buildCandidateSampleRates(SampleRateMode.HIGH_RATE_192K, flexibleHalEmpty)
        )
        assertArrayEquals(
            intArrayOf(192000, 96000, 48000, 44100),
            PassiveHardwareManager.buildCandidateSampleRates(SampleRateMode.AUTO_HARDWARE, tabA9Rates)
        )
        assertArrayEquals(
            intArrayOf(48000, 44100),
            PassiveHardwareManager.buildCandidateSampleRates(SampleRateMode.NATIVE_48K, tabA9Rates)
        )
    }

    @Test
    fun lockFreeRingBuffer_handlesWrapAroundAndConcurrentSpscOrder() {
        val ring = LockFreeAudioRingBuffer(requestedCapacity = 8192)
        val totalSamples = 20000
        val received = ArrayList<Float>(totalSamples)
        var lastSeen = -1f
        var monotonicOk = true

        val producer = Thread {
            val chunk = FloatArray(256)
            var idx = 0
            while (idx < totalSamples) {
                val n = minOf(256, totalSamples - idx)
                for (i in 0 until n) chunk[i] = (idx + i).toFloat()
                while (ring.availableRead() > 6000) Thread.yield()
                ring.write(chunk, 0, n)
                idx += n
            }
        }
        val consumer = Thread {
            val out = FloatArray(256)
            var count = 0
            while (count < totalSamples) {
                val r = ring.read(out, out.size)
                if (r > 0) {
                    for (i in 0 until r) {
                        val v = out[i]
                        if (v != (lastSeen + 1f)) monotonicOk = false
                        lastSeen = v
                        received.add(v)
                    }
                    count += r
                } else Thread.yield()
            }
        }
        consumer.start()
        producer.start()
        producer.join(5000L)
        consumer.join(5000L)

        assertTrue(monotonicOk)
        assertEquals(totalSamples, received.size)
    }

    @Test
    fun autoOptimizeController_stateMachineAndDynamicVarianceWork() {
        val controller = AutoOptimizeController()
        val baseSettings = PassiveSettings(calibTargetFrames = 30, autoSmartFiltersAndBalance = true)
        assertTrue(controller.calibrationState is CalibrationState.Idle)

        val startState = controller.beginSingleClickCalibration(targetFrames = 30)
        assertTrue(startState is CalibrationState.SamplingVariance)

        val doneMetrics = com.example.passive.model.ScanMetrics(
            actualSampleRate = 192000,
            calibProgress = 30,
            calibTarget = 30,
            isCalibrated = true,
            sensorVariance = 0.05f
        )
        val (lockedState, lockedSettings) = controller.onCalibrationSample(
            metrics = doneMetrics,
            motionLevel = 0.15f,
            currentSettings = baseSettings,
            nowMs = 1300L
        )
        assertTrue(lockedState is CalibrationState.Locked)
        assertTrue(lockedSettings != null)
        assertEquals(SoilType.ALLUVIAL_LOAM, lockedSettings!!.soilType)
    }

    @Test
    fun experientialMl_growsMonotonicallyAcrossTrips_andBlendsPassbandAndWalkingMotion() {
        val ml = ExperientialMlEngine()
        // Trip 1 calibration
        for (i in 0 until 24) {
            ml.observeCalibrationSample(floatArrayOf(-8.0f, -8.0f, -8.0f, -8.0f, 0.0f), motionLevel = 0.1f)
        }
        ml.updateJackPassbandProfile(76000f, floatArrayOf(1.0f, 1.0f, 1.0f, 1.2f))
        ml.completeCalibrationSession()
        val expTrip1 = ml.experienceScore
        assertEquals(1, ml.calibrationSessionsCount)
        assertEquals(24, ml.cumulativeCalibSamples)

        // Normal walking swing on clean ground adapts motionNoiseBias gently
        for (i in 0 until 12) {
            ml.inferAndLearn(
                rawFeat5 = floatArrayOf(-7.75f, -7.85f, -7.95f, -8.0f, 0.01f),
                motionLevel = 0.85f,
                jerkLevel = 0.35f,
                headingRateDegPerSec = 5f,
                salinityStrength = 0.5f,
                effectiveThreshold = 3.8f,
                acousticChirpRatio = 0.5f,
                crestRatio = 2.0f
            )
        }

        // Trip 2 recalibration on new soil (keepExperienceWeights = true) must NEVER drop experienceScore
        ml.reset(keepExperienceWeights = true)
        assertTrue("Recalibration on new trip must preserve or exceed Trip 1 score", ml.experienceScore >= expTrip1)
        for (i in 0 until 24) {
            ml.observeCalibrationSample(floatArrayOf(-7.2f, -7.2f, -7.2f, -7.2f, 0.0f), motionLevel = 0.1f)
        }
        ml.updateJackPassbandProfile(84000f, floatArrayOf(1.0f, 1.0f, 1.0f, 0.8f))
        ml.completeCalibrationSession()

        assertEquals(2, ml.calibrationSessionsCount)
        assertEquals(48, ml.cumulativeCalibSamples)
        assertTrue("Trip 2 score must strictly exceed Trip 1 score", ml.experienceScore > expTrip1)
        // Blended cutoff lies smoothly between 76kHz and 84kHz rather than overwriting cleanly to 84kHz
        assertTrue("Jack passband cutoff should blend across trips", ml.learnedJackCutoffHz in 76500f..83500f)

        val snap = ml.exportSnapshot(FloatArray(48) { 0.2f })
        assertEquals(2, snap.version)
        assertEquals(2, snap.calibrationSessionsCount)
        assertEquals(48, snap.cumulativeCalibSamples)
    }

    @Test
    fun spectrumPreview192kHz_maps4BandsQuasiLog_withHighBandPeakAt78kHz() {
        val core = PassiveRadarCore(initialWindowSize = 2048, overlapDivisor = 8)
        core.updateSettings(PassiveSettings(calibTargetFrames = 20, requireAntennaConnection = true))
        core.configureSampleRate(192000f)
        core.setFieldState(motion = 0.1f, walking = false, jackConnected = true, headingRadians = 0f)

        val sr = 192000.0
        val chunk = FloatArray(512)
        var sampleIdx = 0L
        var lastMetrics = core.pushSamples(chunk, chunk.size)

        // Quiet background calibration
        for (frame in 0 until 25) {
            for (i in chunk.indices) {
                val t = (sampleIdx + i) / sr
                chunk[i] = (0.01 * sin(2.0 * PI * 500.0 * t)).toFloat()
            }
            sampleIdx += chunk.size
            lastMetrics = core.pushSamples(chunk, chunk.size) ?: lastMetrics
        }
        assertTrue(lastMetrics?.isCalibrated == true)

        // Inject 78kHz signal -> should peak specifically inside Band 3 (bins 36..47), NOT Band 0 (0..11)
        for (frame in 0 until 8) {
            for (i in chunk.indices) {
                val t = (sampleIdx + i) / sr
                chunk[i] = (0.01 * sin(2.0 * PI * 500.0 * t) + 0.35 * sin(2.0 * PI * 78000.0 * t)).toFloat()
            }
            sampleIdx += chunk.size
            lastMetrics = core.pushSamples(chunk, chunk.size) ?: lastMetrics
        }

        val spec = lastMetrics!!.spectrumPreview
        val band0Peak = (0 until 12).maxOf { spec[it] }
        val band3Peak = (36 until 48).maxOf { spec[it] }
        assertTrue("78kHz ultrasonic conductive signal must light up Band 3 (bins 36..47)", band3Peak > band0Peak * 1.8f)
        core.trimBuffers()
    }

    @Test
    fun pinpointScanEngine_excessWeightingPinpointsEccentricTargetAccurately() {
        val pinpoint = PinpointScanEngine()
        pinpoint.startPinpoint(
            initialCategory = AnomalyCategory.CONDUCTIVE,
            initialClass = TargetClass.GOLD,
            bilingualUi = false
        )
        var t = 1000L
        var finalState = pinpoint.onFrame(
            nowMs = t,
            score = 1.2f,
            category = AnomalyCategory.BASELINE,
            targetClass = TargetClass.NATURAL_GROUND,
            effectiveThreshold = 3.6f,
            motionLevel = 0.05f,
            headingDeg = 0f,
            isHoldingSteady = true,
            bilingualUi = false
        ).first

        // Target sits strongly in the South-East (positive +X & positive +Y):
        // Axis 0 (0°): Pole 0 (bottom, +Y) is strong; Axis 1 (90°): Pole 2 (right, +X) is strong;
        // Axis 3 (135°): Pole 2 (+X,+Y bottom-right) is strong!
        for (step in 0 until 260) {
            t += 160L
            val s = finalState
            val axisIdx = s.stage.axisIndex
            val poleIdx = s.stepInAxis
            val strongHere = (axisIdx == 0 && poleIdx == 0) ||
                (axisIdx == 1 && poleIdx == 2) ||
                (axisIdx == 3 && poleIdx == 2)
            val score = if (strongHere) 9.5f else 1.4f
            val cat = if (strongHere) AnomalyCategory.CONDUCTIVE else AnomalyCategory.BASELINE
            val cls = if (strongHere) TargetClass.GOLD else TargetClass.NATURAL_GROUND

            val (nextState, _, done) = pinpoint.onFrame(
                nowMs = t,
                score = score,
                category = cat,
                targetClass = cls,
                effectiveThreshold = 3.6f,
                motionLevel = 0.05f,
                headingDeg = 0f,
                isHoldingSteady = true,
                bilingualUi = false
            )
            finalState = nextState
            if (done) break
        }
        assertEquals(PinpointAxisStage.COMPLETED, finalState.stage)
        assertTrue("Confirmed across multiple axes", finalState.confirmedMultiAxis)
        assertTrue("Epicenter X must lock right (+X) toward eccentric peak", finalState.strongestCenterX > 0.35f)
        assertTrue("Epicenter Y must lock down (+Y) toward eccentric peak", finalState.strongestCenterY > 0.35f)
    }

    @Test
    fun phaseLockCoherence_boostsCoherentTargetConfidenceAndSuppressesRandomPhaseClutter() {
        val mlLocked = ExperientialMlEngine()
        val mlRandom = ExperientialMlEngine()
        for (i in 0 until 24) {
            val base = floatArrayOf(-8.0f, -8.0f, -8.0f, -8.0f, 0.0f)
            mlLocked.observeCalibrationSample(base, motionLevel = 0.05f)
            mlRandom.observeCalibrationSample(base, motionLevel = 0.05f)
        }

        // Physical coil approach over a conductive anomaly (avoiding single-hop teleportation >3.05 L1)
        val approachFeat = floatArrayOf(-7.92f, -7.75f, -7.25f, -7.08f, 0.16f)
        val peakFeat = floatArrayOf(-7.84f, -7.42f, -6.50f, -6.20f, 0.28f)
        mlLocked.inferAndLearn(
            rawFeat5 = approachFeat,
            motionLevel = 0.05f,
            jerkLevel = 0.05f,
            headingRateDegPerSec = 0f,
            salinityStrength = 0.5f,
            effectiveThreshold = 3.6f,
            acousticChirpRatio = 0.5f,
            crestRatio = 2.0f,
            bilingualUi = true,
            phaseLockCoherence = 0.94f
        )
        mlRandom.inferAndLearn(
            rawFeat5 = approachFeat,
            motionLevel = 0.05f,
            jerkLevel = 0.05f,
            headingRateDegPerSec = 0f,
            salinityStrength = 0.5f,
            effectiveThreshold = 3.6f,
            acousticChirpRatio = 0.5f,
            crestRatio = 2.0f,
            bilingualUi = true,
            phaseLockCoherence = 0.14f
        )
        val resLocked = mlLocked.inferAndLearn(
            rawFeat5 = peakFeat,
            motionLevel = 0.05f,
            jerkLevel = 0.05f,
            headingRateDegPerSec = 0f,
            salinityStrength = 0.5f,
            effectiveThreshold = 3.6f,
            acousticChirpRatio = 0.5f,
            crestRatio = 2.0f,
            bilingualUi = true,
            phaseLockCoherence = 0.94f
        )
        val resRandom = mlRandom.inferAndLearn(
            rawFeat5 = peakFeat,
            motionLevel = 0.05f,
            jerkLevel = 0.05f,
            headingRateDegPerSec = 0f,
            salinityStrength = 0.5f,
            effectiveThreshold = 3.6f,
            acousticChirpRatio = 0.5f,
            crestRatio = 2.0f,
            bilingualUi = true,
            phaseLockCoherence = 0.14f
        )

        assertTrue(
            "Phase-locked target confidence (${resLocked.confidence}) must significantly beat random-phase clutter (${resRandom.confidence})",
            resLocked.confidence > resRandom.confidence + 0.18f
        )
        assertEquals(AnomalyCategory.CONDUCTIVE, resLocked.anomalyCategory)
        assertEquals("Two hops of incoherent clutter must still be held back (requires 3)", AnomalyCategory.BASELINE, resRandom.anomalyCategory)

        // Verify PassiveRadarCore computes high PLV (>0.75) on coherent 192kHz / 48kHz target sine wave
        val core = PassiveRadarCore(initialWindowSize = 2048, overlapDivisor = 8)
        core.updateSettings(PassiveSettings(calibTargetFrames = 24, requireAntennaConnection = true))
        core.configureSampleRate(48000f)
        core.setFieldState(motion = 0.1f, walking = false, jackConnected = true, headingRadians = 0f)
        val chunk = FloatArray(512)
        var sampleIdx = 0L
        var lastMetrics = core.pushSamples(chunk, chunk.size)
        for (f in 0 until 24) {
            for (i in chunk.indices) {
                val t = (sampleIdx + i) / 48000.0
                chunk[i] = (0.02 * sin(2.0 * PI * 600.0 * t)).toFloat()
            }
            sampleIdx += chunk.size
            lastMetrics = core.pushSamples(chunk, chunk.size) ?: lastMetrics
        }
        for (f in 0 until 10) {
            for (i in chunk.indices) {
                val t = (sampleIdx + i) / 48000.0
                chunk[i] = (0.02 * sin(2.0 * PI * 600.0 * t) + 0.30 * sin(2.0 * PI * 11200.0 * t)).toFloat()
            }
            sampleIdx += chunk.size
            lastMetrics = core.pushSamples(chunk, chunk.size) ?: lastMetrics
        }
        assertTrue(
            "Coherent conductive target must achieve high PLV (${lastMetrics?.phaseLockCoherence})",
            (lastMetrics?.phaseLockCoherence ?: 0f) > 0.70f
        )
        assertTrue(
            "Coherent conductive target confidence must be high (${lastMetrics?.confidence})",
            (lastMetrics?.confidence ?: 0f) > 0.78f
        )
        core.trimBuffers()
    }

    @Test
    fun passive75TurnCoil_microvoltHeadroom_stationaryCarrierMask_andSolderGlitchGuard() {
        val core = PassiveRadarCore(initialWindowSize = 2048, overlapDivisor = 8)
        core.updateSettings(PassiveSettings(calibTargetFrames = 24, baseMahalCutoff = 3.5f, requireAntennaConnection = true))
        core.configureSampleRate(48000f)
        core.setFieldState(motion = 0.08f, walking = false, jackConnected = true, headingRadians = 0f)

        val sr = 48000.0
        val chunk = FloatArray(512)
        var sampleIdx = 0L
        var lastMetrics = core.pushSamples(chunk, chunk.size)

        // 1. Calibrate on weak passive 75-turn microvolt background (0.00025 RMS) + steady 9000Hz bin-aligned RF carrier
        // Bin k = 384 at 48kHz/2048 = 9000.0 Hz exact bin
        for (f in 0 until 24) {
            for (i in chunk.indices) {
                val t = (sampleIdx + i) / sr
                chunk[i] = (0.00025 * sin(2.0 * PI * 420.0 * t) + 0.015 * sin(2.0 * PI * 9000.0 * t)).toFloat()
            }
            sampleIdx += chunk.size
            lastMetrics = core.pushSamples(chunk, chunk.size) ?: lastMetrics
        }
        assertTrue("Passive microvolt calibration must finish cleanly", lastMetrics?.isCalibrated == true)

        // 2. Slight fluctuation (+40%) of stationary 9000Hz CW carrier must remain masked -> NO false target
        for (f in 0 until 8) {
            for (i in chunk.indices) {
                val t = (sampleIdx + i) / sr
                chunk[i] = (0.00025 * sin(2.0 * PI * 420.0 * t) + 0.022 * sin(2.0 * PI * 9000.0 * t)).toFloat()
            }
            sampleIdx += chunk.size
            lastMetrics = core.pushSamples(chunk, chunk.size) ?: lastMetrics
        }
        assertEquals("Masked stationary RF carrier jitter must stay BASELINE", AnomalyCategory.BASELINE, lastMetrics?.anomalyCategory)

        // 3. Solder-joint / jack-flex extreme clip burst (>0.96f) must be held cleanly (no false alarm)
        var alarmDuringGlitch = false
        for (i in chunk.indices) {
            chunk[i] = if (i % 40 == 0) 0.99f else 0.00025f * sin(2.0 * PI * 420.0 * (sampleIdx + i) / sr).toFloat()
        }
        sampleIdx += chunk.size
        lastMetrics = core.pushSamples(chunk, chunk.size) { alarmDuringGlitch = true } ?: lastMetrics
        assertFalse("Loose solder clip glitch burst must never fire false alarm", alarmDuringGlitch)

        // 4. Faint passive microvolt target (0.0022 RMS, well below old 1e-7 power clamp's linear zone) at 13.5kHz
        for (f in 0 until 12) {
            for (i in chunk.indices) {
                val t = (sampleIdx + i) / sr
                chunk[i] = (
                    0.00025 * sin(2.0 * PI * 420.0 * t) +
                        0.015 * sin(2.0 * PI * 9000.0 * t) +
                        0.0022 * sin(2.0 * PI * 13500.0 * t)
                    ).toFloat()
            }
            sampleIdx += chunk.size
            lastMetrics = core.pushSamples(chunk, chunk.size) ?: lastMetrics
        }
        assertEquals("Faint microvolt conductive target must resolve cleanly", AnomalyCategory.CONDUCTIVE, lastMetrics?.anomalyCategory)
        val band3Live = (36 until 48).maxOf { lastMetrics!!.spectrumPreview[it] }
        val band3Base = (36 until 48).maxOf { lastMetrics!!.soilBaselinePreview[it] }
        assertTrue(
            "Faint microvolt target ($band3Live) must visibly exceed soil baseline ($band3Base)",
            band3Live > band3Base + 0.015f
        )
        core.trimBuffers()

        // 5. Pure quiet passive 75-turn microvolt coil (0.00025 baseline -> 0.0022 target, no 0.015 RF jammer)
        val quietCore = PassiveRadarCore(initialWindowSize = 2048, overlapDivisor = 8)
        quietCore.updateSettings(PassiveSettings(calibTargetFrames = 24, baseMahalCutoff = 3.5f, requireAntennaConnection = true))
        quietCore.configureSampleRate(48000f)
        quietCore.setFieldState(motion = 0.05f, walking = false, jackConnected = true, headingRadians = 0f)
        var qIdx = 0L
        var qMetrics = quietCore.pushSamples(chunk, chunk.size)
        for (f in 0 until 24) {
            for (i in chunk.indices) {
                val t = (qIdx + i) / sr
                chunk[i] = (0.00025 * sin(2.0 * PI * 420.0 * t)).toFloat()
            }
            qIdx += chunk.size
            qMetrics = quietCore.pushSamples(chunk, chunk.size) ?: qMetrics
        }
        for (f in 0 until 12) {
            for (i in chunk.indices) {
                val t = (qIdx + i) / sr
                chunk[i] = (0.00025 * sin(2.0 * PI * 420.0 * t) + 0.0022 * sin(2.0 * PI * 13500.0 * t)).toFloat()
            }
            qIdx += chunk.size
            qMetrics = quietCore.pushSamples(chunk, chunk.size) ?: qMetrics
        }
        assertTrue(
            "Quiet passive 75-turn coil auto-gain must light up faint target preview (${qMetrics?.spectrumPreview?.maxOrNull()})",
            (qMetrics?.spectrumPreview?.maxOrNull() ?: 0f) > 0.25f
        )
        quietCore.trimBuffers()
    }

    @Test
    fun deadOrDisconnectedCoil_neverPhaseLocks_andSnapshotRestartMasksNewRfCarriers() {
        val core = PassiveRadarCore(initialWindowSize = 2048, overlapDivisor = 8)
        core.updateSettings(PassiveSettings(calibTargetFrames = 30, baseMahalCutoff = 3.5f, requireAntennaConnection = true))
        core.configureSampleRate(48000f)

        // 1. Disconnected jack with simulated room noise must stay blocked with zero PLV & zero spectrum
        core.setFieldState(motion = 0f, walking = false, jackConnected = false, headingRadians = 0f, internalMicRouted = false)
        val chunk = FloatArray(512) { i -> (0.4f * sin(2.0 * PI * 1800.0 * i / 48000.0)).toFloat() }
        var alarmNoJack = false
        val blocked = core.pushSamples(chunk, chunk.size) { alarmNoJack = true }
        assertTrue("Disconnected jack must be flagged antennaBlocked", blocked?.antennaBlocked == true)
        assertEquals("Disconnected jack must never phase-lock", 0f, blocked?.phaseLockCoherence ?: -1f, 1e-6f)
        assertFalse("Disconnected jack must never alarm", alarmNoJack)

        // 2. Connected jack with pure zero/dead wire must keep PLV == 0 and never alarm
        core.setFieldState(motion = 0f, walking = false, jackConnected = true, headingRadians = 0f, internalMicRouted = false)
        val zeros = FloatArray(512)
        for (f in 0 until 32) {
            val m = core.pushSamples(zeros, zeros.size) { alarmNoJack = true }
            if (m != null) {
                assertFalse("Dead zero wire must never alarm", m.alarmActive)
            }
        }
        assertFalse("Dead zero wire must never fire alarm", alarmNoJack)

        // 3. Import previously saved ML brain snapshot, then encounter a strong 9kHz radio/EMI carrier:
        //    the automatic 20-frame startup carrier lock must mask it cleanly with zero false alarms.
        val ml = ExperientialMlEngine()
        for (i in 0 until 24) {
            ml.observeCalibrationSample(floatArrayOf(-8.5f, -8.5f, -8.5f, -8.5f, 0.0f), motionLevel = 0.05f)
        }
        ml.completeCalibrationSession()
        val snap = ml.exportSnapshot(FloatArray(48) { 0.1f })

        val restartedCore = PassiveRadarCore(initialWindowSize = 2048, overlapDivisor = 8)
        restartedCore.updateSettings(PassiveSettings(calibTargetFrames = 30, baseMahalCutoff = 3.5f, requireAntennaConnection = true))
        restartedCore.configureSampleRate(48000f)
        restartedCore.importMlBrainSnapshot(snap)
        restartedCore.setFieldState(motion = 0.05f, walking = false, jackConnected = true, headingRadians = 0f)

        var sampleIdx = 0L
        var restartAlarm = false
        var latest = restartedCore.pushSamples(zeros, zeros.size)
        for (f in 0 until 36) {
            for (i in chunk.indices) {
                val t = (sampleIdx + i) / 48000.0
                chunk[i] = (0.0003 * sin(2.0 * PI * 420.0 * t) + 0.025 * sin(2.0 * PI * 9000.0 * t)).toFloat()
            }
            sampleIdx += chunk.size
            latest = restartedCore.pushSamples(chunk, chunk.size) { restartAlarm = true } ?: latest
        }
        assertFalse("Stationary 9kHz radio/EMI carrier after app restart must NEVER false-alarm", restartAlarm)
        assertEquals(AnomalyCategory.BASELINE, latest?.anomalyCategory)
        restartedCore.trimBuffers()
    }

    @Test
    fun coordinateMath_separatesLatAndLonScaleAtMidLatitudes() {
        val latScale = CoordinateMath.metersPerDegLat(35.7)
        val lonScale = CoordinateMath.metersPerDegLon(35.7)
        assertTrue("Lat scale at 35.7N (~110.95km) must differ from Lon scale (~90.5km)", latScale - lonScale > 15_000.0)
        assertTrue("Lat scale must stay near 111km/deg", latScale in 110_500.0..111_500.0)
        assertTrue("Lon scale at 35.7N must shrink by cos(35.7)", lonScale in 89_500.0..91_500.0)

        val utmA = CoordinateMath.latLonToUtm(35.70000, 51.40000, altitudeMeters = 1210.0, accuracyMeters = 3.0f)
        val utmB = CoordinateMath.latLonToUtm(35.700018, 51.40000, altitudeMeters = 1210.0, accuracyMeters = 3.0f)
        val distM = CoordinateMath.distanceMeters(utmA, utmB)
        assertTrue("0.000018 deg lat must measure ~2.0m ($distM)", distM in 1.5f..2.6f)
    }

    @Test
    fun forwardReturnSameSpot_triggersCrossPlusAuto() {
        val core = PassiveRadarCore(initialWindowSize = 2048, overlapDivisor = 8)
        core.updateSettings(PassiveSettings(calibTargetFrames = 24, baseMahalCutoff = 3.5f, requireAntennaConnection = true))
        core.configureSampleRate(48000f)

        val spotUtm = CoordinateMath.latLonToUtm(35.700000, 51.400000, altitudeMeters = 1200.0, accuracyMeters = 2.5f)
        val returnUtm = CoordinateMath.latLonToUtm(35.700008, 51.400005, altitudeMeters = 1200.0, accuracyMeters = 2.5f)
        core.setFieldState(
            motion = 0.08f,
            walking = false,
            jackConnected = true,
            headingRadians = 0f,
            utm = spotUtm,
            steps = 10,
            gyroPresent = true
        )

        val sr = 48000.0
        val chunk = FloatArray(512)
        var sampleIdx = 0L
        var lastMetrics = core.pushSamples(chunk, chunk.size)

        // 1. Calibrate soil baseline
        for (f in 0 until 24) {
            for (i in chunk.indices) {
                val t = (sampleIdx + i) / sr
                chunk[i] = (0.015 * sin(2.0 * PI * 420.0 * t)).toFloat()
            }
            sampleIdx += chunk.size
            lastMetrics = core.pushSamples(chunk, chunk.size) ?: lastMetrics
        }
        assertTrue(lastMetrics?.isCalibrated == true)
        assertEquals(ForwardReturnPhase.SEARCHING, lastMetrics?.forwardReturnPhase)

        // 2. Forward sweep beep over conductive target
        for (f in 0 until 10) {
            for (i in chunk.indices) {
                val t = (sampleIdx + i) / sr
                chunk[i] = (0.015 * sin(2.0 * PI * 420.0 * t) + 0.30 * sin(2.0 * PI * 11200.0 * t)).toFloat()
            }
            sampleIdx += chunk.size
            lastMetrics = core.pushSamples(chunk, chunk.size) ?: lastMetrics
        }
        assertEquals(ForwardReturnPhase.FORWARD_BEEP, lastMetrics?.forwardReturnPhase)

        // 3. Pass off target + turn around 180 deg (heading = PI) -> clean dip -> READY_RETURN
        core.setFieldState(
            motion = 0.12f,
            walking = true,
            jackConnected = true,
            headingRadians = PI.toFloat(),
            utm = returnUtm,
            steps = 14,
            gyroPresent = true
        )
        for (f in 0 until 16) {
            for (i in chunk.indices) {
                val t = (sampleIdx + i) / sr
                chunk[i] = (0.015 * sin(2.0 * PI * 420.0 * t)).toFloat()
            }
            sampleIdx += chunk.size
            lastMetrics = core.pushSamples(chunk, chunk.size) ?: lastMetrics
        }
        assertEquals(ForwardReturnPhase.READY_RETURN, lastMetrics?.forwardReturnPhase)

        // 4. Return sweep beep over exact same spot (< 3m) -> CROSS_PLUS_AUTO
        for (f in 0 until 12) {
            for (i in chunk.indices) {
                val t = (sampleIdx + i) / sr
                chunk[i] = (0.015 * sin(2.0 * PI * 420.0 * t) + 0.30 * sin(2.0 * PI * 11200.0 * t)).toFloat()
            }
            sampleIdx += chunk.size
            lastMetrics = core.pushSamples(chunk, chunk.size) ?: lastMetrics
        }
        assertEquals(ForwardReturnPhase.CROSS_PLUS_AUTO, lastMetrics?.forwardReturnPhase)
        assertEquals(14, lastMetrics?.stepCount)
        assertTrue(lastMetrics?.gyroAvailable == true)
        core.trimBuffers()
    }

    @Test
    fun indoorMainsHumAndEmptyNoiseFloor_neverFalseAlarm() {
        val core = PassiveRadarCore(initialWindowSize = 2048, overlapDivisor = 8)
        core.updateSettings(PassiveSettings(calibTargetFrames = 24, baseMahalCutoff = 3.5f, requireAntennaConnection = true))
        core.configureSampleRate(48000f)
        core.setFieldState(motion = 0.02f, walking = false, jackConnected = true, headingRadians = 0f)

        val sr = 48000.0
        val chunk = FloatArray(512)
        val rng = java.util.Random(42L)
        var sampleIdx = 0L
        var lastMetrics = core.pushSamples(chunk, chunk.size)

        // Baseline calibration in quiet soil with natural micro-noise floor
        for (f in 0 until 24) {
            for (i in chunk.indices) {
                val t = (sampleIdx + i) / sr
                val soilFloor = (rng.nextDouble() - 0.5) * 0.004
                chunk[i] = (0.008 * sin(2.0 * PI * 420.0 * t) + soilFloor).toFloat()
            }
            sampleIdx += chunk.size
            lastMetrics = core.pushSamples(chunk, chunk.size) ?: lastMetrics
        }
        assertTrue(lastMetrics?.isCalibrated == true)

        // Settle 200ms indoor AC environment (50/100/150Hz) and then verify continuous indoor EMI never false-alarms
        for (f in 0 until 20) {
            for (i in chunk.indices) {
                val t = (sampleIdx + i) / sr
                val soilFloor = (rng.nextDouble() - 0.5) * 0.004
                chunk[i] = (
                    0.28 * sin(2.0 * PI * 50.0 * t) +
                        0.09 * sin(2.0 * PI * 100.0 * t) +
                        0.05 * sin(2.0 * PI * 150.0 * t) +
                        soilFloor
                    ).toFloat()
            }
            sampleIdx += chunk.size
            lastMetrics = core.pushSamples(chunk, chunk.size) ?: lastMetrics
        }

        // Inject heavy indoor 50/100/150Hz mains hum + incoherent switching noise without coherent EM target
        var alarmFired = false
        for (f in 0 until 20) {
            for (i in chunk.indices) {
                val t = (sampleIdx + i) / sr
                val whiteNoise = rng.nextDouble() - 0.5
                chunk[i] = (
                    0.28 * sin(2.0 * PI * 50.0 * t) +
                        0.09 * sin(2.0 * PI * 100.0 * t) +
                        0.05 * sin(2.0 * PI * 150.0 * t) +
                        0.012 * whiteNoise
                    ).toFloat()
            }
            sampleIdx += chunk.size
            lastMetrics = core.pushSamples(chunk, chunk.size) { alarmFired = true } ?: lastMetrics
        }

        assertTrue("50/100/150Hz mains hum must be detected as indoorMainsNoise", lastMetrics?.indoorMainsNoise == true)
        assertFalse("Indoor mains hum & incoherent floor must NEVER false-alarm", alarmFired)
        assertEquals(AnomalyCategory.BASELINE, lastMetrics?.anomalyCategory)
        core.trimBuffers()
    }

    @Test
    fun vlfHeatmapProjection_mapsConductiveHotspotsColdVoidsAndRespectsAntennaLock() {
        val w = 80
        val h = 60
        val pixels = IntArray(w * h)
        val gridSize = 20
        val intensities = FloatArray(gridSize * gridSize)
        val polarities = FloatArray(gridSize * gridSize)

        // Conductive peak near center (10, 10)
        intensities[10 * gridSize + 10] = 7.5f
        polarities[10 * gridSize + 10] = 1.0f

        val conductiveGrid = SpatialGridSnapshot(
            size = gridSize,
            intensities = intensities,
            polarities = polarities,
            cursorX = 10,
            cursorY = 10
        )

        // 1. Antenna blocked -> all heatmap pixels strictly cleared to transparent (0)
        val blockedMetrics = ScanMetrics(
            antennaBlocked = true,
            alarmActive = true,
            mahalDistance = 8.0f,
            effectiveThreshold = 3.5f,
            radiusThreshold = 2.1f
        )
        renderVlfHeatmapPixels(
            outPixels = pixels,
            width = w,
            height = h,
            grid = conductiveGrid,
            metrics = blockedMetrics,
            palette = ThermalPalette.IRONBOW,
            blendAlpha = 0.7f
        )
        assertTrue("Blocked coil must blank entire heatmap buffer", pixels.all { it == 0 })

        // 2. Conductive hotspot unlocked -> warm pixel at center, transparent far corner
        val liveMetrics = ScanMetrics(
            antennaBlocked = false,
            alarmActive = true,
            mahalDistance = 7.5f,
            effectiveThreshold = 3.5f,
            radiusThreshold = 2.1f,
            anomalyCategory = AnomalyCategory.CONDUCTIVE,
            polarity = 1.0f
        )
        renderVlfHeatmapPixels(
            outPixels = pixels,
            width = w,
            height = h,
            grid = conductiveGrid,
            metrics = liveMetrics,
            palette = ThermalPalette.IRONBOW,
            blendAlpha = 0.7f
        )
        val centerPx = pixels[(h / 2) * w + (w / 2)]
        val centerAlpha = (centerPx ushr 24) and 0xFF
        val centerRed = (centerPx ushr 16) and 0xFF
        val centerBlue = centerPx and 0xFF
        assertTrue("Center hotspot must be visible (alpha=$centerAlpha)", centerAlpha > 80)
        assertTrue("Conductive Ironbow hotspot must render warmer red ($centerRed) than blue ($centerBlue)", centerRed > centerBlue)
        assertEquals("Quiet far corner must remain transparent", 0, pixels[0])

        // 3. Negative void anomaly at (5, 5) -> cool cyan/ice-blue (blue > red)
        val voidIntensities = FloatArray(gridSize * gridSize)
        val voidPolarities = FloatArray(gridSize * gridSize)
        voidIntensities[5 * gridSize + 5] = 7.5f
        voidPolarities[5 * gridSize + 5] = -1.0f
        val voidGrid = SpatialGridSnapshot(
            size = gridSize,
            intensities = voidIntensities,
            polarities = voidPolarities,
            cursorX = 5,
            cursorY = 5
        )
        val voidMetrics = liveMetrics.copy(
            anomalyCategory = AnomalyCategory.VOID_DIELECTRIC,
            polarity = -1.0f
        )
        renderVlfHeatmapPixels(
            outPixels = pixels,
            width = w,
            height = h,
            grid = voidGrid,
            metrics = voidMetrics,
            palette = ThermalPalette.IRONBOW,
            blendAlpha = 0.7f
        )
        val voidPx = pixels[(h / 4) * w + (w / 4)]
        val voidAlpha = (voidPx ushr 24) and 0xFF
        val voidRed = (voidPx ushr 16) and 0xFF
        val voidBlue = voidPx and 0xFF
        assertTrue("Void hotspot must be visible (alpha=$voidAlpha)", voidAlpha > 80)
        assertTrue("Void anomaly must render cool blue ($voidBlue) > red ($voidRed)", voidBlue > voidRed)
    }

    @Test
    fun vlfDepthEstimator_signalStrengthToDistance_scalesMonotonicallyAndRespectsSoil() {
        val estimatorStrong = VlfDepthEstimator()
        val estimatorWeak = VlfDepthEstimator()
        val feat = floatArrayOf(-6.8f, -6.7f, -6.5f, -6.4f, 0.4f)

        // 1. Baseline / inactive anomaly resets to 0 cm and 0 dB
        val idle = estimatorStrong.estimate(
            liveRms = 0.002f,
            baselineRms = 0.002f,
            mahalScore = 1.2f,
            effectiveThreshold = 3.5f,
            feat5 = feat,
            category = AnomalyCategory.BASELINE,
            soilType = SoilType.ALLUVIAL_LOAM,
            relElevationCm = 0f,
            isAnomalyActive = false
        )
        assertEquals(0f, idle.depthCm, 1e-4f)
        assertEquals(0f, idle.signalExcessDb, 1e-4f)

        // 2. Strong VLF signal (closer target) must yield strictly shallower depth & higher dB than weak signal (deeper target)
        val strongRes = estimatorStrong.estimate(
            liveRms = 0.025f,
            baselineRms = 0.002f,
            mahalScore = 9.5f,
            effectiveThreshold = 3.5f,
            feat5 = feat,
            category = AnomalyCategory.CONDUCTIVE,
            soilType = SoilType.ALLUVIAL_LOAM,
            relElevationCm = 0f,
            isAnomalyActive = true
        )
        val weakRes = estimatorWeak.estimate(
            liveRms = 0.0032f,
            baselineRms = 0.002f,
            mahalScore = 3.8f,
            effectiveThreshold = 3.5f,
            feat5 = feat,
            category = AnomalyCategory.CONDUCTIVE,
            soilType = SoilType.ALLUVIAL_LOAM,
            relElevationCm = 0f,
            isAnomalyActive = true
        )
        assertTrue(
            "Strong VLF signal depth (${strongRes.depthCm} cm) must be shallower than weak signal (${weakRes.depthCm} cm)",
            strongRes.depthCm in 10f..450f && weakRes.depthCm in 10f..450f && strongRes.depthCm < weakRes.depthCm
        )
        assertTrue(
            "Strong signal excess (${strongRes.signalExcessDb} dB) must exceed weak signal (${weakRes.signalExcessDb} dB)",
            strongRes.signalExcessDb > weakRes.signalExcessDb + 5f
        )

        // 3. Dry sandy soil allows deeper VLF penetration (factor 1.25x) than moist saline clay (factor 0.78x)
        val drySandEstimator = VlfDepthEstimator()
        val moistClayEstimator = VlfDepthEstimator()
        val dryDepth = drySandEstimator.estimate(
            liveRms = 0.008f,
            baselineRms = 0.002f,
            mahalScore = 6.0f,
            effectiveThreshold = 3.5f,
            feat5 = feat,
            category = AnomalyCategory.CONDUCTIVE,
            soilType = SoilType.DRY_SANDY,
            relElevationCm = 0f,
            isAnomalyActive = true
        ).depthCm
        val clayDepth = moistClayEstimator.estimate(
            liveRms = 0.008f,
            baselineRms = 0.002f,
            mahalScore = 6.0f,
            effectiveThreshold = 3.5f,
            feat5 = feat,
            category = AnomalyCategory.CONDUCTIVE,
            soilType = SoilType.MOIST_CLAY,
            relElevationCm = 0f,
            isAnomalyActive = true
        ).depthCm
        assertTrue("Dry sandy soil ($dryDepth cm) must penetrate deeper than moist clay ($clayDepth cm)", dryDepth > clayDepth)
    }

    @Test
    fun pinpointMetricGrid_supportsCustomSizesAndProjectsStrongestCenterInMeters() {
        // 1. Subdivision helper produces intuitive metric cell counts for 1x1m, 2x2m, 4x4m, and 10x10m
        assertEquals(4, computeMetricGridSubdivisions(1.0f)) // 0.25m/cell
        assertEquals(4, computeMetricGridSubdivisions(2.0f)) // 0.50m/cell
        assertEquals(4, computeMetricGridSubdivisions(4.0f)) // 1.00m/cell
        assertEquals(5, computeMetricGridSubdivisions(10.0f)) // 2.00m/cell

        // 2. Pinpoint with 4.0m x 4.0m grid maps South-East peak directly to meters (+X East, -Y South)
        val pinpoint = PinpointScanEngine()
        val startState = pinpoint.startPinpoint(
            initialCategory = AnomalyCategory.CONDUCTIVE,
            initialClass = TargetClass.GOLD,
            bilingualUi = true,
            gridSizeMeters = 4.0f
        )
        assertEquals(4.0f, startState.gridSizeMeters, 1e-4f)
        assertTrue("Status hint must include metric grid dimension", startState.statusHint.contains("4×4m"))

        var t = 1000L
        var finalState = startState
        for (step in 0 until 260) {
            t += 160L
            val axisIdx = finalState.stage.axisIndex
            val poleIdx = finalState.stepInAxis
            val strongHere = (axisIdx == 0 && poleIdx == 0) ||
                (axisIdx == 1 && poleIdx == 2) ||
                (axisIdx == 3 && poleIdx == 2)
            val (nextState, _, done) = pinpoint.onFrame(
                nowMs = t,
                score = if (strongHere) 9.5f else 1.4f,
                category = if (strongHere) AnomalyCategory.CONDUCTIVE else AnomalyCategory.BASELINE,
                targetClass = if (strongHere) TargetClass.GOLD else TargetClass.NATURAL_GROUND,
                effectiveThreshold = 3.6f,
                motionLevel = 0.05f,
                headingDeg = 0f,
                isHoldingSteady = true,
                bilingualUi = true
            )
            finalState = nextState
            if (done) break
        }
        assertEquals(PinpointAxisStage.COMPLETED, finalState.stage)
        assertEquals(4.0f, finalState.gridSizeMeters, 1e-4f)
        // Half-width is 2.0m, so eccentric South-East peak (+X, -Y in north-up) sits past +0.7m East, -0.7m South
        assertTrue("Metric X offset must exceed +0.7m (${finalState.strongestCenterXMeters})", finalState.strongestCenterXMeters > 0.7f)
        assertTrue("Metric Y offset must be negative south (${finalState.strongestCenterYMeters})", finalState.strongestCenterYMeters < -0.7f)

        // 3. User resizes grid on the fly to 1x1m -> metric offset scales proportionally to 0.5m half-width
        val resized = pinpoint.updateGridSizeMeters(1.0f, bilingualUi = true)
        assertEquals(1.0f, resized.gridSizeMeters, 1e-4f)
        assertTrue("Resized 1x1m grid must scale center offset inside +/-0.5m", resized.strongestCenterXMeters in 0.15f..0.49f)
    }
}
