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

/** M87 (firmware 2.1.7, Notes on time): Now playing's strip lights a key L after it was sent, as the piano sounds it. */
class HeardKeysTest {
    private var now = 0L
    private var sentLow = 0L
    private var lag = 62L
    private val keys = HeardKeys({ sentLow }, { 0L }, { lag }) { now }

    private fun at(ms: Long): Long {
        now = ms * 1_000_000L
        return keys.low()
    }

    @Test
    fun `a key lights and goes out L after it was sent, and at once without a lag`() {
        assertEquals(0L, at(0))
        sentLow = 1L   // key 24 sent down at 100 ms
        assertEquals("sent, not sounding yet", 0L, at(100))
        assertEquals(0L, at(161))
        assertEquals("sounding from 162 ms", 1L, at(162))
        sentLow = 0L   // let go at 300 ms
        assertEquals("still sounding", 1L, at(300))
        assertEquals("out L after it was let go", 0L, at(362))
        lag = 0L
        sentLow = 2L
        assertEquals("no lag: as sent", 2L, at(400))
    }
}
