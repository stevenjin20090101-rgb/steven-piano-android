// ============================================================================
//  Steven Piano - Android player for the self-playing acoustic piano
//  Copyright (c) 2026 Steven Jin <stevenjin20090101@gmail.com>
//  Original author & creator: Steven Jin.
//  Licensed under the MIT License (see LICENSE). This copyright and attribution
//  notice MUST be preserved in all copies or substantial portions of the work.
//  Authorship provenance (Ed25519 fingerprint): eab16a502f679465  - see PROVENANCE.md
// ============================================================================

package dev.stevenjin.stevenpiano.ui.screens.nowplaying

import org.junit.Assert.assertEquals
import org.junit.Test

/** M87 (firmware 2.1.7, Notes on time): Now playing draws the player's position the piano's lag ago; paused, exactly where it is. */
class RollClockTest {
    private var running = true
    private var lag = 62L

    /** The player's clock: at 100 % from 0 at nanos 0 while running; paused, held at 5 s whatever the time asked. */
    private val clock = RollClock({ nanos -> if (running) nanos / 1_000L else 5_000_000L }) { lag }

    @Test
    fun `playing, the picture is the position L ago - paused or without a lag, exactly the player position`() {
        assertEquals("10 s in, 62 ms behind", 10_000_000L - 62_000L, clock.positionAt(10_000_000_000L))
        lag = 0L
        assertEquals(10_000_000L, clock.positionAt(10_000_000_000L))
        lag = 400L
        assertEquals("never more than the firmware's 150 ms cap", 10_000_000L - 150_000L, clock.positionAt(10_000_000_000L))
        running = false
        lag = 62L
        assertEquals("paused: exact", 5_000_000L, clock.positionAt(10_000_000_000L))
    }
}
