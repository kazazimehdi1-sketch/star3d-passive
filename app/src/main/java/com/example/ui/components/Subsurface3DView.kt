package com.example.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import com.example.passive.model.SpatialGridSnapshot
import com.example.passive.model.TargetClass
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Interactive 3D Isometric Subsurface Tomography Renderer:
 * - Supports drag rotation (yaw & pitch)
 * - Plots Mahalanobis relief heightmap (peaks for metals, troughs for voids/cavities)
 * - Highlights Cross-Scan Pass 1 & Pass 2 tracks + Alarm-Locked 3D Target Voxels
 */
@Composable
fun Subsurface3DView(
    grid: SpatialGridSnapshot,
    threshold: Float,
    modifier: Modifier = Modifier,
    containerColor: Color = Color(0xFF070B10)
) {
    var yawDeg by remember { mutableFloatStateOf(-38f) }
    var pitchDeg by remember { mutableFloatStateOf(32f) }

    Box(
        modifier = modifier
            .background(containerColor)
            .pointerInput(Unit) {
                detectDragGestures { change, dragAmount ->
                    change.consume()
                    yawDeg = (yawDeg + dragAmount.x * 0.35f) % 360f
                    pitchDeg = (pitchDeg - dragAmount.y * 0.25f).coerceIn(12f, 75f)
                }
            }
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val n = grid.size
            if (n < 2) return@Canvas

            val w = size.width
            val h = size.height
            val scale = min(w, h) * 0.036f

            val yaw = Math.toRadians(yawDeg.toDouble()).toFloat()
            val pitch = Math.toRadians(pitchDeg.toDouble()).toFloat()
            val cosY = cos(yaw); val sinY = sin(yaw)
            val cosP = cos(pitch); val sinP = sin(pitch)

            val centerX = w * 0.5f
            val centerY = h * 0.54f

            fun project(gx: Float, gy: Float, gz: Float): Offset {
                val wx = gx - (n - 1) * 0.5f
                val wy = gy - (n - 1) * 0.5f
                val rx = wx * cosY - wy * sinY
                val ry = wx * sinY + wy * cosY
                val py = ry * cosP - gz * sinP
                return Offset(centerX + rx * scale, centerY + py * scale)
            }

            // Pre-project vertices
            val pts = Array(n) { Array(n) { Offset.Zero } }
            val heights = Array(n) { FloatArray(n) }
            val normDenom = (threshold * 2.2f).coerceAtLeast(5f)

            for (y in 0 until n) {
                for (x in 0 until n) {
                    val idx = y * n + x
                    val mahal = grid.intensities[idx]
                    val pol = grid.polarities[idx]
                    val signedPol = if (pol < -0.2f) -1f else 1f
                    val baroRelief = (grid.terrainOffsetsCm[idx] / 60f).coerceIn(-1.2f, 1.2f)
                    val elev = ((mahal / normDenom).coerceIn(0f, 1.5f)) * 5.5f * signedPol + baroRelief
                    heights[y][x] = elev
                    pts[y][x] = project(x.toFloat(), y.toFloat(), elev)
                }
            }

            // Draw reference zero-ground boundary wireframe
            val b00 = project(0f, 0f, 0f)
            val b10 = project((n - 1).toFloat(), 0f, 0f)
            val b11 = project((n - 1).toFloat(), (n - 1).toFloat(), 0f)
            val b01 = project(0f, (n - 1).toFloat(), 0f)
            val basePath = Path().apply {
                moveTo(b00.x, b00.y)
                lineTo(b10.x, b10.y)
                lineTo(b11.x, b11.y)
                lineTo(b01.x, b01.y)
                close()
            }
            drawPath(basePath, color = Color(0x3338BDF8), style = Stroke(width = 1.5f))

            // Draw shaded 3D quads + wireframe mesh
            for (y in 0 until n - 1) {
                for (x in 0 until n - 1) {
                    val idx = y * n + x
                    val mahal = grid.intensities[idx]
                    val clsId = grid.classes[idx]
                    val cls = TargetClass.entries.getOrElse(clsId) { TargetClass.NATURAL_GROUND }

                    val fillColor = when {
                        mahal >= threshold && cls != TargetClass.NATURAL_GROUND ->
                            cls.accentColor.copy(alpha = (0.35f + (mahal / (threshold * 3f)).coerceAtMost(0.55f)))
                        mahal >= threshold * 0.6f ->
                            Color(0x4410B981)
                        else ->
                            Color(0x221E293B)
                    }

                    val quad = Path().apply {
                        moveTo(pts[y][x].x, pts[y][x].y)
                        lineTo(pts[y][x + 1].x, pts[y][x + 1].y)
                        lineTo(pts[y + 1][x + 1].x, pts[y + 1][x + 1].y)
                        lineTo(pts[y + 1][x].x, pts[y + 1][x].y)
                        close()
                    }
                    drawPath(quad, color = fillColor)

                    val wireColor = if (mahal >= threshold) {
                        cls.accentColor.copy(alpha = 0.85f)
                    } else {
                        Color(0x40475569)
                    }
                    drawLine(wireColor, pts[y][x], pts[y][x + 1], strokeWidth = 1f)
                    drawLine(wireColor, pts[y][x], pts[y + 1][x], strokeWidth = 1f)
                }
            }

            // Highlight Cross-Scan tracks & Alarm-Locked 3D Voxels
            for (y in 0 until n) {
                for (x in 0 until n) {
                    val idx = y * n + x
                    val p = pts[y][x]
                    if (grid.pass1Path[idx]) {
                        drawCircle(Color(0x9938BDF8), radius = 2.6f, center = p)
                    }
                    if (grid.pass2CrossPath[idx]) {
                        drawCircle(Color(0x99FBBF24), radius = 2.6f, center = p)
                    }
                    if (grid.starDiagPath[idx]) {
                        drawCircle(Color(0x99C084FC), radius = 2.6f, center = p)
                    }
                    if (grid.alarmLockedCells[idx]) {
                        val base = project(x.toFloat(), y.toFloat(), 0f)
                        val cls = TargetClass.entries.getOrElse(grid.classes[idx]) { TargetClass.GOLD }
                        drawLine(cls.accentColor, base, p, strokeWidth = 2.2f)
                        drawCircle(cls.accentColor, radius = 5.5f, center = p)
                        drawCircle(Color.White, radius = 2.2f, center = p)
                    }
                }
            }

            // Active live scan cursor beacon
            val cur = pts[grid.cursorY.coerceIn(0, n - 1)][grid.cursorX.coerceIn(0, n - 1)]
            drawCircle(Color.White, radius = 7.5f, center = cur, style = Stroke(width = 2.5f))
            drawCircle(Color(0xFF06B6D4), radius = 3.5f, center = cur)
        }
    }
}
