package com.example.ui.screens

import android.graphics.BitmapFactory
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Balance
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.GridOn
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SdStorage
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.ViewInAr
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.passive.model.AnomalyCategory
import com.example.passive.model.AudioDebugDiagnostics
import com.example.passive.model.ConfirmedLockRecord
import com.example.passive.model.ForwardReturnPhase
import com.example.passive.model.PassiveViewMode
import com.example.passive.model.PendingLockCandidate
import com.example.passive.model.SdStorageStatus
import com.example.passive.viewmodel.PassiveUiState
import com.example.ui.components.Subsurface3DView
import com.example.ui.components.ThermalCameraView
import com.example.ui.components.ThermalSnapshotHolder
import com.example.ui.components.computeMetricGridSubdivisions
import com.example.ui.theme.JetBrainsMonoFamily
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Clean, distraction-free Bilingual Passive VLF Receiver Screen:
 * - Telemetry strip (Jack/Coil Status, 192kHz & Passband Cutoff, Mag ΔμT, ML Exp Score, RAM %)
 * - Live Viewport (Real-Time CameraX Thermal LUT + VLF Ground Overlay + 3D Tomography + (+ x) Pinpoint + SD Chip)
 * - Live Spectrum Anomaly Analyzer (Post-STFT Signal vs Green Calibrated Soil Baseline)
 * - Honest 4-Category Physical Separation Readout (COND / IRON / VOID / SOIL + Lat/Lon scale + Alt + Steps)
 * - Bottom 3-Button Bar: START/STOP · CALIBRATE · PINPOINT (+ x)
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PassiveScreen(
    uiState: PassiveUiState,
    hasCameraPermission: Boolean,
    snapshotHolder: ThermalSnapshotHolder? = null,
    onToggleStartStop: () -> Unit,
    onCalibrate: () -> Unit,
    onTogglePinpoint: () -> Unit = {},
    onStartPinpointWithGrid: (Float) -> Unit = { onTogglePinpoint() },
    onUpdateMetricGridSize: (Float) -> Unit = {},
    onConfirmPendingLock: () -> Unit = {},
    onDiscardPendingLock: () -> Unit = {},
    onDeleteConfirmedLock: (Long) -> Unit = {},
    onToggle3DFullView: () -> Unit = {},
    onDiagnosticTap: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val metrics = uiState.metrics
    val settings = uiState.settings
    val bilingual = settings.bilingualUi
    val pinpoint = uiState.pinpointState
    var showSdSheet by remember { mutableStateOf(false) }
    var showMetricGridDialog by remember { mutableStateOf(false) }

    val alarmBorderColor by animateColorAsState(
        targetValue = when {
            metrics.internalMicBlocked -> Color(0xFFEF4444)
            metrics.antennaBlocked -> Color(0xFF475569)
            metrics.alarmActive -> metrics.anomalyCategory.accentColor
            metrics.radiusDetected -> Color(0xFFFBBF24)
            else -> Color(0xFF233042)
        },
        label = "alarmBorder"
    )

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // 1. Telemetry Header Strip
        Surface(
            color = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(14.dp))
        ) {
            Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(9.dp)
                                .clip(CircleShape)
                                .background(
                                    when {
                                        metrics.internalMicBlocked -> Color(0xFFEF4444)
                                        uiState.isCalibrating -> MaterialTheme.colorScheme.primary
                                        metrics.antennaBlocked -> Color(0xFF94A3B8)
                                        metrics.alarmActive -> metrics.anomalyCategory.accentColor
                                        metrics.radiusDetected -> Color(0xFFFBBF24)
                                        metrics.isCalibrated -> Color(0xFF10B981)
                                        else -> Color(0xFF64748B)
                                    }
                                )
                        )
                        val statusTitle = when {
                            metrics.internalMicBlocked ->
                                if (bilingual) "قفل میکروفن داخلی فعال 🔒 (کویل وصل نیست)"
                                else "Internal Mic Locked 🔒 (No Coil)"
                            uiState.isCalibrating || (!metrics.isCalibrated && uiState.isScanning) ->
                                if (bilingual) metrics.autoCalibStage.persianName else metrics.autoCalibStage.englishName
                            !uiState.isScanning && metrics.isCalibrated ->
                                if (bilingual) "کویل ۳.۵mm آماده استارت ✓ (میکروفن قفل 🔒)"
                                else "Coil 3.5mm Ready ✓ (Mic Locked 🔒)"
                            !uiState.isScanning ->
                                if (bilingual) "آماده به کار (کویل ۷۵ دور · تمام اتومات 🔒)"
                                else "Standby (75T Coil · Full Auto 🔒)"
                            metrics.motionFrozen ->
                                if (bilingual) "قفل ضدتکان شتاب‌سنج" else "Shake Freeze"
                            metrics.alarmActive ->
                                metrics.anomalyCategory.displayLabel(bilingual)
                            metrics.radiusDetected ->
                                if (bilingual) "هشدار نزدیک هدف" else "Target Halo"
                            else ->
                                if (bilingual) "اسکن پسیو زنده (کویل ۳.۵mm · میکروفن قفل 🔒)"
                                else "Scanning (Coil 3.5mm · Mic Locked 🔒)"
                        }
                        Text(
                            text = statusTitle,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    val cutoffKhz = (metrics.jackCutoffHz / 1000f).toInt()
                    val magStr = if (metrics.hasMagnetometer) {
                        String.format(Locale.US, "ΔμT %+.1f", metrics.magFluxDeltaUt)
                    } else {
                        "NO MAG"
                    }
                    Text(
                        text = "${metrics.actualSampleRate / 1000}k(${cutoffKhz}k) · $magStr · ML ${metrics.learnedExperienceCycles} · ${metrics.ramUsagePercent}%",
                        fontFamily = JetBrainsMonoFamily,
                        fontSize = 10.sp,
                        color = when {
                            metrics.internalMicBlocked -> MaterialTheme.colorScheme.error
                            metrics.isJackConnected -> Color(0xFF10B981)
                            else -> MaterialTheme.colorScheme.secondary
                        }
                    )
                }

                if ((uiState.isCalibrating || uiState.isScanning) && !metrics.isCalibrated && !metrics.antennaBlocked) {
                    Spacer(modifier = Modifier.height(6.dp))
                    LinearProgressIndicator(
                        progress = { (metrics.calibProgress.toFloat() / metrics.calibTarget.coerceAtLeast(1)).coerceIn(0f, 1f) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(4.dp)
                            .clip(RoundedCornerShape(2.dp)),
                        color = MaterialTheme.colorScheme.primary,
                        trackColor = MaterialTheme.colorScheme.surfaceVariant
                    )
                }
            }
        }

        // 2. Main Viewport: CameraX Real-Time Thermal LUT + VLF Ground Overlay + 3D + (+ x) Pinpoint
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .border(1.5.dp, alarmBorderColor, RoundedCornerShape(18.dp))
        ) {
            when (settings.viewMode) {
                PassiveViewMode.THERMAL_CAMERA -> {
                    ThermalCameraView(
                        metrics = metrics,
                        grid = uiState.grid,
                        pinpointState = pinpoint,
                        palette = settings.thermalPalette,
                        blendAlpha = settings.thermalBlendAlpha,
                        thermalCameraLutEnabled = settings.thermalCameraLutEnabled,
                        bilingualUi = bilingual,
                        hasCameraPermission = hasCameraPermission,
                        snapshotHolder = snapshotHolder,
                        onEditMetricGrid = { showMetricGridDialog = true },
                        modifier = Modifier.fillMaxSize()
                    )
                }
                PassiveViewMode.SURFACE_3D -> {
                    Subsurface3DView(
                        grid = uiState.grid,
                        threshold = metrics.effectiveThreshold,
                        modifier = Modifier.fillMaxSize()
                    )
                }
                PassiveViewMode.HYBRID_SPLIT -> {
                    Column(modifier = Modifier.fillMaxSize()) {
                        ThermalCameraView(
                            metrics = metrics,
                            grid = uiState.grid,
                            pinpointState = pinpoint,
                            palette = settings.thermalPalette,
                            blendAlpha = settings.thermalBlendAlpha,
                            thermalCameraLutEnabled = settings.thermalCameraLutEnabled,
                            bilingualUi = bilingual,
                            hasCameraPermission = hasCameraPermission,
                            snapshotHolder = snapshotHolder,
                            onEditMetricGrid = { showMetricGridDialog = true },
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                        )
                        Subsurface3DView(
                            grid = uiState.grid,
                            threshold = metrics.effectiveThreshold,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                        )
                    }
                }
            }

            // Top-Start Compass & Coil-Jack Match Pill
            Column(
                verticalArrangement = Arrangement.spacedBy(5.dp),
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(10.dp)
            ) {
                MiniAntennaCompass(
                    headingDeg = metrics.headingDeg,
                    isJackConnected = metrics.isJackConnected,
                    internalMicBlocked = metrics.internalMicBlocked,
                    isScanning = uiState.isScanning,
                    sampleRate = metrics.actualSampleRate,
                    bilingual = bilingual
                )
            }

            // Top-End 10GB MicroSD Saved Locks Chip + Forward/Return Status Pill
            Column(
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(5.dp),
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(10.dp)
            ) {
                Surface(
                    color = Color(0xC20B0F14),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier
                        .border(
                            1.dp,
                            if (uiState.sdStatus.mounted) Color(0x9910B981) else Color(0x99F59E0B),
                            RoundedCornerShape(10.dp)
                        )
                        .clickable { showSdSheet = true }
                        .minimumInteractiveComponentSize()
                        .testTag("sd_storage_chip")
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.SdStorage,
                            contentDescription = if (bilingual) "حافظه MicroSD" else "MicroSD Storage",
                            tint = if (uiState.sdStatus.mounted) Color(0xFF10B981) else Color(0xFFF59E0B),
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = if (uiState.sdStatus.mounted) {
                                if (bilingual) "SD ${uiState.sdStatus.savedCount} قفل" else "SD ${uiState.sdStatus.savedCount} Locks"
                            } else {
                                if (bilingual) "SD متصل نیست" else "No MicroSD"
                            },
                            fontFamily = JetBrainsMonoFamily,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFFE2E8F0)
                        )
                    }
                }

                if (metrics.forwardReturnPhase != ForwardReturnPhase.SEARCHING) {
                    val frColor = when (metrics.forwardReturnPhase) {
                        ForwardReturnPhase.CROSS_PLUS_AUTO -> Color(0xFF10B981)
                        ForwardReturnPhase.READY_RETURN -> Color(0xFF38BDF8)
                        ForwardReturnPhase.FORWARD_BEEP -> Color(0xFFFBBF24)
                        else -> Color(0xFF94A3B8)
                    }
                    Surface(
                        color = Color(0xCC0B0F14),
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.border(1.dp, frColor.copy(alpha = 0.8f), RoundedCornerShape(8.dp))
                    ) {
                        Text(
                            text = if (bilingual) metrics.forwardReturnPhase.persianName else metrics.forwardReturnPhase.englishName,
                            fontSize = 9.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = frColor,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                        )
                    }
                }
            }

            // Floating Mini 3D Subsurface Tomography Card
            if (settings.viewMode == PassiveViewMode.THERMAL_CAMERA) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(10.dp)
                        .width(126.dp)
                        .height(96.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .border(1.dp, Color(0x9938BDF8), RoundedCornerShape(12.dp))
                        .clickable { onToggle3DFullView() }
                        .testTag("passive_mini_3d_overlay")
                ) {
                    Subsurface3DView(
                        grid = uiState.grid,
                        threshold = metrics.effectiveThreshold,
                        containerColor = Color(0xBD070B10),
                        modifier = Modifier.fillMaxSize()
                    )
                    Surface(
                        color = Color(0xB30B0F14),
                        shape = RoundedCornerShape(bottomEnd = 8.dp),
                        modifier = Modifier.align(Alignment.TopStart)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.ViewInAr,
                                contentDescription = "3D View",
                                tint = Color(0xFF38BDF8),
                                modifier = Modifier.size(11.dp)
                            )
                            Text(
                                text = if (bilingual) "سه‌بعدی ↗" else "3D ↗",
                                fontSize = 9.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color(0xFFE0F2FE)
                            )
                        }
                    }
                }
            } else if (settings.viewMode == PassiveViewMode.SURFACE_3D) {
                Surface(
                    color = Color(0xCC0B0F14),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(10.dp)
                        .border(1.dp, Color(0x9938BDF8), RoundedCornerShape(10.dp))
                        .clickable { onToggle3DFullView() }
                        .testTag("passive_back_to_camera_badge")
                ) {
                    Text(
                        text = if (bilingual) "بازگشت به دوربین حرارتی ↙" else "Back to Thermal Cam ↙",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFF38BDF8),
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }
            }
        }

        // 3. Real-Time 192kHz / Post-STFT Signal Spectrum Analyzer (Live vs Green Calibrated Soil Baseline)
        SpectrumAnomalyBar(
            liveBins = metrics.spectrumPreview,
            soilBaseline = metrics.soilBaselinePreview,
            sampleRateHz = metrics.actualSampleRate,
            jackCutoffHz = metrics.jackCutoffHz,
            isScanning = uiState.isScanning,
            isCalibrated = metrics.isCalibrated,
            anomalyCategory = metrics.anomalyCategory,
            accent = if (metrics.alarmActive || metrics.radiusDetected) metrics.anomalyCategory.accentColor else Color(0xFF38BDF8),
            bilingual = bilingual,
            modifier = Modifier
                .fillMaxWidth()
                .height(82.dp)
        )

        // 3.5 Real-Time Audio Input Stream & Mic Sensitivity Debug Monitor
        AudioInputDebugMonitor(
            diagnostics = uiState.audioDebug,
            bilingual = bilingual,
            onDiagnosticTap = onDiagnosticTap
        )

        // 4. Honest 4-Category Physical Separation Readout Card
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, alarmBorderColor, RoundedCornerShape(14.dp))
        ) {
            Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    MetricCell(
                        label = if (bilingual) "دسته هدف (۴ حالت)" else "Category",
                        value = metrics.anomalyCategory.displayLabel(bilingual),
                        valueColor = metrics.anomalyCategory.accentColor,
                        modifier = Modifier.weight(1.5f)
                    )
                    MetricCell(
                        label = if (bilingual) "فاز/قفل · اطمینان" else "Phase/PLV·Conf",
                        value = "${metrics.phaseShiftDeg.toInt()}° L${(metrics.phaseLockCoherence * 100).toInt()} · ${(metrics.confidence * 100).toInt()}%",
                        valueColor = MaterialTheme.colorScheme.onSurface,
                        mono = true,
                        modifier = Modifier.weight(1.15f)
                    )
                    MetricCell(
                        label = if (bilingual) "عمق (dB)" else "Depth (dB)",
                        value = if (metrics.estDepthCm > 0f) {
                            "${metrics.estDepthCm.toInt()}cm · +${metrics.signalExcessDb.toInt()}dB"
                        } else "--",
                        valueColor = if (metrics.estDepthCm > 0f) metrics.anomalyCategory.accentColor else MaterialTheme.colorScheme.secondary,
                        mono = true,
                        modifier = Modifier.weight(0.85f)
                    )
                    MetricCell(
                        label = "Score",
                        value = String.format(Locale.US, "%.2f", metrics.mahalDistance),
                        valueColor = if (metrics.alarmActive) metrics.anomalyCategory.accentColor else MaterialTheme.colorScheme.onSurfaceVariant,
                        mono = true,
                        modifier = Modifier.weight(0.60f)
                    )
                }
                val latKmPerDeg = metrics.metersPerDegLat / 1000.0
                val lonKmPerDeg = metrics.metersPerDegLon / 1000.0
                val geoStrip = if (bilingual) {
                    String.format(
                        Locale.US,
                        "عرض: %.2f km/° · طول: %.2f km/° · ارتفاع: %.0fm · گام: %d · %s",
                        latKmPerDeg,
                        lonKmPerDeg,
                        metrics.altitudeMeters,
                        metrics.stepCount,
                        if (metrics.gyroAvailable) "Gyro+Acc" else "Acc+Mag"
                    )
                } else {
                    String.format(
                        Locale.US,
                        "Lat: %.2fkm/° · Lon: %.2fkm/° · Alt: %.0fm · Steps: %d · %s",
                        latKmPerDeg,
                        lonKmPerDeg,
                        metrics.altitudeMeters,
                        metrics.stepCount,
                        if (metrics.gyroAvailable) "Gyro+Acc" else "Acc+Mag"
                    )
                }
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = geoStrip,
                    fontFamily = JetBrainsMonoFamily,
                    fontSize = 9.sp,
                    color = Color(0xFF94A3B8),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (metrics.subHint.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = metrics.subHint,
                        fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        uiState.errorMessage?.let { err ->
            Text(
                text = err,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(horizontal = 4.dp)
            )
        }

        // 5. Bottom 3-Button Action Bar: START/STOP · CALIBRATE · PINPOINT (+ x)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = onToggleStartStop,
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (uiState.isScanning) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                ),
                shape = RoundedCornerShape(14.dp),
                contentPadding = PaddingValues(horizontal = 8.dp),
                modifier = Modifier
                    .weight(1.05f)
                    .heightIn(min = 54.dp)
                    .testTag("passive_start_stop_button")
            ) {
                Icon(
                    imageVector = if (uiState.isScanning) Icons.Default.Stop else Icons.Default.PlayArrow,
                    contentDescription = if (uiState.isScanning) "Stop" else "Start",
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = if (uiState.isScanning) {
                        if (bilingual) "توقف" else "Stop"
                    } else {
                        if (bilingual) "استارت" else "Start"
                    },
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            OutlinedButton(
                onClick = onCalibrate,
                shape = RoundedCornerShape(14.dp),
                contentPadding = PaddingValues(horizontal = 8.dp),
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 54.dp)
                    .testTag("passive_calibrate_button")
            ) {
                Icon(
                    imageVector = Icons.Default.Balance,
                    contentDescription = "Calibrate",
                    tint = if (metrics.isCalibrated) Color(0xFF10B981) else MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = when {
                        uiState.isCalibrating -> if (bilingual) "کالیبره..." else "Calib..."
                        metrics.isCalibrated -> if (bilingual) "کالیبره ✓" else "Calib ✓"
                        else -> if (bilingual) "کالیبره" else "Calibrate"
                    },
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (metrics.isCalibrated) Color(0xFF10B981) else MaterialTheme.colorScheme.secondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            val pinpointActive = pinpoint.active || metrics.forwardReturnPhase == ForwardReturnPhase.CROSS_PLUS_AUTO
            Button(
                onClick = {
                    if (pinpoint.active) {
                        onTogglePinpoint()
                    } else {
                        showMetricGridDialog = true
                    }
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (pinpointActive) Color(0xFFD97706) else Color(0xFF0F293A),
                    contentColor = Color.White
                ),
                shape = RoundedCornerShape(14.dp),
                contentPadding = PaddingValues(horizontal = 8.dp),
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 54.dp)
                    .border(
                        1.dp,
                        if (pinpointActive) Color(0xFFFBBF24) else Color(0xFF38BDF8),
                        RoundedCornerShape(14.dp)
                    )
                    .testTag("passive_pinpoint_button")
            ) {
                Icon(
                    imageVector = Icons.Default.MyLocation,
                    contentDescription = if (bilingual) "اسکن نقطه‌زن" else "Pinpoint +x",
                    tint = if (pinpointActive) Color.White else Color(0xFF38BDF8),
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = if (pinpoint.active) {
                        if (bilingual) "توقف + ×" else "Stop + ×"
                    } else {
                        if (bilingual) "اسکن + ×" else "Scan + ×"
                    },
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }

    // Triple-Confirmation Overlay Dialog before writing any lock to 10GB SD + ML Brain
    uiState.pendingLockCandidate?.let { cand ->
        TripleConfirmLockDialog(
            candidate = cand,
            sdStatus = uiState.sdStatus,
            bilingual = bilingual,
            onConfirm = onConfirmPendingLock,
            onDiscard = onDiscardPendingLock
        )
    }

    // 10GB MicroSD Saved Real Locks Bottom Sheet
    if (showSdSheet) {
        ModalBottomSheet(
            onDismissRequest = { showSdSheet = false },
            containerColor = MaterialTheme.colorScheme.surface
        ) {
            ConfirmedLocksBottomSheetContent(
                sdStatus = uiState.sdStatus,
                locks = uiState.confirmedLocks,
                bilingual = bilingual,
                onDeleteLock = onDeleteConfirmedLock
            )
        }
    }

    // User-Controlled Metric Alignment Grid Dialog (1x1m, 2x2m, or any custom size) for + x Scan
    if (showMetricGridDialog) {
        MetricGridConfigDialog(
            initialMeters = if (pinpoint.active) pinpoint.gridSizeMeters else settings.pinpointGridSizeMeters,
            isEditingActiveScan = pinpoint.active,
            bilingual = bilingual,
            onDismiss = { showMetricGridDialog = false },
            onConfirmMeters = { meters ->
                showMetricGridDialog = false
                if (pinpoint.active) {
                    onUpdateMetricGridSize(meters)
                } else {
                    onStartPinpointWithGrid(meters)
                }
            }
        )
    }
}

@Composable
private fun MetricGridConfigDialog(
    initialMeters: Float,
    isEditingActiveScan: Boolean,
    bilingual: Boolean,
    onDismiss: () -> Unit,
    onConfirmMeters: (Float) -> Unit
) {
    var inputText by remember(initialMeters) {
        mutableStateOf(
            if (initialMeters % 1f == 0f) initialMeters.toInt().toString()
            else String.format(Locale.US, "%.1f", initialMeters)
        )
    }
    val parsed = inputText.replace(',', '.').toFloatOrNull()
    val validMeters = parsed?.coerceIn(0.5f, 25f)
    val previewMeters = validMeters ?: initialMeters.coerceIn(0.5f, 25f)
    val subDivs = computeMetricGridSubdivisions(previewMeters)
    val cellMeters = previewMeters / subDivs

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF0E1722),
        icon = {
            Icon(
                imageVector = Icons.Default.GridOn,
                contentDescription = null,
                tint = Color(0xFF38BDF8)
            )
        },
        title = {
            Text(
                text = if (bilingual) "تنظیم شبکه متری اسکن (+ ×)" else "Metric Alignment Grid (+ ×)",
                fontWeight = FontWeight.Bold,
                color = Color(0xFFE2E8F0)
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = if (bilingual) {
                        "ابعاد شبکه متری را روی پیش‌نمایش دوربین انتخاب یا وارد کنید تا ترازبندی الگوهای + و × و نقطه وسط پرقدرت با دقت انجام شود:"
                    } else {
                        "Select or enter the metric grid size projected on the camera preview to align + and × scans and pinpoint the strongest center:"
                    },
                    fontSize = 12.sp,
                    color = Color(0xFF94A3B8)
                )

                val presets = listOf(1.0f, 2.0f, 3.0f, 5.0f)
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    presets.forEach { preset ->
                        val selected = validMeters != null && kotlin.math.abs(validMeters - preset) < 0.05f
                        FilterChip(
                            selected = selected,
                            onClick = { inputText = preset.toInt().toString() },
                            label = {
                                Text(
                                    text = "${preset.toInt()}×${preset.toInt()}m",
                                    fontFamily = JetBrainsMonoFamily,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = Color(0xFF0284C7),
                                selectedLabelColor = Color.White,
                                containerColor = Color(0xFF162231),
                                labelColor = Color(0xFFCBD5E1)
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .minimumInteractiveComponentSize()
                                .testTag("grid_preset_${preset.toInt()}m")
                        )
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    OutlinedButton(
                        onClick = {
                            val next = (previewMeters - 0.5f).coerceIn(0.5f, 25f)
                            inputText = if (next % 1f == 0f) next.toInt().toString() else String.format(Locale.US, "%.1f", next)
                        },
                        contentPadding = PaddingValues(horizontal = 10.dp),
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("grid_step_minus")
                    ) {
                        Text("-0.5", fontFamily = JetBrainsMonoFamily, fontWeight = FontWeight.Bold)
                    }

                    OutlinedTextField(
                        value = inputText,
                        onValueChange = { raw ->
                            if (raw.length <= 6) inputText = raw
                        },
                        singleLine = true,
                        label = {
                            Text(if (bilingual) "اندازه (متر)" else "Size (meters)", fontSize = 11.sp)
                        },
                        suffix = { Text("m", fontFamily = JetBrainsMonoFamily) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        isError = validMeters == null,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("metric_grid_size_input")
                    )

                    OutlinedButton(
                        onClick = {
                            val next = (previewMeters + 0.5f).coerceIn(0.5f, 25f)
                            inputText = if (next % 1f == 0f) next.toInt().toString() else String.format(Locale.US, "%.1f", next)
                        },
                        contentPadding = PaddingValues(horizontal = 10.dp),
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("grid_step_plus")
                    ) {
                        Text("+0.5", fontFamily = JetBrainsMonoFamily, fontWeight = FontWeight.Bold)
                    }
                }

                Surface(
                    color = Color(0xFF132030),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, Color(0x5538BDF8), RoundedCornerShape(10.dp))
                ) {
                    val dimLabel = if (previewMeters % 1f == 0f) {
                        "${previewMeters.toInt()}×${previewMeters.toInt()} m"
                    } else {
                        String.format(Locale.US, "%.1f×%.1f m", previewMeters, previewMeters)
                    }
                    Text(
                        text = if (bilingual) {
                            String.format(
                                Locale.US,
                                "شبکه دوربین: %s · %d×%d خانه (%.2fm/خانه) · محدوده مجاز ۰.۵ تا ۲۵ متر",
                                dimLabel, subDivs, subDivs, cellMeters
                            )
                        } else {
                            String.format(
                                Locale.US,
                                "Camera Grid: %s · %d×%d cells (%.2fm/cell) · Range 0.5–25m",
                                dimLabel, subDivs, subDivs, cellMeters
                            )
                        },
                        fontFamily = JetBrainsMonoFamily,
                        fontSize = 10.sp,
                        color = Color(0xFF7DD3FC),
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp)
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { validMeters?.let(onConfirmMeters) },
                enabled = validMeters != null,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0284C7)),
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .testTag("metric_grid_confirm_button")
            ) {
                Text(
                    text = when {
                        isEditingActiveScan && bilingual -> "اعمال روی شبکه"
                        isEditingActiveScan -> "Apply Grid"
                        bilingual -> "شروع اسکن + ×"
                        else -> "Start + × Scan"
                    },
                    fontWeight = FontWeight.Bold
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.minimumInteractiveComponentSize()
            ) {
                Text(if (bilingual) "انصراف" else "Cancel")
            }
        }
    )
}

@Composable
private fun TripleConfirmLockDialog(
    candidate: PendingLockCandidate,
    sdStatus: SdStorageStatus,
    bilingual: Boolean,
    onConfirm: () -> Unit,
    onDiscard: () -> Unit
) {
    val safeBmp = remember(candidate.id, candidate.thermalSnapshot) {
        candidate.thermalSnapshot?.takeIf { !it.isRecycled }
    }
    AlertDialog(
        onDismissRequest = onDiscard,
        containerColor = Color(0xFF0E1722),
        title = {
            Text(
                text = if (bilingual) "تایید قفل هدف واقعی (+ ×)" else "Confirm Target Lock (+ ×)",
                fontWeight = FontWeight.Bold,
                color = candidate.anomalyCategory.accentColor
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (safeBmp != null) {
                    Image(
                        bitmap = safeBmp.asImageBitmap(),
                        contentDescription = if (bilingual) "تصویر حرارتی قفل هدف" else "Target Thermal Snapshot",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(150.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .border(1.dp, candidate.anomalyCategory.accentColor, RoundedCornerShape(12.dp))
                    )
                }

                Text(
                    text = "${candidate.anomalyCategory.displayLabel(bilingual)} (${candidate.targetClass.shortCode})",
                    fontWeight = FontWeight.Bold,
                    color = candidate.anomalyCategory.accentColor,
                    fontSize = 14.sp
                )

                val statsText = String.format(
                    Locale.US,
                    "Score %.2f · Depth %.0f cm · Phase %+.0f° · PLV %d%% · Axes %d/4",
                    candidate.peakMahal,
                    candidate.estDepthCm,
                    candidate.phaseShiftDeg,
                    (candidate.phaseLockCoherence * 100f).toInt(),
                    candidate.axesConfirmed
                )
                Text(
                    text = statsText,
                    fontFamily = JetBrainsMonoFamily,
                    fontSize = 11.sp,
                    color = Color(0xFFE2E8F0)
                )

                val geoLine = candidate.utm?.let { u ->
                    String.format(
                        Locale.US,
                        "UTM %d%c E%.0f N%.0f · Alt %.0fm\nLat %.2fkm/° · Lon %.2fkm/° · Steps %d",
                        u.zoneNumber,
                        u.hemisphereLetter,
                        u.easting,
                        u.northing,
                        u.altitudeMeters,
                        candidate.metersPerDegLat / 1000.0,
                        candidate.metersPerDegLon / 1000.0,
                        candidate.stepCount
                    )
                } ?: String.format(
                    Locale.US,
                    "Lat %.2fkm/° · Lon %.2fkm/° · ΔμT %+.1f · Steps %d",
                    candidate.metersPerDegLat / 1000.0,
                    candidate.metersPerDegLon / 1000.0,
                    candidate.magFluxDeltaUt,
                    candidate.stepCount
                )
                Text(
                    text = geoLine,
                    fontFamily = JetBrainsMonoFamily,
                    fontSize = 10.sp,
                    color = Color(0xFF94A3B8)
                )

                if (!sdStatus.mounted) {
                    Text(
                        text = if (bilingual) {
                            "⚠️ کارت حافظه خارجی (microSD 10GB) متصل نیست؛ تایید فقط یادگیری ML را به‌روزرسانی می‌کند."
                        } else {
                            "⚠️ External microSD not mounted; confirming updates ML only."
                        },
                        fontSize = 11.sp,
                        color = Color(0xFFFBBF24)
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF10B981)),
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("confirm_pending_lock_button")
            ) {
                Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(4.dp))
                Text(if (bilingual) "تایید و ذخیره ✓" else "Confirm & Save ✓", fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            OutlinedButton(
                onClick = onDiscard,
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("discard_pending_lock_button")
            ) {
                Icon(Icons.Default.Close, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(4.dp))
                Text(if (bilingual) "رد ✕" else "Discard ✕")
            }
        }
    )
}

@Composable
private fun ConfirmedLocksBottomSheetContent(
    sdStatus: SdStorageStatus,
    locks: List<ConfirmedLockRecord>,
    bilingual: Boolean,
    onDeleteLock: (Long) -> Unit
) {
    val dateFmt = remember { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US) }
    val usedMb = sdStatus.usedBytes / (1024f * 1024f)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = if (bilingual) "قفل‌های واقعی تایید شده (MicroSD 10GB)" else "Confirmed Target Locks (10GB MicroSD)",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = String.format(Locale.US, "%.1f MB / 10 GB", usedMb),
                fontFamily = JetBrainsMonoFamily,
                fontSize = 11.sp,
                color = if (sdStatus.mounted) Color(0xFF10B981) else Color(0xFFF59E0B)
            )
        }

        Text(
            text = sdStatus.pathLabel,
            fontFamily = JetBrainsMonoFamily,
            fontSize = 10.sp,
            color = Color(0xFF94A3B8)
        )

        if (locks.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 28.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = if (bilingual) {
                        "هنوز هیچ قفل تایید‌شده‌ای ذخیره نشده است (فقط بعد از + × و تایید شما ثبت می‌شود)."
                    } else {
                        "No confirmed target locks saved yet."
                    },
                    fontSize = 12.sp,
                    color = Color(0xFF94A3B8)
                )
            }
        } else {
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 380.dp)
                    .padding(bottom = 16.dp)
            ) {
                items(locks, key = { it.id }) { rec ->
                    val bmp = remember(rec.imagePath) {
                        rec.imagePath?.let { p -> runCatching { BitmapFactory.decodeFile(p) }.getOrNull() }
                    }
                    Surface(
                        color = Color(0xFF0A121C),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(1.dp, rec.anomalyCategory.accentColor.copy(alpha = 0.6f), RoundedCornerShape(12.dp))
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.padding(10.dp)
                        ) {
                            if (bmp != null) {
                                Image(
                                    bitmap = bmp.asImageBitmap(),
                                    contentDescription = "Lock Thumbnail",
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier
                                        .size(64.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                )
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = rec.anomalyCategory.displayLabel(bilingual),
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 12.sp,
                                    color = rec.anomalyCategory.accentColor,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = String.format(
                                        Locale.US,
                                        "Score %.2f · %.0f cm · PLV %d%% · %s",
                                        rec.peakMahal,
                                        rec.estDepthCm,
                                        (rec.phaseLockCoherence * 100f).toInt(),
                                        dateFmt.format(Date(rec.timestampMs))
                                    ),
                                    fontFamily = JetBrainsMonoFamily,
                                    fontSize = 10.sp,
                                    color = Color(0xFFE2E8F0)
                                )
                                rec.utm?.let { u ->
                                    Text(
                                        text = String.format(
                                            Locale.US,
                                            "UTM %d%c E%.0f N%.0f · Alt %.0fm",
                                            u.zoneNumber,
                                            u.hemisphereLetter,
                                            u.easting,
                                            u.northing,
                                            u.altitudeMeters
                                        ),
                                        fontFamily = JetBrainsMonoFamily,
                                        fontSize = 9.5.sp,
                                        color = Color(0xFF94A3B8)
                                    )
                                }
                            }
                            IconButton(
                                onClick = { onDeleteLock(rec.id) },
                                modifier = Modifier.minimumInteractiveComponentSize()
                            ) {
                                Icon(
                                    imageVector = Icons.Default.DeleteOutline,
                                    contentDescription = if (bilingual) "حذف قفل" else "Delete lock",
                                    tint = Color(0xFFEF4444)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SpectrumAnomalyBar(
    liveBins: FloatArray,
    soilBaseline: FloatArray,
    sampleRateHz: Int,
    jackCutoffHz: Float,
    isScanning: Boolean,
    isCalibrated: Boolean,
    anomalyCategory: AnomalyCategory,
    accent: Color,
    bilingual: Boolean,
    modifier: Modifier = Modifier
) {
    val peakHold = remember { FloatArray(48) }
    val stats = remember(liveBins, soilBaseline, isScanning) {
        var maxPosDelta = 0f
        var maxNegDelta = 0f
        var peakVal = 0f
        var peakIdx = 0
        val n = min(48, liveBins.size)
        for (i in 0 until n) {
            val v = liveBins[i].coerceIn(0f, 1f)
            val b = soilBaseline.getOrElse(i) { 0f }.coerceIn(0f, 1f)
            val d = v - b
            if (d > maxPosDelta) maxPosDelta = d
            if (-d > maxNegDelta) maxNegDelta = -d
            if (v > peakVal) {
                peakVal = v
                peakIdx = i
            }
            peakHold[i] = if (isScanning) {
                val decayed = peakHold[i] * 0.92f
                if (v > decayed) v else decayed
            } else {
                peakHold[i] * 0.86f
            }
        }
        Triple(maxPosDelta, maxNegDelta, Pair(peakVal, peakIdx))
    }

    val maxPosPct = (stats.first * 100f).toInt()
    val maxNegPct = (stats.second * 100f).toInt()
    val peakVal = stats.third.first
    val peakIdx = stats.third.second
    val srKhz = (sampleRateHz / 1000).coerceAtLeast(48)
    val cutoffKhz = (jackCutoffHz / 1000f).toInt().coerceIn(18, srKhz / 2)
    val band1Khz = (cutoffKhz * 0.03f).coerceAtLeast(1f)
    val band2Khz = (cutoffKhz * 0.16f).toInt().coerceAtLeast(3)
    val band3Khz = (cutoffKhz * 0.45f).toInt().coerceAtLeast(8)

    Surface(
        color = Color(0xFF08101A),
        shape = RoundedCornerShape(14.dp),
        modifier = modifier.border(1.dp, Color(0xFF1E293B), RoundedCornerShape(14.dp))
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 8.dp, vertical = 4.dp)
        ) {
            // Top micro HUD row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (bilingual) {
                        "طیف ${srKhz}kHz (سبز: خاک · آبی: حفره)"
                    } else {
                        "${srKhz}kHz Spectrum (Green: Soil)"
                    },
                    fontSize = 9.sp,
                    color = Color(0xFF94A3B8),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )

                val deltaText = when {
                    !isScanning && !isCalibrated -> if (bilingual) "آماده نمایش" else "STANDBY"
                    anomalyCategory == AnomalyCategory.VOID_DIELECTRIC || maxNegPct > maxPosPct + 5 ->
                        "-$maxNegPct% · ${cutoffKhz}k"
                    maxPosPct > 3 -> "+$maxPosPct% · ${cutoffKhz}k"
                    else -> "±0% · ${cutoffKhz}kHz"
                }
                Text(
                    text = deltaText,
                    fontFamily = JetBrainsMonoFamily,
                    fontSize = 9.sp,
                    fontWeight = FontWeight.Bold,
                    color = when {
                        anomalyCategory == AnomalyCategory.VOID_DIELECTRIC || maxNegPct > maxPosPct + 5 ->
                            Color(0xFF22D3EE)
                        maxPosPct > 8 -> accent
                        isCalibrated -> Color(0xFF10B981)
                        else -> Color(0xFF64748B)
                    }
                )
            }

            // Real-time Compose Canvas Spectrum Analyzer
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(vertical = 2.dp)
                    .testTag("live_spectrum_canvas")
            ) {
                val n = liveBins.size
                if (n < 2) return@Canvas
                val w = size.width
                val h = size.height
                val stepX = w / (n - 1).coerceAtLeast(1)

                // Horizontal subtle dB guide lines
                val gridColor = Color(0x1E94A3B8)
                for (frac in floatArrayOf(0.25f, 0.50f, 0.75f)) {
                    val y = h * frac
                    drawLine(gridColor, Offset(0f, y), Offset(w, y), strokeWidth = 1f)
                }

                // 4-band vertical separators (B1 Low/Fe | B2 Mid | B3 Eddy | B4 Skin/Void)
                val dashEffect = PathEffect.dashPathEffect(floatArrayOf(4f, 4f), 0f)
                val dividerColor = Color(0x3864748B)
                for (bandDiv in floatArrayOf(0.25f, 0.50f, 0.75f)) {
                    val x = w * bandDiv
                    drawLine(
                        color = dividerColor,
                        start = Offset(x, 0f),
                        end = Offset(x, h),
                        strokeWidth = 1f,
                        pathEffect = dashEffect
                    )
                }

                // Shaded Positive Surge polygon (live > soil)
                val posFillPath = Path().apply {
                    for (i in 0 until n) {
                        val lv = liveBins[i].coerceIn(0f, 1f)
                        val bv = soilBaseline.getOrElse(i) { 0f }.coerceIn(0f, 1f)
                        val topY = h * (1f - maxOf(lv, bv))
                        val x = i * stepX
                        if (i == 0) moveTo(x, topY) else lineTo(x, topY)
                    }
                    for (i in n - 1 downTo 0) {
                        val bv = soilBaseline.getOrElse(i) { 0f }.coerceIn(0f, 1f)
                        val baseY = h * (1f - bv)
                        lineTo(i * stepX, baseY)
                    }
                    close()
                }
                drawPath(
                    path = posFillPath,
                    brush = Brush.verticalGradient(
                        colors = listOf(accent.copy(alpha = 0.42f), accent.copy(alpha = 0.05f)),
                        startY = 0f,
                        endY = h
                    )
                )

                // Shaded Negative Dielectric / Void Attenuation pocket (live < soil)
                val negFillPath = Path().apply {
                    for (i in 0 until n) {
                        val lv = liveBins[i].coerceIn(0f, 1f)
                        val bv = soilBaseline.getOrElse(i) { 0f }.coerceIn(0f, 1f)
                        val lowY = h * (1f - minOf(lv, bv))
                        val x = i * stepX
                        if (i == 0) moveTo(x, lowY) else lineTo(x, lowY)
                    }
                    for (i in n - 1 downTo 0) {
                        val bv = soilBaseline.getOrElse(i) { 0f }.coerceIn(0f, 1f)
                        val baseY = h * (1f - bv)
                        lineTo(i * stepX, baseY)
                    }
                    close()
                }
                drawPath(
                    path = negFillPath,
                    color = Color(0x4722D3EE)
                )

                // Decaying Peak-Hold Envelope Trace
                val peakPath = Path()
                for (i in 0 until min(n, peakHold.size)) {
                    val y = h * (1f - peakHold[i].coerceIn(0f, 1f))
                    val x = i * stepX
                    if (i == 0) peakPath.moveTo(x, y) else peakPath.lineTo(x, y)
                }
                drawPath(
                    path = peakPath,
                    color = accent.copy(alpha = 0.40f),
                    style = Stroke(width = 1.2f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(5f, 3f), 0f))
                )

                // Green calibrated Soil Baseline curve
                val basePath = Path()
                for (i in 0 until n) {
                    val v = soilBaseline.getOrElse(i) { 0f }.coerceIn(0f, 1f)
                    val x = i * stepX
                    val y = h * (1f - v)
                    if (i == 0) basePath.moveTo(x, y) else basePath.lineTo(x, y)
                }
                drawPath(
                    path = basePath,
                    color = Color(0xCC10B981),
                    style = Stroke(width = 2.0f, cap = StrokeCap.Round, join = StrokeJoin.Round)
                )

                // Live smoothed Post-STFT curve
                val livePath = Path()
                for (i in 0 until n) {
                    val v = liveBins[i].coerceIn(0f, 1f)
                    val x = i * stepX
                    val y = h * (1f - v)
                    if (i == 0) livePath.moveTo(x, y) else livePath.lineTo(x, y)
                }
                drawPath(
                    path = livePath,
                    color = accent,
                    style = Stroke(width = 2.6f, cap = StrokeCap.Round, join = StrokeJoin.Round)
                )

                // Live spectral peak marker dot
                if (isScanning && peakVal > 0.06f && peakIdx in 0 until n) {
                    val px = peakIdx * stepX
                    val py = h * (1f - peakVal)
                    drawCircle(color = accent.copy(alpha = 0.28f), radius = 6.5f, center = Offset(px, py))
                    drawCircle(color = Color.White, radius = 2.6f, center = Offset(px, py))
                }
            }

            // Bottom frequency landmarks aligned with 4 geophysical sub-bands
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                val labels = if (bilingual) {
                    listOf(
                        "80Hz",
                        String.format(Locale.US, "%.1fk آهن", band1Khz),
                        "${band2Khz}k آلیاژ",
                        "${band3Khz}k رسانا",
                        "${cutoffKhz}k"
                    )
                } else {
                    listOf(
                        "80Hz",
                        String.format(Locale.US, "%.1fk Fe", band1Khz),
                        "${band2Khz}k Mid",
                        "${band3Khz}k Eddy",
                        "${cutoffKhz}k"
                    )
                }
                labels.forEach { lbl ->
                    Text(
                        text = lbl,
                        fontFamily = JetBrainsMonoFamily,
                        fontSize = 8.sp,
                        color = Color(0xFF64748B)
                    )
                }
            }
        }
    }
}

@Composable
private fun MetricCell(
    label: String,
    value: String,
    valueColor: Color,
    modifier: Modifier = Modifier,
    mono: Boolean = false
) {
    Column(modifier = modifier.padding(horizontal = 2.dp)) {
        Text(
            text = label,
            fontSize = 10.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1
        )
        Text(
            text = value,
            fontFamily = if (mono) JetBrainsMonoFamily else null,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            color = valueColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun MiniAntennaCompass(
    headingDeg: Float,
    isJackConnected: Boolean,
    internalMicBlocked: Boolean,
    isScanning: Boolean,
    sampleRate: Int,
    bilingual: Boolean,
    modifier: Modifier = Modifier
) {
    val activeAccent = when {
        internalMicBlocked -> Color(0xFFEF4444)
        isJackConnected && isScanning -> Color(0xFF10B981)
        isJackConnected -> Color(0xFF06B6D4)
        else -> Color(0xFF94A3B8)
    }
    Surface(
        color = Color(0xB80B0F14),
        shape = RoundedCornerShape(12.dp),
        modifier = modifier.border(1.dp, activeAccent.copy(alpha = 0.75f), RoundedCornerShape(12.dp))
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
        ) {
            Canvas(modifier = Modifier.size(34.dp)) {
                val r = min(size.width, size.height) * 0.45f
                val cx = size.width * 0.5f
                val cy = size.height * 0.5f

                drawCircle(
                    color = activeAccent.copy(alpha = 0.45f),
                    radius = r,
                    center = Offset(cx, cy),
                    style = Stroke(width = 2f)
                )

                val baseAngleRad = (-headingDeg - 90f) * PI.toFloat() / 180f
                val nX = cx + cos(baseAngleRad) * (r * 0.82f)
                val nY = cy + sin(baseAngleRad) * (r * 0.82f)
                val sX = cx - cos(baseAngleRad) * (r * 0.65f)
                val sY = cy - sin(baseAngleRad) * (r * 0.65f)
                val perpX = -sin(baseAngleRad) * 4f
                val perpY = cos(baseAngleRad) * 4f

                val northTri = Path().apply {
                    moveTo(nX, nY); lineTo(cx + perpX, cy + perpY); lineTo(cx - perpX, cy - perpY); close()
                }
                drawPath(northTri, color = if (isJackConnected) Color(0xFFEF4444) else Color(0xFF94A3B8))

                val southTri = Path().apply {
                    moveTo(sX, sY); lineTo(cx + perpX, cy + perpY); lineTo(cx - perpX, cy - perpY); close()
                }
                drawPath(southTri, color = activeAccent.copy(alpha = 0.85f))
                drawCircle(Color.White, radius = 2.2f, center = Offset(cx, cy))
            }

            Column {
                Text(
                    text = "${headingDeg.toInt()}°",
                    fontFamily = JetBrainsMonoFamily,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = activeAccent
                )
                Text(
                    text = when {
                        internalMicBlocked -> if (bilingual) "میکروفن قفل 🔒" else "MIC LOCKED 🔒"
                        isJackConnected && isScanning -> if (bilingual) "کویل ۳.۵mm ✓" else "COIL 3.5mm ✓"
                        isJackConnected -> if (bilingual) "کویل متصل ✓" else "COIL OK ✓"
                        isScanning -> if (bilingual) "در حال اسکن ✓" else "SCANNING ✓"
                        else -> if (bilingual) "میکروفن قفل 🔒" else "MIC LOCKED 🔒"
                    },
                    fontSize = 9.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFFE2E8F0)
                )
            }
        }
    }
}

@Composable
private fun AudioInputDebugMonitor(
    diagnostics: AudioDebugDiagnostics,
    bilingual: Boolean,
    onDiagnosticTap: () -> Unit,
    modifier: Modifier = Modifier
) {
    var expanded by remember { mutableStateOf(false) }
    val statusColor = when {
        diagnostics.isOsBlocked -> Color(0xFFEF4444)
        diagnostics.isCaptureActive -> Color(0xFF10B981)
        else -> Color(0xFF38BDF8)
    }
    val sensitivityFraction = ((diagnostics.sensitivityDbfs + 96f) / 96f).coerceIn(0f, 1f)

    Surface(
        color = if (diagnostics.isOsBlocked) Color(0xFF1A0D10) else Color(0xFF0A1118),
        shape = RoundedCornerShape(12.dp),
        modifier = modifier
            .fillMaxWidth()
            .border(1.dp, statusColor.copy(alpha = 0.6f), RoundedCornerShape(12.dp))
            .clickable { onDiagnosticTap() }
            .testTag("audio_debug_monitor")
    ) {
        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = if (diagnostics.isOsBlocked) Icons.Default.MicOff else Icons.Default.GraphicEq,
                        contentDescription = if (bilingual) "دیباگ ورودی صدا" else "Audio Input Monitor",
                        tint = statusColor,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = if (bilingual) {
                            "مانیتور ورودی: ${diagnostics.sensitivityStatus}"
                        } else {
                            "INPUT DBG: ${diagnostics.sensitivityStatus}"
                        },
                        fontFamily = JetBrainsMonoFamily,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = statusColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                IconButton(
                    onClick = { expanded = !expanded },
                    modifier = Modifier
                        .size(28.dp)
                        .minimumInteractiveComponentSize()
                        .testTag("audio_debug_expand_toggle")
                ) {
                    Icon(
                        imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        contentDescription = if (expanded) "Collapse" else "Expand",
                        tint = Color(0xFF94A3B8),
                        modifier = Modifier.size(16.dp)
                    )
                }
            }

            AnimatedVisibility(visible = expanded) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    // Real-time sensitivity dBFS level bar
                    LinearProgressIndicator(
                        progress = { if (diagnostics.isOsBlocked) 0f else sensitivityFraction },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(4.dp)
                            .clip(RoundedCornerShape(2.dp)),
                        color = when {
                            diagnostics.isOsBlocked -> Color(0xFFEF4444)
                            sensitivityFraction > 0.78f -> Color(0xFFF59E0B)
                            else -> Color(0xFF10B981)
                        },
                        trackColor = Color(0xFF1E293B)
                    )

                    Text(
                        text = if (bilingual) {
                            "منبع استریم: ${diagnostics.inputStreamSource} | مسیر: ${diagnostics.routedDeviceName}"
                        } else {
                            "Stream: ${diagnostics.inputStreamSource} | Route: ${diagnostics.routedDeviceName}"
                        },
                        fontFamily = JetBrainsMonoFamily,
                        fontSize = 9.sp,
                        color = Color(0xFFE2E8F0),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )

                    val rmsText = String.format(Locale.US, "%.4f", diagnostics.rawRms)
                    val peakText = String.format(Locale.US, "%.4f", diagnostics.rawPeak)
                    Text(
                        text = "${diagnostics.sampleRateHz / 1000}k ${diagnostics.encodingLabel} · RMS:$rmsText PK:$peakText · Mode:${diagnostics.audioModeLabel} · Mute:${if (diagnostics.osMicMuted) "ON" else "OFF"} · Apps:${diagnostics.activeOtherRecorders} · Unproc:${if (diagnostics.isUnprocessedSupported) "YES" else "NO"}",
                        fontFamily = JetBrainsMonoFamily,
                        fontSize = 8.5.sp,
                        color = Color(0xFF94A3B8),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )

                    if (diagnostics.isOsBlocked && !diagnostics.osBlockReason.isNullOrBlank()) {
                        Text(
                            text = diagnostics.osBlockReason,
                            fontSize = 9.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFFFCA5A5),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

