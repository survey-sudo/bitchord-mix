package com.music.bitchord.djmix.core.recipes

import com.music.bitchord.djmix.core.contracts.*
import com.music.bitchord.djmix.core.planner.LyricSpanMs
import com.music.bitchord.djmix.core.planner.PairPlanner
import com.music.bitchord.djmix.core.planner.PlannerRequest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SongALyricAndVc105RackTest {

    @Test
    fun enabledRecipeAliasesCompileTheUnifiedRackWithoutLegacyFilterConflicts() {
        val expectedProfiles = mapOf(
            "F_LOOP_CARRY" to "loopCarry",
            "C5" to "loopCarry",
            "F1" to "buildup",
            "F8" to "buildup",
            "C7" to "buildup",
            "F11" to "buildup",
            "C3" to "vocalRide",
            "F4" to "vocalRide",
            "C4" to "vocalRide",
            "S4" to "freezeExit",
            "C2" to "grooveTrade",
            "C1" to "grooveTrade",
            "F3" to "grooveTrade",
            "F12" to "grooveTrade",
            "S2" to "grooveTrade",
            "S1" to "velvetBlend",
            "S3" to "velvetBlend",
            "S6" to "velvetBlend",
            "S5" to "velvetBlend",
        )
        val disabledIds = setOf("F5", "C6", "F6", "F2", "F7", "F9", "C9")
        assertEquals(expectedProfiles.keys + setOf("F10", "C8"), RecipeRegistry.all().filter { it.enabled }.map { it.id }.toSet())
        assertTrue(disabledIds.all { RecipeRegistry.builtIn(it)?.enabled == false })

        for ((id, profile) in expectedProfiles) {
            val recipe = requireNotNull(RecipeRegistry.builtIn(id))
            val loop = recipe.requirements.requiresOutLoop || recipe.steps.any {
                it is RecipeStepV2.ConfigureFx && it.fx == RecipeFxType.LOOP
            }
            val f = CanonicalFixture(release = recipe.lengthOptionsBars.first() * 2.0, outLoop = loop)
            val technique = when (id) {
                "C5", "F_LOOP_CARRY" -> DjTechnique.LOOP_EXTEND_RIDE
                "F1" -> DjTechnique.DROP_SWAP
                "F8" -> DjTechnique.DOUBLE_DROP
                "C7" -> DjTechnique.RISER_BUILD_DROP
                "F11" -> DjTechnique.LOOP_ROLL_DROP_SLAM
                "C3", "C4" -> DjTechnique.ACAPELLA_RIDE
                "F4" -> DjTechnique.STEM_MASHUP_VOCAL_OVER
                "F3" -> DjTechnique.STAGGERED_STEM_SHUFFLE
                "F12" -> DjTechnique.CALL_RESPONSE_BASS_DRUM_TRADE
                "S2", "C1" -> DjTechnique.PHRASE_BLEND
                "S3" -> DjTechnique.MUFFLE_FILTER_OPEN
                "C2", "S4" -> DjTechnique.DUB_ECHO_FREEZE
                else -> DjTechnique.VELVET_BLEND
            }
            val base = f.plan(recipe)
            val plan = base.copy(incomingKeyCamelot = "8B", choreography = Vc108Choreography(technique),
                recipeParams = base.recipeParams + mapOf("clubEngine" to 1.0, "beatRollSafe" to 1.0))
            val geometry = RecipeInterpreter.freezeVc108DeckRates(plan, f.geometry, f.sr)
            val stems = DeckTarget.entries.flatMap { deck ->
                val region = f.region(deck)
                StemKind.entries.map { StemRegionRef(deck, it, region.trackId, region.startMs, region.endMs, sampleRateHz = f.sr) }
            }
            for (noStem in listOf(false, true)) {
                val result = RecipeInterpreter.compileFrozen(
                        recipe = recipe,
                        plan = plan,
                         geometry = geometry,
                         outRegion = f.region(DeckTarget.OUT, geometry),
                         inRegion = f.region(DeckTarget.IN, geometry),
                        stems = stems,
                        useNoStemVariant = noStem,
                    )
                val modeRefusal = ForbiddenFxGuard.modeRefusal(plan.djLevel, id)
                if (modeRefusal != null) {
                    assertEquals(modeRefusal, assertIs<MixOutcome.Refused>(result, "$id/noStem=$noStem").detail)
                    continue
                }
                if (noStem && technique == DjTechnique.ACAPELLA_RIDE) {
                    // The ride has no dry rendition: refused, never rewritten into another move.
                    assertEquals("vocal_stem_move_requires_outgoing_vocal_split", assertIs<MixOutcome.Refused>(result, id).detail)
                    continue
                }
                val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(result, "$id/noStem=$noStem: $result").value
                val rack = assertNotNull(script.vc108Rack, "$id/noStem=$noStem must compile the unified rack")
                assertTrue(rack.unified)
                assertEquals(technique, script.archetypeTechnique)
                assertTrue(rack.outgoing.lanes.map { it.kind.nativeId }.containsAll(listOf(20, 21, 22, 23)))
                val needsRiser = technique in setOf(DjTechnique.DOUBLE_DROP, DjTechnique.RISER_BUILD_DROP,
                    DjTechnique.LOOP_ROLL_DROP_SLAM)
                if (needsRiser) assertTrue(rack.outgoing.lanes.any { it.kind.nativeId == 24 && it.values.any { gain -> gain > 0 } })
                val fx = script.fxParams
                assertFalse(fx.isolate, "$id must not emit legacy isolate alongside the unified rack")
                assertTrue(
                    listOfNotNull(
                        fx.echo?.enabled, fx.reverb?.enabled,
                        fx.sweep?.enabled, fx.incomingSweep?.enabled, fx.brake?.enabled,
                        fx.tapeStop?.enabled, fx.spinback?.enabled,
                    ).none { it },
                    "$id has conflicting legacy filters or returns alongside the unified rack",
                )
                assertTrue(
                    script.envelopes.none {
                        it.kind in setOf(
                            EnvelopeKind.LOW_DB, EnvelopeKind.MID_DB, EnvelopeKind.HIGH_DB,
                            EnvelopeKind.FILTER_KNOB, EnvelopeKind.FILTER_RES,
                        )
                    },
                    "$id must not emit conflicting legacy EQ/filter envelopes alongside the unified rack",
                )
            }
        }
    }

    @Test
    fun syncedLyricsProtectSongAVocalPhraseFromMidWordKillAndHoldGracefulRelease() {
        val barMs = 2_000L
        val barsOut = 90
        val barsIn = 64
        val outDur = barsOut * barMs
        val inDur = barsIn * barMs
        val outTrack = TrackAnalysisV3(
            trackId = "songA",
            durationMs = outDur,
            audibleEndMs = outDur,
            analysisLevel = AnalysisLevel.FULL,
            bpm = 120.0,
            gridConfidence = 0.9f,
            beatsMs = (0L until outDur step 500L).toList(),
            downbeatsMs = (0L until outDur step barMs).toList(),
            energyCurve = List((outDur / 1_000L).toInt()) { 0.78f },
            vocalPresence50fps = FloatArray((outDur / 20L).toInt()) { f ->
                val ms = f * 20L
                if (ms in 128_000L..154_200L) 0.85f else 0.05f
            }.toList(),
            keyCamelot = "8B",
            keyConfidence = 0.9f,
            structure = SongStructureV3(
                sections = listOf(
                    StructureSectionV3(startMs = 0L, endMs = 16_000L, type = SectionType.INTRO, energy = 0.60f, bass = 0.6f),
                    StructureSectionV3(startMs = 16_000L, endMs = 152_000L, type = SectionType.CHORUS, energy = 0.85f, bass = 0.8f),
                    StructureSectionV3(startMs = 152_000L, endMs = outDur, type = SectionType.OUTRO, energy = 0.55f, bass = 0.4f),
                ),
                phrases = (0L until outDur step barMs * 8L).mapIndexed { i, t -> PhraseBoundaryV3(t, i * 8) },
            ),
        )
        val inTrack = TrackAnalysisV3(
            trackId = "songB",
            durationMs = inDur,
            audibleEndMs = inDur,
            analysisLevel = AnalysisLevel.FULL,
            bpm = 120.0,
            gridConfidence = 0.9f,
            beatsMs = (0L until inDur step 500L).toList(),
            downbeatsMs = (0L until inDur step barMs).toList(),
            energyCurve = List((inDur / 1_000L).toInt()) { 0.75f },
            vocalPresence50fps = FloatArray((inDur / 20L).toInt()) { f ->
                if (f * 20L >= 16_000L) 0.8f else 0.05f
            }.toList(),
            keyCamelot = "8B",
            keyConfidence = 0.9f,
            structure = SongStructureV3(
                sections = listOf(
                    StructureSectionV3(startMs = 0L, endMs = 16_000L, type = SectionType.INTRO, energy = 0.60f, bass = 0.6f),
                    StructureSectionV3(startMs = 16_000L, endMs = inDur, type = SectionType.CHORUS, energy = 0.85f, bass = 0.8f),
                ),
                phrases = (0L until inDur step barMs * 8L).mapIndexed { i, t -> PhraseBoundaryV3(t, i * 8) },
            ),
        )

        val f1 = requireNotNull(RecipeRegistry.builtIn("F4"))
        val fixture = CanonicalFixture(release = 16.0)
        val basePlan = fixture.plan(f1, DjLevel.FESTIVAL)
        val f1Plan = basePlan.copy(
            recipeParams = basePlan.recipeParams + mapOf("outVocalReleaseSec" to 10.2, "vocalEntrySec" to 10.3),
        )
        val f1Stems = f1.requirements.requiredStems.map { req ->
            val reg = fixture.region(req.deck)
            StemRegionRef(req.deck, req.stem, reg.trackId, reg.startMs, reg.endMs, sampleRateHz = fixture.sr)
        }
        val script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(
            RecipeInterpreter.compileFrozen(
                recipe = f1,
                plan = f1Plan,
                geometry = fixture.geometry,
                outRegion = fixture.region(DeckTarget.OUT),
                inRegion = fixture.region(DeckTarget.IN),
                stems = f1Stems,
                useNoStemVariant = false,
            ),
        ).value

        val outGain = script.envelopes.first { it.deck == DeckTarget.OUT && it.kind == EnvelopeKind.GAIN }
        val gainAt85 = ChoreoGuard.evaluateLaneAt(outGain, 8.5)
        assertTrue(gainAt85 > 0.5f, "Song A must not slam dead at t=8.0s swap while completing vocal phrase (got $gainAt85)")
        assertEquals(0f, ChoreoGuard.evaluateLaneAt(outGain, 16.0), 1e-3f)
        assertEquals(10_200L * fixture.sr / 1000, assertNotNull(script.vc108Rack).vocalReleaseEndFrame)

        // Stem recipe (C4): OUT STEM_VOCALS stays open cleanly through outVocalReleaseSec then cosine fades
        val c4 = requireNotNull(RecipeRegistry.builtIn("C4"))
        val c4Base = fixture.plan(c4, DjLevel.CLUB)
        val c4Plan = c4Base.copy(
            recipeParams = c4Base.recipeParams + mapOf("clubEngine" to 1.0, "outVocalReleaseSec" to 10.2, "vocalEntrySec" to 10.3),
            choreography = Vc108Choreography(DjTechnique.ACAPELLA_RIDE, requiresVocalStem = true),
        )
        val c4Stems = listOf(StemKind.VOCALS, StemKind.OTHER).map { stem ->
            val reg = fixture.region(DeckTarget.OUT)
            StemRegionRef(DeckTarget.OUT, stem, reg.trackId, reg.startMs, reg.endMs, sampleRateHz = fixture.sr)
        }
        val c4Script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(
            RecipeInterpreter.compileFrozen(
                recipe = c4,
                plan = c4Plan,
                geometry = fixture.geometry,
                outRegion = fixture.region(DeckTarget.OUT),
                inRegion = fixture.region(DeckTarget.IN),
                stems = c4Stems,
                useNoStemVariant = false,
            ),
        ).value
        val splitRack = assertNotNull(c4Script.vc108Rack)
        assertEquals(10_200L * fixture.sr / 1000, splitRack.vocalReleaseEndFrame)
        assertTrue(c4Script.envelopes.none { it.deck == DeckTarget.OUT && it.kind == EnvelopeKind.STEM_VOCALS },
            "Native graceful release owns the vocal; a second envelope must not cut it early")

        // PairPlanner also populates outVocalReleaseSec from lyricsOut
        val req = PlannerRequest(
            generation = 1L,
            outTrack = outTrack,
            inTrack = inTrack,
            djLevel = DjLevel.CLUB,
            positionMs = 120_000L,
            lyricsOut = listOf(LyricSpanMs(startMs = 148_000L, endMs = 154_200L)),
        )
        val outcome = PairPlanner.plan(req)
        val planned = when (outcome) {
            is MixVerdict.Planned -> outcome.plan
            is MixVerdict.Floor -> outcome.plan ?: error("floor without plan: ${outcome.detail}")
            is MixVerdict.AbstainGapless -> error("abstained ${outcome.reason}: ${outcome.detail}")
            is MixVerdict.ThermalDeferred -> error("thermally deferred ${outcome.reason}: ${outcome.detail}")
        }
        assertEquals("8B", planned.incomingKeyCamelot)
        assertFalse(planned.planId.isBlank())

        // Full 8-stem vocalRide (C3) with outVocalReleaseSec wires native gracefulRelease & clean lanes
        val c3 = requireNotNull(RecipeRegistry.builtIn("C3"))
        val c3Base = fixture.plan(c3, DjLevel.CLUB)
        val c3Plan = c3Base.copy(
            recipeParams = c3Base.recipeParams + mapOf("clubEngine" to 1.0, "outVocalReleaseSec" to 10.2, "vocalEntrySec" to 10.4),
            choreography = Vc108Choreography(DjTechnique.ACAPELLA_RIDE, requiresVocalStem = true),
        )
        val allStems = DeckTarget.entries.flatMap { deck ->
            val reg = fixture.region(deck)
            StemKind.entries.map { StemRegionRef(deck, it, reg.trackId, reg.startMs, reg.endMs, sampleRateHz = fixture.sr) }
        }
        val c3Script = assertIs<MixOutcome.Ok<TransitionScriptV1>>(
            RecipeInterpreter.compileFrozen(
                recipe = c3,
                plan = c3Plan,
                geometry = fixture.geometry,
                outRegion = fixture.region(DeckTarget.OUT),
                inRegion = fixture.region(DeckTarget.IN),
                stems = allStems,
                useNoStemVariant = false,
            ),
        ).value
        val rack = assertNotNull(c3Script.vc108Rack)
        assertTrue(rack.unified)
        assertEquals(splitRack.vocalReleaseEndFrame, rack.vocalReleaseEndFrame)
        val c3OutGain = c3Script.envelopes.first { it.deck == DeckTarget.OUT && it.kind == EnvelopeKind.GAIN }
        assertTrue(ChoreoGuard.evaluateLaneAt(c3OutGain, 9.5) > .5f)
        assertEquals(0f, ChoreoGuard.evaluateLaneAt(c3OutGain, 16.0), 1e-4f)
        assertTrue(c3Script.envelopes.none { it.deck == DeckTarget.OUT && it.kind == EnvelopeKind.STEM_VOCALS })
        assertTrue(c3Script.envelopes.none { it.deck == DeckTarget.IN && it.kind == EnvelopeKind.STEM_VOCALS })
        assertTrue(c3Script.envelopes.none { it.kind == EnvelopeKind.LOW_DB })
    }
}
