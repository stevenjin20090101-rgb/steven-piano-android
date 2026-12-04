// ============================================================================
//  Steven Piano - Android player for the self-playing acoustic piano
//  Copyright (c) 2026 Steven Jin <stevenjin20090101@gmail.com>
//  Original author & creator: Steven Jin.
//  Licensed under the MIT License (see LICENSE). This copyright and attribution
//  notice MUST be preserved in all copies or substantial portions of the work.
//  Authorship provenance (Ed25519 fingerprint): eab16a502f679465  - see PROVENANCE.md
// ============================================================================

package dev.stevenjin.stevenpiano.ui.screens.nowplaying

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import dev.stevenjin.stevenpiano.graph
import dev.stevenjin.stevenpiano.player.Player

/**
 * Now playing's lit keys as they are heard (M87, piano firmware 2.1.7, Notes on time): the keyboard strip under the roll
 * reads the player's key bitsets as the router sends them ([sentLow], [sentHigh]: bit `key - 24` for keys 24-87, bit
 * `key - 88` for 88-107), but with a lag L in force ([lagMs], the piano's `!strikelag`) the piano plays each note up to L
 * later, and its own strip lights then. So the strip shows the keys as they were sent L ago, as the roll ([RollClock])
 * draws L behind: both match what is heard. Display only: the sends, the router and the power watch's `HeldKeys` never
 * see it. With L = 0, the keys as they are now, exactly as before.
 *
 * Each draw ([low], [high]) notes the bitsets with the time it saw them, when they changed, in a small ring that covers
 * well over 150 ms of changes, and answers with the latest seen at or before now − L. On the main thread (the draw
 * phase), without allocating.
 */
internal class HeardKeys(
    private val sentLow: () -> Long,
    private val sentHigh: () -> Long,
    private val lagMs: () -> Long,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private val seenAt = LongArray(KEPT)
    private val lows = LongArray(KEPT)
    private val highs = LongArray(KEPT)
    private var newest = -1
    private var count = 0

    /** What the oldest entry replaced: the keys before every change the ring still holds. */
    private var baseLow = 0L
    private var baseHigh = 0L

    /** Keys 24-87 as heard now. */
    fun low(): Long = heard(low = true)

    /** Keys 88-107 as heard now. */
    fun high(): Long = heard(low = false)

    private fun heard(low: Boolean): Long {
        val now = nanoTime()
        note(now)
        val lag = lagMs().coerceIn(0L, LAG_MOST_MS) * NANOS_PER_MS
        val at = now - lag
        for (i in 0 until count) {
            val j = Math.floorMod(newest - i, KEPT)
            if (seenAt[j] <= at) return if (low) lows[j] else highs[j]
        }
        return if (low) baseLow else baseHigh
    }

    /** The bitsets now, kept with [now] when they differ from the last kept. */
    private fun note(now: Long) {
        val l = sentLow()
        val h = sentHigh()
        if (count > 0 && lows[newest] == l && highs[newest] == h) return
        val j = (newest + 1) % KEPT
        if (count == KEPT) {
            baseLow = lows[j]
            baseHigh = highs[j]
        } else {
            count++
        }
        seenAt[j] = now
        lows[j] = l
        highs[j] = h
        newest = j
    }

    private companion object {
        /** Changes kept: a draw notes at most one each time it asks, two asks a frame, so 64 cover several hundred ms. */
        const val KEPT = 64
        const val NANOS_PER_MS = 1_000_000L

        /** The most the piano defers a note (firmware 2.1.7 caps `!strikelag` at 150 ms). */
        const val LAG_MOST_MS = 150L
    }
}

/** Now playing's lit keys for [player], lit at the sound ([HeardKeys], the piano's lag from [dev.stevenjin.stevenpiano.AppGraph.strikeLagMs]). */
@Composable
internal fun rememberHeardKeys(player: Player): HeardKeys {
    val lag = LocalContext.current.graph.strikeLagMs
    return remember(player, lag) { HeardKeys({ player.activeKeysLow }, { player.activeKeysHigh }, { lag.value }) }
}
