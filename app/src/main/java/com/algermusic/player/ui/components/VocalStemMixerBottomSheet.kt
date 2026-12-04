package com.algermusic.player.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.algermusic.player.model.VocalStemConfig
import com.algermusic.player.model.VocalStemPreset
import com.algermusic.player.ui.theme.EmeraldAccent
import kotlin.math.roundToInt

/**
 * 实时人声 / 伴奏分轨 DSP 控制面板（中置频段分离，全曲库实时生效）
 */
@Composable
fun VocalStemMixerBottomSheet(
    config: VocalStemConfig,
    onConfigChanged: (VocalStemConfig) -> Unit,
    onDismiss: () -> Unit,
    backdrop: com.kyant.backdrop.Backdrop? = LocalMainBackdrop.current
) {
    AlgerLiquidGlassBottomSheet(
        onDismiss = onDismiss,
        backdrop = backdrop
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "实时人声 / 伴奏分轨 (DSP)",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                    )
                    Text(
                        text = "220Hz~6.5kHz 中置声场分离 · 保留低音鼓点与立体声伴奏",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(
                        onClick = {
                            onConfigChanged(
                                VocalStemConfig(
                                    isEnabled = false,
                                    preset = VocalStemPreset.ORIGINAL,
                                    vocalGain = 1.0f,
                                    accompanimentGain = 1.0f
                                )
                            )
                        }
                    ) {
                        Text("恢复原声", color = EmeraldAccent, fontWeight = FontWeight.SemiBold)
                    }
                    Switch(
                        checked = config.isEnabled,
                        onCheckedChange = { enabled ->
                            onConfigChanged(config.copy(isEnabled = enabled))
                        },
                        colors = SwitchDefaults.colors(checkedTrackColor = EmeraldAccent)
                    )
                }
            }

            // 2×2 快捷预设按钮
            val presets = listOf(
                VocalStemPreset.ORIGINAL,
                VocalStemPreset.ACCOMPANIMENT,
                VocalStemPreset.VOCAL_ONLY,
                VocalStemPreset.VOCAL_BOOST
            )
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                presets.chunked(2).forEach { rowPresets ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        rowPresets.forEach { preset ->
                            val selected = if (preset == VocalStemPreset.ORIGINAL) {
                                !config.isEnabled || config.preset == VocalStemPreset.ORIGINAL
                            } else {
                                config.isEnabled && config.preset == preset
                            }
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(
                                        if (selected) EmeraldAccent.copy(alpha = 0.16f)
                                        else MaterialTheme.colorScheme.surfaceContainer
                                    )
                                    .border(
                                        width = if (selected) 1.dp else 0.6.dp,
                                        color = if (selected) EmeraldAccent else MaterialTheme.colorScheme.outline,
                                        shape = RoundedCornerShape(14.dp)
                                    )
                                    .clickable {
                                        onConfigChanged(
                                            VocalStemConfig(
                                                isEnabled = preset != VocalStemPreset.ORIGINAL,
                                                preset = preset,
                                                vocalGain = preset.vocalGain,
                                                accompanimentGain = preset.accompanimentGain
                                            )
                                        )
                                    }
                                    .padding(horizontal = 12.dp, vertical = 11.dp),
                                verticalArrangement = Arrangement.spacedBy(3.dp)
                            ) {
                                Text(
                                    text = preset.label,
                                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold),
                                    color = if (selected) EmeraldAccent else MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = "人声 ${(preset.vocalGain * 100).roundToInt()}% · 伴奏 ${(preset.accompanimentGain * 100).roundToInt()}%",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }

            // 人声 / 伴奏双轨精细滑块（0% ~ 150%）
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainer)
                    .border(0.6.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(14.dp))
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "人声轨道",
                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                        modifier = Modifier.width(62.dp)
                    )
                    Slider(
                        value = config.vocalGain,
                        onValueChange = { v ->
                            val snapped = (v * 20f).roundToInt() / 20f
                            onConfigChanged(
                                config.copy(
                                    isEnabled = true,
                                    preset = VocalStemPreset.CUSTOM,
                                    vocalGain = snapped
                                )
                            )
                        },
                        valueRange = 0f..1.5f,
                        modifier = Modifier.weight(1f),
                        colors = SliderDefaults.colors(thumbColor = EmeraldAccent, activeTrackColor = EmeraldAccent)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "${(config.vocalGain * 100).roundToInt()}%",
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                        color = EmeraldAccent,
                        modifier = Modifier.width(44.dp)
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "伴奏轨道",
                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                        modifier = Modifier.width(62.dp)
                    )
                    Slider(
                        value = config.accompanimentGain,
                        onValueChange = { v ->
                            val snapped = (v * 20f).roundToInt() / 20f
                            onConfigChanged(
                                config.copy(
                                    isEnabled = true,
                                    preset = VocalStemPreset.CUSTOM,
                                    accompanimentGain = snapped
                                )
                            )
                        },
                        valueRange = 0f..1.5f,
                        modifier = Modifier.weight(1f),
                        colors = SliderDefaults.colors(thumbColor = EmeraldAccent, activeTrackColor = EmeraldAccent)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "${(config.accompanimentGain * 100).roundToInt()}%",
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                        color = EmeraldAccent,
                        modifier = Modifier.width(44.dp)
                    )
                }
            }
        }
    }
}
