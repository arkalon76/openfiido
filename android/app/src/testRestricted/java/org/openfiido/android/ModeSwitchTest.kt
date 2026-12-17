package org.openfiido.android

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openfiido.android.restricted.MemoryModeStore
import org.openfiido.android.restricted.ModeResult
import org.openfiido.android.restricted.ModeSwitch
import org.openfiido.android.restricted.SavedLegal

class ModeSwitchTest {
    private fun setup(regs: Map<Int, Int> = FakeBike.T2_DEFAULTS): Triple<ModeSwitch, FakeBike, MemoryModeStore> {
        val (c, bike) = fakeClient(FakeBike(regs))
        val store = MemoryModeStore()
        return Triple(
            ModeSwitch(c, store, stepDelayMs = 1, recheckDelayMs = 1, verifyDelayMs = 1, bikeName = { "FIIDO T2 test" }),
            bike, store,
        )
    }

    private fun FakeBike.assertOnlyModeRegisters() {
        assertTrue(writes.all { it.first in setOf(0x27, 0x2C, 0x3C) })
        assertTrue(sent.filter { it[2] != 0x55 }.all { it[2] == 0xAA })
    }

    @Test fun legalToUnrestricted() = runBlocking {
        val (ms, bike, store) = setup(FakeBike.T2_DEFAULTS + (0x27 to 0xA8))
        assertEquals(ModeResult.NOW_UNRESTRICTED, ms.toggle())
        assertEquals(0x40, bike.regs[0x2C]) // bit 7 cleared, bit 6 kept
        assertEquals(100, bike.regs[0x3C])
        assertEquals(0x88, bike.regs[0x27]) // bit 5 cleared, power and light kept
        assertEquals(listOf(0x2C, 0x3C, 0x27), bike.writes.map { it.first })
        assertEquals(SavedLegal(6, true, true), store.load())
        bike.assertOnlyModeRegisters()
    }

    @Test fun unrestrictedToLegalRestoresSavedValues() = runBlocking {
        val (ms, bike, _) = setup(FakeBike.T2_DEFAULTS + (0x3C to 25))
        assertEquals(ModeResult.NOW_UNRESTRICTED, ms.toggle())
        bike.writes.clear()
        assertEquals(ModeResult.NOW_LEGAL, ms.toggle())
        assertEquals(0xC0, bike.regs[0x2C])
        assertEquals(25, bike.regs[0x3C])
        assertEquals(0xA0, bike.regs[0x27])
        assertEquals(listOf(0x2C, 0x3C, 0x27), bike.writes.map { it.first })
        bike.assertOnlyModeRegisters()
    }

    @Test fun legalDefaultsWithoutSavedValues() = runBlocking {
        val (ms, bike, store) = setup(FakeBike.T2_DEFAULTS + mapOf(0x27 to 0x80, 0x2C to 0x40, 0x3C to 100))
        assertNull(store.load())
        assertEquals(ModeResult.NOW_LEGAL, ms.toggle())
        assertEquals(0xC0, bike.regs[0x2C])
        assertEquals(6, bike.regs[0x3C])
        assertEquals(0xA0, bike.regs[0x27])
    }

    @Test fun limit100WithFlagSetCountsAsUnrestricted() = runBlocking {
        val (ms, bike, _) = setup(FakeBike.T2_DEFAULTS + (0x3C to 100))
        assertEquals(ModeResult.NOW_LEGAL, ms.toggle())
        assertEquals(6, bike.regs[0x3C])
        // 0x2C and 0x27 are already legal but always sent; 0x3C is the only change.
        assertEquals(listOf(0x2C, 0x3C, 0x27), bike.writes.map { it.first })
        assertEquals(listOf(0xC0, 6, 0xA0), bike.writes.map { it.second })
    }

    @Test fun rollsBackWhenAStepDoesNotTakeEffect() = runBlocking {
        val (ms, bike, _) = setup()
        bike.ignoreWritesTo += 0x27 // bike refuses to clear the limit flag
        assertEquals(ModeResult.FAILED, ms.toggle())
        assertEquals(0xC0, bike.regs[0x2C])
        assertEquals(6, bike.regs[0x3C])
        assertEquals(0xA0, bike.regs[0x27])
        // Forward 2C, 3C, 27, then rollback 2C, 3C, 27 (27 never changed but is always sent).
        assertEquals(listOf(0x2C, 0x3C, 0x27, 0x2C, 0x3C, 0x27), bike.writes.map { it.first })
        bike.assertOnlyModeRegisters()
    }

    @Test fun rollsBackWhenSpeedLimitRejected() = runBlocking {
        val (ms, bike, _) = setup()
        bike.afterWrite = { a, v -> if (a == 0x3C && v == 100) bike.regs[0x3C] = 25 }
        assertEquals(ModeResult.FAILED, ms.toggle())
        assertEquals(6, bike.regs[0x3C])
        assertEquals(0xC0, bike.regs[0x2C])
        assertEquals(0xA0, bike.regs[0x27])
    }

    @Test fun failsWithoutWritingWhenBikeSilent() = runBlocking {
        val (ms, bike, _) = setup()
        bike.dropReplies = true
        assertEquals(ModeResult.FAILED, ms.toggle())
        assertTrue(bike.writes.isEmpty())
    }

    @Test fun failsWhenLegalCannotBeRestored() = runBlocking {
        val (ms, bike, _) = setup(FakeBike.T2_DEFAULTS + mapOf(0x27 to 0x80, 0x3C to 100))
        bike.ignoreWritesTo += 0x3C
        assertEquals(ModeResult.FAILED, ms.toggle())
        // The other legal steps were still made.
        assertEquals(0xA0, bike.regs[0x27])
    }

    @Test fun everyStepIsLogged() = runBlocking {
        val (ms, bike, _) = setup()
        ms.toggle()
        val text = bike.client.log.export(includeSteps = true)
        assertTrue(text.contains("STEP"))
        assertTrue(text.contains("seq A 1/3 0x2C")); assertTrue(text.contains("seq A 3/3 0x27"))
        assertTrue(text.contains("seq verify")); assertTrue(text.contains("seq end: ok"))
    }

    // Review round 1, item 11: the bike's name is logged before every sequence, in neutral words.
    @Test fun stepLinesNameTheBikeAndUseNeutralWords() = runBlocking {
        val (ms, bike, _) = setup()
        ms.toggle(); ms.toggle()
        val steps = bike.client.log.export(includeSteps = true).lines().filter { it.contains("STEP") }
        assertEquals(2, steps.count { it.contains("seq start, bike FIIDO T2 test") })
        for (line in steps) {
            val l = line.lowercase()
            assertFalse(line, l.contains("unrestricted") || l.contains("legal") || l.contains("mode"))
        }
    }

    // Review round 1, item 1: a mixed state is not legal, so nothing is saved from it.
    @Test fun mixedStateIsNotSavedAndGoesLegal() = runBlocking {
        val (ms, bike, store) = setup(FakeBike.T2_DEFAULTS + mapOf(0x2C to 0x40, 0x3C to 25, 0x27 to 0xA0))
        store.save(SavedLegal(6, true, true))
        assertEquals(ModeResult.NOW_LEGAL, ms.toggle())
        assertEquals(0xC0, bike.regs[0x2C])
        assertEquals(6, bike.regs[0x3C])
        assertEquals(0xA0, bike.regs[0x27])
        assertEquals(SavedLegal(6, true, true), store.load())
    }

    // Source B: clearing 0x2C bit 7 makes the bike set 0x3C = 25 by itself. If the forward
    // sequence then fails, the rollback must restore the saved 6, and 25 must never be saved.
    @Test fun bikeSetting25AfterClearing2cIsNeverSaved() = runBlocking {
        val (ms, bike, store) = setup()
        bike.afterWrite = { a, v -> if (a == 0x2C && v and 0x80 == 0) bike.regs[0x3C] = 25 }
        bike.ignoreWritesTo += 0x27
        assertEquals(ModeResult.FAILED, ms.toggle())
        assertEquals(SavedLegal(6, true, true), store.load())
        assertEquals(6, bike.regs[0x3C])
        assertEquals(0xC0, bike.regs[0x2C])
        // A second press from whatever is left must not save 25 either.
        bike.regs[0x2C] = 0x40; bike.regs[0x3C] = 25
        bike.ignoreWritesTo.clear()
        assertEquals(ModeResult.NOW_LEGAL, ms.toggle())
        assertEquals(6, bike.regs[0x3C])
        assertEquals(SavedLegal(6, true, true), store.load())
    }

    // A stored value is never replaced by a less restrictive one.
    @Test fun storedLimitIsNeverRaised() = runBlocking {
        val (ms, bike, store) = setup(FakeBike.T2_DEFAULTS + (0x3C to 25))
        store.save(SavedLegal(6, true, true))
        assertEquals(ModeResult.NOW_UNRESTRICTED, ms.toggle())
        assertEquals(SavedLegal(6, true, true), store.load())
        assertEquals(ModeResult.NOW_LEGAL, ms.toggle())
        assertEquals(6, bike.regs[0x3C])
    }

    @Test fun storedLimitCanBeLowered() = runBlocking {
        val (ms, _, store) = setup()
        store.save(SavedLegal(25, true, true))
        assertEquals(ModeResult.NOW_UNRESTRICTED, ms.toggle())
        assertEquals(6, store.load()!!.speedLimit)
    }

    @Test fun fullyLegalRule() {
        assertTrue(ModeSwitch.isFullyLegal(0xA0, 0xC0, 6))
        assertTrue(ModeSwitch.isFullyLegal(0xA0, 0xC0, 25))
        assertFalse(ModeSwitch.isFullyLegal(0x80, 0xC0, 6)) // 0x27 bit 5 clear
        assertFalse(ModeSwitch.isFullyLegal(0xA0, 0x40, 25)) // 0x2C bit 7 clear
        assertFalse(ModeSwitch.isFullyLegal(0xA0, 0xC0, 100))
        assertFalse(ModeSwitch.isFullyLegal(0xA0, 0xC0, 20))
    }
}
