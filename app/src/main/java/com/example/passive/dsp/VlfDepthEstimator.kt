package com.example.passive.dsp

import com.example.passive.model.AnomalyCategory
import com.example.passive.model.SoilType
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow

data class DepthEstimateResult(
    val depthCm: Float,
    val signalExcessDb: Float
)

/**
 * Real-Time VLF Signal-Strength-to-Distance Depth Estimator:
 * Inverts near-field inductive magnetic-dipole attenuation S(d) ~ S_ref / ((d + d0) / (d_ref + d0))^alpha
 * using live RMS coil signal-to-baseline ratio, Mahalanobis spectral excess, VLF skin-depth tilt,
 * calibrated soil attenuation, barometric elevation compensation, and EMA temporal smoothing.
 */
class VlfDepthEstimator {
    private var emaDepthCm = 0f
    private var hasSample = false

    fun reset() {
        emaDepthCm = 0f
        hasSample = false
    }

    fun estimate(
        liveRms: Float,
        baselineRms: Float,
        mahalScore: Float,
        effectiveThreshold: Float,
        feat5: FloatArray,
        category: AnomalyCategory,
        soilType: SoilType,
        relElevationCm: Float,
        isAnomalyActive: Boolean
    ): DepthEstimateResult {
        if (!isAnomalyActive || category == AnomalyCategory.BASELINE) {
            reset()
            return DepthEstimateResult(depthCm = 0f, signalExcessDb = 0f)
        }

        val safeBase = baselineRms.coerceAtLeast(1e-5f)
        val ampRatio = (liveRms / safeBase).coerceAtLeast(1f)
        val ampExcess = (ampRatio - 1f).coerceAtLeast(0f)
        val rmsDb = (20.0 * log10(ampRatio.toDouble())).toFloat().coerceIn(0f, 60f)

        val specRatio = (mahalScore / effectiveThreshold.coerceAtLeast(1f)).coerceAtLeast(0.45f)
        val specDb = (20.0 * log10((1.0 + specRatio.toDouble()))).toFloat().coerceIn(0f, 45f)
        val signalExcessDb = max(rmsDb, specDb).coerceIn(0f, 60f)

        // Normalized excess field strength fusing broadband RMS excess and narrowband STFT anomaly excess
        val effectiveStrength = (0.62f * ampExcess + 0.38f * (specRatio * 1.45f)).coerceIn(0.08f, 60f)

        // VLF skin-depth tilt: deeper targets attenuate high-frequency VLF bands faster than low-frequency bands
        val lowBand = if (feat5.size >= 2) (feat5[0] + feat5[1]) * 0.5f else -7.5f
        val highBand = if (feat5.size >= 4) (feat5[2] + feat5[3]) * 0.5f else -7.5f
        val skinTiltFactor = (1f + (lowBand - highBand) * 0.08f).coerceIn(0.82f, 1.38f)

        // Category-specific magnetic-dipole path-loss exponent (alpha) & reference constants (cm)
        val (dRef, d0, sRef, alpha) = when (category) {
            AnomalyCategory.VOID_DIELECTRIC -> Quad(135f, 20f, 1.30f, 2.05f)
            AnomalyCategory.FERROUS -> Quad(52f, 12f, 1.70f, 2.75f)
            AnomalyCategory.CONDUCTIVE -> Quad(46f, 10f, 1.60f, 2.55f)
            AnomalyCategory.BASELINE -> Quad(0f, 0f, 1f, 1f)
        }

        val rawDistanceCm = ((dRef + d0) * (sRef / effectiveStrength).pow(1f / alpha) - d0)
            .coerceAtLeast(10f)

        val baroAdj = if (abs(relElevationCm) > 2f) relElevationCm * 0.20f else 0f
        val instantDepthCm = (rawDistanceCm * skinTiltFactor * soilType.depthAttenuationFactor + baroAdj)
            .coerceIn(10f, 450f)

        emaDepthCm = if (!hasSample) {
            instantDepthCm
        } else {
            0.70f * emaDepthCm + 0.30f * instantDepthCm
        }
        hasSample = true

        return DepthEstimateResult(
            depthCm = emaDepthCm,
            signalExcessDb = signalExcessDb
        )
    }

    private data class Quad(val dRef: Float, val d0: Float, val sRef: Float, val alpha: Float)
}
