package org.openfiido.android

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.openfiido.android.log.FrameLog
import org.openfiido.android.restricted.Legal
import org.openfiido.android.restricted.MemoryModeStore
import org.openfiido.android.restricted.RestrictedFeature
import org.openfiido.android.restricted.RestrictedGrant
import org.openfiido.android.safety.SafetyException
import org.openfiido.android.safety.SafetyFloors
import org.openfiido.android.engine.BikeClient

/** The normal build has no speed-limit switch, and no way to make a restricted write. */
class StandardBuildTest {
    @Test fun buildFlagIsOff() {
        assertFalse(BuildConfig.RESTRICTED)
        assertFalse(Legal.switchBuilt)
    }

    @Test fun modeSwitchClassIsNotInTheBuild() {
        try {
            Class.forName("org.openfiido.android.restricted.ModeSwitch")
            fail("ModeSwitch is in the normal build")
        } catch (_: ClassNotFoundException) {}
    }

    @Test fun noSwitchIsCreated() {
        val client = BikeClient(FakeBike(), FrameLog())
        assertNull(RestrictedFeature.create(client, MemoryModeStore(), { "FIIDO T2 test" }, { true }))
    }

    @Test fun noGrantCanBeIssued() {
        try {
            RestrictedGrant.issue()
            fail("a grant was issued in the normal build")
        } catch (_: IllegalStateException) {}
    }

    @Test fun everyLimitChangeIsRefused() {
        for ((addr, before, after) in listOf(Triple(0x3C, 6, 100), Triple(0x3C, 6, 25), Triple(0x27, 0xA0, 0x80), Triple(0x2C, 0xC0, 0x40))) {
            try {
                SafetyFloors.checkWrite(0xAA, addr, before, after)
                fail("0x%02X %d -> %d was allowed".format(addr, before, after))
            } catch (e: SafetyException) {
                assertTrue(e.message, e.message!!.startsWith("restricted"))
            }
        }
    }

    @Test fun aLegalBikeStaysLegalThroughTheClient() = runBlocking {
        val bike = AsyncFakeBike(this)
        val client = asyncClient(bike)
        try {
            client.exclusive { write(0xAA, 0x3C, "test", null) { 100 } }
            fail("the speed limit was written")
        } catch (_: SafetyException) {}
        assertEquals(6, bike.regs[0x3C])
        assertTrue(bike.writes.isEmpty())
    }
}
