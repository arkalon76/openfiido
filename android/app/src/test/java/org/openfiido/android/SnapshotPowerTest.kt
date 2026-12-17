package org.openfiido.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.openfiido.android.protocol.Blocks
import org.openfiido.android.protocol.Reg
import org.openfiido.android.protocol.Snapshot

/** Review round 3, item K2: power now, from blocks the poller already reads. */
class SnapshotPowerTest {
    private fun u16(a: Int, v: Int) = mapOf(a to (v shr 8 and 0xFF), a + 1 to (v and 0xFF))

    private fun snap(vararg parts: Map<Int, Int>): Snapshot {
        var s = Snapshot()
        for ((a, v) in parts.fold(emptyMap<Int, Int>()) { acc, m -> acc + m }) s = s.with(a, listOf(v), 0)
        return s
    }

    @Test fun batteryPowerIsVoltsTimesAmps() {
        val s = snap(u16(Reg.BATT_VOLTAGE, 520), u16(Reg.BATT_CURRENT, 85)) // 52.0 V x 8.5 A
        assertEquals(442, s.batteryPowerW)
        assertEquals(0, snap(u16(Reg.BATT_VOLTAGE, 520), u16(Reg.BATT_CURRENT, 0)).batteryPowerW)
    }

    @Test fun batteryPowerGuards() {
        assertNull(snap(u16(Reg.BATT_CURRENT, 85)).batteryPowerW) // no voltage
        assertNull(snap(u16(Reg.BATT_VOLTAGE, 5), u16(Reg.BATT_CURRENT, 85)).batteryPowerW) // 0.5 V: implausible
        assertNull(snap(u16(Reg.BATT_VOLTAGE, 600), u16(Reg.BATT_CURRENT, 400)).batteryPowerW) // 2400 W
        assertEquals(2000, snap(u16(Reg.BATT_VOLTAGE, 500), u16(Reg.BATT_CURRENT, 400)).batteryPowerW) // exactly 2000 W
    }

    @Test fun pedalPowerIsTorqueTimesCadence() {
        // 40.0 Nm at 80 rpm = 40 x 80 x 2 pi / 60 = 335.1 W
        val s = snap(u16(Reg.CRANK_TORQUE, 400), u16(Reg.CRANK_RPM, 80))
        assertEquals(40.0, s.crankTorqueNm!!, 1e-9)
        assertEquals(80, s.crankRpm)
        assertEquals(335, s.pedalPowerW)
    }

    @Test fun pedalPowerGuards() {
        assertEquals(0, snap(u16(Reg.CRANK_TORQUE, 300), u16(Reg.CRANK_RPM, 0)).pedalPowerW) // still cranks
        assertEquals(0, snap(u16(Reg.CRANK_TORQUE, 3000), u16(Reg.CRANK_RPM, 0)).pedalPowerW) // rpm 0 wins
        assertNull(snap(u16(Reg.CRANK_TORQUE, 2010), u16(Reg.CRANK_RPM, 80)).pedalPowerW) // 201 Nm
        assertNull(snap(u16(Reg.CRANK_TORQUE, 400), u16(Reg.CRANK_RPM, 201)).pedalPowerW) // 201 rpm
        assertNull(snap(u16(Reg.CRANK_RPM, 80)).pedalPowerW) // no torque
        assertNull(Snapshot().pedalPowerW)
    }

    @Test fun ratedPower() {
        assertEquals(750, snap(u16(Reg.MOTOR_POWER, 750)).motorRatedPowerW)
        assertNull(snap(u16(Reg.MOTOR_POWER, 0xFFFF)).motorRatedPowerW)
    }

    @Test fun fastPollReadsPowerAndAvoidsClosedRanges() {
        assertEquals(true, Blocks.FAST_POLL.any { it.address == 0x82 && it.count == 4 })
        assertEquals(true, Blocks.FAST_POLL.any { it.address == 0xC8 && it.count == 4 })
        for (b in Blocks.FAST_POLL) {
            for (a in b.address until b.address + b.count) {
                assertEquals("${b.name} touches 0x%02X".format(a), false, a in 0x09..0x0E || a in 0xD4..0xD9)
            }
            org.openfiido.android.safety.SafetyFloors.checkRead(b.address, b.count)
        }
    }

    @Test fun slowPollKeepsTheFullBlocks() {
        fun covered(a: Int, n: Int) = Blocks.SLOW_POLL.any { b -> a >= b.address && a + n <= b.address + b.count }
        assertEquals(true, covered(Reg.CRANK_TORQUE, 4)) // 0xC8..0xCB in the 0xC8 block
        assertEquals(true, covered(Reg.BATT_VOLTAGE, 4)) // 0x82..0x85 in the 0x7B block
        assertEquals(true, covered(Reg.MOTOR_POWER, 2)) // 0x9F..0xA0 in the 0x96 block
    }
}
