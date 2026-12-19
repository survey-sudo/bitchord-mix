package com.music.bitchord.ui.player

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.music.bitchord.playback.smart.mixEnergyLabel
import com.music.bitchord.ui.haptics.Haptic
import com.music.bitchord.ui.haptics.rememberHaptics
import kotlin.math.roundToInt

/** Dragging stays local. Playback receives one committed value when the gesture ends. */
@Composable
fun MixEnergySlider(
    energy: Int,
    onCommit: (Int) -> Unit,
    modifier: Modifier = Modifier,
    auto: Boolean = false,
    effectiveEnergy: Int? = null,
    onAuto: (() -> Unit)? = null,
) {
    val haptics = rememberHaptics()
    val shownEnergy = if (auto) effectiveEnergy ?: 50 else energy
    var preview by remember(shownEnergy, auto) { mutableStateOf(shownEnergy.coerceIn(0, 100).toFloat()) }
    var dragged by remember(shownEnergy, auto) { mutableStateOf(false) }
    val value = preview.roundToInt().coerceIn(0, 100)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("Mix energy", style = MaterialTheme.typography.titleSmall)
                Text(
                    text = if (auto && !dragged) {
                        effectiveEnergy?.let { "Auto · ${mixEnergyLabel(it)} · $it" } ?: "Auto · matched to each pair"
                    } else {
                        "${mixEnergyLabel(value)} · $value"
                    },
                    style = MaterialTheme.typography.labelLarge,
                    color = LocalContentColor.current.copy(alpha = 0.72f),
                )
            }
            if (onAuto != null && !auto) {
                TextButton(
                    onClick = {
                        haptics.play(Haptic.Select)
                        onAuto()
                    },
                    modifier = Modifier.semantics {
                        contentDescription = "Set mix energy back to Auto"
                    },
                ) {
                    Text("Auto")
                }
            }
        }
        Slider(
            value = preview,
            onValueChange = {
                if (it.roundToInt() != preview.roundToInt()) haptics.play(Haptic.Tick)
                preview = it
                dragged = true
            },
            onValueChangeFinished = {
                if (dragged && (auto || value != energy)) {
                    haptics.play(Haptic.Select)
                    onCommit(value)
                }
                dragged = false
            },
            valueRange = 0f..100f,
            steps = 99,
            modifier = Modifier.fillMaxWidth().semantics {
                contentDescription = "Mix energy"
                stateDescription = "${mixEnergyLabel(value)}, $value of 100"
            },
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Smooth", style = MaterialTheme.typography.bodySmall, color = LocalContentColor.current.copy(alpha = 0.6f))
            Text("Wild", style = MaterialTheme.typography.bodySmall, color = LocalContentColor.current.copy(alpha = 0.6f))
        }
    }
}
