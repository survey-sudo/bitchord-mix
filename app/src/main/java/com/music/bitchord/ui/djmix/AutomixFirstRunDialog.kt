package com.music.bitchord.ui.djmix

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import com.music.bitchord.R
import com.music.bitchord.ui.player.MixEnergySlider

/**
 * One-screen Automix first-run explainer with a local energy preview.
 *
 * @param onSelectEnergy called with the chosen energy when the user confirms.
 * @param onLearnToggle called when the Learn switch changes (feeds
 *   `TasteModel.learningEnabled` via `DjmixFlags`).
 * @param onDismiss called on dismiss or after confirm.
 */
@Composable
fun AutomixFirstRunDialog(
    onSelectEnergy: (Int) -> Unit,
    onLearnToggle: (Boolean) -> Unit,
    onDismiss: () -> Unit,
    learningEnabled: Boolean = true,
    initialEnergy: Int = 0,
    initialAuto: Boolean = true,
    effectiveEnergy: Int? = null,
    onSelectAuto: () -> Unit = {},
) {
    var selected by remember { mutableStateOf(initialEnergy) }
    var auto by remember { mutableStateOf(initialAuto) }
    var learn by remember(learningEnabled) { mutableStateOf(learningEnabled) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.automix_first_run_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(
                    stringResource(R.string.automix_first_run_body),
                    style = MaterialTheme.typography.bodyMedium,
                )
                MixEnergySlider(selected, { selected = it; auto = false }, auto = auto,
                    effectiveEnergy = effectiveEnergy, onAuto = { auto = true })
                Row(
                    modifier = Modifier.fillMaxWidth()
                        .toggleable(value = learn, role = Role.Switch) {
                            learn = it
                            onLearnToggle(it)
                        }
                        .semantics(mergeDescendants = true) {},
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.automix_learn), style = MaterialTheme.typography.titleSmall)
                        Text(
                            stringResource(R.string.automix_learn_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = learn,
                        onCheckedChange = null,
                    )
                }
                Text(
                    stringResource(R.string.automix_first_run_footer),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (auto) onSelectAuto() else onSelectEnergy(selected)
                    onDismiss()
                },
            ) {
                Text(stringResource(R.string.automix_first_run_start))
            }
        },
    )
}
