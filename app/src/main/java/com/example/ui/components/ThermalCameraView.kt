package com.example.ui.components

import android.graphics.Bitmap
import android.hardware.camera2.CaptureRequest
import android.util.Log
import android.util.Size as AndroidSize
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.AspectRatio
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.passive.model.AnomalyCategory
import com.example.passive.model.PinpointAxisStage
import com.example.passive.model.PinpointScanState
import com.example.passive.model.ScanMetrics
import com.example.passive.model.SpatialGridSnapshot
import com.example.passive.model.ThermalPalette
import com.example.ui.theme.JetBrainsMonoFamily
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

private const val THERMAL_W = 160
private const val THERMAL_H = 120
private const val VLF_HEAT_W = 80
private const val VLF_HEAT_H = 60

/**
 * On-demand snapshot capturer for Triple-Confirmed (+ ×) locks.
 * Zero per-frame Bitmap allocations: renders a 320x240 composite only when called at lock time.
 */
class ThermalSnapshotHolder {
    @Volatile
    private var captureBlock: (() -> Bitmap?)? = null

    internal fun attach(block: (() -> Bitmap?)?) {
        captureBlock = block
    }

    fun captureCompositeBitmap(): Bitmap? = captureBlock?.invoke()
}

/**
 * Real-Time CameraX Thermal Colormap + VLF Ground Overlay:
 * - Strictly locked/disabled when external coil is missing or internal mic is blocked
 * - Low-RAM (160x120 recycled buffer) real-time ImageAnalysis luminance -> Thermal LUT (Ironbow/Lava/Arctic)
 * - Fused with VLF 20x20 spatial field hotspots & live ground target badge right at hotspot
 * - Interactive Cross+Plus (+ x) Pinpoint reticle with 1.5s IMU dwell progress ring & pole nodes
 */
@androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
@Composable
fun ThermalCameraView(
    metrics: ScanMetrics,
    grid: SpatialGridSnapshot,
    pinpointState: PinpointScanState,
    palette: ThermalPalette,
    blendAlpha: Float,
    thermalCameraLutEnabled: Boolean,
    bilingualUi: Boolean,
    hasCameraPermission: Boolean,
    snapshotHolder: ThermalSnapshotHolder? = null,
    onEditMetricGrid: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val isHardwareLocked = metrics.antennaBlocked || metrics.internalMicBlocked
    val lifecycleOwner = LocalLifecycleOwner.current
    val context = LocalContext.current
    val mainExecutor = remember(context) { ContextCompat.getMainExecutor(context) }
    val analysisExecutor = remember { Executors.newSingleThreadExecutor() }

    var cameraProviderRef by remember { mutableStateOf<ProcessCameraProvider?>(null) }
    var cameraBindError by remember { mutableStateOf<String?>(null) }

    // Pre-allocated single mutable Bitmap & ARGB pixel array for zero-GC live thermal LUT frames
    val thermalPixels = remember { IntArray(THERMAL_W * THERMAL_H) }
    val thermalBitmap = remember { Bitmap.createBitmap(THERMAL_W, THERMAL_H, Bitmap.Config.ARGB_8888) }
    val thermalImageBitmap: ImageBitmap = remember(thermalBitmap) { thermalBitmap.asImageBitmap() }
    var thermalFrameTick by remember { mutableIntStateOf(0) }

    // Pre-allocated bilinear-interpolated VLF Anomaly Heat-Map raster projected over CameraX preview
    val vlfHeatPixels = remember { IntArray(VLF_HEAT_W * VLF_HEAT_H) }
    val vlfHeatBitmap = remember { Bitmap.createBitmap(VLF_HEAT_W, VLF_HEAT_H, Bitmap.Config.ARGB_8888) }
    val vlfHeatImageBitmap: ImageBitmap = remember(vlfHeatBitmap) { vlfHeatBitmap.asImageBitmap() }

    val lutTable = remember(palette) { buildThermalLut(palette) }
    var activePaletteLut by remember { mutableStateOf(lutTable) }
    activePaletteLut = lutTable
    var lutActiveFlag by remember { mutableStateOf(thermalCameraLutEnabled) }
    lutActiveFlag = thermalCameraLutEnabled

    val vlfHeatTick = remember(
        grid,
        metrics.mahalDistance,
        metrics.effectiveThreshold,
        metrics.radiusThreshold,
        metrics.anomalyCategory,
        metrics.polarity,
        metrics.alarmActive,
        metrics.radiusDetected,
        metrics.antennaBlocked,
        palette,
        blendAlpha
    ) {
        renderVlfHeatmapPixels(
            outPixels = vlfHeatPixels,
            width = VLF_HEAT_W,
            height = VLF_HEAT_H,
            grid = grid,
            metrics = metrics,
            palette = palette,
            blendAlpha = blendAlpha
        )
        synchronized(vlfHeatBitmap) {
            if (!vlfHeatBitmap.isRecycled) {
                vlfHeatBitmap.setPixels(vlfHeatPixels, 0, VLF_HEAT_W, 0, 0, VLF_HEAT_W, VLF_HEAT_H)
            }
        }
        System.nanoTime()
    }

    val infiniteTransition = rememberInfiniteTransition(label = "radarSweep")
    val sweepAngle by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(2200, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "sweepAngle"
    )

    val latestPinpointState = remember { mutableStateOf(pinpointState) }
    latestPinpointState.value = pinpointState

    DisposableEffect(snapshotHolder, thermalBitmap, vlfHeatBitmap, isHardwareLocked) {
        snapshotHolder?.attach {
            if (isHardwareLocked) return@attach null
            val out = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(out)
            canvas.drawColor(android.graphics.Color.rgb(7, 11, 16))
            val dst = android.graphics.Rect(0, 0, 320, 240)
            synchronized(thermalBitmap) {
                if (!thermalBitmap.isRecycled) {
                    val p = android.graphics.Paint().apply { alpha = 195 }
                    canvas.drawBitmap(thermalBitmap, null, dst, p)
                }
            }
            synchronized(vlfHeatBitmap) {
                if (!vlfHeatBitmap.isRecycled) {
                    val hp = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG).apply {
                        alpha = 235
                    }
                    canvas.drawBitmap(vlfHeatBitmap, null, dst, hp)
                }
            }
            val reticlePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                style = android.graphics.Paint.Style.STROKE
                strokeWidth = 3f
                color = android.graphics.Color.argb(230, 250, 204, 21)
            }
            val cxF = 160f
            val cyF = 120f
            val halfBox = 72f
            canvas.drawRect(cxF - halfBox, cyF - halfBox, cxF + halfBox, cyF + halfBox, reticlePaint)
            canvas.drawCircle(cxF, cyF, halfBox, reticlePaint)
            canvas.drawLine(cxF - halfBox, cyF, cxF + halfBox, cyF, reticlePaint)
            canvas.drawLine(cxF, cyF - halfBox, cxF, cyF + halfBox, reticlePaint)
            canvas.drawLine(cxF - halfBox, cyF - halfBox, cxF + halfBox, cyF + halfBox, reticlePaint)
            canvas.drawLine(cxF - halfBox, cyF + halfBox, cxF + halfBox, cyF - halfBox, reticlePaint)
            val curPin = latestPinpointState.value
            val spotPx = cxF + curPin.strongestCenterX * halfBox
            val spotPy = cyF + curPin.strongestCenterY * halfBox
            val spotPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                style = android.graphics.Paint.Style.FILL
                color = android.graphics.Color.argb(235, 16, 185, 129)
            }
            canvas.drawCircle(spotPx, spotPy, 9f, spotPaint)
            out
        }
        onDispose {
            snapshotHolder?.attach(null)
        }
    }

    DisposableEffect(lifecycleOwner, hasCameraPermission, isHardwareLocked) {
        onDispose {
            try {
                cameraProviderRef?.unbindAll()
            } catch (_: Throwable) {
            }
            if (isHardwareLocked) return@onDispose
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            runCatching { cameraProviderRef?.unbindAll() }
            analysisExecutor.shutdownNow()
        }
    }

    Box(modifier = modifier.background(Color(0xFF070B10))) {
        if (hasCameraPermission && !isHardwareLocked) {
            AndroidView(
                factory = { ctx ->
                    val previewView = PreviewView(ctx).apply {
                        implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                        scaleType = PreviewView.ScaleType.FILL_CENTER
                    }
                    val cameraProviderFuture = ProcessCameraProvider.getInstance(ctx)
                    cameraProviderFuture.addListener({
                        try {
                            val cameraProvider = cameraProviderFuture.get()
                            cameraProviderRef = cameraProvider

                            @Suppress("DEPRECATION")
                            val previewBuilder = Preview.Builder()
                                .setTargetAspectRatio(AspectRatio.RATIO_4_3)

                            val camera2Extender = Camera2Interop.Extender(previewBuilder)
                            camera2Extender.setCaptureRequestOption(
                                CaptureRequest.NOISE_REDUCTION_MODE,
                                CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY
                            )
                            camera2Extender.setCaptureRequestOption(
                                CaptureRequest.CONTROL_AF_MODE,
                                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                            )

                            val preview = previewBuilder.build().also {
                                it.setSurfaceProvider(previewView.surfaceProvider)
                            }

                            @Suppress("DEPRECATION")
                            val analysis = ImageAnalysis.Builder()
                                .setTargetResolution(AndroidSize(320, 240))
                                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                                .build()

                            analysis.setAnalyzer(analysisExecutor) { imageProxy ->
                                try {
                                    if (!lutActiveFlag) return@setAnalyzer
                                    val plane = imageProxy.planes[0]
                                    val buffer = plane.buffer
                                    val rowStride = plane.rowStride
                                    val pixelStride = plane.pixelStride
                                    val srcW = imageProxy.width
                                    val srcH = imageProxy.height
                                    val rot = imageProxy.imageInfo.rotationDegrees
                                    val currentLut = activePaletteLut

                                    for (ty in 0 until THERMAL_H) {
                                        val vNorm = ty / (THERMAL_H - 1f)
                                        for (tx in 0 until THERMAL_W) {
                                            val uNorm = tx / (THERMAL_W - 1f)
                                            val sx: Int
                                            val sy: Int
                                            when (rot) {
                                                90 -> {
                                                    sx = (vNorm * (srcW - 1)).toInt()
                                                    sy = ((1f - uNorm) * (srcH - 1)).toInt()
                                                }
                                                180 -> {
                                                    sx = ((1f - uNorm) * (srcW - 1)).toInt()
                                                    sy = ((1f - vNorm) * (srcH - 1)).toInt()
                                                }
                                                270 -> {
                                                    sx = ((1f - vNorm) * (srcW - 1)).toInt()
                                                    sy = (uNorm * (srcH - 1)).toInt()
                                                }
                                                else -> {
                                                    sx = (uNorm * (srcW - 1)).toInt()
                                                    sy = (vNorm * (srcH - 1)).toInt()
                                                }
                                            }
                                            val idx = sy * rowStride + sx * pixelStride
                                            val luma = if (idx in 0 until buffer.limit()) {
                                                buffer.get(idx).toInt() and 0xFF
                                            } else 0
                                            thermalPixels[ty * THERMAL_W + tx] = currentLut[luma]
                                        }
                                    }
                                    synchronized(thermalBitmap) {
                                        if (!thermalBitmap.isRecycled) {
                                            thermalBitmap.setPixels(
                                                thermalPixels, 0, THERMAL_W, 0, 0, THERMAL_W, THERMAL_H
                                            )
                                        }
                                    }
                                    thermalFrameTick++
                                } catch (_: Throwable) {
                                } finally {
                                    imageProxy.close()
                                }
                            }

                            cameraProvider.unbindAll()
                            val selector = if (cameraProvider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) {
                                CameraSelector.DEFAULT_BACK_CAMERA
                            } else {
                                CameraSelector.DEFAULT_FRONT_CAMERA
                            }
                            cameraProvider.bindToLifecycle(
                                lifecycleOwner,
                                selector,
                                preview,
                                analysis
                            )
                            cameraBindError = null
                        } catch (e: Exception) {
                            Log.e("ThermalCamera", "Camera bind failed", e)
                            cameraBindError = if (bilingualUi) "خطا در اتصال دوربین" else "Camera error"
                        }
                    }, mainExecutor)
                    previewView
                },
                modifier = Modifier.fillMaxSize()
            )
        } else if (isHardwareLocked) {
            Text(
                text = if (bilingualUi) {
                    "🔒 قفل ایمنی بدون آنتن · دوربین و مقلد حرارتی تا اتصال کویل ۳.۵mm غیرفعال است"
                } else {
                    "🔒 Hardware Locked · Camera & Thermal LUT disabled without 3.5mm coil"
                },
                color = Color(0xFFFCA5A5),
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 24.dp)
            )
        } else {
            Text(
                text = if (bilingualUi) {
                    "برای نمایش دوربین حرارتی زنده، استارت یا کالیبره را بزنید"
                } else {
                    "Tap Start or Calibrate to enable live thermal camera"
                },
                color = Color(0xFF94A3B8),
                fontSize = 12.sp,
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 24.dp)
            )
        }

        cameraBindError?.let { err ->
            Text(
                text = err,
                color = Color(0xFFFCA5A5),
                fontSize = 11.sp,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 10.dp)
            )
        }

        // Live Thermal LUT Overlay + Continuous Bilinear VLF Heat-Map + Interactive (+ x) Pinpoint Reticle
        Canvas(modifier = Modifier.fillMaxSize()) {
            val tickRead = thermalFrameTick
            @Suppress("UNUSED_VARIABLE")
            val heatTickRead = vlfHeatTick
            val cx = size.width * 0.5f
            val cy = size.height * 0.5f
            val outerR = min(size.width, size.height) * 0.39f
            val radiusRingR = outerR * 0.68f
            val coreRingR = outerR * 0.30f

            // 0) Real-Time CameraX YUV Luminance Thermal Colormap Overlay (only when antenna unlocked)
            if (hasCameraPermission && !isHardwareLocked && thermalCameraLutEnabled && tickRead > 0) {
                drawImage(
                    image = thermalImageBitmap,
                    srcOffset = IntOffset.Zero,
                    srcSize = IntSize(THERMAL_W, THERMAL_H),
                    dstOffset = IntOffset.Zero,
                    dstSize = IntSize(size.width.toInt().coerceAtLeast(1), size.height.toInt().coerceAtLeast(1)),
                    alpha = (blendAlpha * 0.68f).coerceIn(0.18f, 0.68f)
                )
            }

            val activeColor = when {
                metrics.antennaBlocked -> Color(0xFF64748B)
                metrics.alarmActive -> metrics.anomalyCategory.accentColor
                metrics.radiusDetected -> Color(0xFFFBBF24)
                else -> Color(0xCC06B6D4)
            }

            // 1) Continuous Bilinear-Interpolated VLF Anomaly Heat-Map projected directly onto camera preview
            val baseThermalAlpha = blendAlpha.coerceIn(0.24f, 0.85f)
            val gSize = grid.size.coerceAtLeast(1)
            val cellW = size.width / gSize
            val cellH = size.height / gSize
            if (!metrics.antennaBlocked) {
                drawImage(
                    image = vlfHeatImageBitmap,
                    srcOffset = IntOffset.Zero,
                    srcSize = IntSize(VLF_HEAT_W, VLF_HEAT_H),
                    dstOffset = IntOffset.Zero,
                    dstSize = IntSize(size.width.toInt().coerceAtLeast(1), size.height.toInt().coerceAtLeast(1)),
                    alpha = 1f
                )

                // Iso-contour lock rings around verified VLF peak cells + live coil position marker
                val threshCut = metrics.radiusThreshold.coerceAtLeast(1.8f) * 0.85f
                for (gy in 0 until gSize) {
                    for (gx in 0 until gSize) {
                        val idx = gy * gSize + gx
                        val intensity = grid.intensities.getOrElse(idx) { 0f }
                        val locked = grid.alarmLockedCells.getOrElse(idx) { false }
                        if (locked || intensity > metrics.effectiveThreshold) {
                            val px = (gx + 0.5f) * cellW
                            val py = (gy + 0.5f) * cellH
                            val isCold = grid.polarities.getOrElse(idx) { 0f } < -0.1f
                            val ringColor = if (isCold) Color(0xFF38BDF8) else Color(0xFFFDE047)
                            drawCircle(
                                color = ringColor.copy(alpha = 0.72f),
                                radius = min(cellW, cellH) * 0.42f,
                                center = Offset(px, py),
                                style = Stroke(width = 1.6f)
                            )
                        } else if (intensity > threshCut) {
                            val px = (gx + 0.5f) * cellW
                            val py = (gy + 0.5f) * cellH
                            drawCircle(
                                color = Color(0x44FBBF24),
                                radius = min(cellW, cellH) * 0.30f,
                                center = Offset(px, py),
                                style = Stroke(width = 1.0f)
                            )
                        }
                    }
                }

                // Live coil cursor thermal probe dot on the 20x20 ground projection
                val curPx = (grid.cursorX + 0.5f) * cellW
                val curPy = (grid.cursorY + 0.5f) * cellH
                drawCircle(
                    color = activeColor.copy(alpha = 0.85f),
                    radius = 5.dp.toPx(),
                    center = Offset(curPx, curPy),
                    style = Stroke(width = 1.8f)
                )
            }

            // 2) Active Center VLF Isotherm Halo when anomaly detected
            val spotX = cx + (if (pinpointState.confirmedMultiAxis) pinpointState.strongestCenterX * outerR else 0f)
            val spotY = cy + (if (pinpointState.confirmedMultiAxis) pinpointState.strongestCenterY * outerR else 0f)
            if (!metrics.antennaBlocked && (metrics.alarmActive || metrics.radiusDetected)) {
                val mahalNorm = ((metrics.mahalDistance - 1.2f) / (metrics.effectiveThreshold * 1.4f)).coerceIn(0.32f, 1.0f)
                val haloAlpha = (baseThermalAlpha * mahalNorm * 0.88f).coerceIn(0.20f, 0.72f)
                val isColdVoid = metrics.anomalyCategory == AnomalyCategory.VOID_DIELECTRIC
                val paletteColors = thermalGradientColors(palette, isColdVoid, haloAlpha)
                val glowR = if (metrics.alarmActive) radiusRingR * 1.22f else outerR * 0.92f
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = paletteColors,
                        center = Offset(spotX, spotY),
                        radius = glowR
                    ),
                    radius = glowR,
                    center = Offset(spotX, spotY)
                )
                drawCircle(
                    color = paletteColors.first().copy(alpha = (haloAlpha * 1.2f).coerceAtMost(0.90f)),
                    radius = glowR * 0.50f,
                    center = Offset(spotX, spotY),
                    style = Stroke(width = 1.8f)
                )
            }

            // 2.5) User-Controlled Metric Alignment Grid Overlay (1x1m, 2x2m, or custom size)
            val pinpointVisible = pinpointState.active || pinpointState.stage == PinpointAxisStage.COMPLETED
            if (pinpointVisible && !metrics.antennaBlocked) {
                val left = cx - outerR
                val top = cy - outerR
                val boxSize = outerR * 2f
                val subDivs = computeMetricGridSubdivisions(pinpointState.gridSizeMeters)
                val dashEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 6f), 0f)

                for (step in 1 until subDivs) {
                    val frac = step.toFloat() / subDivs
                    val xLine = left + boxSize * frac
                    val yLine = top + boxSize * frac
                    val isHalfCenter = (subDivs % 2 == 0) && (step == subDivs / 2)
                    if (!isHalfCenter) {
                        drawLine(
                            color = Color(0x6638BDF8),
                            start = Offset(xLine, top),
                            end = Offset(xLine, top + boxSize),
                            strokeWidth = 1.1f,
                            pathEffect = dashEffect
                        )
                        drawLine(
                            color = Color(0x6638BDF8),
                            start = Offset(left, yLine),
                            end = Offset(left + boxSize, yLine),
                            strokeWidth = 1.1f,
                            pathEffect = dashEffect
                        )
                    }
                }

                // Outer metric square frame
                drawRect(
                    color = Color(0xAA38BDF8),
                    topLeft = Offset(left, top),
                    size = Size(boxSize, boxSize),
                    style = Stroke(width = 1.8f)
                )

                // Optical fiducial L-brackets at corners for exact ground alignment
                val brk = outerR * 0.16f
                val brkColor = Color(0xFFFACC15)
                // Top-Left
                drawLine(brkColor, Offset(left, top), Offset(left + brk, top), strokeWidth = 3f)
                drawLine(brkColor, Offset(left, top), Offset(left, top + brk), strokeWidth = 3f)
                // Top-Right
                drawLine(brkColor, Offset(left + boxSize, top), Offset(left + boxSize - brk, top), strokeWidth = 3f)
                drawLine(brkColor, Offset(left + boxSize, top), Offset(left + boxSize, top + brk), strokeWidth = 3f)
                // Bottom-Left
                drawLine(brkColor, Offset(left, top + boxSize), Offset(left + brk, top + boxSize), strokeWidth = 3f)
                drawLine(brkColor, Offset(left, top + boxSize), Offset(left, top + boxSize - brk), strokeWidth = 3f)
                // Bottom-Right
                drawLine(brkColor, Offset(left + boxSize, top + boxSize), Offset(left + boxSize - brk, top + boxSize), strokeWidth = 3f)
                drawLine(brkColor, Offset(left + boxSize, top + boxSize), Offset(left + boxSize, top + boxSize - brk), strokeWidth = 3f)
            }

            // 3) 4-Axis Star-Cross (+ & x) Guides aligned to Metric Square Edges & Corners
            val axisSpecs = arrayOf(
                Pair(0f, outerR),                        // + Vertical 0° (to square top/bottom edge)
                Pair(90f, outerR),                       // + Horizontal 90° (to square left/right edge)
                Pair(45f, outerR * 1.4142f),             // × Diagonal +45° (corner to corner)
                Pair(135f, outerR * 1.4142f)             // × Diagonal -45° (corner to corner)
            )
            for (i in axisSpecs.indices) {
                val (deg, spanLen) = axisSpecs[i]
                val rad = deg * PI.toFloat() / 180f
                val dx = sin(rad) * spanLen
                val dy = -cos(rad) * spanLen
                val isCurrentAxis = pinpointState.active && pinpointState.stage.axisIndex == i
                val isCompletedAxis = pinpointVisible && pinpointState.capturedPoles.count { it.stage.axisIndex == i } >= 3
                val axisColor = when {
                    isCurrentAxis -> Color(0xFFFACC15)
                    isCompletedAxis -> Color(0xBB10B981)
                    pinpointVisible -> Color(0x8838BDF8)
                    else -> Color(0x5594A3B8)
                }
                drawLine(
                    color = axisColor,
                    start = Offset(cx - dx, cy - dy),
                    end = Offset(cx + dx, cy + dy),
                    strokeWidth = when {
                        isCurrentAxis -> 3.4f
                        isCompletedAxis -> 2.2f
                        else -> 1.2f
                    }
                )
            }

            // Concentric radar rings
            drawCircle(
                color = activeColor.copy(alpha = 0.65f),
                radius = outerR,
                center = Offset(cx, cy),
                style = Stroke(width = 2.0f)
            )
            drawCircle(
                color = if (!metrics.antennaBlocked && (metrics.radiusDetected || metrics.alarmActive)) {
                    Color(0xDDFBBF24)
                } else {
                    Color(0x5506B6D4)
                },
                radius = radiusRingR,
                center = Offset(cx, cy),
                style = Stroke(width = if (metrics.radiusDetected) 2.8f else 1.3f)
            )
            drawCircle(
                color = if (!metrics.antennaBlocked && metrics.alarmActive) {
                    metrics.anomalyCategory.accentColor
                } else {
                    Color(0x7706B6D4)
                },
                radius = coreRingR,
                center = Offset(cx, cy),
                style = Stroke(width = if (metrics.alarmActive) 3.2f else 1.3f)
            )

            // Rotating radar sweep line
            val sweepRad = (sweepAngle - 90f) * PI.toFloat() / 180f
            drawLine(
                color = activeColor.copy(alpha = 0.85f),
                start = Offset(cx, cy),
                end = Offset(cx + cos(sweepRad) * outerR, cy + sin(sweepRad) * outerR),
                strokeWidth = 2.2f
            )

            // Interactive (+ x) Pinpoint Poles, 1.5s IMU Dwell Arc & Strongest Center Intersection
            if (pinpointVisible) {
                for (pole in pinpointState.capturedPoles) {
                    val px = cx + pole.relX * outerR
                    val py = cy + pole.relY * outerR
                    drawCircle(
                        color = if (pole.category != AnomalyCategory.BASELINE) pole.category.accentColor else Color(0xFF38BDF8),
                        radius = 6.dp.toPx(),
                        center = Offset(px, py)
                    )
                    drawCircle(
                        color = Color.White,
                        radius = 2.5.dp.toPx(),
                        center = Offset(px, py)
                    )
                }

                if (pinpointState.active && pinpointState.stage != PinpointAxisStage.COMPLETED) {
                    val axRad = Math.toRadians(pinpointState.stage.axisAngleDeg.toDouble()).toFloat()
                    val posOnAx = when (pinpointState.stepInAxis) {
                        0 -> -0.72f
                        1 -> 0f
                        else -> 0.72f
                    }
                    val targetX = cx + sin(axRad) * posOnAx * outerR
                    val targetY = cy - cos(axRad) * posOnAx * outerR
                    val reticleR = 14.dp.toPx()

                    drawCircle(
                        color = Color(0xFFFACC15),
                        radius = reticleR,
                        center = Offset(targetX, targetY),
                        style = Stroke(width = 2.2f)
                    )
                    if (pinpointState.dwellProgress > 0.01f) {
                        drawArc(
                            color = Color(0xFF10B981),
                            startAngle = -90f,
                            sweepAngle = pinpointState.dwellProgress * 360f,
                            useCenter = false,
                            topLeft = Offset(targetX - reticleR, targetY - reticleR),
                            size = Size(reticleR * 2f, reticleR * 2f),
                            style = Stroke(width = 4.dp.toPx())
                        )
                    }
                }

                // Live Peak Candidate or Confirmed Multi-Axis Strongest Center Point
                if (pinpointState.confirmedMultiAxis || pinpointState.strongestScore > 0f) {
                    val lockX = cx + pinpointState.strongestCenterX * outerR
                    val lockY = cy + pinpointState.strongestCenterY * outerR
                    val crossHalf = 15.dp.toPx()
                    val isConfirmed = pinpointState.confirmedMultiAxis
                    val lockColor = if (isConfirmed) {
                        pinpointState.strongestCategory.accentColor
                    } else {
                        Color(0xFFFACC15)
                    }
                    // Vector line from grid center (0m, 0m) to strongest center peak
                    drawLine(
                        color = lockColor.copy(alpha = 0.7f),
                        start = Offset(cx, cy),
                        end = Offset(lockX, lockY),
                        strokeWidth = 1.6f
                    )
                    if (isConfirmed) {
                        drawCircle(
                            color = lockColor.copy(alpha = 0.25f),
                            radius = 22.dp.toPx(),
                            center = Offset(lockX, lockY)
                        )
                    }
                    drawCircle(
                        color = lockColor,
                        radius = if (isConfirmed) 16.dp.toPx() else 11.dp.toPx(),
                        center = Offset(lockX, lockY),
                        style = Stroke(width = if (isConfirmed) 3.2f else 2f)
                    )
                    drawLine(
                        color = Color.White,
                        start = Offset(lockX - crossHalf, lockY),
                        end = Offset(lockX + crossHalf, lockY),
                        strokeWidth = 2.6f
                    )
                    drawLine(
                        color = Color.White,
                        start = Offset(lockX, lockY - crossHalf),
                        end = Offset(lockX, lockY + crossHalf),
                        strokeWidth = 2.6f
                    )
                }
            } else {
                // Inclinometer horizon line when not actively pinpointing
                val rollRad = (metrics.rollDeg * PI.toFloat() / 180f)
                val pitchOffset = (metrics.pitchDeg / 45f).coerceIn(-1f, 1f) * (coreRingR * 0.7f)
                val hHalf = coreRingR * 0.85f
                val hDx = cos(rollRad) * hHalf
                val hDy = sin(rollRad) * hHalf
                drawLine(
                    color = Color(0xBB38BDF8),
                    start = Offset(cx - hDx, cy + pitchOffset - hDy),
                    end = Offset(cx + hDx, cy + pitchOffset + hDy),
                    strokeWidth = 2f
                )
            }

            // Thermal scale bar on right edge
            val barW = 7.dp.toPx()
            val barH = outerR * 1.10f
            val barX = size.width - 14.dp.toPx()
            val barY = cy - barH * 0.5f
            val scaleColors = when (palette) {
                ThermalPalette.IRONBOW -> listOf(Color(0xFFFEF08A), Color(0xFFEA580C), Color(0xFF7E22CE), Color(0xFF1E3A8A))
                ThermalPalette.LAVA -> listOf(Color(0xFFFEF08A), Color(0xFFDC2626), Color(0xFF7F1D1D), Color(0xFF1E293B))
                ThermalPalette.ARCTIC -> listOf(Color(0xFFE0F2FE), Color(0xFF38BDF8), Color(0xFF0284C7), Color(0xFF0F172A))
            }
            drawRoundRect(
                brush = Brush.verticalGradient(colors = scaleColors, startY = barY, endY = barY + barH),
                topLeft = Offset(barX, barY),
                size = Size(barW, barH),
                cornerRadius = CornerRadius(4f, 4f),
                alpha = 0.82f
            )
            val markerFraction = (metrics.mahalDistance / (metrics.effectiveThreshold * 1.5f).coerceAtLeast(1f)).coerceIn(0f, 1f)
            val markerY = barY + barH * (1f - markerFraction)
            drawLine(
                color = Color.White,
                start = Offset(barX - 3f, markerY),
                end = Offset(barX + barW + 3f, markerY),
                strokeWidth = 2.5f
            )

            // Real-time subsurface Depth Gauge Bar on left edge (10cm shallow top -> 450cm deep bottom)
            val depthBarX = 8.dp.toPx()
            val depthBarW = 6.dp.toPx()
            val depthGradColors = listOf(
                Color(0xFF10B981),
                Color(0xFFFBBF24),
                Color(0xFFEA580C),
                Color(0xFF38BDF8)
            )
            drawRoundRect(
                brush = Brush.verticalGradient(colors = depthGradColors, startY = barY, endY = barY + barH),
                topLeft = Offset(depthBarX, barY),
                size = Size(depthBarW, barH),
                cornerRadius = CornerRadius(4f, 4f),
                alpha = if (!metrics.antennaBlocked && (metrics.alarmActive || metrics.radiusDetected)) 0.88f else 0.32f
            )
            if (!metrics.antennaBlocked && (metrics.alarmActive || metrics.radiusDetected) && metrics.estDepthCm > 0f) {
                val depthFrac = ((metrics.estDepthCm - 10f) / 440f).coerceIn(0f, 1f)
                val depthMarkerY = barY + barH * depthFrac
                drawLine(
                    color = Color.White,
                    start = Offset(depthBarX - 3f, depthMarkerY),
                    end = Offset(depthBarX + depthBarW + 4f, depthMarkerY),
                    strokeWidth = 2.8f
                )
            }
        }

        // Bottom-start pitch / palette / LUT badge (cleanly clear of TopEnd SD chip & BottomEnd 3D card)
        Surface(
            color = Color(0xAA0B0F14),
            shape = RoundedCornerShape(8.dp),
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(start = 10.dp, bottom = 10.dp)
        ) {
            Text(
                text = "∠${metrics.pitchDeg.toInt()}° | ${palette.shortTag()}" +
                    if (thermalCameraLutEnabled) " LUT+VLF" else " VLF-HM",
                fontFamily = JetBrainsMonoFamily,
                color = Color(0xFFE2E8F0),
                fontSize = 10.sp,
                modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
            )
        }

        // Top-Center Active Metric Grid Overlay Badge (+ x) with live resize tap & center offset
        if ((pinpointState.active || pinpointState.stage == PinpointAxisStage.COMPLETED) && !metrics.antennaBlocked) {
            val gM = pinpointState.gridSizeMeters
            val subDivs = computeMetricGridSubdivisions(gM)
            val cellM = gM / subDivs
            val dimTxt = if (gM % 1f == 0f) "${gM.toInt()}×${gM.toInt()}m" else String.format(Locale.US, "%.1f×%.1fm", gM, gM)
            val cellTxt = String.format(Locale.US, "%.2fm", cellM)
            val centerTxt = if (pinpointState.strongestScore > 0f || pinpointState.confirmedMultiAxis) {
                String.format(Locale.US, " · (%+.2fm,%+.2fm)", pinpointState.strongestCenterXMeters, pinpointState.strongestCenterYMeters)
            } else ""
            Surface(
                color = Color(0xCC0B0F14),
                shape = RoundedCornerShape(9.dp),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 10.dp)
                    .border(1.dp, Color(0x9938BDF8), RoundedCornerShape(9.dp))
                    .then(
                        if (onEditMetricGrid != null) {
                            Modifier
                                .clickable { onEditMetricGrid() }
                                .minimumInteractiveComponentSize()
                        } else Modifier
                    )
                    .testTag("metric_grid_overlay_badge")
            ) {
                Text(
                    text = if (bilingualUi) {
                        "شبکه $dimTxt ($cellTxt/خانه)$centerTxt ✎"
                    } else {
                        "Grid $dimTxt ($cellTxt/div)$centerTxt ✎"
                    },
                    fontFamily = JetBrainsMonoFamily,
                    color = Color(0xFF7DD3FC),
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                )
            }
        }

        // Live Target & Real-Time Depth Label Directly Painted Over Ground Center
        if (!metrics.antennaBlocked && (metrics.alarmActive || metrics.radiusDetected)) {
            val pct = (metrics.confidence * 100f).toInt().coerceIn(5, 99)
            val depthCm = metrics.estDepthCm
            val depthFormatted = when {
                depthCm <= 0f -> "--"
                depthCm >= 100f -> String.format(Locale.US, "%d cm (%.2f m)", depthCm.toInt(), depthCm / 100f)
                else -> "${depthCm.toInt()} cm"
            }
            Surface(
                color = metrics.anomalyCategory.accentColor.copy(alpha = 0.90f),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(bottom = 86.dp)
                    .testTag("live_depth_readout")
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = "${metrics.anomalyCategory.displayLabel(bilingualUi)} · $pct%",
                        color = Color(0xFF070B10),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.ExtraBold
                    )
                    if (depthCm > 0f) {
                        Text(
                            text = if (bilingualUi) {
                                "عمق تخمینی: $depthFormatted · +${metrics.signalExcessDb.toInt()} dB"
                            } else {
                                "Depth: $depthFormatted · +${metrics.signalExcessDb.toInt()} dB"
                            },
                            fontFamily = JetBrainsMonoFamily,
                            color = Color(0xFF070B10),
                            fontSize = 10.sp,
                            fontWeight = FontWeight.ExtraBold
                        )
                    }
                    if (metrics.subHint.isNotEmpty()) {
                        Text(
                            text = "${metrics.subHint} · φ=${metrics.phaseShiftDeg.toInt()}°",
                            color = Color(0xFF0F172A),
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }

        // Bottom Pinpoint Guide / Anti-Shake / Internal Mic Block Banner
        val bottomBanner: Pair<Color, String>? = when {
            metrics.internalMicBlocked -> Color(0xDD991B1B) to (
                if (bilingualUi) "🔒 میکروفن داخلی قفل است · برای شروع فیش کویل ۳.۵mm وصل شود"
                else "🔒 Internal Mic Locked · Connect 3.5mm Coil Plug"
            )
            metrics.antennaBlocked -> Color(0xCC1E293B) to (
                if (bilingualUi) "🔒 کویل متصل نیست · میکروفن داخلی کاملاً قفل است"
                else "🔒 No Coil · Internal Mic Strictly Locked"
            )
            metrics.motionFrozen -> Color(0xCC78350F) to (
                if (bilingualUi) "قفل ضدتکان شتاب‌سنج (آهن کاذب مسدود)"
                else "Shake Freeze (IMU Guard)"
            )
            metrics.acousticRejected -> Color(0xCC334155) to (
                if (bilingualUi) "حذف صدای محیط / چهچه پرنده"
                else "Acoustic / Chirp Filtered"
            )
            metrics.areaJumpSuppressed -> Color(0xCC1E3A8A) to (
                if (bilingualUi) "مهار پرش ناحیه‌ای خاک"
                else "Area-Jump Guard"
            )
            pinpointState.active || pinpointState.stage == PinpointAxisStage.COMPLETED -> {
                val col = if (pinpointState.confirmedMultiAxis) Color(0xCC065F46) else Color(0xCC0F172A)
                col to pinpointState.statusHint
            }
            else -> null
        }

        if (bottomBanner != null) {
            Surface(
                color = bottomBanner.first,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            ) {
                Text(
                    text = bottomBanner.second,
                    color = Color.White,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                )
            }
        }
    }
}

private fun ThermalPalette.shortTag(): String = when (this) {
    ThermalPalette.IRONBOW -> "IRON"
    ThermalPalette.LAVA -> "LAVA"
    ThermalPalette.ARCTIC -> "ARCTIC"
}

private fun buildThermalLut(palette: ThermalPalette): IntArray {
    val lut = IntArray(256)
    for (i in 0 until 256) {
        val t = i / 255f
        val (r, g, b) = when (palette) {
            ThermalPalette.IRONBOW -> when {
                t < 0.25f -> {
                    val u = t / 0.25f
                    Triple((12 + u * 64).toInt(), (10 + u * 18).toInt(), (45 + u * 115).toInt())
                }
                t < 0.55f -> {
                    val u = (t - 0.25f) / 0.30f
                    Triple((76 + u * 135).toInt(), (28 + u * 45).toInt(), (160 - u * 90).toInt())
                }
                t < 0.82f -> {
                    val u = (t - 0.55f) / 0.27f
                    Triple((211 + u * 42).toInt(), (73 + u * 115).toInt(), (70 - u * 50).toInt())
                }
                else -> {
                    val u = (t - 0.82f) / 0.18f
                    Triple(255, (188 + u * 67).toInt(), (20 + u * 195).toInt())
                }
            }
            ThermalPalette.LAVA -> when {
                t < 0.35f -> {
                    val u = t / 0.35f
                    Triple((18 + u * 110).toInt(), (18 + u * 12).toInt(), (28 + u * 14).toInt())
                }
                t < 0.72f -> {
                    val u = (t - 0.35f) / 0.37f
                    Triple((128 + u * 122).toInt(), (30 + u * 75).toInt(), (42 - u * 30).toInt())
                }
                else -> {
                    val u = (t - 0.72f) / 0.28f
                    Triple(255, (105 + u * 145).toInt(), (12 + u * 165).toInt())
                }
            }
            ThermalPalette.ARCTIC -> when {
                t < 0.45f -> {
                    val u = t / 0.45f
                    Triple((10 + u * 16).toInt(), (20 + u * 90).toInt(), (50 + u * 140).toInt())
                }
                t < 0.80f -> {
                    val u = (t - 0.45f) / 0.35f
                    Triple((26 + u * 120).toInt(), (110 + u * 105).toInt(), (190 + u * 60).toInt())
                }
                else -> {
                    val u = (t - 0.80f) / 0.20f
                    Triple((146 + u * 108).toInt(), (215 + u * 40).toInt(), 255)
                }
            }
        }
        lut[i] = (0xFF shl 24) or (r.coerceIn(0, 255) shl 16) or (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)
    }
    return lut
}

private fun thermalGradientColors(
    palette: ThermalPalette,
    isColdVoid: Boolean,
    alpha: Float
): List<Color> = when {
    isColdVoid -> listOf(
        Color(0xFF38BDF8).copy(alpha = alpha),
        Color(0xFF0284C7).copy(alpha = alpha * 0.45f),
        Color.Transparent
    )
    palette == ThermalPalette.IRONBOW -> listOf(
        Color(0xFFFDE047).copy(alpha = alpha),
        Color(0xFFEA580C).copy(alpha = alpha * 0.65f),
        Color(0xFF7E22CE).copy(alpha = alpha * 0.25f),
        Color.Transparent
    )
    palette == ThermalPalette.LAVA -> listOf(
        Color(0xFFFEF08A).copy(alpha = alpha),
        Color(0xFFDC2626).copy(alpha = alpha * 0.55f),
        Color.Transparent
    )
    else -> listOf(
        Color(0xFFE0F2FE).copy(alpha = alpha),
        Color(0xFF06B6D4).copy(alpha = alpha * 0.55f),
        Color.Transparent
    )
}

/**
 * Pure bilinear-interpolated VLF anomaly heat-map rasterizer (zero heap allocations).
 * Projects 20x20 spatial grid anomalies + live cursor VLF intensity onto an ARGB heatmap buffer.
 */
internal fun renderVlfHeatmapPixels(
    outPixels: IntArray,
    width: Int,
    height: Int,
    grid: SpatialGridSnapshot,
    metrics: ScanMetrics,
    palette: ThermalPalette,
    blendAlpha: Float
) {
    if (outPixels.size < width * height || metrics.antennaBlocked) {
        outPixels.fill(0)
        return
    }
    val gSize = grid.size.coerceAtLeast(2)
    val maxIdx = gSize - 1
    val threshCut = metrics.radiusThreshold.coerceAtLeast(1.8f) * 0.58f
    val span = (metrics.effectiveThreshold * 1.25f).coerceAtLeast(1.0f)
    val liveActive = metrics.alarmActive || metrics.radiusDetected
    val liveNorm = if (liveActive) {
        ((metrics.mahalDistance - threshCut) / span).coerceIn(0f, 1f)
    } else 0f
    val cursorGx = grid.cursorX.toFloat().coerceIn(0f, maxIdx.toFloat())
    val cursorGy = grid.cursorY.toFloat().coerceIn(0f, maxIdx.toFloat())
    val alphaCeiling = blendAlpha.coerceIn(0.25f, 0.88f)

    for (py in 0 until height) {
        val gy = (py / (height - 1f).coerceAtLeast(1f)) * maxIdx
        val y0 = gy.toInt().coerceIn(0, maxIdx)
        val y1 = (y0 + 1).coerceAtMost(maxIdx)
        val fy = gy - y0

        for (px in 0 until width) {
            val gx = (px / (width - 1f).coerceAtLeast(1f)) * maxIdx
            val x0 = gx.toInt().coerceIn(0, maxIdx)
            val x1 = (x0 + 1).coerceAtMost(maxIdx)
            val fx = gx - x0

            val i00 = grid.intensities.getOrElse(y0 * gSize + x0) { 0f }
            val i10 = grid.intensities.getOrElse(y0 * gSize + x1) { 0f }
            val i01 = grid.intensities.getOrElse(y1 * gSize + x0) { 0f }
            val i11 = grid.intensities.getOrElse(y1 * gSize + x1) { 0f }

            val topI = i00 + (i10 - i00) * fx
            val botI = i01 + (i11 - i01) * fx
            val interpIntensity = topI + (botI - topI) * fy

            val p00 = grid.polarities.getOrElse(y0 * gSize + x0) { 0f }
            val p10 = grid.polarities.getOrElse(y0 * gSize + x1) { 0f }
            val p01 = grid.polarities.getOrElse(y1 * gSize + x0) { 0f }
            val p11 = grid.polarities.getOrElse(y1 * gSize + x1) { 0f }

            val topP = p00 + (p10 - p00) * fx
            val botP = p01 + (p11 - p01) * fx
            val interpPol = topP + (botP - topP) * fy

            val gridNorm = ((interpIntensity - threshCut) / span).coerceIn(0f, 1f)
            val dx = gx - cursorGx
            val dy = gy - cursorGy
            val distSq = dx * dx + dy * dy
            val liveGauss = if (liveNorm > 0.02f && distSq < 9.0f) {
                liveNorm * kotlin.math.exp((-distSq / 2.2f).toDouble()).toFloat()
            } else 0f

            val heat = maxOf(gridNorm, liveGauss)
            if (heat <= 0.03f) {
                outPixels[py * width + px] = 0
                continue
            }

            val pol = if (liveGauss > gridNorm) metrics.polarity else interpPol
            val isVoid = pol < -0.15f
            val isFerrous = !isVoid && metrics.anomalyCategory == AnomalyCategory.FERROUS && liveGauss >= gridNorm * 0.85f
            val alpha = ((heat * 0.86f + 0.08f) * alphaCeiling * 255f).toInt().coerceIn(0, 225)

            val r: Int
            val g: Int
            val b: Int
            if (isVoid) {
                r = (14 + heat * 48).toInt().coerceIn(0, 255)
                g = (116 + heat * 118).toInt().coerceIn(0, 255)
                b = (210 + heat * 45).toInt().coerceIn(0, 255)
            } else if (isFerrous) {
                r = (185 + heat * 70).toInt().coerceIn(0, 255)
                g = (28 + heat * 78).toInt().coerceIn(0, 255)
                b = (38 + heat * 32).toInt().coerceIn(0, 255)
            } else {
                when (palette) {
                    ThermalPalette.IRONBOW -> {
                        if (heat < 0.45f) {
                            val u = heat / 0.45f
                            r = (120 + u * 114).toInt()
                            g = (32 + u * 64).toInt()
                            b = (185 - u * 140).toInt()
                        } else {
                            val u = (heat - 0.45f) / 0.55f
                            r = (234 + u * 21).toInt()
                            g = (96 + u * 148).toInt()
                            b = (45 + u * 45).toInt()
                        }
                    }
                    ThermalPalette.LAVA -> {
                        r = (175 + heat * 80).toInt().coerceIn(0, 255)
                        g = (25 + heat * 195).toInt().coerceIn(0, 255)
                        b = (20 + heat * 85).toInt().coerceIn(0, 255)
                    }
                    ThermalPalette.ARCTIC -> {
                        r = (20 + heat * 204).toInt().coerceIn(0, 255)
                        g = (165 + heat * 82).toInt().coerceIn(0, 255)
                        b = (225 + heat * 30).toInt().coerceIn(0, 255)
                    }
                }
            }
            outPixels[py * width + px] = (alpha shl 24) or (r shl 16) or (g shl 8) or b
        }
    }
}

internal fun computeMetricGridSubdivisions(gridSizeMeters: Float): Int {
    val g = gridSizeMeters.coerceIn(0.5f, 25f)
    return when {
        g <= 1.2f -> 4              // e.g. 1x1m -> 0.25m sub-cells
        g <= 2.5f -> 4              // e.g. 2x2m -> 0.50m sub-cells
        g <= 6.0f -> g.roundToInt().coerceIn(3, 6) // e.g. 3m..6m -> 1.0m sub-cells
        else -> 5                   // large grids -> 5 even metric divisions
    }
}

