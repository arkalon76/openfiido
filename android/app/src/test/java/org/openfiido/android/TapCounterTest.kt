package org.openfiido.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.openfiido.android.restricted.TapCounter

class TapCounterTest {
    @Test fun sevenTapsWithinThreeSecondsFire() {
        val t = TapCounter()
        for (i in 0 until 6) assertFalse(t.tap(i * 400L))
        assertTrue(t.tap(2900))
    }

    @Test fun sixTapsDoNotFire() {
        val t = TapCounter()
        assertEquals(0, (0 until 6).count { t.tap(it * 100L) })
    }

    @Test fun slowTapsDoNotFire() {
        val t = TapCounter()
        assertEquals(0, (0 until 20).count { t.tap(it * 600L) })
    }

    @Test fun oldTapsExpire() {
        val t = TapCounter()
        for (i in 0 until 6) t.tap(i * 10L)
        assertFalse(t.tap(5000)) // the first six are outside the window
        for (i in 1..5) assertFalse(t.tap(5000L + i))
        assertTrue(t.tap(5010))
    }

    @Test fun restartsAfterFiring() {
        val t = TapCounter()
        assertEquals(2, (0 until 14).count { t.tap(it * 50L) })
    }

    @Test fun resetClears() {
        val t = TapCounter()
        for (i in 0 until 6) t.tap(i.toLong())
        t.reset()
        assertFalse(t.tap(10))
    }
}
