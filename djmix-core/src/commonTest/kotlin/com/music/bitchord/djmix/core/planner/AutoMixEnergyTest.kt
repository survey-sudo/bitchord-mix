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

    @Test fun mismatchedPairsFavorIncomingEntryWithoutInventingAPeak() {
        val falling = deriveAutoMixEnergy(energetic, mellow).energy
        val rising = deriveAutoMixEnergy(mellow, energetic).energy
        assertTrue(falling in 25..40)
        assertTrue(rising in 65..80)
        assertTrue(rising < deriveAutoMixEnergy(energetic, energetic).energy)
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
