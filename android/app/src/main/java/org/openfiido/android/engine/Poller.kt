package org.openfiido.android.engine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.currentCoroutineContext
import org.openfiido.android.protocol.Blocks
import org.openfiido.android.protocol.ReadBlock

/**
 * Poll loop (port of Poller.swift). The fast blocks every [intervalMs] (the official app
 * uses 2.5 s; a dashboard wants faster), the slower blocks every [slowEvery] cycles.
 * The bike is silent until polled.
 *
 * A block whose (addr, n) is quiet after a lost reply is skipped that cycle (no wait while
 * holding the wire). A fast block that times out [BACKOFF_AFTER] times in a row is read with
 * the slow blocks instead, until it answers again. The status block (it carries speed) is
 * never backed off.
 *
 * During a ride capture the [capture] blocks (0x0F-0xD3) are read every cycle as well, and
 * fast blocks they already cover are left out. A cycle then takes about a second.
 */
class Poller(
    private val client: BikeClient,
    private val intervalMs: Long = 1000,
    private val slowEvery: Int = 5,
    private val clock: () -> Long = System::currentTimeMillis,
    private val fast: List<ReadBlock> = Blocks.FAST_POLL,
    private val slow: List<ReadBlock> = Blocks.SLOW_POLL,
    private val onConnect: List<ReadBlock> = Blocks.ON_CONNECT,
    /** True while a ride capture runs: the capture blocks are read every cycle too. */
    private val capturing: () -> Boolean = { false },
    private val capture: List<ReadBlock> = Blocks.CAPTURE,
) {
    /** Addresses the capture blocks read; a fast block inside them is not read twice. */
    private val captureCovers: Set<Int> = capture.flatMap { it.address until it.address + it.count }.toSet()

    private fun coveredByCapture(b: ReadBlock): Boolean =
        b != Blocks.STATUS && (b.address until b.address + b.count).all { it in captureCovers }

    private val timeoutsInARow = HashMap<ReadBlock, Int>()

    /** True while [b] is backed off to the slow schedule. */
    fun isBackedOff(b: ReadBlock): Boolean = b != Blocks.STATUS && (timeoutsInARow[b] ?: 0) >= BACKOFF_AFTER

    suspend fun run() {
        for (b in onConnect) pollOne(b)
        var cycle = 0
        while (currentCoroutineContext().isActive) {
            val start = clock()
            val slowCycle = cycle % slowEvery == 0
            val cap = capturing()
            for (b in fast) {
                if (cap && coveredByCapture(b)) continue
                if (!isBackedOff(b) || slowCycle) pollOne(b)
            }
            if (cap) for (b in capture) pollOne(b)
            if (slowCycle) for (b in slow) pollOne(b)
            cycle++
            val wait = intervalMs - (clock() - start)
            if (wait > 0) delay(wait)
        }
    }

    private suspend fun pollOne(b: ReadBlock) {
        val r = try {
            client.poll(b)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            PollResult.FAILED // timeouts are logged by the client; keep polling
        }
        when (r) {
            PollResult.ANSWERED -> {
                if (isBackedOff(b)) client.log.info("${b.name} answers again; back to every cycle")
                timeoutsInARow.remove(b)
            }
            PollResult.TIMED_OUT -> {
                val n = (timeoutsInARow[b] ?: 0) + 1
                timeoutsInARow[b] = n
                if (n == BACKOFF_AFTER && b in fast && b != Blocks.STATUS) client.log.info("${b.name}: $n timeouts in a row; reading it with the slow blocks")
            }
            PollResult.SKIPPED, PollResult.FAILED -> {}
        }
    }

    companion object {
        const val BACKOFF_AFTER = 3
    }
}
