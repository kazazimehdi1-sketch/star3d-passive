package com.example.passive.dsp

import com.example.passive.model.AnomalyCategory
import com.example.passive.model.PinpointAxisStage
import com.example.passive.model.PinpointPoleSample
import com.example.passive.model.PinpointScanState
import com.example.passive.model.TargetClass
import java.util.Locale
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * Interactive Cross & Plus (+ and ×) Pinpoint Scan Engine:
 * - Guides sweeps across 0° (+ Vertical), 90° (+ Horizontal), +45° (× Diag A), and -45° (× Diag B).
 * - Uses tablet Accelerometer steady-hold detection (1.5s dwell) at Pole A, Center, and Pole B
 *   to auto-register each point hands-free without touching the screen.
 * - Resolves exact multi-axis strongest center intersection and outputs feedback for ML experience learning.
 */
class PinpointScanEngine {

    private var active = false
    private var stage = PinpointAxisStage.AXIS_PLUS_A
    private var stepInAxis = 0 // 0 = Pole A, 1 = Center, 2 = Pole B
    private var steadyStartMs = 0L
    private var poleLockCooloffUntilMs = 0L

    private val poles = mutableListOf<PinpointPoleSample>()
    private var currentAxisPeakScore = 0f
    private var currentAxisPeakCategory = AnomalyCategory.BASELINE
    private var currentAxisPeakClass = TargetClass.NATURAL_GROUND
    private var currentAxisPeakRelX = 0f
    private var currentAxisPeakRelY = 0f

    private var bestOverallScore = 0f
    private var bestRelX = 0f
    private var bestRelY = 0f
    private var bestCategory = AnomalyCategory.BASELINE
    private var bestClass = TargetClass.NATURAL_GROUND
    private var confirmedAxesMask = 0

    private var sweepPosOnAxis = -0.75f
    private var currentGridSizeMeters = 2.0f

    fun startPinpoint(
        initialCategory: AnomalyCategory = AnomalyCategory.BASELINE,
        initialClass: TargetClass = TargetClass.NATURAL_GROUND,
        bilingualUi: Boolean = true,
        gridSizeMeters: Float = currentGridSizeMeters
    ): PinpointScanState {
        active = true
        currentGridSizeMeters = gridSizeMeters.coerceIn(0.5f, 25f)
        stage = PinpointAxisStage.AXIS_PLUS_A
        stepInAxis = 0
        steadyStartMs = 0L
        poleLockCooloffUntilMs = 0L
        poles.clear()
        currentAxisPeakScore = 0f
        currentAxisPeakCategory = initialCategory
        currentAxisPeakClass = initialClass
        currentAxisPeakRelX = 0f
        currentAxisPeakRelY = 0f
        bestOverallScore = 0f
        bestRelX = 0f
        bestRelY = 0f
        bestCategory = initialCategory
        bestClass = initialClass
        confirmedAxesMask = 0
        sweepPosOnAxis = -0.75f
        return buildState(dwellProgress = 0f, statusHint = currentHint(bilingualUi))
    }

    fun updateGridSizeMeters(meters: Float, bilingualUi: Boolean = true): PinpointScanState {
        currentGridSizeMeters = meters.coerceIn(0.5f, 25f)
        return buildState(dwellProgress = 0f, statusHint = currentHint(bilingualUi))
    }

    fun stopPinpoint(): PinpointScanState {
        active = false
        stage = PinpointAxisStage.IDLE
        return PinpointScanState(
            active = false,
            stage = PinpointAxisStage.IDLE,
            gridSizeMeters = currentGridSizeMeters
        )
    }

    fun isActive(): Boolean = active

    private var lastThresholdUsed = 3.5f

    /**
     * Updates Pinpoint state on each live DSP/IMU frame.
     * Returns Triple(PinpointScanState, justAutoLockedPoleBoolean, justCompletedAllAxesBoolean).
     */
    fun onFrame(
        nowMs: Long,
        score: Float,
        category: AnomalyCategory,
        targetClass: TargetClass,
        effectiveThreshold: Float,
        motionLevel: Float,
        headingDeg: Float,
        isHoldingSteady: Boolean,
        bilingualUi: Boolean = true
    ): Triple<PinpointScanState, Boolean, Boolean> {
        if (!active || stage == PinpointAxisStage.COMPLETED || stage == PinpointAxisStage.IDLE) {
            return Triple(buildState(0f, currentHint(bilingualUi)), false, false)
        }
        lastThresholdUsed = effectiveThreshold.coerceAtLeast(1.8f)

        val axisAngleRad = Math.toRadians(stage.axisAngleDeg.toDouble()).toFloat()
        val targetPos = when (stepInAxis) {
            0 -> -0.72f
            1 -> 0f
            else -> 0.72f
        }
        sweepPosOnAxis = sweepPosOnAxis * 0.88f + targetPos * 0.12f
        val relX = sin(axisAngleRad) * sweepPosOnAxis
        val relY = -cos(axisAngleRad) * sweepPosOnAxis

        val isAlert = score >= lastThresholdUsed * 0.75f && category != AnomalyCategory.BASELINE
        if (score > currentAxisPeakScore) {
            currentAxisPeakScore = score
            if (category != AnomalyCategory.BASELINE) {
                currentAxisPeakCategory = category
                currentAxisPeakClass = targetClass
            }
            currentAxisPeakRelX = relX * 0.45f
            currentAxisPeakRelY = relY * 0.45f
        }
        if (score > bestOverallScore) {
            bestOverallScore = score
            if (category != AnomalyCategory.BASELINE) {
                bestCategory = category
                bestClass = targetClass
            }
            bestRelX = if (stepInAxis == 1) relX * 0.25f else currentAxisPeakRelX
            bestRelY = if (stepInAxis == 1) relY * 0.25f else currentAxisPeakRelY
        }

        if (nowMs < poleLockCooloffUntilMs) {
            return Triple(buildState(0f, currentHint(bilingualUi)), false, false)
        }

        // IMU Auto-Hold 1.5s dwell registration on Pole A / Center / Pole B
        var justLocked = false
        var justCompleted = false
        val dwellTargetMs = 1500L
        val steadyOk = isHoldingSteady && motionLevel < 0.34f

        val progress = if (steadyOk) {
            if (steadyStartMs == 0L) steadyStartMs = nowMs
            ((nowMs - steadyStartMs).toFloat() / dwellTargetMs).coerceIn(0f, 1f)
        } else {
            steadyStartMs = 0L
            0f
        }

        if (steadyOk && progress >= 1f) {
            justLocked = true
            val regScore = score
            val regCat = category
            val regClass = targetClass
            poles.add(
                PinpointPoleSample(
                    stage = stage,
                    poleIndex = stepInAxis,
                    relX = targetPos * sin(axisAngleRad),
                    relY = -targetPos * cos(axisAngleRad),
                    strength = regScore,
                    category = regCat,
                    targetClass = regClass,
                    headingDeg = headingDeg
                )
            )
            if (isAlert || regScore >= lastThresholdUsed * 0.85f) {
                confirmedAxesMask = confirmedAxesMask or (1 shl stage.axisIndex)
            }
            steadyStartMs = 0L
            poleLockCooloffUntilMs = nowMs + 650L
            justCompleted = advanceStep()
        }

        return Triple(buildState(progress, currentHint(bilingualUi)), justLocked, justCompleted)
    }

    private fun advanceStep(): Boolean {
        if (stepInAxis < 2) {
            stepInAxis++
            return false
        }
        stepInAxis = 0
        currentAxisPeakScore = 0f
        stage = when (stage) {
            PinpointAxisStage.AXIS_PLUS_A -> PinpointAxisStage.AXIS_PLUS_B
            PinpointAxisStage.AXIS_PLUS_B -> PinpointAxisStage.AXIS_CROSS_A
            PinpointAxisStage.AXIS_CROSS_A -> PinpointAxisStage.AXIS_CROSS_B
            PinpointAxisStage.AXIS_CROSS_B -> PinpointAxisStage.COMPLETED
            else -> PinpointAxisStage.COMPLETED
        }
        if (stage == PinpointAxisStage.COMPLETED) {
            finalizeCenterAndWinner()
            return true
        }
        return false
    }

    private fun finalizeCenterAndWinner() {
        if (poles.isEmpty()) return
        val noiseFloor = lastThresholdUsed * 0.55f
        var sumW = 0f
        var wx = 0f
        var wy = 0f
        var peak = 0f
        var winnerCat = bestCategory
        var winnerClass = bestClass

        // Weight strictly by excess squared above ground noise floor so clean outer edges don't pull the epicenter
        for (p in poles) {
            val excess = (p.strength - noiseFloor).coerceAtLeast(0f)
            val w = excess * excess
            if (w > 0f) {
                sumW += w
                wx += p.relX * w
                wy += p.relY * w
            }
            if (p.strength > peak) {
                peak = p.strength
                if (p.category != AnomalyCategory.BASELINE) {
                    winnerCat = p.category
                    winnerClass = p.targetClass
                }
            }
        }
        if (sumW > 0f) {
            bestRelX = (wx / sumW).coerceIn(-0.68f, 0.68f)
            bestRelY = (wy / sumW).coerceIn(-0.68f, 0.68f)
        }
        bestOverallScore = max(bestOverallScore, peak)
        bestCategory = winnerCat
        bestClass = winnerClass
    }

    private fun formatGridDim(): String {
        val g = currentGridSizeMeters
        return if (g % 1f == 0f) "${g.toInt()}×${g.toInt()}m" else String.format(Locale.US, "%.1f×%.1fm", g, g)
    }

    private fun currentHint(bilingualUi: Boolean): String {
        val halfM = currentGridSizeMeters * 0.5f
        val xM = bestRelX * halfM
        val yM = -bestRelY * halfM // North (+Y) positive in display hint
        if (stage == PinpointAxisStage.COMPLETED) {
            val axesConfirmed = Integer.bitCount(confirmedAxesMask)
            val offsetStr = String.format(Locale.US, "(%+.2fm, %+.2fm)", xM, yM)
            return if (axesConfirmed >= 2 && bestCategory != AnomalyCategory.BASELINE) {
                if (bilingualUi) {
                    "قفل مرکز [${formatGridDim()}]: ${bestCategory.displayLabel(true)} $offsetStr ($axesConfirmed/4 ✓)"
                } else {
                    "Center [${formatGridDim()}]: ${bestCategory.englishName} $offsetStr ($axesConfirmed/4 ✓)"
                }
            } else {
                if (bilingualUi) "پایان شبکه ${formatGridDim()} · نقطه وسط پرقدرت: $offsetStr"
                else "Grid ${formatGridDim()} Done · Peak Center: $offsetStr"
            }
        }
        return if (bilingualUi) {
            val posLabel = when (stepInAxis) {
                0 -> "ابتدای محور"
                1 -> "مرکز هدف"
                else -> "انتهای محور"
            }
            "[${formatGridDim()}] ${stage.persianName} · «$posLabel» را ۱.۵ ثانیه ثابت نگه دارید"
        } else {
            val posEn = when (stepInAxis) {
                0 -> "Start Edge"
                1 -> "Center Peak"
                else -> "End Edge"
            }
            "[${formatGridDim()}] ${stage.englishName} · Hold $posEn steady 1.5s"
        }
    }

    private fun buildState(dwellProgress: Float, statusHint: String): PinpointScanState {
        val axesConfirmed = Integer.bitCount(confirmedAxesMask)
        val totalAxesDone = poles.map { it.stage }.distinct().count { s ->
            poles.count { it.stage == s } >= 3
        }
        val halfMeters = currentGridSizeMeters * 0.5f
        return PinpointScanState(
            active = active,
            stage = stage,
            stepInAxis = stepInAxis,
            dwellProgress = dwellProgress,
            axesConfirmed = axesConfirmed,
            totalAxesCompleted = totalAxesDone,
            capturedPoles = poles.toList(),
            strongestCenterX = bestRelX,
            strongestCenterY = bestRelY,
            gridSizeMeters = currentGridSizeMeters,
            strongestCenterXMeters = bestRelX * halfMeters,
            strongestCenterYMeters = -bestRelY * halfMeters,
            strongestScore = bestOverallScore,
            strongestCategory = bestCategory,
            strongestClass = bestClass,
            confirmedMultiAxis = axesConfirmed >= 2 && bestCategory != AnomalyCategory.BASELINE,
            statusHint = statusHint
        )
    }
}
