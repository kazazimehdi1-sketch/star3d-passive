package com.example.passive.sensor

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRouting
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.example.passive.dsp.LockFreeAudioRingBuffer
import com.example.passive.geo.CoordinateMath
import com.example.passive.geo.UtmCoordinate
import com.example.passive.model.AnomalyCategory
import com.example.passive.model.AudioDebugDiagnostics
import com.example.passive.model.SampleRateMode
import com.example.passive.model.TargetClass
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

data class MotionState(
    val motionLevel: Float = 0f,
    val jerkLevel: Float = 0f,
    val isHoldingSteady: Boolean = true,
    val isWalking: Boolean = false,
    val headingRad: Float = 0f,
    val headingRateDegPerSec: Float = 0f,
    val pitchDeg: Float = 0f,
    val rollDeg: Float = 0f,
    val magFluxDeltaUt: Float = 0f,
    val hasMagnetometer: Boolean = false,
    val nearSurface: Boolean = false,
    val stepCount: Int = 0,
    val gyroAvailable: Boolean = false
)

data class BatteryState(
    val percent: Int = 100,
    val isCharging: Boolean = false
)

data class MemoryState(
    val heapPercent: Int = 0,
    val usedMb: Int = 0,
    val maxMb: Int = 256,
    val systemLowMemory: Boolean = false
)

/**
 * Hardware Manager tuned specifically for Samsung Galaxy Tab A9 LTE (SM-X115):
 * - Sensors: Real 3-axis Accelerometer + 3-axis Magnetometer (NO nonexistent Barometer or Gyro)
 * - Coil Intake: Strict external 3.5mm jack/USB guard — blocks TYPE_BUILTIN_MIC inside app
 * - Audio Alert: Forces AudioTrack output to TYPE_BUILTIN_SPEAKER even while TRRS coil plug is inserted
 * - Vibration: Disabled by default to preserve battery unless user enables it
 */
class PassiveHardwareManager(private val context: Context) {

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
    private val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
    private val fusedLocationClient = LocationServices.getFusedLocationProviderClient(context)

    @Volatile
    var motionState = MotionState()
        private set

    @Volatile
    var currentUtm: UtmCoordinate? = null
        private set

    @Volatile
    var isInternalMicRouted: Boolean = false
        private set

    @Volatile
    private var baselineMagNormUt: Float? = null

    val audioRingBuffer = LockFreeAudioRingBuffer(LockFreeAudioRingBuffer.DEFAULT_CAPACITY)
    private val audioCaptureRunning = AtomicBoolean(false)
    private val ringSignal = Semaphore(0)
    private var producerThread: Thread? = null
    private var consumerThread: Thread? = null
    @Volatile
    private var activeAudioRecord: AudioRecord? = null
    @Volatile
    private var activeAudioSourceId: Int = -1
    @Volatile
    private var activeSampleRateHz: Int = 48000
    @Volatile
    private var activeEncodingId: Int = AudioFormat.ENCODING_PCM_FLOAT
    @Volatile
    private var activeSessionId: Int = -1
    @Volatile
    private var recordInitFailed: Boolean = false
    @Volatile
    private var lastReadErrorCode: Int = 0
    @Volatile
    private var consecutiveZeroReads: Int = 0
    @Volatile
    private var liveRawRms: Float = 0f
    @Volatile
    private var liveRawPeak: Float = 0f

    private var sensorListener: SensorEventListener? = null
    private var fusedCallback: LocationCallback? = null
    private var nativeGpsListener: LocationListener? = null

    private var lastBeepTimeMs = 0L
    private var lastBatteryPollMs = 0L
    private var cachedBatteryState = BatteryState()
    private var lastMemoryPollMs = 0L
    private var cachedMemoryState = MemoryState()
    private val cachedMemInfo = ActivityManager.MemoryInfo()

    private val alarmAudioExecutor = Executors.newSingleThreadExecutor()
    private val isPlayingTone = AtomicBoolean(false)
    @Volatile
    private var exclusiveFocusRequest: AudioFocusRequest? = null

    private fun queryNativeFramesPerBurst(): Int {
        val prop = audioManager?.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)
        return prop?.toIntOrNull()?.coerceIn(64, 1024) ?: 256
    }

    fun getPreferredExternalInputDevice(): AudioDeviceInfo? {
        val devices = audioManager?.getDevices(AudioManager.GET_DEVICES_INPUTS) ?: return null
        return devices.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_LINE_ANALOG ||
                it.type == AudioDeviceInfo.TYPE_AUX_LINE ||
                it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_USB_DEVICE
        }
    }

    fun hasWiredOutputWithoutMic(): Boolean {
        if (getPreferredExternalInputDevice() != null) return false
        val outDevices = audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS) ?: return false
        return outDevices.any {
            it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET
        }
    }

    private fun ensureExternalHeadsetInputFocus() {
        val am = audioManager ?: return
        runCatching {
            @Suppress("DEPRECATION")
            if (am.isBluetoothScoOn) {
                am.stopBluetoothSco()
                am.isBluetoothScoOn = false
            }
            @Suppress("DEPRECATION")
            if (am.isSpeakerphoneOn) {
                am.isSpeakerphoneOn = false
            }
            if (am.mode != AudioManager.MODE_NORMAL) {
                am.mode = AudioManager.MODE_NORMAL
            }
            if (exclusiveFocusRequest == null) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_UNKNOWN)
                            .build()
                    )
                    .setWillPauseWhenDucked(true)
                    .build()
                am.requestAudioFocus(req)
                exclusiveFocusRequest = req
            }
        }
    }

    private fun abandonExternalAudioFocus() {
        val am = audioManager ?: return
        val req = exclusiveFocusRequest ?: return
        exclusiveFocusRequest = null
        runCatching { am.abandonAudioFocusRequest(req) }
    }

    fun getBuiltInSpeakerOutputDevice(): AudioDeviceInfo? {
        val devices = audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS) ?: return null
        return devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
    }

    /**
     * Strictly verifies a live external wired/USB input device (never deprecated isWiredHeadsetOn
     * or sticky headset broadcasts, and never falls back to built-in air microphone).
     */
    fun isExternalCoilOrJackConnected(): Boolean {
        return getPreferredExternalInputDevice() != null
    }

    /**
     * Enforces built-in microphone lock immediately on app open/resume before any stream opens.
     */
    fun enforceExternalMicLockOnResume(): Boolean {
        val ext = getPreferredExternalInputDevice()
        isInternalMicRouted = (ext == null)
        return ext != null
    }

    fun inspectOsAudioDiagnostics(bilingual: Boolean): AudioDebugDiagnostics {
        val permGranted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        val captureActive = audioCaptureRunning.get()
        val hasWired = isExternalCoilOrJackConnected()
        val osMicMuted = audioManager?.isMicrophoneMute == true
        val mode = audioManager?.mode ?: AudioManager.MODE_NORMAL
        val modeLabel = when (mode) {
            AudioManager.MODE_NORMAL -> "NORMAL"
            AudioManager.MODE_RINGTONE -> "RINGTONE"
            AudioManager.MODE_IN_CALL -> "IN_CALL"
            AudioManager.MODE_IN_COMMUNICATION -> "IN_COMM"
            AudioManager.MODE_CALL_SCREENING -> "CALL_SCREEN"
            else -> "MODE_$mode"
        }

        val otherRecorders = try {
            val activeConfigs = audioManager?.activeRecordingConfigurations.orEmpty()
            activeConfigs.count { cfg ->
                activeSessionId < 0 || cfg.clientAudioSessionId != activeSessionId
            }
        } catch (_: Throwable) {
            0
        }

        val unprocSupported = try {
            audioManager?.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
        } catch (_: Throwable) {
            false
        }

        val activeRecord = activeAudioRecord
        val routedDevice = try {
            activeRecord?.routedDevice
        } catch (_: Throwable) {
            null
        } ?: getPreferredExternalInputDevice()

        val wiredHeadphonesNoMic = hasWiredOutputWithoutMic()
        val routedDeviceName = when {
            routedDevice != null && routedDevice.type != AudioDeviceInfo.TYPE_BUILTIN_MIC ->
                formatAudioDeviceLabel(routedDevice)
            wiredHeadphonesNoMic -> if (bilingual) {
                "فیش وصل (هدفون بدون میکروفون)"
            } else {
                "Plugged (Headphones Only - No Mic)"
            }
            else -> if (bilingual) {
                "آنتن وصل نیست (میکروفون بدنه قفل 🔒)"
            } else {
                "No External Coil (Built-in Mic Locked 🔒)"
            }
        }

        val sourceLabel = if (!captureActive) {
            when {
                hasWired -> if (bilingual) "آماده (جک ۳.۵mm باز ✓)" else "STANDBY (3.5mm Mic Ready ✓)"
                wiredHeadphonesNoMic -> if (bilingual) "نیاز به مقاومت ~1kΩ–2.2kΩ روی برد هندزفری" else "Headphones Only (Needs ~1kΩ–2.2kΩ Bias)"
                else -> if (bilingual) "قفل سخت‌افزاری (بدون آنتن 🔒)" else "LOCKED (No Antenna 🔒)"
            }
        } else {
            when (activeAudioSourceId) {
                MediaRecorder.AudioSource.UNPROCESSED -> "UNPROCESSED (9)"
                MediaRecorder.AudioSource.CAMCORDER -> "CAMCORDER (5)"
                MediaRecorder.AudioSource.MIC -> "MIC (1)"
                MediaRecorder.AudioSource.VOICE_RECOGNITION -> "VOICE_REC (6)"
                else -> "SRC($activeAudioSourceId)"
            }
        }

        val encLabel = if (activeEncodingId == AudioFormat.ENCODING_PCM_FLOAT) "PCM_FLOAT" else "PCM_16"
        val rms = if (captureActive) liveRawRms else 0f
        val peak = if (captureActive) liveRawPeak else 0f
        val dbfs = if (rms > 1e-6f) (20f * log10(rms)).coerceIn(-120f, 0f) else -120f

        val routedType = try {
            activeRecord?.routedDevice?.type
        } catch (_: Throwable) {
            null
        }

        val blockReason: String? = when {
            !permGranted -> if (bilingual) {
                "قفل سیستم‌عامل: مجوز RECORD_AUDIO (ورودی صدا/جک) توسط کاربر یا اندروید رد شده است."
            } else {
                "OS Block: RECORD_AUDIO permission is denied."
            }
            osMicMuted -> if (bilingual) {
                "قفل سیستم‌عامل: کلید بی‌صدای میکروفون اندروید (Microphone Mute) فعال است."
            } else {
                "OS Block: System hardware microphone mute is ON."
            }
            mode != AudioManager.MODE_NORMAL -> if (bilingual) {
                "تداخل سخت‌افزاری OS: تبلت در حالت تماس/ارتباط ($modeLabel) است و ورودی کویل را مسدود کرده است."
            } else {
                "OS Conflict: AudioManager stuck in $modeLabel mode (call/VoIP active)."
            }
            otherRecorders > 0 -> if (bilingual) {
                "تداخل نرم‌افزاری OS: $otherRecorders برنامه دیگر هم‌زمان ورودی صدا را اشغال کرده است."
            } else {
                "Hardware Conflict: $otherRecorders other app(s) holding audio input lock."
            }
            wiredHeadphonesNoMic -> if (bilingual) {
                "فیش وصل است اما تبلت آن را هدفون بدون میکروفون شناخت! برد هندزفری باید مقاومت ~1kΩ–2.2kΩ + خازن داشته باشد تا جک باز شود 🔒"
            } else {
                "Plugged as Headphones Only! Samsung jack requires ~1kΩ–2.2kΩ resistor + cap on MIC/GND to switch from Built-in Mic 🔒"
            }
            recordInitFailed -> if (bilingual) {
                "خطای سخت‌افزاری OS: درایور AudioRecord باز نشد (کلید حریم خصوصی یا تداخل نرخ نمونه‌برداری)."
            } else {
                "OS Hardware Lock: AudioRecord failed to initialize (Mic privacy toggle or HAL conflict)."
            }
            lastReadErrorCode < 0 -> if (bilingual) {
                "خطای استریم OS (کد $lastReadErrorCode): سیستم‌عامل دریافت ورودی را متوقف کرد."
            } else {
                "OS Stream Error ($lastReadErrorCode): Audio HAL interrupted recording."
            }
            captureActive && !hasWired -> if (bilingual) {
                "قفل میکروفون داخلی 🔒: فیش ۳.۵mm کویل متصل نیست؛ مسیر میکروفون بدنه (${formatDeviceTypeShort(routedType)}) مسدود و صفر شد."
            } else {
                "Internal Mic Lock 🔒: No 3.5mm coil detected; Built-in Mic (${formatDeviceTypeShort(routedType)}) muted & zeroed."
            }
            captureActive && routedType == AudioDeviceInfo.TYPE_BUILTIN_MIC -> if (bilingual) {
                "قفل سخت‌افزاری 🔒: سیستم‌عامل مسیر را روی میکروفون داخلی برگرداند؛ دریافت متوقف و صفر شد!"
            } else {
                "Hardware Lock 🔒: Android HAL routed to Built-in Mic; capture stopped & zeroed!"
            }
            captureActive && hasWired && consecutiveZeroReads >= 45 -> if (bilingual) {
                "مسدودسازی سیستم‌عامل: جک وصل است اما جریان صفر محض برمی‌گردد (کلید دسترسی میکروفون در نوار بالای اندروید را چک کنید)."
            } else {
                "OS Privacy Block: 3.5mm jack active but HAL delivers pure 0.0000 zeros (check Android Mic Access tile)."
            }
            else -> null
        }

        val sensitivityStatus = when {
            blockReason != null -> if (bilingual) "مسدود / صفر مطلق" else "BLOCKED / ZEROED"
            !captureActive -> if (hasWired) {
                if (bilingual) "آماده دریافت از جک" else "JACK READY"
            } else {
                if (bilingual) "قفل (بدون آنتن)" else "LOCKED (NO COIL)"
            }
            dbfs > -22f -> if (bilingual) "حساسیت بالا (${String.format(Locale.US, "%.0f", dbfs)} dBFS)" else "HIGH (${String.format(Locale.US, "%.0f", dbfs)} dBFS)"
            dbfs > -62f -> if (bilingual) "فعال · مطلوب (${String.format(Locale.US, "%.0f", dbfs)} dBFS)" else "OPTIMAL (${String.format(Locale.US, "%.0f", dbfs)} dBFS)"
            else -> if (bilingual) "کف نویز آرام (${String.format(Locale.US, "%.0f", dbfs)} dBFS)" else "QUIET FLOOR (${String.format(Locale.US, "%.0f", dbfs)} dBFS)"
        }

        return AudioDebugDiagnostics(
            inputStreamSource = sourceLabel,
            routedDeviceName = routedDeviceName,
            sensitivityStatus = sensitivityStatus,
            sensitivityDbfs = dbfs,
            rawRms = rms,
            rawPeak = peak,
            isUnprocessedSupported = unprocSupported,
            audioModeLabel = modeLabel,
            osMicMuted = osMicMuted,
            permissionGranted = permGranted,
            isOsBlocked = blockReason != null,
            osBlockReason = blockReason,
            encodingLabel = encLabel,
            sampleRateHz = activeSampleRateHz,
            activeOtherRecorders = otherRecorders,
            isCaptureActive = captureActive
        )
    }

    private fun formatDeviceTypeShort(type: Int?): String = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "Built-in Mic"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired Headset 3.5mm"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "Wired Headphones"
        AudioDeviceInfo.TYPE_LINE_ANALOG -> "Analog Line-In"
        AudioDeviceInfo.TYPE_AUX_LINE -> "AUX Line"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB Headset"
        AudioDeviceInfo.TYPE_USB_DEVICE -> "USB Audio"
        null -> "Default"
        else -> "Dev#$type"
    }

    private fun formatAudioDeviceLabel(info: AudioDeviceInfo): String {
        val kind = formatDeviceTypeShort(info.type)
        val prod = info.productName?.toString()?.trim().orEmpty()
        return if (prod.isNotEmpty() && !prod.equals(kind, ignoreCase = true)) {
            "$kind ($prod)"
        } else {
            kind
        }
    }

    fun resetMagnetometerBaseline() {
        baselineMagNormUt = null
        motionState = motionState.copy(magFluxDeltaUt = 0f)
    }

    fun getBatteryState(): BatteryState {
        val now = System.currentTimeMillis()
        if (now - lastBatteryPollMs < 4000L) return cachedBatteryState
        lastBatteryPollMs = now
        try {
            val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (intent != null) {
                val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
                val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                    status == BatteryManager.BATTERY_STATUS_FULL
                val pct = if (level >= 0) ((level * 100f) / scale).toInt().coerceIn(0, 100) else 100
                cachedBatteryState = BatteryState(percent = pct, isCharging = charging)
            }
        } catch (_: Throwable) {
        }
        return cachedBatteryState
    }

    fun getMemoryState(forceRefresh: Boolean = false): MemoryState {
        val now = System.currentTimeMillis()
        if (!forceRefresh && now - lastMemoryPollMs < 1800L) return cachedMemoryState
        lastMemoryPollMs = now
        val rt = Runtime.getRuntime()
        val maxBytes = rt.maxMemory().coerceAtLeast(1L)
        val usedBytes = (rt.totalMemory() - rt.freeMemory()).coerceAtLeast(0L)
        val heapPct = ((usedBytes * 100.0) / maxBytes).toInt().coerceIn(0, 100)
        var sysLow = false
        try {
            activityManager?.getMemoryInfo(cachedMemInfo)
            sysLow = cachedMemInfo.lowMemory
        } catch (_: Throwable) {
        }
        cachedMemoryState = MemoryState(
            heapPercent = heapPct,
            usedMb = (usedBytes / (1024L * 1024L)).toInt(),
            maxMb = (maxBytes / (1024L * 1024L)).toInt().coerceAtLeast(1),
            systemLowMemory = sysLow
        )
        return cachedMemoryState
    }

    fun resetStepCount() {
        motionState = motionState.copy(stepCount = 0)
    }

    fun startSensors() {
        if (sensorListener != null) return
        val rawAccel = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val magnetometer = sensorManager?.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)
        val proximity = sensorManager?.getDefaultSensor(Sensor.TYPE_PROXIMITY)
        val gyroscope = sensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        val stepDetector = sensorManager?.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR)
        val proxMaxRange = proximity?.maximumRange ?: 5f
        val hasMagSensor = magnetometer != null
        val hasGyroSensor = gyroscope != null

        val rotMatrix = FloatArray(9)
        val inclMatrix = FloatArray(9)
        val orientation = FloatArray(3)
        val gravity = FloatArray(3)
        val prevAccel = FloatArray(3)
        val filteredMag = FloatArray(3)

        var hasGravity = false
        var hasAccelPrev = false
        var hasMagSample = false
        var filteredMotion = 0f
        var filteredJerk = 0f
        var filteredMagNorm = 0f
        var lastHeadingRad = 0f
        var lastHeadingMs = 0L
        var filteredHeadingRate = 0f
        var lastAccelStepMs = 0L
        var hardwareStepSeen = false

        motionState = motionState.copy(
            hasMagnetometer = hasMagSensor,
            gyroAvailable = hasGyroSensor
        )

        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                when (event.sensor.type) {
                    Sensor.TYPE_ACCELEROMETER -> {
                        val ax = event.values[0]
                        val ay = event.values[1]
                        val az = event.values[2]

                        if (!hasGravity) {
                            gravity[0] = ax; gravity[1] = ay; gravity[2] = az
                            hasGravity = true
                        } else {
                            gravity[0] = 0.80f * gravity[0] + 0.20f * ax
                            gravity[1] = 0.80f * gravity[1] + 0.20f * ay
                            gravity[2] = 0.80f * gravity[2] + 0.20f * az
                        }

                        // Gravity-free dynamic acceleration
                        val lx = ax - gravity[0]
                        val ly = ay - gravity[1]
                        val lz = az - gravity[2]
                        val dynMag = sqrt(lx * lx + ly * ly + lz * lz)
                        filteredMotion = 0.78f * filteredMotion + 0.22f * dynMag

                        // Raw instantaneous jerk impulse for immediate shake veto (eliminates false IRON!)
                        val instJerk = if (hasAccelPrev) {
                            val dx = ax - prevAccel[0]
                            val dy = ay - prevAccel[1]
                            val dz = az - prevAccel[2]
                            sqrt(dx * dx + dy * dy + dz * dz)
                        } else 0f
                        prevAccel[0] = ax; prevAccel[1] = ay; prevAccel[2] = az
                        hasAccelPrev = true
                        filteredJerk = 0.50f * filteredJerk + 0.50f * instJerk

                        val steady = filteredJerk < 0.35f && filteredMotion < 0.25f

                        // Real physical stride cadence detection (used unless hardware STEP_DETECTOR fires)
                        val nowMs = System.currentTimeMillis()
                        var nextStepCount = motionState.stepCount
                        if (!hardwareStepSeen && dynMag > 1.35f && dynMag < 7.5f && (nowMs - lastAccelStepMs) > 360L) {
                            lastAccelStepMs = nowMs
                            nextStepCount++
                        }

                        var newHeading = motionState.headingRad
                        var newPitch = motionState.pitchDeg
                        var newRoll = motionState.rollDeg
                        var nextHeadingRate = filteredHeadingRate

                        if (hasMagSample && SensorManager.getRotationMatrix(rotMatrix, inclMatrix, gravity, filteredMag)) {
                            SensorManager.getOrientation(rotMatrix, orientation)
                            newHeading = orientation[0]
                            newPitch = orientation[1] * 180f / PI.toFloat()
                            newRoll = orientation[2] * 180f / PI.toFloat()

                            if (!hasGyroSensor) {
                                if (lastHeadingMs > 0L) {
                                    val dtSec = ((nowMs - lastHeadingMs) / 1000f).coerceAtLeast(0.02f)
                                    val rawDiffDeg = abs(((newHeading - lastHeadingRad) * 180f / PI.toFloat() + 540f) % 360f - 180f)
                                    val rate = (rawDiffDeg / dtSec).coerceIn(0f, 360f)
                                    filteredHeadingRate = 0.72f * filteredHeadingRate + 0.28f * rate
                                    nextHeadingRate = filteredHeadingRate
                                }
                                lastHeadingRad = newHeading
                                lastHeadingMs = nowMs
                            }
                        }

                        motionState = motionState.copy(
                            motionLevel = filteredMotion,
                            jerkLevel = filteredJerk,
                            isHoldingSteady = steady,
                            isWalking = filteredMotion > 0.42f,
                            headingRad = newHeading,
                            headingRateDegPerSec = nextHeadingRate,
                            pitchDeg = newPitch,
                            rollDeg = newRoll,
                            stepCount = nextStepCount
                        )
                    }

                    Sensor.TYPE_GYROSCOPE -> {
                        val yawDegPerSec = abs(event.values[2] * 180f / PI.toFloat()).coerceIn(0f, 360f)
                        filteredHeadingRate = 0.65f * filteredHeadingRate + 0.35f * yawDegPerSec
                        motionState = motionState.copy(
                            headingRateDegPerSec = filteredHeadingRate,
                            gyroAvailable = true
                        )
                    }

                    Sensor.TYPE_STEP_DETECTOR -> {
                        hardwareStepSeen = true
                        motionState = motionState.copy(stepCount = motionState.stepCount + 1)
                    }

                    Sensor.TYPE_MAGNETIC_FIELD -> {
                        val mx = event.values[0]
                        val my = event.values[1]
                        val mz = event.values[2]
                        if (!hasMagSample) {
                            filteredMag[0] = mx; filteredMag[1] = my; filteredMag[2] = mz
                            hasMagSample = true
                        } else {
                            filteredMag[0] = 0.78f * filteredMag[0] + 0.22f * mx
                            filteredMag[1] = 0.78f * filteredMag[1] + 0.22f * my
                            filteredMag[2] = 0.78f * filteredMag[2] + 0.22f * mz
                        }

                        // Compute scalar magnetic flux anomaly |B| - baseline |B| in microTesla (independent badge)
                        val normUt = sqrt(mx * mx + my * my + mz * mz)
                        filteredMagNorm = if (filteredMagNorm == 0f) normUt else 0.85f * filteredMagNorm + 0.15f * normUt
                        val baseUt = baselineMagNormUt ?: filteredMagNorm.also { baselineMagNormUt = it }
                        val deltaUt = filteredMagNorm - baseUt

                        if (hasGravity && SensorManager.getRotationMatrix(rotMatrix, inclMatrix, gravity, filteredMag)) {
                            SensorManager.getOrientation(rotMatrix, orientation)
                            motionState = motionState.copy(
                                headingRad = orientation[0],
                                pitchDeg = orientation[1] * 180f / PI.toFloat(),
                                rollDeg = orientation[2] * 180f / PI.toFloat(),
                                magFluxDeltaUt = deltaUt,
                                hasMagnetometer = true
                            )
                        } else {
                            motionState = motionState.copy(
                                magFluxDeltaUt = deltaUt,
                                hasMagnetometer = true
                            )
                        }
                    }

                    Sensor.TYPE_PROXIMITY -> {
                        val dist = event.values[0]
                        motionState = motionState.copy(
                            nearSurface = dist < proxMaxRange && dist < 5.0f
                        )
                    }
                }
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }

        rawAccel?.let { sensorManager?.registerListener(listener, it, SensorManager.SENSOR_DELAY_GAME) }
        magnetometer?.let { sensorManager?.registerListener(listener, it, SensorManager.SENSOR_DELAY_GAME) }
        proximity?.let { sensorManager?.registerListener(listener, it, SensorManager.SENSOR_DELAY_UI) }
        gyroscope?.let { sensorManager?.registerListener(listener, it, SensorManager.SENSOR_DELAY_GAME) }
        stepDetector?.let { runCatching { sensorManager?.registerListener(listener, it, SensorManager.SENSOR_DELAY_NORMAL) } }
        sensorListener = listener
    }

    fun stopSensors() {
        sensorListener?.let { sensorManager?.unregisterListener(it) }
        sensorListener = null
    }

    @SuppressLint("MissingPermission")
    fun startLocationUpdates(hasLocationPermission: Boolean) {
        if (!hasLocationPermission) return

        if (nativeGpsListener == null) {
            try {
                locationManager?.getLastKnownLocation(LocationManager.GPS_PROVIDER)?.let { loc ->
                    updateUtmFromLocation(loc)
                }
                if (locationManager?.isProviderEnabled(LocationManager.GPS_PROVIDER) == true) {
                    val gpsListener = object : LocationListener {
                        override fun onLocationChanged(location: Location) {
                            updateUtmFromLocation(location)
                        }
                        @Deprecated("Deprecated in Android API 29")
                        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
                    }
                    locationManager.requestLocationUpdates(
                        LocationManager.GPS_PROVIDER,
                        1200L,
                        0.5f,
                        gpsListener,
                        Looper.getMainLooper()
                    )
                    nativeGpsListener = gpsListener
                }
            } catch (e: Throwable) {
                Log.w(TAG, "Native offline GPS unavailable", e)
            }
        }

        if (fusedCallback == null) {
            try {
                fusedLocationClient.lastLocation.addOnSuccessListener { loc ->
                    if (loc != null) updateUtmFromLocation(loc)
                }
                val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1500L)
                    .setMinUpdateIntervalMillis(800L)
                    .build()
                val cb = object : LocationCallback() {
                    override fun onLocationResult(result: LocationResult) {
                        result.lastLocation?.let { updateUtmFromLocation(it) }
                    }
                }
                fusedLocationClient.requestLocationUpdates(request, cb, Looper.getMainLooper())
                fusedCallback = cb
            } catch (e: Throwable) {
                Log.w(TAG, "Fused location fallback skipped", e)
            }
        }
    }

    private fun updateUtmFromLocation(loc: Location) {
        currentUtm = CoordinateMath.latLonToUtm(
            loc.latitude,
            loc.longitude,
            loc.altitude,
            loc.accuracy
        )
    }

    fun stopLocationUpdates() {
        nativeGpsListener?.let {
            try {
                locationManager?.removeUpdates(it)
            } catch (_: Throwable) {
            }
        }
        nativeGpsListener = null
        fusedCallback?.let { fusedLocationClient.removeLocationUpdates(it) }
        fusedCallback = null
    }

    @SuppressLint("MissingPermission")
    fun startAudioCapture(
        scope: CoroutineScope,
        sampleRateMode: SampleRateMode,
        onConfiguredSampleRate: (Int) -> Unit,
        onSamples: (FloatArray, Int) -> Unit,
        onError: (String) -> Unit
    ) {
        stopAudioCapture()
        val preferredInput = getPreferredExternalInputDevice()
        if (preferredInput == null) {
            isInternalMicRouted = true
            val msg = if (hasWiredOutputWithoutMic()) {
                "فیش ۳.۵mm وصل است اما تبلت ورودی میکروفون هندزفری را باز نکرد (هدفون شناسایی شد)! برد هندزفری باید مقاومت ~1kΩ–2.2kΩ + خازن داشته باشد — میکروفون داخلی قفل ماند 🔒"
            } else {
                "آنتن / کویل ۳.۵mm متصل نیست! سیستم برای جلوگیری از نویز الکی و قفل فاز روی میکروفون داخلی، اسکن را قفل کرد 🔒"
            }
            scope.launch(Dispatchers.Main) {
                onError(msg)
            }
            return
        }

        audioRingBuffer.clear()
        ringSignal.drainPermits()
        recordInitFailed = false
        lastReadErrorCode = 0
        consecutiveZeroReads = 0
        liveRawRms = 0f
        liveRawPeak = 0f
        audioCaptureRunning.set(true)

        val hardwareSupportedRates = preferredInput.sampleRates ?: IntArray(0)
        val candidateRates = buildCandidateSampleRates(sampleRateMode, hardwareSupportedRates)
        val nativeBurst = queryNativeFramesPerBurst()

        val pThread = Thread({
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            } catch (_: Throwable) {
                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                } catch (_: Throwable) {
                }
            }

            var record: AudioRecord? = null
            var chosenRate = 48000
            var chosenEncoding = AudioFormat.ENCODING_PCM_FLOAT
            var chosenSource = MediaRecorder.AudioSource.UNPROCESSED
            var minBufBytes = 2048

            val encodings = intArrayOf(
                AudioFormat.ENCODING_PCM_FLOAT,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val sources = intArrayOf(
                MediaRecorder.AudioSource.UNPROCESSED,
                MediaRecorder.AudioSource.CAMCORDER,
                MediaRecorder.AudioSource.MIC,
                MediaRecorder.AudioSource.VOICE_RECOGNITION
            )

            outer@ for (rate in candidateRates) {
                for (enc in encodings) {
                    val minBytes = AudioRecord.getMinBufferSize(
                        rate,
                        AudioFormat.CHANNEL_IN_MONO,
                        enc
                    )
                    if (minBytes <= 0) continue

                    val bps = if (enc == AudioFormat.ENCODING_PCM_FLOAT) 4 else 2
                    val alignedBurst = if (rate >= 176400) 256 else nativeBurst
                    val lowLatencyBytes = maxOf(
                        minBytes,
                        ((minBytes * 3) / 2),
                        alignedBurst * bps * 4
                    )

                    for (src in sources) {
                        try {
                            val candidate = AudioRecord.Builder()
                                .setAudioSource(src)
                                .setAudioFormat(
                                    AudioFormat.Builder()
                                        .setEncoding(enc)
                                        .setSampleRate(rate)
                                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                                        .build()
                                )
                                .setBufferSizeInBytes(lowLatencyBytes)
                                .build()

                            if (candidate.state == AudioRecord.STATE_INITIALIZED) {
                                record = candidate
                                chosenRate = candidate.sampleRate.takeIf { it > 0 } ?: rate
                                chosenEncoding = enc
                                chosenSource = src
                                minBufBytes = minBytes
                                break@outer
                            } else {
                                candidate.release()
                            }
                        } catch (_: Throwable) {
                        }
                    }
                }
            }

            if (record == null) {
                recordInitFailed = true
                audioCaptureRunning.set(false)
                ringSignal.release()
                scope.launch(Dispatchers.Main) {
                    onError("سخت‌افزار ورودی کویل پسیو توسط سیستم‌عامل مسدود است یا در دسترس نیست.")
                }
                return@Thread
            }

            activeAudioRecord = record
            activeAudioSourceId = chosenSource
            activeSampleRateHz = chosenRate
            activeEncodingId = chosenEncoding
            activeSessionId = record.audioSessionId
            var boundDeviceId: Int? = preferredInput.let {
                record.setPreferredDevice(it)
                it.id
            }

            val mainHandler = Handler(Looper.getMainLooper())
            val routingListener = AudioRouting.OnRoutingChangedListener {
                val hasExt = getPreferredExternalInputDevice() != null
                val rType = runCatching { record.routedDevice?.type }.getOrNull()
                isInternalMicRouted = !hasExt || rType == AudioDeviceInfo.TYPE_BUILTIN_MIC
            }
            val deviceCallback = object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                    val ext = getPreferredExternalInputDevice()
                    if (ext != null && ext.id != boundDeviceId) {
                        runCatching { record.setPreferredDevice(ext) }
                        boundDeviceId = ext.id
                    }
                    isInternalMicRouted = (ext == null)
                }

                override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                    val ext = getPreferredExternalInputDevice()
                    if (ext == null) {
                        boundDeviceId = null
                        runCatching { record.setPreferredDevice(null) }
                        isInternalMicRouted = true
                        audioCaptureRunning.set(false)
                        scope.launch(Dispatchers.Main) {
                            onError("فیش آنتن ۳.۵mm جدا شد — دریافت و قفل فاز فوراً متوقف گردید 🔒")
                        }
                    } else if (ext.id != boundDeviceId) {
                        runCatching { record.setPreferredDevice(ext) }
                        boundDeviceId = ext.id
                        isInternalMicRouted = false
                    }
                }
            }
            runCatching {
                record.addOnRoutingChangedListener(routingListener, mainHandler)
                audioManager?.registerAudioDeviceCallback(deviceCallback, mainHandler)
            }

            onConfiguredSampleRate(chosenRate)

            val bytesPerSample = if (chosenEncoding == AudioFormat.ENCODING_PCM_FLOAT) 4 else 2
            val chunkSamples = when {
                chosenRate >= 176400 -> 256
                chosenRate >= 88200 -> 256
                else -> (minBufBytes / bytesPerSample).coerceIn(128, 512)
            }
            val floatBuf = FloatArray(chunkSamples)
            val shortBuf = if (chosenEncoding == AudioFormat.ENCODING_PCM_16BIT) ShortArray(chunkSamples) else null
            var deviceCheckCounter = 0
            var initialRouteCheckCount = 0
            var blockedRouteStreak = 0

            try {
                ensureExternalHeadsetInputFocus()
                record.setPreferredDevice(preferredInput)
                boundDeviceId = preferredInput.id
                record.startRecording()
                val initRoutedType = runCatching { record.routedDevice?.type }.getOrNull()
                isInternalMicRouted = !isExternalCoilOrJackConnected() ||
                    initRoutedType == AudioDeviceInfo.TYPE_BUILTIN_MIC

                while (audioCaptureRunning.get() && !Thread.currentThread().isInterrupted) {
                    val read = if (chosenEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
                        record.read(floatBuf, 0, chunkSamples, AudioRecord.READ_BLOCKING)
                    } else {
                        val sBuf = shortBuf!!
                        val r = record.read(sBuf, 0, chunkSamples, AudioRecord.READ_BLOCKING)
                        if (r > 0) {
                            for (i in 0 until r) {
                                floatBuf[i] = sBuf[i] * (1f / 32768f)
                            }
                        }
                        r
                    }
                    if (read > 0) {
                        lastReadErrorCode = 0
                        initialRouteCheckCount++
                        val extNow = getPreferredExternalInputDevice()
                        val routedType = runCatching { record.routedDevice?.type }.getOrNull()
                        val isKnownExternalRoute = routedType == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                            routedType == AudioDeviceInfo.TYPE_LINE_ANALOG ||
                            routedType == AudioDeviceInfo.TYPE_AUX_LINE ||
                            routedType == AudioDeviceInfo.TYPE_USB_HEADSET ||
                            routedType == AudioDeviceInfo.TYPE_USB_DEVICE
                        val routeUnverified = (routedType == null && initialRouteCheckCount > 5) ||
                            (routedType != null && !isKnownExternalRoute)

                        if (extNow == null || routedType == AudioDeviceInfo.TYPE_BUILTIN_MIC || routeUnverified) {
                            // 🔒 STRICT INTERNAL MIC LOCK:
                            // Zero every sample before DSP and abort capture if HAL fell back to built-in mic!
                            floatBuf.fill(0f, 0, read)
                            isInternalMicRouted = true
                            liveRawRms = 0f
                            liveRawPeak = 0f
                            consecutiveZeroReads = 0
                            blockedRouteStreak++
                            if (blockedRouteStreak >= 5 && audioCaptureRunning.compareAndSet(true, false)) {
                                scope.launch(Dispatchers.Main) {
                                    onError("مسیر ورودی اکسترنال ۳.۵mm قفل یا به میکروفون داخلی برگشت — اسکن متوقف شد 🔒")
                                }
                                break
                            }
                        } else if (routedType == null) {
                            // Wait up to 5 initial chunks for HAL routedDevice settlement without feeding DSP
                            floatBuf.fill(0f, 0, read)
                            isInternalMicRouted = true
                            liveRawRms = 0f
                            liveRawPeak = 0f
                            extNow.let { runCatching { record.setPreferredDevice(it) } }
                        } else {
                            // Confirmed external 3.5mm wired headset / USB audio route!
                            blockedRouteStreak = 0
                            isInternalMicRouted = false
                            var sumSq = 0f
                            var maxAbs = 0f
                            for (i in 0 until read) {
                                val v = floatBuf[i]
                                sumSq += v * v
                                val av = abs(v)
                                if (av > maxAbs) maxAbs = av
                            }
                            val chunkRms = sqrt(sumSq / read)
                            liveRawRms = 0.65f * liveRawRms + 0.35f * chunkRms
                            liveRawPeak = maxAbs
                            if (maxAbs == 0f) {
                                consecutiveZeroReads++
                            } else {
                                consecutiveZeroReads = 0
                            }
                        }

                        audioRingBuffer.write(floatBuf, 0, read)
                        if (ringSignal.availablePermits() == 0) {
                            ringSignal.release()
                        }
                        deviceCheckCounter++
                        if (deviceCheckCounter >= 40) {
                            deviceCheckCounter = 0
                            if (extNow != null && (extNow.id != boundDeviceId || routedType == AudioDeviceInfo.TYPE_BUILTIN_MIC)) {
                                runCatching { record.setPreferredDevice(extNow) }
                                boundDeviceId = extNow.id
                            }
                        }
                    } else if (read < 0) {
                        lastReadErrorCode = read
                        Thread.sleep(4L)
                    }
                }
            } catch (e: Throwable) {
                if (audioCaptureRunning.get()) {
                    Log.e(TAG, "AudioRecord 192kHz RT producer error", e)
                    scope.launch(Dispatchers.Main) {
                        onError(e.localizedMessage ?: "خطا در دریافت سیگنال پسیو")
                    }
                }
            } finally {
                audioCaptureRunning.set(false)
                activeAudioRecord = null
                isInternalMicRouted = false
                abandonExternalAudioFocus()
                runCatching {
                    record.removeOnRoutingChangedListener(routingListener)
                    audioManager?.unregisterAudioDeviceCallback(deviceCallback)
                }
                ringSignal.release()
                try {
                    record.stop()
                } catch (_: Throwable) {
                }
                record.release()
                floatBuf.fill(0f)
                shortBuf?.fill(0)
            }
        }, "PassiveAudio192kRT").apply {
            priority = Thread.MAX_PRIORITY
            isDaemon = true
        }

        val cThread = Thread({
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            } catch (_: Throwable) {
            }
            val drainBuf = FloatArray(512)
            val maxLagSamples = 4096
            while (audioCaptureRunning.get() && !Thread.currentThread().isInterrupted) {
                try {
                    ringSignal.tryAcquire(25L, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    break
                }
                if (!audioCaptureRunning.get()) break

                audioRingBuffer.skipStaleIfLagging(maxLagSamples)
                while (audioCaptureRunning.get()) {
                    val readCount = audioRingBuffer.read(drainBuf, drainBuf.size)
                    if (readCount <= 0) break
                    onSamples(drainBuf, readCount)
                }
            }
            drainBuf.fill(0f)
        }, "PassiveStftConsumer").apply {
            priority = Thread.NORM_PRIORITY + 2
            isDaemon = true
        }

        producerThread = pThread
        consumerThread = cThread
        cThread.start()
        pThread.start()
    }

    fun stopAudioCapture() {
        audioCaptureRunning.set(false)
        ringSignal.release()
        try {
            activeAudioRecord?.stop()
        } catch (_: Throwable) {
        }
        abandonExternalAudioFocus()
        val p = producerThread
        val c = consumerThread
        producerThread = null
        consumerThread = null
        try {
            p?.join(250L)
        } catch (_: Throwable) {
        }
        try {
            c?.join(150L)
        } catch (_: Throwable) {
        }
        p?.interrupt()
        c?.interrupt()
        audioRingBuffer.clear()
        isInternalMicRouted = false
        activeAudioSourceId = -1
        activeSessionId = -1
        liveRawRms = 0f
        liveRawPeak = 0f
        consecutiveZeroReads = 0
    }

    fun triggerAlarmFeedback(
        anomalyCategory: AnomalyCategory,
        targetClass: TargetClass,
        mahalDistance: Float,
        isRadiusOnly: Boolean,
        audioEnabled: Boolean,
        vibrationEnabled: Boolean = false
    ) {
        val now = System.currentTimeMillis()
        val cooldown = if (isRadiusOnly) 450L else 260L
        if (now - lastBeepTimeMs < cooldown) return
        lastBeepTimeMs = now

        if (vibrationEnabled) {
            vibrateOneShot(if (isRadiusOnly) 30L else 60L)
        }

        if (!audioEnabled) return

        val baseFreq = when (anomalyCategory) {
            AnomalyCategory.CONDUCTIVE -> when (targetClass) {
                TargetClass.SILVER -> 1480f
                TargetClass.GOLD -> 1340f
                TargetClass.COPPER -> 1180f
                else -> 1040f
            }
            AnomalyCategory.FERROUS -> 340f
            AnomalyCategory.VOID_DIELECTRIC -> if (targetClass == TargetClass.SAROOJ) 460f else 240f
            AnomalyCategory.BASELINE -> if (isRadiusOnly) 740f else return
        }
        val pitchShift = if (isRadiusOnly) 0.88 else 1.0
        val freq = ((baseFreq + (mahalDistance * 18f).coerceAtMost(280f)) * pitchShift)
        val duration = if (isRadiusOnly) 55 else 95

        if (isPlayingTone.compareAndSet(false, true)) {
            alarmAudioExecutor.execute {
                try {
                    playShortTone(freq, duration)
                } finally {
                    isPlayingTone.set(false)
                }
            }
        }
    }

    fun triggerCalibrateStartFeedback(audioEnabled: Boolean, vibrationEnabled: Boolean = false) {
        if (vibrationEnabled) vibrateOneShot(40L)
        if (!audioEnabled) return
        if (isPlayingTone.compareAndSet(false, true)) {
            alarmAudioExecutor.execute {
                try {
                    playShortTone(540.0, 65)
                } catch (_: Throwable) {
                } finally {
                    isPlayingTone.set(false)
                }
            }
        }
    }

    fun triggerCalibrateCompleteFeedback(audioEnabled: Boolean, vibrationEnabled: Boolean = false) {
        if (vibrationEnabled) vibrateOneShot(70L)
        if (!audioEnabled) return
        if (isPlayingTone.compareAndSet(false, true)) {
            alarmAudioExecutor.execute {
                try {
                    playShortTone(784.0, 55)
                    Thread.sleep(35L)
                    playShortTone(1175.0, 85)
                } catch (_: Throwable) {
                } finally {
                    isPlayingTone.set(false)
                }
            }
        }
    }

    fun triggerPinpointPoleLockFeedback(audioEnabled: Boolean, vibrationEnabled: Boolean = false) {
        if (vibrationEnabled) vibrateOneShot(35L)
        if (!audioEnabled) return
        if (isPlayingTone.compareAndSet(false, true)) {
            alarmAudioExecutor.execute {
                try {
                    playShortTone(980.0, 55)
                } catch (_: Throwable) {
                } finally {
                    isPlayingTone.set(false)
                }
            }
        }
    }

    fun triggerPinpointDwellToneFeedback(score: Float, effectiveThreshold: Float, audioEnabled: Boolean) {
        if (!audioEnabled) return
        val ratio = (score / effectiveThreshold.coerceAtLeast(1f)).coerceIn(0.5f, 3.5f)
        val freq = (420.0 + (ratio * 380.0)).coerceIn(400.0, 1800.0)
        if (isPlayingTone.compareAndSet(false, true)) {
            alarmAudioExecutor.execute {
                try {
                    playShortTone(freq, 40)
                } catch (_: Throwable) {
                } finally {
                    isPlayingTone.set(false)
                }
            }
        }
    }

    fun triggerPinpointCompleteFeedback(audioEnabled: Boolean, vibrationEnabled: Boolean = false) {
        if (vibrationEnabled) vibrateOneShot(85L)
        if (!audioEnabled) return
        if (isPlayingTone.compareAndSet(false, true)) {
            alarmAudioExecutor.execute {
                try {
                    playShortTone(880.0, 60)
                    Thread.sleep(30L)
                    playShortTone(1175.0, 60)
                    Thread.sleep(30L)
                    playShortTone(1568.0, 100)
                } catch (_: Throwable) {
                } finally {
                    isPlayingTone.set(false)
                }
            }
        }
    }

    private fun vibrateOneShot(ms: Long) {
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            vibrator?.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (_: Throwable) {
        }
    }

    /**
     * Forces AudioTrack strictly to TYPE_BUILTIN_SPEAKER using USAGE_ALARM + FLAG_AUDIBILITY_ENFORCED
     * (keeping AudioManager in MODE_NORMAL so 192kHz UNPROCESSED capture stays wideband).
     * Never plays audio out over the 3.5mm TRRS coil plug, preventing coil-cable feedback loops.
     */
    private fun playShortTone(freqHz: Double, durationMs: Int) {
        val builtInSpeaker = getBuiltInSpeakerOutputDevice() ?: return
        val sr = 24000
        val count = (sr * durationMs) / 1000
        val pcm = ShortArray(count)
        for (i in 0 until count) {
            val env = sin(PI * i / count)
            pcm[i] = (sin(2.0 * PI * freqHz * i / sr) * env * 18500.0).toInt().toShort()
        }
        var track: AudioTrack? = null
        try {
            track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .setFlags(AudioAttributes.FLAG_AUDIBILITY_ENFORCED)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sr)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(pcm.size * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()

            track.setPreferredDevice(builtInSpeaker)
            // Keep AudioManager mode untouched (MODE_NORMAL) so 192kHz UNPROCESSED capture never drops to 16kHz comms
            if (audioManager?.mode == AudioManager.MODE_NORMAL) {
                track.write(pcm, 0, pcm.size)
                track.play()
                val actualOutType = track.routedDevice?.type
                if (actualOutType != null && actualOutType != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) {
                    // Safety veto: abort immediately if HAL tries routing beep down the 3.5mm coil plug
                    track.stop()
                    return
                }
                Thread.sleep(durationMs.toLong() + 14L)
            }
        } catch (_: Throwable) {
        } finally {
            try {
                track?.stop()
                track?.release()
            } catch (_: Throwable) {
            }
        }
    }

    fun release() {
        stopAudioCapture()
        stopSensors()
        stopLocationUpdates()
        alarmAudioExecutor.shutdownNow()
    }

    companion object {
        private const val TAG = "PassiveHardware"

        fun buildCandidateSampleRates(
            mode: SampleRateMode,
            deviceHardwareRates: IntArray
        ): IntArray {
            val full192kOrder = intArrayOf(192000, 96000, 48000, 44100)
            val base48k = intArrayOf(48000, 44100)
            return when (mode) {
                SampleRateMode.HIGH_RATE_192K -> full192kOrder
                SampleRateMode.AUTO_HARDWARE -> {
                    if (deviceHardwareRates.isEmpty()) {
                        full192kOrder
                    } else {
                        val supported = listOf(192000, 96000, 48000, 44100).filter { rate ->
                            deviceHardwareRates.any { it == rate }
                        }
                        if (supported.isNotEmpty()) supported.toIntArray() else full192kOrder
                    }
                }
                SampleRateMode.NATIVE_48K -> base48k
            }
        }
    }
}
