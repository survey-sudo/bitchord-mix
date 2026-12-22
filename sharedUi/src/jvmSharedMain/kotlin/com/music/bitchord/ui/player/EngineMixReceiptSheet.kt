package com.music.bitchord.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.playback.smart.AutomixRankingNudge
import com.music.bitchord.playback.smart.automixStatusPill
import com.music.bitchord.sharedui.resources.*
import dev.chrisbanes.haze.HazeState
import org.jetbrains.compose.resources.stringResource

/** Whether the EngineMixReceipt bottom sheet is open. One player per process. */
object EngineMixReceiptRequest {
    var open by mutableStateOf(false)
}

/**
 * Tappable live status pill's compact EngineMixReceipt sheet: planned vs heard overlap, move,
 * active DSP assist, active runtime provider, and subtle post-firewall ranking nudges.
 */
@Composable
internal fun EngineMixReceiptOverlay(hazeState: HazeState) {
    val open = EngineMixReceiptRequest.open
    val status by PlayerSettings.automixStatus.collectAsStateWithLifecycle()
    val inspector by PlayerSettings.mixInspector.collectAsStateWithLifecycle()
    PlayerBackHandler(enabled = open) { EngineMixReceiptRequest.open = false }
    if (!open) return
    val pill = automixStatusPill(status?.verdict)
    val receipt = status?.receipt
    val rows = automixReceiptRows(receipt, inspector)
    val nudgeHandler = MixInspectorActions.nudge
    var applied by remember { mutableStateOf(setOf<AutomixRankingNudge>()) }
    PlayerDrawer(
        hazeState = hazeState,
        title = stringResource(Res.string.mix_receipt_title),
        onDismiss = { EngineMixReceiptRequest.open = false },
    ) {
        Text(
            text = pill?.label ?: status?.headline ?: stringResource(Res.string.mix_receipt_title),
            style = MaterialTheme.typography.titleMedium,
            color = Color.White,
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 4.dp, bottom = 6.dp),
        )
        Text(
            text = stringResource(Res.string.mix_receipt_honesty),
            style = MaterialTheme.typography.bodySmall,
            color = Color.White.copy(alpha = 0.55f),
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 4.dp, bottom = 12.dp),
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(Color(0xFF1E1E1E).copy(alpha = 0.75f))
                .padding(horizontal = 12.dp, vertical = 4.dp),
        ) {
            for (row in rows) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = row.label,
                        style = MaterialTheme.typography.labelMedium,
                        color = Color.White.copy(alpha = 0.55f),
                    )
                    Text(
                        text = row.value,
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color.White.copy(alpha = 0.9f),
                        maxLines = 2,
                        textAlign = TextAlign.End,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
        if (nudgeHandler != null) {
            Spacer(Modifier.height(16.dp))
            Text(
                text = stringResource(Res.string.mix_receipt_nudges_title),
                style = MaterialTheme.typography.labelLarge,
                color = Color.White.copy(alpha = 0.85f),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 4.dp, bottom = 6.dp),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (nudge in AutomixRankingNudge.entries) {
                    OutlinedButton(
                        onClick = { if (nudgeHandler(nudge)) applied = applied + nudge },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            text = if (nudge in applied) "${nudge.label} ✓" else nudge.label,
                            maxLines = 1,
                        )
                    }
                }
            }
            Text(
                text = stringResource(Res.string.mix_receipt_nudges_note),
                style = MaterialTheme.typography.bodySmall,
                color = Color.White.copy(alpha = 0.55f),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 4.dp, top = 6.dp, bottom = 4.dp),
            )
        }
    }
}
