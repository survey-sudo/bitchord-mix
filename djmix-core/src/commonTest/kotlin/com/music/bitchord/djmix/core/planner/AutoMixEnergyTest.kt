package com.music.bitchord.djmix.core.planner

import com.music.bitchord.djmix.core.contracts.MixEnergyEvidence
import com.music.bitchord.djmix.core.contracts.deriveAutoMixEnergy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AutoMixEnergyTest {
    private val energetic = MixEnergyEvidence(0.9, 0.85, -9.0, 0.9, 0.85, 0.8, "House")
    private val mellow = MixEnergyEvidence(0.2, 0.25, -25.0, 0.15, 0.1, 0.8, "Ambient")

    @Test fun measuredDanceHiphopAndRockFitHigherThanMellowSongs() {
        for (genre in listOf("House", "Hip-Hop", "Rock")) {
            val dance = energetic.copy(genre = genre)
            assertTrue(deriveAutoMixEnergy(dance, dance).energy >= 80)
        }
        assertTrue(deriveAutoMixEnergy(mellow, mellow).energy <= 30)
    }

    @Test fun mismatchedPairsBridgeSmoothlyWithoutIncomingJumpscare() {
        val falling = deriveAutoMixEnergy(energetic, mellow).energy
        val rising = deriveAutoMixEnergy(mellow, energetic).energy
        assertTrue(falling in 35..52, "falling=$falling")
        assertTrue(rising in 35..55, "rising=$rising")
        assertTrue(rising > deriveAutoMixEnergy(mellow, mellow).energy)
        assertTrue(rising < deriveAutoMixEnergy(energetic, energetic).energy)
    }

    @Test fun chillLaidBackMasterAtMinus16LufsScoresSmoothNotEnergetic() {
        for (genre in listOf("R&B", "Lo-Fi", "Soul", "Acoustic", "Singer-Songwriter", "Jazz", "Indie", "Chill", null)) {
            val chill = MixEnergyEvidence(
                localEnergy = 0.25,
                wholeTrackEnergy = 0.26,
                loudnessLufs = -16.0,
                bass = 0.20,
                percussion = 0.16,
                structureConfidence = 0.8,
                genre = genre,
                bpm = 85.0,
            )
            val decision = deriveAutoMixEnergy(chill, chill)
            assertTrue(decision.energy in 15..35, "genre=$genre scored ${decision.energy} (${decision.signals})")
        }
    }

    @Test fun chillIntoHypeBridgesAnd128BpmClubBangersScoreEnergetic() {
        val chill = MixEnergyEvidence(
            localEnergy = 0.24,
            wholeTrackEnergy = 0.26,
            loudnessLufs = -16.0,
            bass = 0.20,
            percussion = 0.15,
            structureConfidence = 0.8,
            genre = "R&B",
            bpm = 85.0,
        )
        val clubBanger = MixEnergyEvidence(
            localEnergy = 0.86,
            wholeTrackEnergy = 0.82,
            loudnessLufs = -8.5,
            bass = 0.82,
            percussion = 0.85,
            structureConfidence = 0.85,
            genre = "K-Pop",
            bpm = 128.0,
        )
        val bridge = deriveAutoMixEnergy(chill, clubBanger).energy
        val cooldown = deriveAutoMixEnergy(clubBanger, chill).energy
        val clubPair = deriveAutoMixEnergy(clubBanger, clubBanger).energy
        assertTrue(bridge in 35..55, "chill->hype bridge=$bridge")
        assertTrue(cooldown in 35..52, "hype->chill cooldown=$cooldown")
        assertTrue(clubPair in 68..88, "128 BPM banger pair=$clubPair")
    }

    @Test fun realisticLufsAndTempoDriveCalibrationsAndMixedGenreBehavior() {
        assertEquals(0.15, com.music.bitchord.djmix.core.contracts.lufsToMixEnergy(-22.0), 0.01)
        assertEquals(0.50, com.music.bitchord.djmix.core.contracts.lufsToMixEnergy(-14.0), 0.01)
        assertEquals(0.90, com.music.bitchord.djmix.core.contracts.lufsToMixEnergy(-8.0), 0.01)
        assertTrue(com.music.bitchord.djmix.core.contracts.tempoToMixDrive(85.0) in 0.15..0.30)
        assertTrue(com.music.bitchord.djmix.core.contracts.tempoToMixDrive(128.0) in 0.70..0.95)
        val mixed = MixEnergyEvidence(structureConfidence = 0.8, genre = "Indie Rock")
        assertTrue(deriveAutoMixEnergy(mixed, mixed).signals.contains("genre_unavailable"))
        val rnb = MixEnergyEvidence(localEnergy = 0.25, wholeTrackEnergy = 0.25, loudnessLufs = -16.0, bass = 0.2, percussion = 0.15, structureConfidence = 0.8, genre = "R&B", bpm = 85.0)
        assertTrue(deriveAutoMixEnergy(rnb, rnb).signals.contains("metadata_genre"))
    }

    @Test fun localEntryMattersMoreThanWholeTrackAndGenre() {
        val quietEntry = energetic.copy(localEnergy = 0.1, loudnessLufs = -27.0)
        assertTrue(deriveAutoMixEnergy(quietEntry, quietEntry).energy < 45)
        val falselyTagged = mellow.copy(genre = "EDM")
        assertTrue(deriveAutoMixEnergy(falselyTagged, falselyTagged).energy < 35)
    }

    @Test fun uncertaintyCapsComplexityAtClubWithoutForcingSubtle() {
        val uncertain = energetic.copy(structureConfidence = 0.1)
        assertEquals(66, deriveAutoMixEnergy(uncertain, uncertain).energy)
        assertEquals(66, deriveAutoMixEnergy(energetic, energetic.copy(structureConfidence = null)).energy)
        assertTrue(deriveAutoMixEnergy(uncertain, uncertain).signals.contains("uncertain_club_cap"))
    }

    @Test fun missingAndMalformedEvidenceStaysHonestAndDeterministic() {
        val absent = MixEnergyEvidence()
        val expected = deriveAutoMixEnergy(absent, absent)
        assertEquals(50, expected.energy)
        assertTrue(expected.signals.contains("genre_unavailable+neutral_prior"))
        assertEquals(expected, deriveAutoMixEnergy(absent.copy(localEnergy = Double.NaN), absent))
        repeat(5) { assertEquals(expected, deriveAutoMixEnergy(absent, absent)) }
        assertTrue(deriveAutoMixEnergy(absent.copy(genre = "Rockefeller"), absent).signals.contains("genre_unavailable"))
        val bounds = MixEnergyEvidence(-5.0, 50.0, Double.POSITIVE_INFINITY, structureConfidence = 1.0)
        assertTrue(deriveAutoMixEnergy(bounds, bounds).energy in 0..100)
    }
}
