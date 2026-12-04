// ============================================================================
//  Steven Piano - Android player for the self-playing acoustic piano
//  Copyright (c) 2026 Steven Jin <stevenjin20090101@gmail.com>
//  Original author & creator: Steven Jin.
//  Licensed under the MIT License (see LICENSE). This copyright and attribution
//  notice MUST be preserved in all copies or substantial portions of the work.
//  Authorship provenance (Ed25519 fingerprint): eab16a502f679465  - see PROVENANCE.md
// ============================================================================

package dev.stevenjin.stevenpiano.power

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M87 (piano firmware 2.1.7, Notes on time): the piano defers each note-on by 0..L and its note-off by the same, never
 * earlier, so the power watch counts each note until its note-off plus the L it was sent with, and no longer; and (M87)
 * the pedal explains a draw only on a piano that has one (`pedalon=1`). Fire safety: a coil on past that still trips.
 */
class StrikeLagWatchTest {
    private var clock = 0L
    private var lag = 150L
    private val keys = HeldKeys({ lag }) { clock }
    private val watched = WatchedKeys(keys, { HOLD_MS }) { true }

    /** A 10-key chord (keys 24..33) sent from 0 to 1000 ms, with the lag in force now. */
    private fun chord() {
        clock = 0L
        keys.record(CHORD, 0L, false)
        clock = 1_000L
        keys.record(0L, 0L, false)
    }

    private fun sample(at: Long, watts: Double, keys: WatchedKeys = watched): PowerSample =
        PowerWatch.sample(at, at, watts, keys::held, keys::pedalDown, fullPower = true)

    @Test
    fun `the music's own last notes, sounding within L of their note-off, are explained`() {
        chord()
        // The plug's second [150, 1150]: the chord as the piano played it, every note deferred by the whole 150 ms.
        assertEquals("all ten held until 1150", 10.0, keys.held(150L, 1_150L, HOLD_MS), 1e-9)
        val heard = sample(1_150L, IDLE + 10 * PowerWatch.COIL_WATTS)
        assertTrue("no residual at the most keys held", heard.watts - IDLE - heard.heldMost * PowerWatch.COIL_WATTS <= PowerWatch.STUCK_WATTS)
        assertEquals(PowerVerdict.Fine, PowerWatch(IDLE).reading(heard))
        // Without the lag the same second would be 12 W unexplained (the piano's deferral read as a stuck coil).
        val plain = HeldKeys { clock }
        clock = 0L
        plain.record(CHORD, 0L, false)
        clock = 1_000L
        plain.record(0L, 0L, false)
        val strict = sample(1_150L, IDLE + 10 * PowerWatch.COIL_WATTS, WatchedKeys(plain, { HOLD_MS }) { true })
        assertTrue(strict.watts - IDLE - strict.heldMost * PowerWatch.COIL_WATTS > PowerWatch.STUCK_WATTS)
    }

    @Test
    fun `a coil on after its note-off plus L, nothing else held, is unexplained and trips`() {
        chord()
        assertEquals("nothing explains a draw past 1150", 0.0, keys.held(1_151L, 2_151L, HOLD_MS), 0.0)
        val watch = PowerWatch(IDLE)
        var verdict: PowerVerdict = PowerVerdict.Fine
        var at = 3_000L
        while (verdict == PowerVerdict.Fine && at < 40_000L) {
            clock = at
            verdict = watch.reading(sample(at, IDLE + PowerWatch.COIL_WATTS))   // one coil left on
            at += 2_000L
        }
        assertTrue("the floor watch's verdict: $verdict", verdict is PowerVerdict.Stuck)
        assertTrue("8 readings over 16 s, as any coil on (the first, whose second still had the chord in it, waits)", at <= 24_000L)
    }

    @Test
    fun `a key still down counts until its longest hold plus L, and with L = 0 exactly as before`() {
        clock = 0L
        keys.record(1L, 0L, false)   // key 24 down, never let go
        clock = 5_000L
        assertEquals(1.0, keys.held(HOLD_MS, HOLD_MS + 150L, HOLD_MS), 1e-9)
        assertEquals("its watchdog has let go by then", 0.0, keys.held(HOLD_MS + 150L, HOLD_MS + 1_150L, HOLD_MS), 0.0)
        val plain = HeldKeys { clock }
        clock = 0L
        plain.record(1L, 0L, false)
        clock = 100L
        plain.record(0L, 0L, false)
        assertEquals(0.0, plain.held(100L, 1_100L, HOLD_MS), 0.0)
    }

    @Test
    fun `the pedal explains a draw only on a piano with one (pedalon=1)`() {
        clock = 0L
        keys.record(0L, 0L, true)   // a file's CC64 down
        clock = 5_000L
        val withPedal = sample(5_000L, IDLE + PowerWatch.COIL_WATTS)
        assertTrue(withPedal.pedalDown)
        val noPedal = WatchedKeys(keys, { HOLD_MS }) { false }
        val without = sample(5_000L, IDLE + PowerWatch.COIL_WATTS, noPedal)
        assertFalse("pedalon=0: no motor draws, so the watches don't look away", without.pedalDown)
        // The floor watch: a coil on under a file's pedal still counts on a piano without one, and trips.
        val watch = PowerWatch(IDLE)
        var verdict: PowerVerdict = PowerVerdict.Fine
        var at = 5_000L
        while (verdict == PowerVerdict.Fine && at < 40_000L) {
            clock = at
            verdict = watch.reading(sample(at, IDLE + PowerWatch.COIL_WATTS, noPedal))
            at += 2_000L
        }
        assertTrue(verdict is PowerVerdict.Stuck)
        assertEquals("with the pedal on, the same readings are skipped", PowerVerdict.Fine, PowerWatch(IDLE).reading(withPedal))
        // A stretch of the pedal counts until L after it came up.
        clock = 6_000L
        keys.record(0L, 0L, false)
        assertTrue(keys.pedalDown(6_100L, 6_200L))
        assertFalse(keys.pedalDown(6_151L, 6_300L))
    }

    private companion object {
        const val IDLE = 20.0
        const val HOLD_MS = 2_000L
        const val CHORD = 0x3FFL
    }
}
