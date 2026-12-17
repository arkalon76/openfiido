package org.openfiido.android.dash

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RideStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun ride(start: Long, km: Double = 5.0) =
        Ride(start, start + 600_000, km, 550, 21.5, 31.2, 80, 72, 61, null, 2.4)

    @Test fun jsonRoundTrip() {
        val rides = listOf(ride(1_700_000_000_000), ride(1_700_000_900_000).copy(avgKmh = null, batteryStart = null, avgAssist = null))
        val back = RideJson.decode(RideJson.encode(rides))
        assertEquals(2, back.size)
        assertEquals(rides[0].startMs, back[0].startMs)
        assertEquals(rides[0].distanceKm, back[0].distanceKm, 1e-3)
        assertEquals(rides[0].avgKmh!!, back[0].avgKmh!!, 1e-3)
        assertEquals(null, back[1].avgKmh)
        assertEquals(null, back[1].batteryStart)
        assertEquals(61, back[0].peakMotorC)
        assertEquals(null, back[0].peakControllerC)
    }

    @Test fun nonFiniteNumbersAreWrittenAsNull() {
        val r = ride(1000).copy(avgKmh = Double.NaN, topKmh = Double.POSITIVE_INFINITY)
        val text = RideJson.encode(listOf(r))
        assertTrue("NaN" !in text && "Infinity" !in text)
        val back = RideJson.decode(text).single()
        assertEquals(null, back.avgKmh)
        assertEquals(null, back.topKmh)
    }

    @Test fun badRidesAreSkippedAndValuesRangeChecked() {
        val text = """{"version":1,"rides":[{"start":1,"end":0,"km":1},{"start":5,"end":10,"km":-3},
            {"start":5,"end":10,"km":2.5,"battStart":250,"motor":9999,"avg":"fast","assist":7},"junk",
            {"end":10,"km":1}]}"""
        val back = RideJson.decode(text)
        assertEquals(1, back.size)
        assertEquals(2.5, back[0].distanceKm, 1e-9)
        assertEquals(null, back[0].batteryStart)
        assertEquals(null, back[0].peakMotorC)
        assertEquals(null, back[0].avgKmh)
        assertEquals(null, back[0].avgAssist)
    }

    private fun bads() = tmp.root.listFiles { f -> f.name.startsWith("rides.json.bad") }!!.sortedBy { it.name }

    @Test fun corruptFileIsMovedAsideNotOverwritten() {
        val f = File(tmp.root, "rides.json")
        var t = 1_000L
        val junks = listOf("{", "not json", "{\"rides\":5}", "[1,2,3]", "\u0000\u0001", "[".repeat(10_000))
        for (junk in junks) {
            f.writeText(junk)
            val store = RideStore(f) { t++ }
            assertEquals("for: ${junk.take(20)}", emptyList<Ride>(), store.load())
            assertFalse(f.exists())
            assertTrue(store.save(listOf(ride(1))))
            assertEquals(1, store.load().size)
        }
        // A new .bad file each time, never overwritten; only the newest three are kept.
        assertEquals(RideStore.MAX_BAD, bads().size)
        assertEquals(junks.takeLast(3).toSet(), bads().map { it.readText() }.toSet())
    }

    @Test fun sameTimeNeverOverwritesABadFile() {
        val f = File(tmp.root, "rides.json")
        f.writeText("one"); RideStore(f) { 5L }.load()
        f.writeText("two"); RideStore(f) { 5L }.load()
        assertEquals(setOf("one", "two"), bads().map { it.readText() }.toSet())
    }

    @Test fun oneBadByteKeepsTheHistory() {
        val f = File(tmp.root, "rides.json")
        RideStore(f).save((1..50).map { ride(it * 1000L) })
        f.writeText(f.readText().replaceFirst("}", "#")) // breaks the first ride only
        val back = RideStore(f).load()
        assertEquals(49, back.size)
        assertEquals((2..50).map { it * 1000L }, back.map { it.startMs })
    }

    @Test fun probeTwoCorruptionsInARow() {
        val f = File(tmp.root, "rides.json")
        var t = 10_000L
        val clock = { t }
        RideStore(f, clock).save((1..100).map { ride(it * 1_000_000L) })
        f.appendText("x")
        val s1 = RideStore(f, clock)
        assertEquals(100, s1.load().size)
        // The app then saves something else entirely (worst case: a single ride).
        assertTrue(s1.save(listOf(ride(999_000_000L))))
        f.appendText("y")
        t += 1
        val back = RideStore(f, clock).load()
        assertEquals(101, back.size)
        assertTrue(back.any { it.startMs == 1_000_000L } && back.any { it.startMs == 999_000_000L })
    }

    @Test fun previousGoodCopyIsKeptAndUsed() {
        val f = File(tmp.root, "rides.json")
        val store = RideStore(f)
        store.save(listOf(ride(1)))
        store.save(listOf(ride(1), ride(2)))
        assertEquals(listOf(1L), RideJson.decode(File(tmp.root, "rides.json.prev").readText()).map { it.startMs })
        // The log is lost entirely: the previous copy is loaded.
        f.delete()
        assertEquals(listOf(1L), RideStore(f).load().map { it.startMs })
        // The log is garbage: the previous copy is merged in.
        store.save(listOf(ride(1), ride(2)))
        f.writeText("garbage")
        assertEquals(listOf(1L), RideStore(f).load().map { it.startMs })
    }

    @Test fun aCorruptLogIsNeverCopiedOverPrev() {
        val f = File(tmp.root, "rides.json")
        RideStore(f).save(listOf(ride(1)))
        RideStore(f).also { it.load() }.save(listOf(ride(1), ride(2))) // prev = [1]
        f.writeText("{junk")
        val store = RideStore(f)
        store.load()
        store.save(listOf(ride(3)))
        assertEquals(listOf(1L), RideJson.decode(File(tmp.root, "rides.json.prev").readText()).map { it.startMs })
    }

    @Test fun salvageKeepsEveryCompleteRide() {
        val text = RideJson.encode((1..5).map { ride(it * 1000L) })
        val cut = text.substring(0, text.length * 3 / 4) // truncated mid-file
        val got = RideJson.salvage(cut)
        assertTrue(got.size in 3..4)
        assertEquals(got.map { it.startMs }, got.map { it.startMs }.sorted())
        for (junk in listOf("", "{", "}{", "{\"start\":", "\u0000", "[".repeat(5000), "{".repeat(5000))) {
            RideJson.salvage(junk) // never throws
        }
    }

    @Test fun emptyFileIsAnEmptyLog() {
        val f = File(tmp.root, "rides.json")
        f.writeText("")
        assertEquals(emptyList<Ride>(), RideStore(f).load())
        assertTrue(bads().isEmpty())
    }

    @Test fun saveIsRefusedIfTheBadFileCannotBeMovedAside() {
        val dir = tmp.newFolder("ro")
        val f = File(dir, "rides.json")
        f.writeText("{broken")
        dir.setWritable(false)
        try {
            val store = RideStore(f)
            assertEquals(emptyList<Ride>(), store.load())
            assertFalse(store.save(listOf(ride(1))))
        } finally {
            dir.setWritable(true)
        }
        assertEquals("{broken", f.readText())
    }

    @Test fun checkpointIsReadAndCleared() {
        val f = File(tmp.root, "rides.json")
        val store = RideStore(f)
        assertEquals(null, store.readCheckpoint())
        assertTrue(store.saveCheckpoint(ride(5)))
        assertTrue(store.saveCheckpoint(ride(6))) // replaced, not added
        assertEquals(6L, RideStore(f).readCheckpoint()!!.startMs)
        assertEquals(6L, RideStore(f).readCheckpoint()!!.startMs) // reading does not delete
        store.clearCheckpoint()
        assertEquals(null, store.readCheckpoint())
        File(tmp.root, "ride_current.json").writeText("{junk")
        assertEquals(null, store.readCheckpoint())
    }

    @Test fun clearAllRemovesEveryCopy() {
        val f = File(tmp.root, "rides.json")
        var t = 1L
        val store = RideStore(f) { t++ }
        store.save(listOf(ride(1))); store.save(listOf(ride(2)))
        store.saveAfterDelete(listOf(ride(2)), 1)
        f.writeText("bad"); store.load()
        File(tmp.root, "rides.json.tmp").writeText("x")
        store.saveCheckpoint(ride(3))
        assertTrue(store.clearAll(alsoCheckpoint = false))
        assertEquals(listOf("ride_current.json"), tmp.root.list()!!.sorted())
        assertTrue(store.clearAll(alsoCheckpoint = true))
        assertTrue(tmp.root.list()!!.isEmpty())
        assertEquals(emptyList<Ride>(), RideStore(f).load())
    }

    @Test fun clearAllWorksEvenWhenSavingIsBlockedAndReportsFailure() {
        val dir = tmp.newFolder("ro")
        val f = File(dir, "rides.json")
        f.writeText("{broken")
        dir.setWritable(false)
        try {
            val store = RideStore(f)
            store.load() // cannot move aside: blocked
            assertFalse(store.clearAll(alsoCheckpoint = true)) // cannot delete either: says so
        } finally {
            dir.setWritable(true)
        }
        val store = RideStore(f)
        store.load()
        assertTrue(store.clearAll(alsoCheckpoint = true))
        assertTrue(dir.list()!!.isEmpty())
    }

    @Test fun missingFileIsEmpty() {
        assertEquals(emptyList<Ride>(), RideStore(File(tmp.root, "none.json")).load())
    }

    @Test fun capsAtFiveHundredDroppingOldest() {
        val f = File(tmp.root, "rides.json")
        val store = RideStore(f)
        val rides = (0 until 520).map { ride(it * 1_000_000L) }.shuffled()
        assertTrue(store.save(rides))
        val back = store.load()
        assertEquals(RideStore.MAX_RIDES, back.size)
        assertEquals(20 * 1_000_000L, back.first().startMs)
        assertEquals(519 * 1_000_000L, back.last().startMs)
        assertTrue(!File(tmp.root, "rides.json.tmp").exists())
    }

    @Test fun saveOverwrites() {
        val store = RideStore(File(tmp.root, "rides.json"))
        store.save(listOf(ride(1), ride(2)))
        store.save(listOf(ride(3)))
        assertEquals(listOf(3L), store.load().map { it.startMs })
    }

    @Test fun historySurvivesAKillRightAfterRecovery() {
        val f = File(tmp.root, "rides.json")
        RideStore(f).save((1..5).map { ride(it * 1_000_000L) }) // first save: no .prev
        f.writeText(f.readText().dropLast(3)) // the last ride is cut short
        val run1 = RideStore(f) { 100L }
        assertEquals(4, run1.load().size)
        assertTrue(run1.recovered)
        // Killed before saving: the log is gone, only the .bad file is left.
        assertFalse(f.exists())
        val run2 = RideStore(f) { 200L }
        val back = run2.load()
        assertEquals(4, back.size)
        assertTrue(run2.recovered)
        assertTrue(run2.save(back + ride(9_000_000L)))
        val run3 = RideStore(f)
        assertEquals(5, run3.load().size)
        assertFalse(run3.recovered)
    }

    @Test fun deletedRideNeverComesBack() {
        val f = File(tmp.root, "rides.json")
        val store = RideStore(f) { 50L }
        val all = (1..4).map { ride(it * 1000L) }
        store.save(all)
        f.appendText("x"); store.load() // a .bad copy holding all four
        store.save(all)
        val left = all.filterNot { it.startMs == 2000L }
        assertTrue(store.saveAfterDelete(left, 2000L))
        assertEquals(left.map { it.startMs }, RideStore(f).load().map { it.startMs })
        f.writeText("garbage") // salvage from .prev and .bad must not return it
        assertEquals(left.map { it.startMs }, RideStore(f) { 60L }.load().map { it.startMs })
        f.delete()
        assertEquals(left.map { it.startMs }, RideStore(f) { 70L }.load().map { it.startMs })
    }
}
