package com.music.bitchord.ui.player

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
fun MixEnergySlider(energy: Int, onCommit: (Int) -> Unit, modifier: Modifier = Modifier) {
    val haptics = rememberHaptics()
    var preview by remember(energy) { mutableStateOf(energy.coerceIn(0, 100).toFloat()) }
    val value = preview.roundToInt().coerceIn(0, 100)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Mix Energy", style = MaterialTheme.typography.titleSmall)
            Text("${mixEnergyLabel(value)} · $value", style = MaterialTheme.typography.labelLarge)
        }
        Slider(
            value = preview,
            onValueChange = {
                if (it.roundToInt() != preview.roundToInt()) haptics.play(Haptic.Tick)
                preview = it
            },
            onValueChangeFinished = {
                if (value != energy) {
                    haptics.play(Haptic.Select)
                    onCommit(value)
                }
            },
            valueRange = 0f..100f,
            steps = 99,
            modifier = Modifier.fillMaxWidth().semantics {
                contentDescription = "Mix Energy"
                stateDescription = "${mixEnergyLabel(value)}, $value of 100"
            },
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Smooth", style = MaterialTheme.typography.bodySmall)
            Text("Wild", style = MaterialTheme.typography.bodySmall)
        }
    }
}
