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
import dev.stevenjin.stevenpiano.ui.components.SongClock
import dev.stevenjin.stevenpiano.ui.theme.Motion

/**
 * The position Now playing draws at: the player's own, except for the one orchestrated moment.
 * When play is pressed the roll eases from still to moving over 320 ms (ease-out) and meets the
 * music exactly at the end, so the picture never lags the piano. Reduced motion: no ease, a cut.
 * A piece that starts with the pause before it eases from below zero (about -2 s), so its first
 * notes travel down to the tracker bar during the pause and meet it at 0, as the piano plays them;
 * the pause is playing, so nothing cuts the ease short.
 *
 * M87 (piano firmware 2.1.7, Notes on time): with a lag L in force ([lagMs], the piano's `!strikelag`) every note sounds L
 * after the player sends it, so the picture is drawn at the player's position L ago ([heard]): the roll, the falling notes,
 * the score and the scrubber, which share this clock, match what is heard. The player's own clock does the rest: paused it
 * holds its exact position whatever the time asked, and a seek or a start holds at its new position until L has passed,
 * so a seek or pause stays exact. With L = 0, exactly as before.
 *
 * [position] is the player's clock ([dev.stevenjin.stevenpiano.player.Player.positionMicrosAt]).
 */
internal class RollClock(private val position: (Long) -> Long, private val lagMs: () -> Long = { 0L }) : SongClock {
    private var easeFrom = 0L
    private var easeStart = 0L
    private var easing = false

    /** Called with the first frame after playing starts. */
    fun easeIn(frameNanos: Long) {
        easeFrom = heard(frameNanos)
        easeStart = frameNanos
        easing = true
    }

    fun cut() {
        easing = false
    }

    /** M87: the player's position at the moment whose notes are heard at [frameNanos]: L earlier. */
    fun heard(frameNanos: Long): Long = position(frameNanos - lagMs().coerceIn(0L, LAG_MOST_MS) * NANOS_PER_MS)

    override fun positionAt(frameNanos: Long): Long {
        val actual = heard(frameNanos)
        if (!easing) return actual
        val t = (frameNanos - easeStart) / EASE_NANOS
        if (t >= 1f) return actual
        return easeFrom + ((actual - easeFrom) * Motion.Enter.transform(t.coerceAtLeast(0f))).toLong()
    }

    private companion object {
        const val EASE_NANOS = Motion.EmphasisedMs * 1_000_000f
        const val NANOS_PER_MS = 1_000_000L

        /** The most the piano defers a note (firmware 2.1.7 caps `!strikelag` at 150 ms). */
        const val LAG_MOST_MS = 150L
    }
}

/** Now playing's clock for [player], drawn the piano's lag behind it (M87: [dev.stevenjin.stevenpiano.AppGraph.strikeLagMs]). */
@Composable
internal fun rememberRollClock(player: Player): RollClock {
    val lag = LocalContext.current.graph.strikeLagMs
    return remember(player, lag) { RollClock(player::positionMicrosAt) { lag.value } }
}
