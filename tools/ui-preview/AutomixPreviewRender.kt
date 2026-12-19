package com.music.bitchord.ui.player

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.music.bitchord.data.model.QueueEntryIdentity
import com.music.bitchord.data.settings.MixDeck
import com.music.bitchord.data.settings.MixTransitionView
import com.music.bitchord.playback.smart.AutomixStatus
import com.music.bitchord.playback.smart.MixInspectorPhase
import com.music.bitchord.playback.smart.MixInspectorRecipeScore
import com.music.bitchord.playback.smart.MixInspectorState
import com.music.bitchord.playback.smart.MixInspectorTrack
import com.music.bitchord.playback.smart.choreo.DjLevel
import dev.chrisbanes.haze.HazeState
import kotlinx.coroutines.flow.MutableStateFlow
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Proxy
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.Test
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize

private fun androidx.compose.ui.Modifier.fillMaxSizeCompat() = this.fillMaxSize()

/**
 * Design preview only, not a test of behaviour: draws the AutoMix mix view with
 * sample data to PNGs so a UI change can be looked at before a phone build.
 * Does nothing unless AUTOMIX_PREVIEW_OUT names an output folder.
 */
class AutomixPreviewRender {
    @Test
    fun renderMixView() {
        val out = System.getenv("AUTOMIX_PREVIEW_OUT")?.let(::File) ?: return
        out.mkdirs()
        val inspector = MutableStateFlow<MixInspectorState?>(null)
        val status = MutableStateFlow<AutomixStatus?>(null)
        installFakeHost(inspector, status)

        val ready = sampleInspector(MixInspectorPhase.PREPARED)
        inspector.value = ready
        status.value = AutomixStatus(
            "Mix in 0:18 · 16 bars · Phrase Blend", "", "mix", .4f,
            honestMove = "Phrase Blend · LR4 EQ", reason = "B lands on its own phrase start",
            actualDeckOverlapMs = 30_000, overlapBars = 16,
        )
        render(File(out, "mixview-ready.png")) { MixViewPopupPreview(ready, sampleView(countdown = 18), live = false) }

        val running = sampleInspector(MixInspectorPhase.RUNNING)
        inspector.value = running
        render(File(out, "mixview-mixing.png")) { MixViewPopupPreview(running, sampleView(countdown = null), live = true) }
    }

    @androidx.compose.runtime.Composable
    private fun MixViewPopupPreview(state: MixInspectorState, view: MixTransitionView, live: Boolean) {
        MixViewPopup(
            view = view,
            visible = true,
            live = live,
            hazeState = HazeState(),
            onDismiss = {},
            inspector = state,
            onRemix = { true },
            onThumbsUp = {},
            onThumbsDown = {},
            onFlag = {},
            onMixNow = { true },
        )
    }

    private fun render(file: File, content: @androidx.compose.runtime.Composable () -> Unit) {
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
            override val lifecycle: Lifecycle get() = registry
        }
        val scene = ImageComposeScene(
            width = 1080, height = 2400, density = Density(2.625f),
            coroutineContext = kotlinx.coroutines.Dispatchers.Unconfined,
        ) {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    androidx.compose.foundation.layout.Box(
                        androidx.compose.ui.Modifier.fillMaxSizeCompat()
                            .then(androidx.compose.ui.Modifier.background(androidx.compose.ui.graphics.Color(0xFF15161A))),
                    ) { content() }
                }
            }
        }
        try {
            var frame = 0L
            repeat(30) {
                androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
                scene.render(frame)
                Thread.sleep(30)
                frame += 50_000_000L
            }
            androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
            val image = scene.render(frame)
            file.writeBytes(image.encodeToData(EncodedImageFormat.PNG)!!.bytes)
        } catch (t: Throwable) {
            File(file.parentFile, file.nameWithoutExtension + "-error.txt").writeText(t.stackTraceToString())
            throw t
        } finally {
            scene.close()
        }
    }

    private fun sampleInspector(phase: MixInspectorPhase) = MixInspectorState(
        generation = 7,
        current = MixInspectorTrack("dQw4w9WgXcQ", "Selfish Waltz", "Sample Artist A", QueueEntryIdentity("dQw4w9WgXcQ", "q-41", 0)),
        next = MixInspectorTrack("9bZkp7q19f0", "NUEVAYoL", "Sample Artist B", QueueEntryIdentity("9bZkp7q19f0", "q-42", 0)),
        level = DjLevel.CLUB,
        phase = phase,
        recipeId = "S6",
        recipeName = "Phrase Blend",
        topCandidates = listOf(
            MixInspectorRecipeScore("S6", "Phrase Blend", 0.812, "Both songs heard together for 16 bars"),
            MixInspectorRecipeScore("S2", "Bass Swap", 0.774, "Clean bass handover on the drop"),
        ),
        reason = "B lands on its own phrase start, keys are neighbours",
        path = "ENGINE",
        stemsReady = true,
        stemCount = 2,
        analysisMs = 1240, planMs = 180, buildMs = 96, preparedLeadSec = 21.4,
        fxCount = 2,
        effects = listOf("Low-cut filter", "Echo tail"),
        remixAvailable = phase != MixInspectorPhase.RUNNING,
        honestMoveName = "Phrase Blend · LR4 EQ",
        tempoKeyStrategy = "124 → 126 BPM · Approach Ramp",
        archetypeFamily = "Clean Phrase Handover",
        engineTierLabel = "LR4 EQ",
        acousticPassed = listOf("Phrase", "Beat lock", "Single bass"),
        nativeSessionReady = true,
        mixEnergy = 46,
    )

    private fun sampleView(countdown: Int?): MixTransitionView {
        fun wave(seed: Double, n: Int = 360) = FloatArray(n) { i ->
            val t = i / n.toDouble()
            (0.35 + 0.45 * abs(sin(2 * PI * (t * 32 + seed))) * (0.6 + 0.4 * sin(2 * PI * t * 3 + seed))).toFloat()
                .coerceIn(0.05f, 1f)
        }
        val out = MixDeck("Selfish Waltz", "Sample Artist A", null, 124.0, "8A", 214_000L, 150.0, 214.0,
            wave(0.1), wave(0.3), wave(0.7))
        val inc = MixDeck("NUEVAYoL", "Sample Artist B", null, 126.0, "9A", 188_000L, 0.0, 64.0,
            wave(0.5), wave(0.2), wave(0.9))
        val n = 64
        return MixTransitionView(
            outgoing = out, incoming = inc,
            outStart = 0.45, outEnd = 1.0, inStart = 0.0, inEnd = 0.55,
            beats = 64,
            beatMarks = FloatArray(16) { it / 16f },
            fadeOut = FloatArray(n) { 1f - it / (n - 1f) },
            fadeIn = FloatArray(n) { it / (n - 1f) },
            countdownSec = countdown,
            vc105RackProfile = "Phrase Blend · LR4 EQ",
            activeFxLabel = "Low-cut filter · Echo tail",
            canMixNow = true,
        )
    }

    /** Every setting the popup reads, the rest left at harmless defaults. */
    private fun installFakeHost(
        inspector: MutableStateFlow<MixInspectorState?>,
        status: MutableStateFlow<AutomixStatus?>,
    ) {
        val named = mapOf<String, Any?>(
            "getMixInspector" to inspector,
            "getAutomixStatus" to status,
            "getSmartMixProgress" to MutableStateFlow(0.42f),
            "getReduceDynamicBlur" to MutableStateFlow(true),
            "getReduceAnimation" to MutableStateFlow(true),
            "getAutomixEnergy" to MutableStateFlow(46),
            "getAutomixEnergyMode" to MutableStateFlow(com.music.bitchord.djmix.core.contracts.MixEnergyMode.AUTO),
            "getAutomixEffectiveEnergy" to MutableStateFlow<Int?>(46),
            "getCanSetMixEnergy" to true,
            "getAutomixTechnicalDetails" to MutableStateFlow(true),
        )
        val flows = HashMap<String, Any?>()
        val settings = Proxy.newProxyInstance(
            PlayerSettingsSource::class.java.classLoader, arrayOf(PlayerSettingsSource::class.java),
        ) { _, method, _ ->
            when {
                named.containsKey(method.name) -> named[method.name]
                method.returnType == Boolean::class.javaPrimitiveType -> false
                method.returnType == Void.TYPE -> null
                kotlinx.coroutines.flow.StateFlow::class.java.isAssignableFrom(method.returnType) ->
                    flows.getOrPut(method.name) { MutableStateFlow(defaultFor(method.genericReturnType)) }
                else -> null
            }
        } as PlayerSettingsSource
        val host = Proxy.newProxyInstance(
            PlayerHost::class.java.classLoader, arrayOf(PlayerHost::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getSettings" -> settings
                "showMessage" -> null
                else -> if (method.returnType == Boolean::class.javaPrimitiveType) false else null
            }
        } as PlayerHost
        PlayerPlatform.install(host)
    }

    private fun defaultFor(type: java.lang.reflect.Type): Any? {
        val arg = (type as? ParameterizedType)?.actualTypeArguments?.firstOrNull() ?: return null
        val raw = (arg as? Class<*>) ?: ((arg as? java.lang.reflect.WildcardType)?.upperBounds?.firstOrNull() as? Class<*>)
        return when {
            raw == null -> null
            raw == java.lang.Boolean::class.java -> false
            raw == java.lang.Integer::class.java -> 0
            raw == java.lang.Float::class.java -> 0f
            raw == java.lang.String::class.java -> ""
            raw.isEnum -> raw.enumConstants.first()
            List::class.java.isAssignableFrom(raw) -> emptyList<Any>()
            else -> null
        }
    }
}
