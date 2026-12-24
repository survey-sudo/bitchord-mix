package com.music.bitchord.ui.player

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.unit.isSpecified
import com.music.bitchord.playback.smart.AutomixStatus
import com.music.bitchord.playback.smart.MixInspectorPhase
import com.music.bitchord.data.model.ArtistCredit
import com.music.bitchord.data.model.CreditSegment
import com.music.bitchord.data.model.creditSegments
import com.music.bitchord.sharedui.resources.*
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.graphics.Shape
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.expandVertically
import dev.chrisbanes.haze.HazeState
import com.music.bitchord.ui.components.liveMenuFrost
import com.music.bitchord.ui.components.MenuFrostDark
import com.music.bitchord.playback.PlaybackPosition
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.material.icons.rounded.Flag
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import com.music.bitchord.playback.smart.MixInspectorState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.animation.AnimatedVisibility

import org.jetbrains.compose.resources.DrawableResource
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.absolutePadding
import androidx.compose.ui.draw.alpha
import kotlinx.coroutines.delay
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeDown
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.CastConnected
import androidx.compose.material.icons.rounded.DirectionsCar
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material.icons.rounded.Watch
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import org.jetbrains.compose.resources.stringResource
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.vectorResource
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.music.bitchord.ui.components.LINE_FADE
import com.music.bitchord.ui.graphics.fadingEdges
import com.music.bitchord.ui.haptics.Haptic
import com.music.bitchord.ui.haptics.rememberHaptics
import com.music.bitchord.ui.icons.BitChordIcons
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.data.NerdStats
import com.music.bitchord.data.listentogether.PartyMember
import com.music.bitchord.data.settings.TrackAnalysisState
import com.music.bitchord.data.settings.AudioQuality
import com.music.bitchord.data.model.Song
import com.music.bitchord.playback.AutoMixVisualPhase
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

// Fork-owned (tools/upstream-sync/fork-owned.txt): BitChord's AutoMix pieces of the player screen.
// PlayerControls.kt, an upstream file, only calls them at its FORK-HOOK(player-status) lines; see
// docs/AUTOMIX_UI_HOOKS.md. They draw AppSettings.automixStatus, which the engine's one screen
// state (AutomixScreen) feeds; nothing here computes mix timing.

/** The pill's breathing period while a mix runs. */
private const val CHIP_PULSE_MS = 900

/**
 * Restored `vc94` live countdown pill ("Mix in 0:12 · Loop Carry") before overlap,
 * transitioning into a pulsing Apple-style "Mixing · [Move Name]" pill during overlap
 * (kept cleanly lit through the post-artwork-switch tail). Tapping opens the Live
 * Transition Deck ([MixViewOverlay]).
 *
 * The 36.dp minimum height slot stays constant across states so controls above and
 * below never jump when the countdown becomes the active Mixing pill.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun UpcomingTransitionChip(mixing: Boolean) {
    val enabled by PlayerSettings.smartFadeEnabled.collectAsStateWithLifecycle()
    if (!enabled) return
    val inspector by PlayerSettings.mixInspector.collectAsStateWithLifecycle()
    val status by PlayerSettings.automixStatus.collectAsStateWithLifecycle()
    val mixView by PlayerSettings.smartMixView.collectAsStateWithLifecycle()
    val mixPreview by PlayerSettings.smartMixPreview.collectAsStateWithLifecycle()
    val reduceAnimation = rememberAutomixReducedMotion()

    val isMixing = mixing ||
        status?.state == "mixing" ||
        status?.state == "echo" ||
        inspector?.phase == MixInspectorPhase.RUNNING
    // A planned mix is described by its countdown/move below; the tier pill only
    // takes the chip over for a floor, gapless or cooling-down verdict.
    val livePill = automixStatusPillLabel(status).takeIf { automixPillWins(status) }
    val inactiveInspector = livePill == null && !isMixing && inspector != null && inspector?.phase in INACTIVE_CHIP_PHASES
    val activeView = mixView ?: mixPreview
    val liveMoveName = preferredAutomixMove(
        mixView?.vc105RackProfile,
        status?.planType,
        activeView?.vc105RackProfile,
        inspector?.takeUnless { it.phase in INACTIVE_CHIP_PHASES }?.recipeName,
        activeView?.activeFxLabel,
    )
    // One name per mix: the one it carried when it started. Partway through, the player already
    // names B and the status moves on to the next pair, which left only the plan's catalogue
    // recipe name to fall back on ("Dub-Echo Bridge" became "Filter wash + echo" mid-mix).
    // The held name is tied to its mix key, so a skip into the next mix cannot inherit it.
    val mixName = remember { arrayOfNulls<String>(2) }
    val liveMixKeyId = inspector?.key?.let { "${it.generation}:${it.outId}->${it.inId}" }
    if (!isMixing) {
        mixName[0] = null; mixName[1] = null
    } else if (liveMoveName != null &&
        (mixName[1] == null || (mixName[0] != null && liveMixKeyId != null && mixName[0] != liveMixKeyId))
    ) {
        mixName[0] = liveMixKeyId; mixName[1] = liveMoveName
    }
    val moveName = if (isMixing) mixName[1] ?: liveMoveName else liveMoveName

    val fallbackChip = rememberAutomixChipLabel(status, inspector)
    val label = when {
        livePill != null -> livePill
        inactiveInspector -> null
        isMixing -> when {
            status?.state == "echo" -> "Ending with echo-out"
            moveName != null -> "Mixing · $moveName"
            else -> stringResource(Res.string.mixing)
        }
        else -> {
            val sec = activeView?.countdownSec
            val mmSs = when {
                sec != null && sec > 0 -> "${sec / 60}:${(sec % 60).toString().padStart(2, '0')}"
                status?.state in COUNTDOWN_CHIP_STATES -> status?.headline?.let { CHIP_COUNTDOWN_REGEX.find(it)?.groupValues?.get(1) }
                else -> null
            }
            if (mmSs != null) {
                moveName?.let { "Mix in $mmSs · $it" } ?: "Mix in $mmSs"
            } else {
                fallbackChip
            }
        }
    }

    // A blend that just ended keeps its pill for a minute, so the owner can flag the landing they
    // just heard. The pair is captured while it mixes; the next pair's preparation cannot redirect it.
    val liveFlagLabel = label.takeIf { isMixing }
    val latestFlagLabel by rememberUpdatedState(liveFlagLabel)
    val latestInspector by rememberUpdatedState(inspector)
    val latestMove by rememberUpdatedState(moveName)
    val recentMix = RecentMixPill.value
    LaunchedEffect(isMixing) {
        if (isMixing) {
            snapshotFlow { latestFlagLabel to latestInspector }.collect { (flagLabel, pair) ->
                if (flagLabel != null && pair != null) RecentMixPill.value = RecentMix(flagLabel, latestMove, pair)
            }
        } else {
            val ended = RecentMixPill.value?.let { it.endedAtMs ?: System.currentTimeMillis().also { now -> RecentMixPill.value = it.copy(endedAtMs = now) } }
            if (ended != null) {
                delay((ended + RECENT_MIX_FLAG_WINDOW_MS - System.currentTimeMillis()).coerceAtLeast(0L))
                RecentMixPill.value = null
            }
        }
    }
    // If the user sought back out of a running mix on the same pair (no handover happened),
    // clear the recent-mix pill so the live countdown returns instead of "Mixed".
    val samePairUpcoming = recentMix != null && !isMixing &&
        inspector != null && inspector?.key == recentMix.inspector.key &&
        status?.state in COUNTDOWN_CHIP_STATES
    LaunchedEffect(samePairUpcoming) {
        if (samePairUpcoming) RecentMixPill.value = null
    }
    // Within the window the finished blend's pill outranks the next pair's preparation chip.
    val recent = recentMix.takeIf {
        !isMixing && !samePairUpcoming && it?.endedAtMs?.let { ended -> System.currentTimeMillis() - ended < RECENT_MIX_FLAG_WINDOW_MS } != false
    }
    val shownLabel = if (isMixing || livePill != null) label else recent?.let { r -> r.move?.let { "Mixed · $it" } ?: "Mixed" } ?: label
    val flagHandler = rememberMixFlagAction()
    val flagAction: (() -> Unit)? = flagHandler?.let { handler ->
        when {
            isMixing && label != null -> {
                { handler(inspector, label) }
            }
            recent != null -> {
                { handler(recent.inspector, recent.label) }
            }
            else -> null
        }
    }

    val mixingPulseAlpha = if (isMixing && !reduceAnimation) {
        rememberInfiniteTransition(label = "mixingPillPulse").animateFloat(
            initialValue = 1f,
            targetValue = 0.62f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = CHIP_PULSE_MS, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "mixingPillPulseAlpha",
        )
    } else {
        null
    }

    Box(
        modifier = Modifier.fillMaxWidth().heightIn(min = 36.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (shownLabel == null) return@Box
        val openLabel = stringResource(Res.string.mix_receipt_open)
        val dotColor = if (isMixing) automixStyleColor(status?.style) else Color.White.copy(alpha = 0.6f)
        // A quiet caption, not a pill: no fill, no border, the scrubber labels' own small type.
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            modifier = Modifier
                .widthIn(max = 300.dp)
                .semantics { contentDescription = "Automix: $shownLabel" }
                .combinedClickable(
                    role = Role.Button,
                    onClickLabel = openLabel,
                    indication = null,
                    interactionSource = remember { MutableInteractionSource() },
                    onLongClickLabel = flagAction?.let { FLAG_MIX_LABEL },
                    onLongClick = flagAction,
                    onClick = { EngineMixReceiptRequest.open = true },
                )
                .graphicsLayer {
                    alpha = mixingPulseAlpha?.value ?: 1f
                    compositingStrategy = CompositingStrategy.ModulateAlpha
                }
                .additiveChrome(LocalPlayerChrome.current),
        ) {
            if (isMixing) {
                Box(Modifier.size(5.dp).clip(CircleShape).background(dotColor))
            }
            Text(
                text = shownLabel,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontWeight = FontWeight.Medium,
                    fontFeatureSettings = "tnum",
                ),
                color = chromeWhite(if (isMixing) 0.75f else 0.55f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (flagAction != null) {
                // One tap: capture exactly what just played and hand it over.
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .clickable(role = Role.Button, onClickLabel = FLAG_MIX_LABEL) { flagAction() },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Flag,
                        contentDescription = FLAG_MIX_LABEL,
                        tint = chromeWhite(0.7f),
                        modifier = Modifier.size(13.dp),
                    )
                }
            }
        }
    }
}

private val INACTIVE_CHIP_PHASES = setOf(
    MixInspectorPhase.IDLE,
    MixInspectorPhase.DONE,
    MixInspectorPhase.CANCELLED,
)
private val COUNTDOWN_CHIP_STATES = setOf("ready", "arming", "preparing")
/** How long a finished blend's pill stays up (and flaggable). */
private const val RECENT_MIX_FLAG_WINDOW_MS = 60_000L
internal const val FLAG_MIX_LABEL = "Flag this mix"

/** What the pill last showed while a blend ran: the text, the move, and the pair to flag. */
private data class RecentMix(val label: String, val move: String?, val inspector: MixInspectorState, val endedAtMs: Long? = null)

/** Held outside composition so leaving and re-entering the player does not forget a blend that just ended. */
private object RecentMixPill {
    var value by mutableStateOf<RecentMix?>(null)
}

/** The host's "flag this mix" action with a haptic tick; null when the host registered none (desktop). */
@Composable
internal fun rememberMixFlagAction(): ((MixInspectorState?, String?) -> Unit)? {
    val handler = MixInspectorActions.flagPill ?: return null
    val haptics = LocalHapticFeedback.current
    return remember(handler, haptics) {
        { state: MixInspectorState?, pillLabel: String? ->
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            handler(state, pillLabel)
        }
    }
}

private val CHIP_COUNTDOWN_REGEX = Regex("\\bin\\s+(\\d+:\\d{2})(?=\\s|[·.]|$)")

/**
 * The Automix line. Collects its own state so a countdown tick rebuilds this
 * row and not the player around it. Tap expands the diagnostic text.
 */
@Composable
internal fun AutomixStatusLine(
    blocked: String?,
    fallback: String,
    textStyle: androidx.compose.ui.text.TextStyle,
) {
    if (blocked != null) {
        Text(
            text = blocked,
            style = textStyle,
            color = Color.White.copy(alpha = 0.5f),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
        return
    }
    val status by PlayerSettings.automixStatus.collectAsStateWithLifecycle()
    val inspector by PlayerSettings.mixInspector.collectAsStateWithLifecycle()
    var expanded by remember { mutableStateOf(false) }
    val color = automixStyleColor(status?.style)
    // The one clean Automix chip text (AE3 M7 / Part A §7) — no rung, tempo
    // or "locked" tag on the headline. The rung/reason line survives only in
    // the expanded diagnostics below (behind the tap).
    val chip = rememberAutomixChipLabel(status, inspector)
    val liveChip = automixCardHeadline(status, chip)
    // Held until the mix being heard ends: after the hand-over the live status
    // already describes the next pair (its tempo numbers included), while the
    // finished mix is still sounding. See [automixCaptionDisplay].
    var heldCaption by remember { mutableStateOf<AutomixCaptionHeld?>(null) }
    val liveDetail = automixCardDetail(status)
    val (caption, nextHeld) = automixCaptionDisplay(
        statusState = status?.state,
        inspectorPhase = inspector?.phase,
        liveMixKey = inspector?.key,
        liveHeadline = liveChip ?: status?.headline ?: fallback,
        liveDetail = liveDetail,
        held = heldCaption,
        liveCurrentId = inspector?.current?.mediaId,
    )
    if (heldCaption != nextHeld) heldCaption = nextHeld
    val shownChip = caption.headline
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .semantics {
                val visibleLabel = shownChip ?: fallback
                contentDescription = status?.let {
                    val progress = it.progress.takeIf { value -> value.isFinite() && value >= 0f }
                        ?.coerceIn(0f, 1f)?.let { value -> " Progress ${(value * 100f).roundToInt()}%." }.orEmpty()
                    "Automix: $visibleLabel. Transition style: ${it.style.ifBlank { "unknown" }}.$progress"
                } ?: "Automix: $visibleLabel"
                stateDescription = if (expanded) "Details expanded" else "Details collapsed"
            }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                role = Role.Button,
                onClickLabel = if (expanded) "Hide Automix details" else "Show Automix details",
                enabled = status != null,
            ) { expanded = !expanded },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            AutomixMark(color = color, progress = status?.progress ?: -1f)
            Spacer(Modifier.width(6.dp))
            Text(
                text = shownChip ?: fallback,
                style = textStyle,
                color = Color.White.copy(alpha = 0.72f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
        }
        if (expanded && caption.detail != null) {
            Spacer(Modifier.height(2.dp))
            Text(
                text = caption.detail,
                style = textStyle,
                color = Color.White.copy(alpha = 0.5f),
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/**
 * AE3 (M7): the "why" helper and the single Automix chip text now live in
 * `MixViewPopup.kt` ([automixReasonLine] / [automixChipLabel]) so this file
 * depends one way on the popup and the file cycle is gone. No rung, tempo
 * or "locked" reaches the player headline — see [AutomixStatusLine].
 */

@Composable
private fun AutomixMark(color: Color, progress: Float) {
    Canvas(Modifier.size(12.dp)) {
        val stroke = Stroke(width = 1.5.dp.toPx())
        drawCircle(color = color.copy(alpha = 0.28f), style = stroke)
        if (progress >= 0f) {
            drawArc(
                color = color,
                startAngle = -90f,
                sweepAngle = 360f * progress.coerceIn(0f, 1f),
                useCenter = false,
                style = stroke,
            )
        } else {
            drawCircle(color = color, radius = size.minDimension * 0.22f)
        }
    }
}

internal fun automixStyleColor(style: String?): Color = when (style) {
    "loop" -> Color(0xFFFFB020)
    "blend" -> Color(0xFF7DDEA0)
    "filter" -> Color(0xFF8EB4FF)
    "echo", "roll", "reverb" -> Color(0xFFD2A4FF)
    "crossfade" -> Color(0xFFB7B7B7)
    else -> Color.White.copy(alpha = 0.7f)
}
