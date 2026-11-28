package com.example.passive.dsp

import com.example.passive.model.CalibrationState
import com.example.passive.model.PassiveSettings
import com.example.passive.model.ScanMetrics
import kotlin.math.abs

/**
 * Coordinates the single-click calibration state machine and real-time sensor-variance Auto-Optimize loop.
 * Used directly by PassiveViewModel and unit-testable without Android dependencies.
 */
class AutoOptimizeController {
    var calibrationState: CalibrationState = CalibrationState.Idle
        private set

    var emaSensorVariance: Float = 0f
        private set

    var emaMotionVariance: Float = 0f
        private set

    private var lastAppliedVariance = -1f
    private var lastAppliedMotion = -1f
    private var lastAdaptMs = 0L

    fun beginSingleClickCalibration(targetFrames: Int): CalibrationState {
        emaSensorVariance = 0f
        emaMotionVariance = 0f
        lastAppliedVariance = -1f
        lastAppliedMotion = -1f
        calibrationState = CalibrationState.SamplingVariance(
            progressFrames = 0,
            targetFrames = targetFrames,
            liveSensorVariance = 0f,
            liveMotionVariance = 0f
        )
        return calibrationState
    }

    fun onCalibrationSample(
        metrics: ScanMetrics,
        motionLevel: Float,
        currentSettings: PassiveSettings,
        nowMs: Long = System.currentTimeMillis()
    ): Pair<CalibrationState, PassiveSettings?> {
        emaSensorVariance = if (emaSensorVariance == 0f) {
            metrics.sensorVariance
        } else {
            0.85f * emaSensorVariance + 0.15f * metrics.sensorVariance
        }
        emaMotionVariance = if (emaMotionVariance == 0f) {
            motionLevel
        } else {
            0.85f * emaMotionVariance + 0.15f * motionLevel
        }

        if (!metrics.isCalibrated) {
            calibrationState = CalibrationState.SamplingVariance(
                progressFrames = metrics.calibProgress,
                targetFrames = metrics.calibTarget,
                liveSensorVariance = emaSensorVariance,
                liveMotionVariance = emaMotionVariance
            )
            return calibrationState to null
        }

        val optimized = PassiveRadarCore.computeAutoOptimizedFromVariance(
            current = currentSettings,
            sensorVariance = emaSensorVariance,
            motionVariance = emaMotionVariance,
            actualSampleRate = metrics.actualSampleRate.coerceAtLeast(16000).toFloat(),
            indoorHum = metrics.indoorMainsNoise
        )
        lastAppliedVariance = emaSensorVariance
        lastAppliedMotion = emaMotionVariance
        lastAdaptMs = nowMs

        calibrationState = CalibrationState.Locked(
            measuredVariance = emaSensorVariance,
            adaptedNoiseGate = optimized.cutoffNoiseGate,
            adaptedMahalCutoff = optimized.baseMahalCutoff,
            adaptedSalinityStrength = optimized.salinityRejectionStrength,
            soilStabilityLabel = classifyStabilityLabel(emaSensorVariance, emaMotionVariance)
        )
        return calibrationState to optimized
    }

    /**
     * Dynamically adapts noise threshold & ground balancing filters during active scanning
     * whenever sensor/motion variance shifts meaningfully while Auto-Optimize is enabled.
     */
    fun onLiveScanFrame(
        metrics: ScanMetrics,
        motionLevel: Float,
        currentSettings: PassiveSettings,
        nowMs: Long = System.currentTimeMillis()
    ): PassiveSettings? {
        if (!currentSettings.autoSmartFiltersAndBalance || !metrics.isCalibrated) {
            return null
        }
        if (metrics.alarmActive || metrics.radiusDetected) {
            return null
        }

        emaSensorVariance = if (emaSensorVariance == 0f) {
            metrics.sensorVariance
        } else {
            0.92f * emaSensorVariance + 0.08f * metrics.sensorVariance
        }
        emaMotionVariance = 0.90f * emaMotionVariance + 0.10f * motionLevel

        val varianceShifted = lastAppliedVariance < 0f ||
            abs(emaSensorVariance - lastAppliedVariance) >= 0.025f ||
            abs(emaMotionVariance - lastAppliedMotion) >= 0.25f

        if (!varianceShifted || (nowMs - lastAdaptMs) < 550L) {
            return null
        }

        val adapted = PassiveRadarCore.computeAutoOptimizedFromVariance(
            current = currentSettings,
            sensorVariance = emaSensorVariance,
            motionVariance = emaMotionVariance,
            actualSampleRate = metrics.actualSampleRate.coerceAtLeast(16000).toFloat(),
            indoorHum = metrics.indoorMainsNoise
        )
        lastAppliedVariance = emaSensorVariance
        lastAppliedMotion = emaMotionVariance
        lastAdaptMs = nowMs

        if (calibrationState is CalibrationState.Locked) {
            calibrationState = CalibrationState.Locked(
                measuredVariance = emaSensorVariance,
                adaptedNoiseGate = adapted.cutoffNoiseGate,
                adaptedMahalCutoff = adapted.baseMahalCutoff,
                adaptedSalinityStrength = adapted.salinityRejectionStrength,
                soilStabilityLabel = classifyStabilityLabel(emaSensorVariance, emaMotionVariance)
            )
        }
        return adapted
    }

    fun buildOptimizingSnapshot(currentSettings: PassiveSettings): CalibrationState.OptimizingFilters {
        val state = CalibrationState.OptimizingFilters(
            measuredVariance = emaSensorVariance,
            adaptedNoiseGate = currentSettings.cutoffNoiseGate,
            adaptedMahalCutoff = currentSettings.baseMahalCutoff,
            adaptedSalinityStrength = currentSettings.salinityRejectionStrength
        )
        calibrationState = state
        return state
    }

    fun onCalibrationError(reason: String): CalibrationState {
        calibrationState = CalibrationState.Error(reason)
        return calibrationState
    }

    fun resetToIdle(): CalibrationState {
        calibrationState = CalibrationState.Idle
        return calibrationState
    }

    companion object {
        fun classifyStabilityLabel(sensorVariance: Float, motionVariance: Float): String {
            return when {
                sensorVariance < 0.08f && motionVariance < 0.6f -> "خاک پایدار و تمیز ✓"
                sensorVariance < 0.22f -> "خاک نیمه‌معدنی (متعادل) ✓"
                else -> "خاک پرنویز/مرطوب — محافظت بالا ✓"
            }
        }
    }
}
