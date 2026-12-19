package com.example.continuumstudio.service.tts

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AutoReadLedgerTest {
    @Before
    fun reset() = AutoReadLedger.clearForTest()

    @Test
    fun theFirstSurfaceSpeaksAndTheSecondStaysQuiet() {
        assertTrue(AutoReadLedger.claim("d1"))
        assertFalse(AutoReadLedger.claim("d1"))
        assertTrue(AutoReadLedger.claim("d2"))
    }

    @Test
    fun aBlankIdIsNeverSuppressed() {
        assertTrue(AutoReadLedger.claim(""))
        assertTrue(AutoReadLedger.claim(""))
    }

    @Test
    fun theOldestIdsAgeOutSoMemoryIsBounded() {
        val set = LinkedHashSet<String>()
        repeat(200) { assertTrue(AutoReadLedger.claimInto(set, "id$it")) }
        assertTrue(set.size <= 64)
        // The newest is still remembered, the oldest has aged out.
        assertFalse(AutoReadLedger.claimInto(set, "id199"))
        assertTrue(AutoReadLedger.claimInto(set, "id0"))
    }
}
