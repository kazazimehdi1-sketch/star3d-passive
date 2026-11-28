package com.example.passive.viewmodel

import android.app.Application
import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.passive.dsp.AutoOptimizeController
import com.example.passive.dsp.PassiveRadarCore
import com.example.passive.dsp.PinpointScanEngine
import com.example.passive.geo.CoordinateMath
import com.example.passive.geo.UtmCoordinate
import com.example.passive.ml.MlBrainStorage
import com.example.passive.ml.SdLockStorage
import com.example.passive.model.AnomalyCategory
import com.example.passive.model.AntennaProfile
import com.example.passive.model.AudioDebugDiagnostics
import com.example.passive.model.AutoCalibStage
import com.example.passive.model.CalibrationState
import com.example.passive.model.ConfirmedLockRecord
import com.example.passive.model.ForwardReturnPhase
import com.example.passive.model.LockedTargetPoint
import com.example.passive.model.PassiveSettings
import com.example.passive.model.PassiveViewMode
import com.example.passive.model.PendingLockCandidate
import com.example.passive.model.PinpointScanState
import com.example.passive.model.SampleRateMode
import com.example.passive.model.ScanMetrics
import com.example.passive.model.SdStorageStatus
import com.example.passive.model.SoilType
import com.example.passive.model.SpatialGridSnapshot
import com.example.passive.model.ThermalPalette
import com.example.passive.sensor.PassiveHardwareManager
import com.example.ui.components.ThermalSnapshotHolder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI

private val Context.passiveDataStore by preferencesDataStore(name = "passive_settings")

data class PassiveUiState(
    val isScanning: Boolean = false,
    val isCalibrating: Boolean = false,
    val calibrationState: CalibrationState = CalibrationState.Idle,
    val liveSensorVariance: Float = 0f,
    val metrics: ScanMetrics = ScanMetrics(),
    val grid: SpatialGridSnapshot = SpatialGridSnapshot(),
    val settings: PassiveSettings = PassiveSettings(),
    val pinpointState: PinpointScanState = PinpointScanState(),
    val currentUtm: UtmCoordinate? = null,
    val lockedTargets: List<LockedTargetPoint> = emptyList(),
    val confirmedLocks: List<ConfirmedLockRecord> = emptyList(),
    val pendingLockCandidate: PendingLockCandidate? = null,
    val sdStatus: SdStorageStatus = SdStorageStatus(),
    val mlBrainPathLabel: String = "",
    val mlBrainSavedOnDisk: Boolean = false,
    val audioDebug: AudioDebugDiagnostics = AudioDebugDiagnostics(),
    val diagnosticToastEvent: Pair<Long, String>? = null,
    val errorMessage: String? = null
)

class PassiveViewModel(application: Application) : AndroidViewModel(application) {

    private val radarCore = PassiveRadarCore(initialWindowSize = 2048, overlapDivisor = 8)
    private val hardware = PassiveHardwareManager(application)
    private val autoOptimize = AutoOptimizeController()
    private val pinpointEngine = PinpointScanEngine()
    private val mlBrainStorage = MlBrainStorage(application)
    private val sdLockStorage = SdLockStorage(application)
    val thermalSnapshotHolder = ThermalSnapshotHolder()

    private val _uiState = MutableStateFlow(
        PassiveUiState(
            mlBrainPathLabel = mlBrainStorage.getDisplayStoragePath(),
            mlBrainSavedOnDisk = mlBrainStorage.existsOnDisk(),
            sdStatus = sdLockStorage.getStatus()
        )
    )
    val uiState: StateFlow<PassiveUiState> = _uiState.asStateFlow()

    private var lastGridPublishMs = 0L
    private var lastAutoPersistMs = 0L
    private var lastJackPollMs = 0L
    @Volatile
    private var cachedJackConnected = false
    private var lastAutoRamTrimMs = 0L
    @Volatile
    private var wasCalibratedPreviously = false
    private var lastToastBlockReason: String? = null
    private var lastToastEmittedMs = 0L
    private var autoPinpointCompletedAtMs = 0L
    private var autoPinpointClearSinceMs = 0L

    init {
        hardware.enforceExternalMicLockOnResume()
        hardware.startSensors()
        viewModelScope.launch(Dispatchers.IO) {
            val loadedSettings = loadSettingsFromDataStore()
            val savedBrain = mlBrainStorage.load()
            val sdStat = sdLockStorage.getStatus()
            val savedLocks = sdLockStorage.loadConfirmedLocks()
            radarCore.updateSettings(loadedSettings)
            val syncedPinpoint = pinpointEngine.updateGridSizeMeters(
                meters = loadedSettings.pinpointGridSizeMeters,
                bilingualUi = loadedSettings.bilingualUi
            )
            if (savedBrain != null) {
                radarCore.importMlBrainSnapshot(savedBrain)
                wasCalibratedPreviously = savedBrain.sampleCount >= 4
            }
            _uiState.update { state ->
                state.copy(
                    settings = loadedSettings,
                    pinpointState = syncedPinpoint,
                    sdStatus = sdStat,
                    confirmedLocks = savedLocks,
                    mlBrainPathLabel = mlBrainStorage.getDisplayStoragePath(),
                    mlBrainSavedOnDisk = savedBrain != null,
                    metrics = state.metrics.copy(
                        isJackConnected = hardware.isExternalCoilOrJackConnected(),
                        internalMicBlocked = hardware.isInternalMicRouted,
                        antennaBlocked = !hardware.isExternalCoilOrJackConnected() || hardware.isInternalMicRouted,
                        learnedExperienceCycles = radarCore.getCalibratedExperienceScore(),
                        calibrationSessionsCount = radarCore.getCalibrationSessionsCount(),
                        jackCutoffHz = savedBrain?.jackCutoffHz ?: state.metrics.jackCutoffHz,
                        isCalibrated = (savedBrain?.sampleCount ?: 0) >= 4,
                        autoCalibStage = if ((savedBrain?.sampleCount ?: 0) >= 4) {
                            AutoCalibStage.LOCKED
                        } else {
                            AutoCalibStage.IDLE
                        },
                        soilBaselinePreview = savedBrain?.soilBaselinePreview ?: state.metrics.soilBaselinePreview
                    )
                )
            }
        }

        // Keep compass, magnetometer ΔμT, coil plug state, built-in mic lock, battery, RAM & real-time OS audio diagnostics live
        viewModelScope.launch {
            while (isActive) {
                val bilingual = _uiState.value.settings.bilingualUi
                val diag = hardware.inspectOsAudioDiagnostics(bilingual)
                val nowMs = System.currentTimeMillis()
                var nextToast: Pair<Long, String>? = null
                if (diag.isOsBlocked && !diag.osBlockReason.isNullOrBlank()) {
                    val reasonChanged = diag.osBlockReason != lastToastBlockReason
                    val cooldownExpired = (nowMs - lastToastEmittedMs) > 6500L
                    if (reasonChanged || (diag.isCaptureActive && cooldownExpired)) {
                        lastToastBlockReason = diag.osBlockReason
                        lastToastEmittedMs = nowMs
                        nextToast = nowMs to diag.osBlockReason
                    }
                } else if (!diag.isOsBlocked) {
                    lastToastBlockReason = null
                }

                if (!_uiState.value.isScanning && !_uiState.value.isCalibrating) {
                    val hasExtJack = hardware.enforceExternalMicLockOnResume()
                    val m = hardware.motionState
                    val bat = hardware.getBatteryState()
                    val mem = hardware.getMemoryState()
                    val utm = hardware.currentUtm
                    val headingDeg = ((m.headingRad * 180f / PI.toFloat()) + 360f) % 360f
                    val latScale = utm?.let { CoordinateMath.metersPerDegLat(it.latitude) } ?: _uiState.value.metrics.metersPerDegLat
                    val lonScale = utm?.let { CoordinateMath.metersPerDegLon(it.latitude) } ?: _uiState.value.metrics.metersPerDegLon
                    _uiState.update { state ->
                        state.copy(
                            audioDebug = diag,
                            currentUtm = utm ?: state.currentUtm,
                            diagnosticToastEvent = nextToast ?: state.diagnosticToastEvent,
                            metrics = state.metrics.copy(
                                isJackConnected = hasExtJack,
                                internalMicBlocked = !hasExtJack,
                                antennaBlocked = !hasExtJack,
                                headingDeg = headingDeg,
                                pitchDeg = m.pitchDeg,
                                rollDeg = m.rollDeg,
                                magFluxDeltaUt = m.magFluxDeltaUt,
                                hasMagnetometer = m.hasMagnetometer,
                                batteryPercent = bat.percent,
                                isCharging = bat.isCharging,
                                ramUsagePercent = mem.heapPercent,
                                stepCount = m.stepCount,
                                gyroAvailable = m.gyroAvailable,
                                altitudeMeters = utm?.altitudeMeters ?: state.metrics.altitudeMeters,
                                metersPerDegLat = latScale,
                                metersPerDegLon = lonScale,
                                learnedExperienceCycles = radarCore.getCalibratedExperienceScore(),
                                calibrationSessionsCount = radarCore.getCalibrationSessionsCount()
                            )
                        )
                    }
                } else {
                    _uiState.update { state ->
                        state.copy(
                            audioDebug = diag,
                            diagnosticToastEvent = nextToast ?: state.diagnosticToastEvent
                        )
                    }
                }
                delay(150L)
            }
        }
    }

    fun onAppForegroundResume() {
        val hasExt = hardware.enforceExternalMicLockOnResume()
        val diag = hardware.inspectOsAudioDiagnostics(_uiState.value.settings.bilingualUi)
        viewModelScope.launch(Dispatchers.IO) {
            val sdStat = sdLockStorage.getStatus()
            val locks = sdLockStorage.loadConfirmedLocks()
            _uiState.update { state ->
                state.copy(
                    audioDebug = diag,
                    sdStatus = sdStat,
                    confirmedLocks = locks,
                    metrics = state.metrics.copy(
                        isJackConnected = hasExt,
                        internalMicBlocked = !hasExt,
                        antennaBlocked = !hasExt
                    )
                )
            }
        }
    }

    fun triggerDiagnosticToastCheck() {
        val diag = hardware.inspectOsAudioDiagnostics(_uiState.value.settings.bilingualUi)
        val nowMs = System.currentTimeMillis()
        val msg = diag.osBlockReason ?: if (_uiState.value.settings.bilingualUi) {
            "سخت‌افزار آزاد است ✓ · ورودی: ${diag.routedDeviceName} · حساسیت: ${diag.sensitivityStatus}"
        } else {
            "Input Clear ✓ · Route: ${diag.routedDeviceName} · Level: ${diag.sensitivityStatus}"
        }
        lastToastEmittedMs = nowMs
        _uiState.update {
            it.copy(
                audioDebug = diag,
                diagnosticToastEvent = nowMs to msg
            )
        }
    }

    fun onPermissionDeniedDiagnostic() {
        val diag = hardware.inspectOsAudioDiagnostics(_uiState.value.settings.bilingualUi)
        val nowMs = System.currentTimeMillis()
        val msg = diag.osBlockReason ?: if (_uiState.value.settings.bilingualUi) {
            "قفل سیستم‌عامل: مجوز RECORD_AUDIO (ورودی کویل/میکروفون) داده نشد."
        } else {
            "OS Block: RECORD_AUDIO permission was denied."
        }
        lastToastBlockReason = msg
        lastToastEmittedMs = nowMs
        _uiState.update {
            it.copy(
                audioDebug = diag,
                diagnosticToastEvent = nowMs to msg,
                errorMessage = msg
            )
        }
    }

    fun startOrStopScan(hasAudioPermission: Boolean, hasLocationPermission: Boolean) {
        if (_uiState.value.isScanning) {
            stopScan()
        } else {
            startScan(hasAudioPermission, hasLocationPermission)
        }
    }

    fun startScan(hasAudioPermission: Boolean, hasLocationPermission: Boolean) {
        if (!hasAudioPermission) {
            onPermissionDeniedDiagnostic()
            return
        }
        if (!hardware.isExternalCoilOrJackConnected()) {
            val diag = hardware.inspectOsAudioDiagnostics(_uiState.value.settings.bilingualUi)
            val msg = diag.osBlockReason ?: if (_uiState.value.settings.bilingualUi) {
                "آنتن / کویل ۳.۵mm متصل نیست! اسکن و قفل فاز بدون آنتن قفل است 🔒"
            } else {
                "No 3.5mm coil detected — scan & phase lock blocked 🔒"
            }
            val nowMs = System.currentTimeMillis()
            lastToastBlockReason = msg
            lastToastEmittedMs = nowMs
            _uiState.update {
                it.copy(
                    isScanning = false,
                    isCalibrating = false,
                    audioDebug = diag,
                    diagnosticToastEvent = nowMs to msg,
                    errorMessage = msg
                )
            }
            return
        }

        _uiState.update { it.copy(isScanning = true, isCalibrating = false, errorMessage = null) }
        cachedJackConnected = true
        lastJackPollMs = System.currentTimeMillis()
        hardware.startSensors()
        hardware.startLocationUpdates(hasLocationPermission)

        hardware.startAudioCapture(
            scope = viewModelScope,
            sampleRateMode = _uiState.value.settings.sampleRateMode,
            onConfiguredSampleRate = { rate ->
                radarCore.configureSampleRate(rate.toFloat())
            },
            onSamples = { samples, count ->
                val nowMs = System.currentTimeMillis()
                val motion = hardware.motionState
                if (nowMs - lastJackPollMs >= 200L) {
                    lastJackPollMs = nowMs
                    cachedJackConnected = hardware.isExternalCoilOrJackConnected()
                }
                val jack = cachedJackConnected
                if (!jack) {
                    viewModelScope.launch(Dispatchers.Main) {
                        if (_uiState.value.isScanning) {
                            stopScan()
                            val msg = if (_uiState.value.settings.bilingualUi) {
                                "فیش آنتن ۳.۵mm قطع شد — اسکن و میکروفون داخلی متوقف شد 🔒"
                            } else {
                                "3.5mm antenna disconnected — scan stopped 🔒"
                            }
                            lastToastBlockReason = msg
                            lastToastEmittedMs = System.currentTimeMillis()
                            _uiState.update {
                                it.copy(
                                    diagnosticToastEvent = System.currentTimeMillis() to msg,
                                    errorMessage = msg
                                )
                            }
                        }
                    }
                    return@startAudioCapture
                }
                val bat = hardware.getBatteryState()
                val mem = hardware.getMemoryState()
                val curSettings = _uiState.value.settings

                // Silent automatic RAM cleanup strictly at >= 80% heap (never at 58%/74%, and NEVER logged to ML)
                val highHeap = mem.heapPercent >= 80 || mem.systemLowMemory
                if (curSettings.autoTrimMemoryAt80Percent &&
                    highHeap &&
                    (nowMs - lastAutoRamTrimMs) > 6000L
                ) {
                    lastAutoRamTrimMs = nowMs
                    performSilentRamCleanup()
                }

                radarCore.setFieldState(
                    motion = motion.motionLevel,
                    walking = motion.isWalking,
                    jackConnected = jack,
                    headingRadians = motion.headingRad,
                    pitchDegrees = motion.pitchDeg,
                    rollDegrees = motion.rollDeg,
                    jerkLevel = motion.jerkLevel,
                    headingRateDegPerSec = motion.headingRateDegPerSec,
                    internalMicRouted = hardware.isInternalMicRouted,
                    magFluxDeltaUt = motion.magFluxDeltaUt,
                    hasMagnetometer = motion.hasMagnetometer,
                    proximityNearSurface = motion.nearSurface,
                    batteryPct = bat.percent,
                    charging = bat.isCharging,
                    ramPct = mem.heapPercent,
                    ramTrimmedRecently = (nowMs - lastAutoRamTrimMs) < 3500L,
                    ringFillPct = hardware.audioRingBuffer.fillPercent(),
                    ringOverrunCount = hardware.audioRingBuffer.totalOverruns(),
                    utm = hardware.currentUtm,
                    steps = motion.stepCount,
                    gyroPresent = motion.gyroAvailable
                )

                // Zero writes on raw alarm sweep: target locks happen ONLY after Forward+Return -> +x -> User Confirmation!
                val metrics = radarCore.pushSamples(samples, count, onAlarmLock = null)

                if (metrics != null) {
                    val now = System.currentTimeMillis()
                    var activeCalibState = _uiState.value.calibrationState
                    var updatedAutoSettings = curSettings

                    if (!metrics.antennaBlocked) {
                        if (!metrics.isCalibrated) {
                            wasCalibratedPreviously = false
                            val (stateStep, _) = autoOptimize.onCalibrationSample(
                                metrics = metrics,
                                motionLevel = motion.motionLevel,
                                currentSettings = curSettings,
                                nowMs = now
                            )
                            activeCalibState = stateStep
                        } else if (!wasCalibratedPreviously) {
                            wasCalibratedPreviously = true
                            val (lockedState, optimizedSettings) = autoOptimize.onCalibrationSample(
                                metrics = metrics,
                                motionLevel = motion.motionLevel,
                                currentSettings = curSettings,
                                nowMs = now
                            )
                            activeCalibState = lockedState
                            if (optimizedSettings != null && curSettings.autoSmartFiltersAndBalance) {
                                updatedAutoSettings = optimizedSettings
                                radarCore.applyRuntimeAutoOptimize(optimizedSettings)
                                if ((now - lastAutoPersistMs) > 2500L) {
                                    lastAutoPersistMs = now
                                    viewModelScope.launch { saveSettingsToDataStore(optimizedSettings) }
                                }
                            }
                            hardware.triggerCalibrateCompleteFeedback(
                                audioEnabled = updatedAutoSettings.enableAudioAlert,
                                vibrationEnabled = updatedAutoSettings.enableVibrationAlert
                            )
                            persistMlBrainAsync()
                        } else if (curSettings.autoSmartFiltersAndBalance) {
                            val liveAdapted = autoOptimize.onLiveScanFrame(
                                metrics = metrics,
                                motionLevel = motion.motionLevel,
                                currentSettings = curSettings,
                                nowMs = now
                            )
                            if (liveAdapted != null) {
                                updatedAutoSettings = liveAdapted
                                radarCore.applyRuntimeAutoOptimize(liveAdapted)
                                activeCalibState = autoOptimize.calibrationState
                                if ((now - lastAutoPersistMs) > 4000L) {
                                    lastAutoPersistMs = now
                                    viewModelScope.launch { saveSettingsToDataStore(liveAdapted) }
                                }
                            }
                        }
                    }

                    // Autonomous Cycle: Forward Pass Beep -> Return Pass Beep on Same Spot -> Unconditional +x Pinpoint
                    var nextPinpoint = _uiState.value.pinpointState
                    var createdCandidate: PendingLockCandidate? = _uiState.value.pendingLockCandidate
                    if (!metrics.antennaBlocked && metrics.isCalibrated && createdCandidate == null) {
                        if (!pinpointEngine.isActive() &&
                            metrics.forwardReturnPhase == ForwardReturnPhase.CROSS_PLUS_AUTO
                        ) {
                            autoPinpointCompletedAtMs = 0L
                            autoPinpointClearSinceMs = 0L
                            radarCore.resetForwardReturnTracker()
                            nextPinpoint = pinpointEngine.startPinpoint(
                                initialCategory = metrics.anomalyCategory,
                                initialClass = metrics.targetClass,
                                bilingualUi = updatedAutoSettings.bilingualUi,
                                gridSizeMeters = updatedAutoSettings.pinpointGridSizeMeters
                            )
                            hardware.triggerPinpointPoleLockFeedback(
                                audioEnabled = updatedAutoSettings.enableAudioAlert,
                                vibrationEnabled = updatedAutoSettings.enableVibrationAlert
                            )
                        } else if (pinpointEngine.isActive()) {
                            val (pState, justPoleLocked, justCompletedAll) = pinpointEngine.onFrame(
                                nowMs = now,
                                score = metrics.mahalDistance,
                                category = metrics.anomalyCategory,
                                targetClass = metrics.targetClass,
                                effectiveThreshold = metrics.effectiveThreshold,
                                motionLevel = motion.motionLevel,
                                headingDeg = metrics.headingDeg,
                                isHoldingSteady = motion.isHoldingSteady,
                                bilingualUi = updatedAutoSettings.bilingualUi
                            )
                            nextPinpoint = pState
                            if (justCompletedAll) {
                                autoPinpointCompletedAtMs = now
                                hardware.triggerPinpointCompleteFeedback(
                                    audioEnabled = updatedAutoSettings.enableAudioAlert,
                                    vibrationEnabled = updatedAutoSettings.enableVibrationAlert
                                )
                                val snapBmp = runCatching {
                                    thermalSnapshotHolder.captureCompositeBitmap()
                                }.getOrNull()
                                val utmNow = hardware.currentUtm
                                createdCandidate = PendingLockCandidate(
                                    id = now,
                                    timestampMs = now,
                                    anomalyCategory = pState.strongestCategory.takeIf { it != AnomalyCategory.BASELINE }
                                        ?: metrics.anomalyCategory,
                                    targetClass = pState.strongestClass,
                                    shapeType = metrics.shapeType,
                                    estDepthCm = metrics.estDepthCm,
                                    peakMahal = pState.strongestScore.coerceAtLeast(metrics.mahalDistance),
                                    phaseShiftDeg = metrics.phaseShiftDeg,
                                    phaseLockCoherence = metrics.phaseLockCoherence,
                                    confidence = metrics.confidence,
                                    axesConfirmed = pState.axesConfirmed,
                                    utm = utmNow,
                                    metersPerDegLat = metrics.metersPerDegLat,
                                    metersPerDegLon = metrics.metersPerDegLon,
                                    headingDeg = metrics.headingDeg,
                                    pitchDeg = metrics.pitchDeg,
                                    rollDeg = metrics.rollDeg,
                                    magFluxDeltaUt = metrics.magFluxDeltaUt,
                                    stepCount = metrics.stepCount,
                                    thermalSnapshot = snapBmp
                                )
                            } else if (justPoleLocked) {
                                hardware.triggerPinpointPoleLockFeedback(
                                    audioEnabled = updatedAutoSettings.enableAudioAlert,
                                    vibrationEnabled = updatedAutoSettings.enableVibrationAlert
                                )
                            } else if (pState.dwellProgress > 0.05f && pState.dwellProgress < 0.95f) {
                                hardware.triggerPinpointDwellToneFeedback(
                                    score = metrics.mahalDistance,
                                    effectiveThreshold = metrics.effectiveThreshold,
                                    audioEnabled = updatedAutoSettings.enableAudioAlert
                                )
                            }
                        }
                    }

                    // Beep strictly through tablet speaker (vibration off unless toggled)
                    if (!metrics.antennaBlocked && (metrics.alarmActive || metrics.radiusDetected)) {
                        hardware.triggerAlarmFeedback(
                            anomalyCategory = metrics.anomalyCategory,
                            targetClass = metrics.targetClass,
                            mahalDistance = metrics.mahalDistance,
                            isRadiusOnly = !metrics.alarmActive,
                            audioEnabled = updatedAutoSettings.enableAudioAlert,
                            vibrationEnabled = updatedAutoSettings.enableVibrationAlert
                        )
                    }

                    val shouldPublishGrid = (now - lastGridPublishMs) > 100L || metrics.alarmActive
                    val nextGrid = if (shouldPublishGrid) {
                        lastGridPublishMs = now
                        radarCore.getSpatialGridSnapshot()
                    } else {
                        _uiState.value.grid
                    }

                    _uiState.update {
                        it.copy(
                            isCalibrating = if (metrics.isCalibrated) false else it.isCalibrating,
                            calibrationState = activeCalibState,
                            liveSensorVariance = autoOptimize.emaSensorVariance,
                            settings = updatedAutoSettings,
                            metrics = metrics,
                            grid = nextGrid,
                            pinpointState = nextPinpoint,
                            pendingLockCandidate = createdCandidate,
                            currentUtm = hardware.currentUtm
                        )
                    }
                }
            },
            onError = { err ->
                val diag = hardware.inspectOsAudioDiagnostics(_uiState.value.settings.bilingualUi)
                val fullMsg = diag.osBlockReason ?: err
                val errState = autoOptimize.onCalibrationError(fullMsg)
                stopScan()
                val nowMs = System.currentTimeMillis()
                lastToastBlockReason = fullMsg
                lastToastEmittedMs = nowMs
                _uiState.update {
                    it.copy(
                        calibrationState = errState,
                        audioDebug = diag,
                        diagnosticToastEvent = nowMs to fullMsg,
                        errorMessage = fullMsg
                    )
                }
            }
        )
    }

    fun stopScan() {
        hardware.stopAudioCapture()
        hardware.stopLocationUpdates()
        autoPinpointCompletedAtMs = 0L
        autoPinpointClearSinceMs = 0L
        radarCore.resetForwardReturnTracker()
        if (pinpointEngine.isActive()) {
            pinpointEngine.stopPinpoint()
        }
        persistMlBrainAsync()
        if (_uiState.value.settings.autoTrimMemoryOnStop) {
            radarCore.trimBuffers()
            val mem = hardware.getMemoryState(forceRefresh = true)
            if (mem.heapPercent >= 80 || mem.systemLowMemory) {
                performSilentRamCleanup()
            }
        }
        _uiState.update {
            it.copy(
                isScanning = false,
                isCalibrating = false,
                pinpointState = PinpointScanState(active = false)
            )
        }
    }

    fun setPinpointGridSizeMeters(meters: Float) {
        val clamped = meters.coerceIn(0.5f, 25f)
        val bilingual = _uiState.value.settings.bilingualUi
        val updatedSettings = _uiState.value.settings.copy(pinpointGridSizeMeters = clamped)
        val updatedPinpoint = pinpointEngine.updateGridSizeMeters(clamped, bilingual)
        radarCore.updateSettings(updatedSettings)
        _uiState.update {
            it.copy(
                settings = updatedSettings,
                pinpointState = updatedPinpoint
            )
        }
        viewModelScope.launch {
            saveSettingsToDataStore(updatedSettings)
        }
    }

    fun startOrStopPinpointScan(
        hasAudioPermission: Boolean,
        hasLocationPermission: Boolean,
        gridSizeMeters: Float? = null
    ) {
        val bilingual = _uiState.value.settings.bilingualUi
        if (pinpointEngine.isActive()) {
            val stopped = pinpointEngine.stopPinpoint()
            radarCore.resetForwardReturnTracker()
            _uiState.update { it.copy(pinpointState = stopped) }
            return
        }
        val chosenMeters = (gridSizeMeters ?: _uiState.value.settings.pinpointGridSizeMeters).coerceIn(0.5f, 25f)
        val updatedSettings = _uiState.value.settings.copy(pinpointGridSizeMeters = chosenMeters)
        if (!hasAudioPermission) {
            onPermissionDeniedDiagnostic()
            return
        }
        if (!hardware.isExternalCoilOrJackConnected()) {
            _uiState.update { it.copy(settings = updatedSettings) }
            viewModelScope.launch { saveSettingsToDataStore(updatedSettings) }
            startScan(hasAudioPermission, hasLocationPermission)
            return
        }
        radarCore.resetForwardReturnTracker()
        val m = _uiState.value.metrics
        val initial = pinpointEngine.startPinpoint(
            initialCategory = m.anomalyCategory,
            initialClass = m.targetClass,
            bilingualUi = bilingual,
            gridSizeMeters = chosenMeters
        )
        _uiState.update {
            it.copy(
                settings = updatedSettings,
                pinpointState = initial
            )
        }
        viewModelScope.launch { saveSettingsToDataStore(updatedSettings) }
        hardware.triggerPinpointPoleLockFeedback(
            audioEnabled = updatedSettings.enableAudioAlert,
            vibrationEnabled = updatedSettings.enableVibrationAlert
        )
        if (!_uiState.value.isScanning) {
            startScan(hasAudioPermission, hasLocationPermission)
        }
    }

    fun calibrateGroundBalance(
        hasAudioPermission: Boolean = true,
        hasLocationPermission: Boolean = true
    ) {
        val curSettings = _uiState.value.settings
        if (!hasAudioPermission) {
            onPermissionDeniedDiagnostic()
            return
        }
        if (!hardware.isExternalCoilOrJackConnected()) {
            val diag = hardware.inspectOsAudioDiagnostics(curSettings.bilingualUi)
            val msg = diag.osBlockReason ?: if (curSettings.bilingualUi) {
                "آنتن / کویل ۳.۵mm متصل نیست! کالیبره بدون آنتن قفل است 🔒"
            } else {
                "No 3.5mm coil detected — calibration blocked 🔒"
            }
            val nowMs = System.currentTimeMillis()
            lastToastBlockReason = msg
            lastToastEmittedMs = nowMs
            _uiState.update {
                it.copy(
                    isCalibrating = false,
                    audioDebug = diag,
                    diagnosticToastEvent = nowMs to msg,
                    errorMessage = msg
                )
            }
            return
        }

        if (_uiState.value.isCalibrating && !_uiState.value.isScanning) {
            return
        }

        val wasScanning = _uiState.value.isScanning
        wasCalibratedPreviously = false
        cachedJackConnected = true
        lastJackPollMs = System.currentTimeMillis()
        hardware.resetMagnetometerBaseline()
        radarCore.resetGroundBalance()
        val initialSamplingState = autoOptimize.beginSingleClickCalibration(curSettings.calibTargetFrames)
        hardware.triggerCalibrateStartFeedback(
            audioEnabled = curSettings.enableAudioAlert,
            vibrationEnabled = curSettings.enableVibrationAlert
        )

        _uiState.update { state ->
            state.copy(
                isCalibrating = true,
                calibrationState = initialSamplingState,
                liveSensorVariance = 0f,
                metrics = state.metrics.copy(
                    calibProgress = 0,
                    calibTarget = curSettings.calibTargetFrames,
                    autoCalibStage = AutoCalibStage.PASSBAND_SCAN,
                    isCalibrated = false,
                    alarmActive = false,
                    radiusDetected = false
                ),
                errorMessage = null
            )
        }

        if (wasScanning) {
            return
        }

        hardware.startSensors()
        hardware.startLocationUpdates(hasLocationPermission)
        val calibCompleted = AtomicBoolean(false)

        hardware.startAudioCapture(
            scope = viewModelScope,
            sampleRateMode = curSettings.sampleRateMode,
            onConfiguredSampleRate = { rate ->
                radarCore.configureSampleRate(rate.toFloat())
            },
            onSamples = { samples, count ->
                if (calibCompleted.get()) return@startAudioCapture
                val nowMs = System.currentTimeMillis()
                val motion = hardware.motionState
                if (nowMs - lastJackPollMs >= 200L) {
                    lastJackPollMs = nowMs
                    cachedJackConnected = hardware.isExternalCoilOrJackConnected()
                }
                val jack = cachedJackConnected
                if (!jack) {
                    if (calibCompleted.compareAndSet(false, true)) {
                        viewModelScope.launch(Dispatchers.Main) {
                            hardware.stopAudioCapture()
                            val msg = if (_uiState.value.settings.bilingualUi) {
                                "فیش آنتن ۳.۵mm جدا شد — کالیبره متوقف شد 🔒"
                            } else {
                                "3.5mm antenna disconnected — calibration aborted 🔒"
                            }
                            lastToastBlockReason = msg
                            lastToastEmittedMs = System.currentTimeMillis()
                            _uiState.update {
                                it.copy(
                                    isCalibrating = false,
                                    calibrationState = autoOptimize.onCalibrationError(msg),
                                    diagnosticToastEvent = System.currentTimeMillis() to msg,
                                    errorMessage = msg
                                )
                            }
                        }
                    }
                    return@startAudioCapture
                }
                val bat = hardware.getBatteryState()
                val mem = hardware.getMemoryState()

                radarCore.setFieldState(
                    motion = motion.motionLevel,
                    walking = motion.isWalking,
                    jackConnected = jack,
                    headingRadians = motion.headingRad,
                    pitchDegrees = motion.pitchDeg,
                    rollDegrees = motion.rollDeg,
                    jerkLevel = motion.jerkLevel,
                    headingRateDegPerSec = motion.headingRateDegPerSec,
                    internalMicRouted = hardware.isInternalMicRouted,
                    magFluxDeltaUt = motion.magFluxDeltaUt,
                    hasMagnetometer = motion.hasMagnetometer,
                    proximityNearSurface = motion.nearSurface,
                    batteryPct = bat.percent,
                    charging = bat.isCharging,
                    ramPct = mem.heapPercent,
                    ramTrimmedRecently = false,
                    ringFillPct = hardware.audioRingBuffer.fillPercent(),
                    ringOverrunCount = hardware.audioRingBuffer.totalOverruns(),
                    utm = hardware.currentUtm,
                    steps = motion.stepCount,
                    gyroPresent = motion.gyroAvailable
                )

                val metrics = radarCore.pushSamples(samples, count, onAlarmLock = null)
                if (metrics != null) {
                    if (metrics.isCalibrated) {
                        if (calibCompleted.compareAndSet(false, true)) {
                            wasCalibratedPreviously = true
                            val (lockedState, optimizedSettings) = autoOptimize.onCalibrationSample(
                                metrics = metrics,
                                motionLevel = motion.motionLevel,
                                currentSettings = _uiState.value.settings,
                                nowMs = nowMs
                            )
                            val finalSettings = if (optimizedSettings != null && _uiState.value.settings.autoSmartFiltersAndBalance) {
                                radarCore.applyRuntimeAutoOptimize(optimizedSettings)
                                viewModelScope.launch { saveSettingsToDataStore(optimizedSettings) }
                                optimizedSettings
                            } else {
                                _uiState.value.settings
                            }
                            hardware.triggerCalibrateCompleteFeedback(
                                audioEnabled = finalSettings.enableAudioAlert,
                                vibrationEnabled = finalSettings.enableVibrationAlert
                            )
                            persistMlBrainAsync()
                            _uiState.update { state ->
                                state.copy(
                                    isCalibrating = false,
                                    isScanning = false,
                                    calibrationState = lockedState,
                                    liveSensorVariance = autoOptimize.emaSensorVariance,
                                    settings = finalSettings,
                                    metrics = metrics,
                                    currentUtm = hardware.currentUtm
                                )
                            }
                            viewModelScope.launch(Dispatchers.Default) {
                                hardware.stopAudioCapture()
                            }
                        }
                    } else {
                        val (samplingState, _) = autoOptimize.onCalibrationSample(
                            metrics = metrics,
                            motionLevel = motion.motionLevel,
                            currentSettings = _uiState.value.settings,
                            nowMs = nowMs
                        )
                        _uiState.update { state ->
                            state.copy(
                                calibrationState = samplingState,
                                liveSensorVariance = autoOptimize.emaSensorVariance,
                                metrics = metrics
                            )
                        }
                    }
                }
            },
            onError = { err ->
                if (calibCompleted.compareAndSet(false, true)) {
                    val diag = hardware.inspectOsAudioDiagnostics(_uiState.value.settings.bilingualUi)
                    val fullMsg = diag.osBlockReason ?: err
                    hardware.stopAudioCapture()
                    val nowMs = System.currentTimeMillis()
                    lastToastBlockReason = fullMsg
                    lastToastEmittedMs = nowMs
                    _uiState.update {
                        it.copy(
                            isCalibrating = false,
                            calibrationState = autoOptimize.onCalibrationError(fullMsg),
                            audioDebug = diag,
                            diagnosticToastEvent = nowMs to fullMsg,
                            errorMessage = fullMsg
                        )
                    }
                }
            }
        )

        viewModelScope.launch {
            delay(4500L)
            if (!calibCompleted.get() && _uiState.value.isCalibrating && !_uiState.value.isScanning) {
                calibCompleted.set(true)
                val diag = hardware.inspectOsAudioDiagnostics(_uiState.value.settings.bilingualUi)
                hardware.stopAudioCapture()
                val timeoutMsg = diag.osBlockReason ?: if (_uiState.value.settings.bilingualUi) {
                    "زمان کالیبراسیون تمام شد — لطفاً اتصال جک کویل را بررسی کنید."
                } else {
                    "Calibration timed out — check 3.5mm coil connection."
                }
                val nowMs = System.currentTimeMillis()
                lastToastBlockReason = timeoutMsg
                lastToastEmittedMs = nowMs
                _uiState.update {
                    it.copy(
                        isCalibrating = false,
                        calibrationState = autoOptimize.onCalibrationError(timeoutMsg),
                        audioDebug = diag,
                        diagnosticToastEvent = nowMs to timeoutMsg,
                        errorMessage = timeoutMsg
                    )
                }
            }
        }
    }

    fun clearSpatialGrid() {
        radarCore.resetSpatialGrid()
        _uiState.update { it.copy(grid = radarCore.getSpatialGridSnapshot()) }
    }

    fun resetMlBrainMemory() {
        viewModelScope.launch(Dispatchers.IO) {
            mlBrainStorage.clear()
            radarCore.resetMlBrain()
            wasCalibratedPreviously = false
            autoOptimize.resetToIdle()
            _uiState.update { state ->
                state.copy(
                    calibrationState = CalibrationState.Idle,
                    mlBrainSavedOnDisk = false,
                    metrics = state.metrics.copy(
                        isCalibrated = false,
                        autoCalibStage = AutoCalibStage.IDLE,
                        learnedExperienceCycles = 0,
                        calibrationSessionsCount = 0,
                        soilBaselinePreview = FloatArray(48)
                    )
                )
            }
        }
    }

    fun confirmPendingLock() {
        val candidate = _uiState.value.pendingLockCandidate ?: return
        val bilingual = _uiState.value.settings.bilingualUi
        pinpointEngine.stopPinpoint()
        radarCore.resetForwardReturnTracker()
        if (candidate.anomalyCategory != AnomalyCategory.BASELINE) {
            radarCore.reinforceMlFromPinpoint(candidate.anomalyCategory)
            persistMlBrainAsync()
        }
        val sessionPoint = LockedTargetPoint(
            id = candidate.id,
            timestampMs = candidate.timestampMs,
            utm = candidate.utm,
            targetClass = candidate.targetClass,
            shapeType = candidate.shapeType,
            estDepthCm = candidate.estDepthCm,
            peakMahal = candidate.peakMahal,
            starCrossVerified = candidate.axesConfirmed >= 2,
            axesCompleted = candidate.axesConfirmed,
            gridX = _uiState.value.grid.cursorX,
            gridY = _uiState.value.grid.cursorY
        )

        viewModelScope.launch(Dispatchers.IO) {
            val saveRes = sdLockStorage.saveConfirmedLock(candidate)
            val sdStat = sdLockStorage.getStatus()
            val locks = sdLockStorage.loadConfirmedLocks()
            runCatching { candidate.thermalSnapshot?.recycle() }
            val nowMs = System.currentTimeMillis()
            val toastMsg = if (saveRes.isSuccess) {
                if (bilingual) "هدف واقعی تایید و در ۱۰GB کارت حافظه ذخیره شد ✓"
                else "Confirmed lock saved to 10GB MicroSD ✓"
            } else {
                if (bilingual) "کارت حافظه خارجی (microSD) یافت نشد — روی حافظه داخلی ذخیره نشد!"
                else "External microSD not found — lock not written to internal memory"
            }
            _uiState.update { state ->
                state.copy(
                    pendingLockCandidate = null,
                    pinpointState = PinpointScanState(active = false),
                    lockedTargets = (listOf(sessionPoint) + state.lockedTargets).take(24),
                    confirmedLocks = locks,
                    sdStatus = sdStat,
                    diagnosticToastEvent = nowMs to toastMsg,
                    errorMessage = if (saveRes.isFailure) toastMsg else state.errorMessage
                )
            }
        }
    }

    fun discardPendingLock() {
        val candidate = _uiState.value.pendingLockCandidate ?: return
        runCatching { candidate.thermalSnapshot?.recycle() }
        pinpointEngine.stopPinpoint()
        radarCore.resetForwardReturnTracker()
        _uiState.update {
            it.copy(
                pendingLockCandidate = null,
                pinpointState = PinpointScanState(active = false)
            )
        }
    }

    fun deleteConfirmedLock(id: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            sdLockStorage.deleteLock(id)
            val sdStat = sdLockStorage.getStatus()
            val locks = sdLockStorage.loadConfirmedLocks()
            _uiState.update { it.copy(sdStatus = sdStat, confirmedLocks = locks) }
        }
    }

    private fun persistMlBrainAsync() {
        viewModelScope.launch(Dispatchers.IO) {
            val snap = radarCore.exportMlBrainSnapshot()
            if (snap.sampleCount >= 4) {
                val ok = mlBrainStorage.save(snap)
                _uiState.update {
                    it.copy(
                        mlBrainSavedOnDisk = ok || mlBrainStorage.existsOnDisk(),
                        mlBrainPathLabel = mlBrainStorage.getDisplayStoragePath()
                    )
                }
            }
        }
    }

    /**
     * Silent RAM trim strictly at >= 80% heap usage; never writes any ML log or interrupts scan.
     */
    private fun performSilentRamCleanup() {
        radarCore.trimTransientScratch()
        _uiState.update { state ->
            if (state.lockedTargets.size > 12) {
                state.copy(lockedTargets = state.lockedTargets.take(12))
            } else {
                state
            }
        }
        viewModelScope.launch(Dispatchers.Default) {
            System.gc()
            hardware.getMemoryState(forceRefresh = true)
        }
    }

    fun updateSettings(transform: (PassiveSettings) -> PassiveSettings) {
        val prev = _uiState.value.settings
        val updated = transform(prev).copy(requireAntennaConnection = true)
        radarCore.updateSettings(updated)
        _uiState.update { it.copy(settings = updated) }
        viewModelScope.launch {
            saveSettingsToDataStore(updated)
        }
    }

    fun dismissError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    override fun onCleared() {
        super.onCleared()
        hardware.release()
        radarCore.trimBuffers()
    }

    private suspend fun loadSettingsFromDataStore(): PassiveSettings {
        val prefs = getApplication<Application>().passiveDataStore.data.first()
        return PassiveSettings(
            viewMode = prefs[KEY_VIEW_MODE]?.let { runCatching { PassiveViewMode.valueOf(it) }.getOrNull() }
                ?: PassiveViewMode.THERMAL_CAMERA,
            thermalPalette = prefs[KEY_PALETTE]?.let { runCatching { ThermalPalette.valueOf(it) }.getOrNull() }
                ?: ThermalPalette.IRONBOW,
            thermalBlendAlpha = prefs[KEY_BLEND_ALPHA] ?: 0.55f,
            thermalCameraLutEnabled = prefs[KEY_THERMAL_LUT] ?: true,
            bilingualUi = prefs[KEY_BILINGUAL] ?: true,
            pinpointGridSizeMeters = (prefs[KEY_PINPOINT_GRID_METERS] ?: 2.0f).coerceIn(0.5f, 25f),
            soilType = prefs[KEY_SOIL]?.let { runCatching { SoilType.valueOf(it) }.getOrNull() }
                ?: SoilType.ALLUVIAL_LOAM,
            antennaProfile = prefs[KEY_ANTENNA_PROFILE]?.let { runCatching { AntennaProfile.valueOf(it) }.getOrNull() }
                ?: AntennaProfile.AIR_CORE_WIDEBAND,
            sampleRateMode = prefs[KEY_SAMPLE_RATE_MODE]?.let { runCatching { SampleRateMode.valueOf(it) }.getOrNull() }
                ?: SampleRateMode.HIGH_RATE_192K,
            requireAntennaConnection = true,
            enableAudioAlert = prefs[KEY_AUDIO_ALERT] ?: true,
            enableVibrationAlert = prefs[KEY_VIB_ALERT] ?: false
        )
    }

    private suspend fun saveSettingsToDataStore(s: PassiveSettings) {
        getApplication<Application>().passiveDataStore.edit { prefs ->
            prefs[KEY_VIEW_MODE] = s.viewMode.name
            prefs[KEY_PALETTE] = s.thermalPalette.name
            prefs[KEY_BLEND_ALPHA] = s.thermalBlendAlpha
            prefs[KEY_THERMAL_LUT] = s.thermalCameraLutEnabled
            prefs[KEY_BILINGUAL] = s.bilingualUi
            prefs[KEY_PINPOINT_GRID_METERS] = s.pinpointGridSizeMeters
            prefs[KEY_SOIL] = s.soilType.name
            prefs[KEY_ANTENNA_PROFILE] = s.antennaProfile.name
            prefs[KEY_SAMPLE_RATE_MODE] = s.sampleRateMode.name
            prefs[KEY_AUDIO_ALERT] = s.enableAudioAlert
            prefs[KEY_VIB_ALERT] = s.enableVibrationAlert
        }
    }

    companion object {
        private val KEY_VIEW_MODE = stringPreferencesKey("view_mode_v2")
        private val KEY_PALETTE = stringPreferencesKey("palette")
        private val KEY_BLEND_ALPHA = floatPreferencesKey("blend_alpha_v3")
        private val KEY_THERMAL_LUT = booleanPreferencesKey("thermal_lut_v1")
        private val KEY_BILINGUAL = booleanPreferencesKey("bilingual_ui_v1")
        private val KEY_PINPOINT_GRID_METERS = floatPreferencesKey("pinpoint_grid_meters_v1")
        private val KEY_SOIL = stringPreferencesKey("soil")
        private val KEY_ANTENNA_PROFILE = stringPreferencesKey("antenna_profile_v2")
        private val KEY_SAMPLE_RATE_MODE = stringPreferencesKey("sample_rate_mode_v2")
        private val KEY_AUDIO_ALERT = booleanPreferencesKey("audio_alert")
        private val KEY_VIB_ALERT = booleanPreferencesKey("vibration_alert_v1")
    }
}
