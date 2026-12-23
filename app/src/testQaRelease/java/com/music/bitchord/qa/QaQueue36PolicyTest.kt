package com.music.bitchord.qa

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QaQueue36PolicyTest {

    private val library = (1..40).map { "media-$it" }.toSet()
    private val good36 = (1..36).map { "media-$it" }

    @Test fun exact36KnownIdsAccepted() {
        val result = QaQueue36Policy.validate(good36, library)
        assertTrue(result.ok)
        assertEquals(good36, result.ids)
        assertEquals(null, result.refusal)
    }

    @Test fun repeatedOccurrencesAccepted() {
        // The G4 queue repeats tracks (20 distinct / 36 occurrences).
        val ids = (1..18).flatMap { listOf("media-$it", "media-$it") }
        val result = QaQueue36Policy.validate(ids, library)
        assertTrue(result.ok)
        assertEquals(36, result.ids.size)
    }

    @Test fun wrongCountRefused() {
        val short = QaQueue36Policy.validate(good36.dropLast(1), library)
        assertFalse(short.ok)
        assertTrue(short.refusal!!.contains("got 35"))
        val long = QaQueue36Policy.validate(good36 + "media-37", library)
        assertFalse(long.ok)
        assertTrue(long.refusal!!.contains("got 37"))
    }

    @Test fun unknownIdsRefusedAndAllListed() {
        val ids = good36.toMutableList().apply {
            this[3] = "ghost-a"
            this[10] = "ghost-b"
        }
        val result = QaQueue36Policy.validate(ids, library)
        assertFalse(result.ok)
        assertTrue(result.refusal!!.contains("ghost-a"))
        assertTrue(result.refusal!!.contains("ghost-b"))
        assertTrue(result.ids.isEmpty()) // all-or-nothing: nothing accepted
    }

    @Test fun missingAndBlankRefused() {
        assertFalse(QaQueue36Policy.validate(null, library).ok)
        val withBlank = good36.toMutableList().apply { this[0] = "  " }
        val result = QaQueue36Policy.validate(withBlank, library)
        assertFalse(result.ok)
        assertTrue(result.refusal!!.contains("blank"))
    }

    @Test fun trimmingIsApplied() {
        val padded = good36.map { " $it " }
        assertTrue(QaQueue36Policy.validate(padded, library).ok)
    }

    @Test fun orderHashIsOrderSensitiveAndStable() {
        val a = QaQueue36Policy.orderSha256(good36)
        val b = QaQueue36Policy.orderSha256(good36.reversed())
        assertEquals(64, a.length)
        assertFalse(a == b)
        assertEquals(a, QaQueue36Policy.orderSha256(good36))
    }

    @Test fun parseIdsPrefersArrayThenCsv() {
        assertEquals(listOf("a", "b"), QaQueue36Policy.parseIds(arrayOf("a", "b"), "x,y"))
        assertEquals(listOf("a", "b"), QaQueue36Policy.parseIds(null, "a,b"))
        assertEquals(null, QaQueue36Policy.parseIds(null, null))
        assertEquals(emptyList<String>(), QaQueue36Policy.parseIds(emptyArray(), null))
    }

    @Test fun actionConstantsAreQaOnlyStrings() {
        // Compile-time constants: referencing them must not require the
        // receiver's Android-heavy companion initialization on host.
        assertEquals("com.music.bitchord.qa.QUEUE36", QaCaptureReceiver.ACTION_QUEUE36)
        assertEquals("QUEUE36", QaCaptureReceiver.CONFIRM_QUEUE36)
        assertEquals(36, QaQueue36Policy.EXPECTED_COUNT)
    }
}
