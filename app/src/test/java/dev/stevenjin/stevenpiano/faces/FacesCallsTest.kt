// ============================================================================
//  Steven Piano - Android player for the self-playing acoustic piano
//  Copyright (c) 2026 Steven Jin <stevenjin20090101@gmail.com>
//  Original author & creator: Steven Jin.
//  Licensed under the MIT License (see LICENSE). This copyright and attribution
//  notice MUST be preserved in all copies or substantial portions of the work.
//  Authorship provenance (Ed25519 fingerprint): eab16a502f679465  - see PROVENANCE.md
// ============================================================================

package dev.stevenjin.stevenpiano.faces

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.TimeUnit

/**
 * The main process's side of the faces process (M90): whatever the faces process does (hangs inside a binder call, which
 * no interrupt stops; stops answering; dies), no caller in the main process (the web server's threads, the watchdog)
 * waits past its deadline, a full pool turns callers away at once, and three missed calls in a row end the faces process.
 * The player and the power watches never call into it at all: their timing with the camera on is the emulator's check.
 */
class FacesCallsTest {
    /** A binder call into a process that hangs: it doesn't end on an interrupt, only when [released]. */
    private class Hang {
        @Volatile
        var released = false

        fun call(): Int {
            while (!released) {
                try {
                    Thread.sleep(5)
                } catch (e: InterruptedException) {
                    // A binder transaction doesn't stop for this.
                }
            }
            return 1
        }
    }

    private fun millis(block: () -> Unit): Long {
        val start = System.nanoTime()
        block()
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
    }

    @Test
    fun `a call that hangs is answered null by its deadline, and a pool full of them turns callers away at once`() {
        val calls = BoundedCalls(3, 6, "faces-test")
        val hang = Hang()
        val first = millis { assertNull(calls.within(200) { hang.call() }) }
        assertTrue("answered by its deadline: $first ms", first in 190..800)

        // Many callers at once, all into the hang: each is answered null by its own deadline or sooner.
        val waits = Collections.synchronizedList(mutableListOf<Long>())
        val callers = (1..16).map {
            Thread { waits += millis { assertNull(calls.within(300) { hang.call() }) } }.apply { start() }
        }
        callers.forEach { it.join(5_000) }
        assertEquals(16, waits.size)
        assertTrue("no caller waited past its deadline: $waits", waits.all { it < 900 })
        // Three threads hang and six calls wait behind them: the rest are turned away without waiting.
        val turnedAway = millis { assertNull(calls.within(2_000) { 7 }) }
        assertTrue("a full pool answers at once: $turnedAway ms", turnedAway < 100)

        // The faces process ended: its calls come back, and the pool answers again.
        hang.released = true
        val until = System.currentTimeMillis() + 5_000
        var answer: Int? = null
        while (answer == null && System.currentTimeMillis() < until) answer = calls.within(500) { 42 }
        assertEquals(42, answer)
        assertNull("a call that fails is answered null", calls.within(500) { error("gone") })
        assertNull("no time left, no call", calls.within(0) { 1 })
    }

    @Test
    fun `three missed calls in a row end the faces process once, and an answer starts the count again`() {
        var ended = 0
        val watch = HangWatch(FacesClient.HUNG_AFTER) { ended++ }
        watch.answered(false)
        watch.answered(false)
        watch.answered(true)
        watch.answered(false)
        watch.answered(false)
        assertEquals("two, an answer, two: not yet", 0, ended)
        watch.answered(false)
        assertEquals(1, ended)
        watch.answered(false)
        watch.answered(false)
        assertEquals("counted again from none", 1, ended)
        watch.answered(false)
        assertEquals(2, ended)
    }
}
