package com.example.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.passive.model.PassiveSettings
import com.example.passive.model.PassiveViewMode
import com.example.passive.model.ThermalPalette
import com.example.passive.viewmodel.PassiveUiState
import com.example.ui.theme.JetBrainsMonoFamily

/**
 * Minimal, Field-Safe Settings Screen:
 * Zero manual filter sliders, zero STFT/gain/cutoff knobs, zero buffer/RAM buttons, zero log clutter.
 * Exposes ONLY:
 * 1) View Mode, CameraX Thermal LUT Colormap & Palette
 * 2) Built-in Speaker Audio Beep & Battery-Saving Vibration Toggle (OFF by default)
 * 3) Language Mode (Bilingual EN+FA / English)
 * 4) Experiential ML Brain Persistence Status + Reset ML Brain Memory
 * 5) Clear 3D Grid
 */
@Composable
fun SettingsScreen(
    uiState: PassiveUiState,
    onUpdateSettings: ((PassiveSettings) -> PassiveSettings) -> Unit,
    onResetMlBrain: () -> Unit,
    onClearSpatialGrid: () -> Unit,
    modifier: Modifier = Modifier
) {
    val s = uiState.settings
    val bilingual = s.bilingualUi

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text(
            text = if (bilingual) "تنظیمات نمایش و حافظه یادگیری" else "Display & Experiential Brain Settings",
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.primary
        )

        // 1. Display, Thermal LUT & Palette
        SettingsSectionCard(
            title = if (bilingual) "نمایش سه‌بعدی و دوربین حرارتی زنده" else "3D & Live Thermal Camera"
        ) {
            Text(
                text = if (bilingual) "حالت نمایش صفحه پسیو:" else "Viewport Mode:",
                style = MaterialTheme.typography.bodySmall
            )
            Spacer(modifier = Modifier.height(6.dp))
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                PassiveViewMode.entries.forEach { mode ->
                    FilterChip(
                        selected = s.viewMode == mode,
                        onClick = { onUpdateSettings { it.copy(viewMode = mode) } },
                        label = { Text(if (bilingual) mode.persianName else mode.englishName) },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))
            SettingToggleRow(
                title = if (bilingual) "لایه رنگی حرارتی CameraX روی دوربین" else "Real-Time CameraX Thermal LUT",
                subtitle = if (bilingual) "تبدیل نور تصویر زنده به طیف حرارتی هم‌راستا با هدف" else "Renders live luminance thermal colormap over ground view",
                checked = s.thermalCameraLutEnabled,
                onCheckedChange = { c -> onUpdateSettings { it.copy(thermalCameraLutEnabled = c) } }
            )

            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = if (bilingual) "پالت حرارتی (Colormap):" else "Thermal Palette:",
                style = MaterialTheme.typography.bodySmall
            )
            Spacer(modifier = Modifier.height(6.dp))
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                ThermalPalette.entries.forEach { pal ->
                    FilterChip(
                        selected = s.thermalPalette == pal,
                        onClick = { onUpdateSettings { it.copy(thermalPalette = pal) } },
                        label = { Text(if (bilingual) pal.persianName else pal.englishName) },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = if (bilingual) {
                    "شدت ترکیب لایه حرارتی: ${(s.thermalBlendAlpha * 100).toInt()}%"
                } else {
                    "Thermal Blend Opacity: ${(s.thermalBlendAlpha * 100).toInt()}%"
                }
            )
            Slider(
                value = s.thermalBlendAlpha,
                onValueChange = { v -> onUpdateSettings { it.copy(thermalBlendAlpha = v) } },
                valueRange = 0.20f..0.90f
            )

            OutlinedButton(
                onClick = onClearSpatialGrid,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("clear_3d_grid_button")
            ) {
                Icon(Icons.Default.DeleteSweep, contentDescription = null)
                Spacer(modifier = Modifier.width(6.dp))
                Text(if (bilingual) "پاکسازی شبکه سه‌بعدی فعلی" else "Clear 3D Ground Grid")
            }
        }

        // 2. Speaker Audio, Battery-Saver Vibration & Language
        SettingsSectionCard(
            title = if (bilingual) "صدای اسپیکر تبلت، باتری و زبان" else "Speaker Audio, Battery & Language"
        ) {
            SettingToggleRow(
                title = if (bilingual) "صدای بوق تفکیک از اسپیکر تبلت" else "Built-in Speaker Audio Alerts",
                subtitle = if (bilingual) "اجبار خروج صدا از بلندگوی تبلت حتی هنگام اتصال جک کویل ۳.۵mm" else "Routes alerts through tablet loudspeaker even with coil plug inserted",
                checked = s.enableAudioAlert,
                onCheckedChange = { c -> onUpdateSettings { it.copy(enableAudioAlert = c) } }
            )
            SettingToggleRow(
                title = if (bilingual) "ویبره هنگام هشدار (کاهش شارژ باتری)" else "Haptic Vibration Alerts (Battery Usage)",
                subtitle = if (bilingual) "به صورت پیش‌فرض خاموش است تا باتری SM-X115 دوام بیشتری داشته باشد" else "Off by default to maximize tablet battery life",
                checked = s.enableVibrationAlert,
                onCheckedChange = { c -> onUpdateSettings { it.copy(enableVibrationAlert = c) } }
            )
            SettingToggleRow(
                title = if (bilingual) "نمایش دوزبانه (فارسی + English)" else "Bilingual Labels (Persian + English)",
                subtitle = if (bilingual) "غیرفعال شدن این گزینه تمام متون را تمام‌انگلیسی می‌کند" else "Switch off for English-only terminology",
                checked = s.bilingualUi,
                onCheckedChange = { c -> onUpdateSettings { it.copy(bilingualUi = c) } }
            )
        }

        // 3. Persistent Experiential ML Brain
        SettingsSectionCard(
            title = if (bilingual) "حافظه یادگیری خودتجربه‌گر (فقط وزن‌های یادگیری)" else "Experiential ML Brain Memory"
        ) {
            Surface(
                color = Color(0xFF0A141E),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.padding(12.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Psychology,
                        contentDescription = null,
                        tint = Color(0xFF38BDF8)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (bilingual) {
                                "تجربه ML: ${uiState.metrics.learnedExperienceCycles} (${uiState.metrics.calibrationSessionsCount} سفر کالیبره) · " +
                                    if (uiState.mlBrainSavedOnDisk) "ذخیره در حافظه ✓" else "تازه شروع شده"
                            } else {
                                "ML Exp: ${uiState.metrics.learnedExperienceCycles} (${uiState.metrics.calibrationSessionsCount} trips) · " +
                                    if (uiState.mlBrainSavedOnDisk) "Saved on Disk ✓" else "Blank Slate"
                            },
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFFE0F2FE)
                        )
                        Text(
                            text = "${uiState.mlBrainPathLabel} (~1.5 KB weights only · Jack cutoff: ${(uiState.metrics.jackCutoffHz / 1000f).toInt()}kHz)",
                            fontFamily = JetBrainsMonoFamily,
                            fontSize = 10.sp,
                            color = Color(0xFF94A3B8)
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(10.dp))
            OutlinedButton(
                onClick = onResetMlBrain,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("reset_ml_brain_button")
            ) {
                Icon(Icons.Default.RestartAlt, contentDescription = null)
                Spacer(modifier = Modifier.width(6.dp))
                Text(if (bilingual) "بازنشانی حافظه یادگیری ML (شروع از صفر)" else "Reset ML Brain Weights")
            }
        }
    }
}

@Composable
private fun SettingsSectionCard(
    title: String,
    content: @Composable () -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.secondary,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(10.dp))
            content()
        }
    }
}

@Composable
private fun SettingToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 12.dp)
        ) {
            Text(text = title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Text(text = subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
