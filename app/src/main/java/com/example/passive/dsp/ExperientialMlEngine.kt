package com.example.passive.dsp

import com.example.passive.ml.ExperientialBrainSnapshot
import com.example.passive.model.AnomalyCategory
import com.example.passive.model.TargetClass
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

data class MlInferenceResult(
    val score: Float,
    val anomalyCategory: AnomalyCategory,
    val targetClass: TargetClass,
    val subHint: String,
    val phaseShiftDeg: Float,
    val confidence: Float,
    val motionFrozen: Boolean,
    val areaJumpSuppressed: Boolean,
    val acousticRejected: Boolean
)

/**
 * Lightweight On-Device Self-Experiential Offline ML Engine (Zero Matrix Inversion, <0.2ms/hop):
 * - Strictly runs POST-STFT on [band0_lowVLF, band1_midLow, band2_eddyHigh, band3_skinDepth, phaseQuadrature].
 * - Loads/exports compact learned weights across sessions (jack passband, motion weights, confirmed prototypes).
 * - Separates ground readings into 4 honest geophysical states:
 *   1) CONDUCTIVE (Non-Ferrous Eddy + Phase Lead)
 *   2) FERROUS (Ferromagnetic Low-Band Load + Phase Lag)
 *   3) VOID_DIELECTRIC (Broadband Attenuation / Dielectric Contrast)
 *   4) BASELINE (Calibrated Natural Soil Equilibrium)
 * - Enforces IMU Jerk Anti-Shake Veto, Anti-Area-Jump Continuity Guard, and Anti-Chirp/Voice Rejector.
 */
class ExperientialMlEngine {

    // Online Welford mean & diagonal std for 5 post-STFT features
    private val meanFeat = FloatArray(5)
    private val m2Feat = FloatArray(5)
    private val diagStd = FloatArray(5) { 0.34f }
    private var sampleCount = 0

    // Self-experiential learned SM-X115 jack equalization, hand-motion bias, & salinity drift
    private val passbandWeights = FloatArray(4) { 1.0f }
    private val motionNoiseBias = FloatArray(5)
    private val salinityIonicBaseline = FloatArray(4)
    private var salinityInit = false
    private val emaMotionFeat = FloatArray(5)
    var learnedJackCutoffHz: Float = 82000f
        private set

    // Learned field-confirmed class prototypes from Cross+Plus (+ ×) verifications
    private val conductiveProto = FloatArray(5)
    private val ferrousProto = FloatArray(5)
    private val voidProto = FloatArray(5)
    private var conductiveCount = 0
    private var ferrousCount = 0
    private var voidCount = 0
    private val lastActiveFeat = FloatArray(5)

    // Continuity & previous-frame tracking
    private val prevFeat = FloatArray(5)
    private var hasPrev = false

    // Jerk veto & area-jump suppression timers
    private var shakeCooldownFrames = 0
    private var areaJumpCooldownFrames = 0
    private var consecutiveHits = 0
    private var lastHitCatId = 0
    private var leakyScore = 0f

    var learnedCleanFrames: Int = 0
        private set
    var learnedMotionRejects: Int = 0
        private set
    var learnedAreaReanchors: Int = 0
        private set
    var confirmedPinpoints: Int = 0
        private set
    var cumulativeCalibSamples: Int = 0
        private set
    var calibrationSessionsCount: Int = 0
        private set
    private var hasLearnedPassband: Boolean = false

    val experienceScore: Int
        get() = (cumulativeCalibSamples / 8) +
            (calibrationSessionsCount * 3) +
            (learnedCleanFrames / 40) +
            learnedMotionRejects +
            (confirmedPinpoints * 5)

    fun reset(keepExperienceWeights: Boolean = false) {
        meanFeat.fill(0f)
        m2Feat.fill(0f)
        diagStd.fill(0.34f)
        sampleCount = 0
        salinityIonicBaseline.fill(0f)
        salinityInit = false
        prevFeat.fill(0f)
        hasPrev = false
        shakeCooldownFrames = 0
        areaJumpCooldownFrames = 0
        consecutiveHits = 0
        lastHitCatId = 0
        leakyScore = 0f
        if (!keepExperienceWeights) {
            passbandWeights.fill(1.0f)
            motionNoiseBias.fill(0f)
            emaMotionFeat.fill(0f)
            conductiveProto.fill(0f)
            ferrousProto.fill(0f)
            voidProto.fill(0f)
            conductiveCount = 0
            ferrousCount = 0
            voidCount = 0
            learnedCleanFrames = 0
            learnedMotionRejects = 0
            learnedAreaReanchors = 0
            confirmedPinpoints = 0
            cumulativeCalibSamples = 0
            calibrationSessionsCount = 0
            hasLearnedPassband = false
            learnedJackCutoffHz = 82000f
        }
    }

    /**
     * Resets only the local ground-mean Welford state for a fresh scan session
     * while keeping 100% of learned passband weights, motion bias, and prototypes.
     */
    fun resetSessionBaselineKeepExperience() {
        meanFeat.fill(0f)
        m2Feat.fill(0f)
        diagStd.fill(0.34f)
        sampleCount = 0
        salinityIonicBaseline.fill(0f)
        salinityInit = false
        prevFeat.fill(0f)
        hasPrev = false
        shakeCooldownFrames = 0
        areaJumpCooldownFrames = 0
        consecutiveHits = 0
        lastHitCatId = 0
        leakyScore = 0f
    }

    fun updateJackPassbandProfile(cutoffHz: Float, bandWeights: FloatArray) {
        val clCutoff = cutoffHz.coerceIn(14000f, 92000f)
        if (!hasLearnedPassband && calibrationSessionsCount == 0) {
            learnedJackCutoffHz = clCutoff
            for (i in 0 until min(4, bandWeights.size)) {
                passbandWeights[i] = bandWeights[i].coerceIn(0.65f, 1.45f)
            }
            hasLearnedPassband = true
        } else {
            val alpha = 1f / min(8, max(2, calibrationSessionsCount + 1))
            learnedJackCutoffHz = (learnedJackCutoffHz * (1f - alpha) + clCutoff * alpha).coerceIn(14000f, 92000f)
            for (i in 0 until min(4, bandWeights.size)) {
                val targetW = bandWeights[i].coerceIn(0.65f, 1.45f)
                passbandWeights[i] = (passbandWeights[i] * (1f - alpha) + targetW * alpha).coerceIn(0.65f, 1.45f)
            }
        }
    }

    fun completeCalibrationSession() {
        calibrationSessionsCount++
        hasLearnedPassband = true
    }

    /**
     * Learns clean soil ground baseline + phase equilibrium during calibration.
     */
    fun observeCalibrationSample(feat5: FloatArray, motionLevel: Float) {
        sampleCount++
        cumulativeCalibSamples++
        val n = sampleCount.toFloat()
        for (i in 0 until 5) {
            val wFeat = if (i < 4) feat5[i] * passbandWeights[i] else feat5[i]
            val x = wFeat - motionNoiseBias[i] * (motionLevel.coerceIn(0f, 1.5f) * 0.35f)
            val d1 = x - meanFeat[i]
            meanFeat[i] += d1 / n
            val d2 = x - meanFeat[i]
            m2Feat[i] += d1 * d2
            val variance = if (sampleCount > 2) (m2Feat[i] / (sampleCount - 1)) else 0.11f
            diagStd[i] = sqrt(max(0.08f, variance))
        }
        for (i in 0 until 4) {
            salinityIonicBaseline[i] = meanFeat[i]
        }
        salinityInit = true
        System.arraycopy(feat5, 0, prevFeat, 0, 5)
        hasPrev = true
    }

    /**
     * Reinforces the ML prototype library when a target is genuinely confirmed across multiple axes (+ ×).
     */
    fun reinforceConfirmedTarget(category: AnomalyCategory, featOverride: FloatArray? = null) {
        if (category == AnomalyCategory.BASELINE) return
        val src = featOverride ?: lastActiveFeat
        val delta = FloatArray(5) { i -> src[i] - meanFeat[i] }
        confirmedPinpoints++
        when (category) {
            AnomalyCategory.CONDUCTIVE -> {
                conductiveCount++
                val a = 1f / conductiveCount.coerceAtMost(12)
                for (i in 0 until 5) conductiveProto[i] = conductiveProto[i] * (1f - a) + delta[i] * a
            }
            AnomalyCategory.FERROUS -> {
                ferrousCount++
                val a = 1f / ferrousCount.coerceAtMost(12)
                for (i in 0 until 5) ferrousProto[i] = ferrousProto[i] * (1f - a) + delta[i] * a
            }
            AnomalyCategory.VOID_DIELECTRIC -> {
                voidCount++
                val a = 1f / voidCount.coerceAtMost(12)
                for (i in 0 until 5) voidProto[i] = voidProto[i] * (1f - a) + delta[i] * a
            }
            AnomalyCategory.BASELINE -> {}
        }
    }

    fun exportSnapshot(soilBaselinePreview: FloatArray): ExperientialBrainSnapshot {
        return ExperientialBrainSnapshot(
            version = 2,
            updatedAtMs = System.currentTimeMillis(),
            sampleCount = sampleCount,
            cumulativeCalibSamples = cumulativeCalibSamples,
            calibrationSessionsCount = calibrationSessionsCount,
            learnedCleanFrames = learnedCleanFrames,
            learnedMotionRejects = learnedMotionRejects,
            learnedAreaReanchors = learnedAreaReanchors,
            confirmedPinpoints = confirmedPinpoints,
            jackCutoffHz = learnedJackCutoffHz,
            meanFeat = meanFeat.copyOf(),
            diagStd = diagStd.copyOf(),
            passbandWeights = passbandWeights.copyOf(),
            motionNoiseBias = motionNoiseBias.copyOf(),
            salinityIonicBaseline = salinityIonicBaseline.copyOf(),
            conductivePrototype = conductiveProto.copyOf(),
            ferrousPrototype = ferrousProto.copyOf(),
            voidPrototype = voidProto.copyOf(),
            conductiveCount = conductiveCount,
            ferrousCount = ferrousCount,
            voidCount = voidCount,
            soilBaselinePreview = soilBaselinePreview.copyOf()
        )
    }

    fun importSnapshot(snapshot: ExperientialBrainSnapshot) {
        sampleCount = snapshot.sampleCount.coerceAtLeast(0)
        cumulativeCalibSamples = max(sampleCount, snapshot.cumulativeCalibSamples.coerceAtLeast(0))
        calibrationSessionsCount = snapshot.calibrationSessionsCount.coerceAtLeast(if (sampleCount >= 4) 1 else 0)
        hasLearnedPassband = calibrationSessionsCount > 0 || sampleCount >= 4
        learnedCleanFrames = snapshot.learnedCleanFrames.coerceAtLeast(0)
        learnedMotionRejects = snapshot.learnedMotionRejects.coerceAtLeast(0)
        learnedAreaReanchors = snapshot.learnedAreaReanchors.coerceAtLeast(0)
        confirmedPinpoints = snapshot.confirmedPinpoints.coerceAtLeast(0)
        learnedJackCutoffHz = snapshot.jackCutoffHz.coerceIn(14000f, 92000f)
        System.arraycopy(snapshot.meanFeat, 0, meanFeat, 0, min(5, snapshot.meanFeat.size))
        System.arraycopy(snapshot.diagStd, 0, diagStd, 0, min(5, snapshot.diagStd.size))
        for (i in 0 until 5) diagStd[i] = diagStd[i].coerceIn(0.24f, 1.5f)
        System.arraycopy(snapshot.passbandWeights, 0, passbandWeights, 0, min(4, snapshot.passbandWeights.size))
        System.arraycopy(snapshot.motionNoiseBias, 0, motionNoiseBias, 0, min(5, snapshot.motionNoiseBias.size))
        System.arraycopy(snapshot.motionNoiseBias, 0, emaMotionFeat, 0, min(5, snapshot.motionNoiseBias.size))
        System.arraycopy(snapshot.salinityIonicBaseline, 0, salinityIonicBaseline, 0, min(4, snapshot.salinityIonicBaseline.size))
        System.arraycopy(snapshot.conductivePrototype, 0, conductiveProto, 0, min(5, snapshot.conductivePrototype.size))
        System.arraycopy(snapshot.ferrousPrototype, 0, ferrousProto, 0, min(5, snapshot.ferrousPrototype.size))
        System.arraycopy(snapshot.voidPrototype, 0, voidProto, 0, min(5, snapshot.voidPrototype.size))
        conductiveCount = snapshot.conductiveCount.coerceAtLeast(0)
        ferrousCount = snapshot.ferrousCount.coerceAtLeast(0)
        voidCount = snapshot.voidCount.coerceAtLeast(0)
        salinityInit = sampleCount > 4
    }

    /**
     * Runs instant Post-STFT inference with IMU anti-shake, moisture/salinity compensation,
     * acoustic chirp/voice rejection, and anti-area-jump guard.
     */
    fun inferAndLearn(
        rawFeat5: FloatArray,
        motionLevel: Float,
        jerkLevel: Float,
        headingRateDegPerSec: Float,
        salinityStrength: Float,
        effectiveThreshold: Float,
        acousticChirpRatio: Float,
        crestRatio: Float,
        bilingualUi: Boolean = true,
        phaseLockCoherence: Float = 0.78f
    ): MlInferenceResult {
        if (sampleCount < 4) {
            return MlInferenceResult(
                score = 0f,
                anomalyCategory = AnomalyCategory.BASELINE,
                targetClass = TargetClass.NATURAL_GROUND,
                subHint = "",
                phaseShiftDeg = 0f,
                confidence = 0f,
                motionFrozen = false,
                areaJumpSuppressed = false,
                acousticRejected = false
            )
        }

        // 1. IMU Accelerometer Jerk Anti-Shake Veto (eliminates false IRON when shaking tablet!)
        val violentShake = jerkLevel > 2.95f || motionLevel > 2.05f
        if (violentShake) {
            shakeCooldownFrames = 22 // ~290ms lock after physical shock impulse
            learnedMotionRejects++
            consecutiveHits = 0
            leakyScore *= 0.25f
            for (i in 0 until 5) {
                val wFeat = if (i < 4) rawFeat5[i] * passbandWeights[i] else rawFeat5[i]
                val delta = (wFeat - meanFeat[i]).coerceIn(-2.5f, 3.5f)
                emaMotionFeat[i] = 0.85f * emaMotionFeat[i] + 0.15f * delta
                motionNoiseBias[i] = emaMotionFeat[i].coerceIn(-1.2f, 2.2f)
            }
            return MlInferenceResult(
                score = 0f,
                anomalyCategory = AnomalyCategory.BASELINE,
                targetClass = TargetClass.NATURAL_GROUND,
                subHint = if (bilingualUi) "قفل ضدتکان شتاب‌سنج" else "Shake Frozen (IMU)",
                phaseShiftDeg = 0f,
                confidence = 0f,
                motionFrozen = true,
                areaJumpSuppressed = false,
                acousticRejected = false
            )
        }
        if (shakeCooldownFrames > 0) {
            shakeCooldownFrames--
            consecutiveHits = 0
            leakyScore *= 0.42f
            return MlInferenceResult(
                score = 0f,
                anomalyCategory = AnomalyCategory.BASELINE,
                targetClass = TargetClass.NATURAL_GROUND,
                subHint = if (bilingualUi) "تثبیت شتاب‌سنج..." else "Stabilizing...",
                phaseShiftDeg = 0f,
                confidence = 0f,
                motionFrozen = true,
                areaJumpSuppressed = false,
                acousticRejected = false
            )
        }

        // 2. Apply learned SM-X115 passband equalization & subtract learned hand-motion + salinity drift
        val corrected = FloatArray(5)
        val motionScale = (motionLevel.coerceIn(0f, 1.8f) * 0.36f)
        for (i in 0 until 5) {
            val wFeat = if (i < 4) rawFeat5[i] * passbandWeights[i] else rawFeat5[i]
            corrected[i] = wFeat - motionNoiseBias[i] * motionScale
        }
        if (salinityInit && salinityStrength > 0.05f) {
            for (k in 0 until 4) {
                val w = if (k <= 1) 1.0f else 0.35f
                val ionicDrift = (salinityIonicBaseline[k] - meanFeat[k]) * salinityStrength * w
                corrected[k] -= ionicDrift
            }
        }

        // 3. Anti-Oscilloscope: reject human voice / bird chirps ("چهچه") / narrow acoustic harmonics
        val isAcousticLeak = acousticChirpRatio > 3.5f ||
            (crestRatio > 8.6f && hasPrev && abs(corrected[0] - prevFeat[0]) > 1.65f)
        if (isAcousticLeak) {
            consecutiveHits = max(0, consecutiveHits - 1)
            leakyScore *= 0.55f
            System.arraycopy(corrected, 0, prevFeat, 0, 5)
            return MlInferenceResult(
                score = leakyScore * 0.30f,
                anomalyCategory = AnomalyCategory.BASELINE,
                targetClass = TargetClass.NATURAL_GROUND,
                subHint = if (bilingualUi) "رد صدای محیط / چهچه" else "Acoustic Rejected",
                phaseShiftDeg = 0f,
                confidence = 0f,
                motionFrozen = false,
                areaJumpSuppressed = false,
                acousticRejected = true
            )
        }

        // 4. Instant O(5) Normalized Post-STFT Spectral + Phase Distance
        var sumSq = 0f
        var rawJumpMag = 0f
        for (i in 0 until 5) {
            val weight = when (i) {
                0 -> 0.85f
                4 -> 1.25f // Phase coherence strongly discriminates conductive targets from clutter
                else -> 1.0f
            }
            val diff = (corrected[i] - meanFeat[i]) / diagStd[i].coerceAtLeast(0.28f)
            sumSq += (diff * diff) * weight
            if (hasPrev) {
                rawJumpMag += abs(corrected[i] - prevFeat[i])
            }
        }
        val instDist = sqrt(sumSq).coerceAtMost(24f)

        val d0 = corrected[0] - meanFeat[0]
        val d1 = corrected[1] - meanFeat[1]
        val d2 = corrected[2] - meanFeat[2]
        val d3 = corrected[3] - meanFeat[3]
        val phaseShift = corrected[4] - meanFeat[4]
        val phaseDeg = (phaseShift * 90f).coerceIn(-90f, 90f)

        // 5. No-Area-Jump Continuity Guard: prevents false beeps on sudden soil transitions or quick turns
        val widebandShift = (abs(d0) > 0.34f && abs(d1) > 0.34f && abs(d2) > 0.34f && abs(d3) > 0.34f) &&
            (abs(d0 - d3) < 0.18f) && abs(phaseShift) < 0.22f
        val fastTurn = headingRateDegPerSec > 85f
        val stepJump = rawJumpMag > 3.05f && instDist > effectiveThreshold && consecutiveHits == 0

        if (widebandShift || fastTurn || stepJump) {
            areaJumpCooldownFrames = if (widebandShift || fastTurn) 7 else 4
            learnedAreaReanchors++
            if (widebandShift || fastTurn) {
                val reanchorAlpha = if (widebandShift) 0.14f else 0.05f
                for (i in 0 until 5) {
                    meanFeat[i] = meanFeat[i] * (1f - reanchorAlpha) + corrected[i] * reanchorAlpha
                }
                if (salinityInit) {
                    for (k in 0 until 4) {
                        salinityIonicBaseline[k] = salinityIonicBaseline[k] * 0.90f + corrected[k] * 0.10f
                    }
                }
            }
            consecutiveHits = 0
            leakyScore *= 0.42f
            System.arraycopy(corrected, 0, prevFeat, 0, 5)
            hasPrev = true
            return MlInferenceResult(
                score = leakyScore * 0.42f,
                anomalyCategory = AnomalyCategory.BASELINE,
                targetClass = TargetClass.NATURAL_GROUND,
                subHint = if (bilingualUi) "مهار پرش ناحیه‌ای" else "Area-Jump Guard",
                phaseShiftDeg = phaseDeg,
                confidence = 0f,
                motionFrozen = false,
                areaJumpSuppressed = true,
                acousticRejected = false
            )
        }
        if (areaJumpCooldownFrames > 0) {
            areaJumpCooldownFrames--
            System.arraycopy(corrected, 0, prevFeat, 0, 5)
            return MlInferenceResult(
                score = instDist * 0.40f,
                anomalyCategory = AnomalyCategory.BASELINE,
                targetClass = TargetClass.NATURAL_GROUND,
                subHint = "",
                phaseShiftDeg = phaseDeg,
                confidence = 0f,
                motionFrozen = false,
                areaJumpSuppressed = true,
                acousticRejected = false
            )
        }

        System.arraycopy(corrected, 0, prevFeat, 0, 5)
        hasPrev = true

        val plv = phaseLockCoherence.coerceIn(0f, 1f)
        val lockedInstDist = if (plv < 0.28f && instDist < effectiveThreshold * 1.35f) {
            instDist * (0.72f + 0.28f * (plv / 0.28f))
        } else {
            instDist
        }

        // Instant Post-STFT Score & Honest 4-Category Physical Separation
        leakyScore = 0.58f * leakyScore + 0.42f * lockedInstDist
        val deltaNormSq = d0 * d0 + d1 * d1 + d2 * d2 + d3 * d3
        val candidateThreshold = effectiveThreshold * 0.72f

        if (lockedInstDist < candidateThreshold || deltaNormSq < 0.34f) {
            consecutiveHits = max(0, consecutiveHits - 1)
            if (lockedInstDist < candidateThreshold * 0.78f && motionLevel < 1.2f) {
                learnedCleanFrames++
                for (i in 0 until 5) {
                    meanFeat[i] = meanFeat[i] * 0.994f + corrected[i] * 0.006f
                }
                if (salinityInit) {
                    for (k in 0 until 4) {
                        salinityIonicBaseline[k] = salinityIonicBaseline[k] * 0.988f + corrected[k] * 0.012f
                    }
                }
            }
            // Also adapt hand-swing bias gently on verified clean ground during normal walking sweeps
            if (lockedInstDist < candidateThreshold * 0.75f && motionLevel in 0.30f..1.85f) {
                val swingNorm = (motionLevel * 0.36f).coerceAtLeast(0.18f)
                for (i in 0 until 5) {
                    val wFeat = if (i < 4) rawFeat5[i] * passbandWeights[i] else rawFeat5[i]
                    val swingDelta = ((wFeat - meanFeat[i]) / swingNorm).coerceIn(-1.2f, 2.0f)
                    emaMotionFeat[i] = 0.975f * emaMotionFeat[i] + 0.025f * swingDelta
                    motionNoiseBias[i] = emaMotionFeat[i].coerceIn(-1.2f, 2.2f)
                }
            }
            return MlInferenceResult(
                score = leakyScore,
                anomalyCategory = AnomalyCategory.BASELINE,
                targetClass = TargetClass.NATURAL_GROUND,
                subHint = "",
                phaseShiftDeg = phaseDeg,
                confidence = ((leakyScore / effectiveThreshold) * (0.55f + 0.45f * plv)).coerceIn(0f, 0.58f),
                motionFrozen = false,
                areaJumpSuppressed = false,
                acousticRejected = false
            )
        }

        System.arraycopy(corrected, 0, lastActiveFeat, 0, 5)

        val lowShift = (d0 + d1) * 0.5f
        val highShift = (d2 + d3) * 0.5f
        val avgAbs = (abs(d0) + abs(d1) + abs(d2) + abs(d3)) * 0.25f + 1e-4f
        val peakVal = max(max(abs(d0), abs(d1)), max(abs(d2), abs(d3)))
        val qSharpness = peakVal / avgAbs
        val spectralSlope = d3 - d0

        // Blend physical rules with learned +× field prototypes if trained!
        val curDelta = floatArrayOf(d0, d1, d2, d3, phaseShift)
        var protoVote: AnomalyCategory? = null
        if (conductiveCount > 0 || ferrousCount > 0 || voidCount > 0) {
            var bestCos = 0.72f
            if (conductiveCount > 0) {
                val sim = cosineSim(curDelta, conductiveProto)
                if (sim > bestCos) { bestCos = sim; protoVote = AnomalyCategory.CONDUCTIVE }
            }
            if (ferrousCount > 0) {
                val sim = cosineSim(curDelta, ferrousProto)
                if (sim > bestCos) { bestCos = sim; protoVote = AnomalyCategory.FERROUS }
            }
            if (voidCount > 0) {
                val sim = cosineSim(curDelta, voidProto)
                if (sim > bestCos) { protoVote = AnomalyCategory.VOID_DIELECTRIC }
            }
        }

        val ruleCategory = when {
            (lowShift < -0.22f && highShift < 0.12f) ||
                (d1 < -0.35f && d2 < -0.35f && d3 < 0.35f) ||
                (lowShift < -0.20f && d0 < -0.18f && d3 > d0 + 0.25f && d3 < 0.65f) ||
                (d0 < -0.20f && d2 > 0.14f && d3 < 0.55f && qSharpness < 1.48f) ->
                AnomalyCategory.VOID_DIELECTRIC
            lowShift > highShift + 0.16f && d0 > 0.18f && phaseShift <= 0.14f ->
                AnomalyCategory.FERROUS
            else -> AnomalyCategory.CONDUCTIVE
        }

        val category = protoVote ?: ruleCategory
        val compatClass: TargetClass
        val hint: String

        when (category) {
            AnomalyCategory.VOID_DIELECTRIC -> {
                val isSarooj = d3 > d0 + 0.24f || d2 > 0.12f
                compatClass = if (isSarooj) TargetClass.SAROOJ else TargetClass.VOID_CAVITY
                hint = when {
                    isSarooj -> if (bilingualUi) "ساختار عایق / احتمال ساروج" else "Dense Sarooj / Mortar"
                    else -> if (bilingualUi) "تضعیف پهن‌باند / حفره" else "Void / Chamber Attenuation"
                }
            }
            AnomalyCategory.FERROUS -> {
                compatClass = TargetClass.IRON
                hint = if (bilingualUi) "تاخیر فاز القایی · آهن / فرومغناطیس" else "Inductive Lag · Ferrous"
            }
            AnomalyCategory.CONDUCTIVE, AnomalyCategory.BASELINE -> {
                compatClass = when {
                    d3 > d2 * 1.10f && spectralSlope > 0.42f && qSharpness >= 1.44f -> TargetClass.SILVER
                    (d2 > d1 + 0.14f && d2 >= d3 * 0.86f && qSharpness >= 1.30f) ||
                        (phaseShift > 0.22f && d2 > 0.20f) -> TargetClass.GOLD
                    highShift > lowShift + 0.20f && d3 >= 0.28f && d2 >= 0.26f -> TargetClass.COPPER
                    d2 > d0 + 0.12f && d1 > 0.05f -> TargetClass.BRASS
                    else -> TargetClass.BRONZE
                }
                hint = when (compatClass) {
                    TargetClass.SILVER -> if (bilingualUi) "اثر پوستی بالا · طیف نقره/مس" else "High Skin-Effect · Ag/Cu"
                    TargetClass.GOLD -> if (bilingualUi) "تقدم فاز قوی · طیف طلا/مس" else "Strong Phase Lead · Au/Cu"
                    TargetClass.COPPER -> if (bilingualUi) "قله گردابی · طیف مس/برنز" else "Eddy Peak · Cu/Bronze"
                    else -> if (bilingualUi) "رسانای غیرآهنی میانی" else "Mid Conductive Alloy"
                }
            }
        }

        // Physical dispersion coupling: checks agreement between Post-STFT Phase, Spectral Slope & Q-Factor
        val dispersionMatch = when (category) {
            AnomalyCategory.CONDUCTIVE -> {
                val slopeScore = ((highShift - lowShift + 0.15f) / 0.65f).coerceIn(0f, 1f)
                val qScore = ((qSharpness - 1.05f) / 0.70f).coerceIn(0f, 1f)
                val phaseLeadBonus = if (phaseShift > 0.04f) 1.0f else 0.55f
                (0.45f * slopeScore + 0.30f * qScore + 0.25f * phaseLeadBonus).coerceIn(0f, 1f)
            }
            AnomalyCategory.FERROUS -> {
                val lowLoadScore = ((lowShift - highShift + 0.10f) / 0.60f).coerceIn(0f, 1f)
                val lagBonus = if (phaseShift <= 0.10f) 1.0f else 0.45f
                (0.60f * lowLoadScore + 0.40f * lagBonus).coerceIn(0f, 1f)
            }
            AnomalyCategory.VOID_DIELECTRIC -> {
                val voidDropScore = ((-lowShift) / 0.55f).coerceIn(0f, 1f)
                val broadScore = if (qSharpness < 1.65f) 1.0f else 0.55f
                (0.65f * voidDropScore + 0.35f * broadScore).coerceIn(0f, 1f)
            }
            AnomalyCategory.BASELINE -> 0f
        }

        if (category.id == lastHitCatId) {
            consecutiveHits = min(20, consecutiveHits + 1)
        } else {
            lastHitCatId = category.id
            consecutiveHits = 1
        }

        // Crisp confirmation when phase lock & physical dispersion strongly agree; cautious on incoherent clutter
        val requiredDwell = when {
            plv < 0.32f -> 3
            plv >= 0.72f && dispersionMatch >= 0.60f && lockedInstDist >= effectiveThreshold * 1.06f -> 1
            lockedInstDist >= effectiveThreshold * 1.22f -> 1
            else -> 2
        }
        val confirmedCat = if (consecutiveHits >= requiredDwell) category else AnomalyCategory.BASELINE
        val confirmedClass = if (consecutiveHits >= requiredDwell) compatClass else TargetClass.NATURAL_GROUND

        val snrRatio = (lockedInstDist / effectiveThreshold.coerceAtLeast(1f)).coerceIn(0f, 1.35f)
        val dwellBoost = (0.58f + 0.08f * consecutiveHits.coerceAtMost(5)).coerceAtMost(0.95f)
        val plvFactor = 0.62f + 0.38f * plv
        val dispFactor = 0.76f + 0.24f * dispersionMatch
        val conf = (snrRatio * dwellBoost * plvFactor * dispFactor).coerceIn(0f, 0.99f)

        return MlInferenceResult(
            score = max(leakyScore, lockedInstDist),
            anomalyCategory = confirmedCat,
            targetClass = confirmedClass,
            subHint = if (confirmedCat == AnomalyCategory.BASELINE) "" else hint,
            phaseShiftDeg = phaseDeg,
            confidence = conf,
            motionFrozen = false,
            areaJumpSuppressed = false,
            acousticRejected = false
        )
    }

    private fun cosineSim(a: FloatArray, b: FloatArray): Float {
        var dot = 0f
        var na = 0f
        var nb = 0f
        for (i in 0 until 5) {
            dot += a[i] * b[i]
            na += a[i] * a[i]
            nb += b[i] * b[i]
        }
        val denom = sqrt(na * nb)
        return if (denom > 1e-5f) dot / denom else 0f
    }
}
