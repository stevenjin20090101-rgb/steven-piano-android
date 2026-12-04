// ============================================================================
//  Steven Piano - Android player for the self-playing acoustic piano
//  Copyright (c) 2026 Steven Jin <stevenjin20090101@gmail.com>
//  Original author & creator: Steven Jin.
//  Licensed under the MIT License (see LICENSE). This copyright and attribution
//  notice MUST be preserved in all copies or substantial portions of the work.
//  Authorship provenance (Ed25519 fingerprint): eab16a502f679465  - see PROVENANCE.md
// ============================================================================

package dev.stevenjin.stevenpiano.piano

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Notes on time paused while notes must sound the instant they are sent (M87, piano firmware 2.1.7), on a piano that says
 * `!compproto=1` and lets this tablet write: nothing at all on any other, so an older piano behaves as it always has.
 *
 * With Notes on time in force every note waits up to the lag (`!strikelag`, ≤ 150 ms) in the piano's delay line. That is
 * felt under the fingers, and it would move the key test's strikes out of the windows its microphone check listens in, so
 * while either runs the tablet holds `strikebypass 1`: nothing waits, and `!strikelag` reads 0.
 *
 * - **What goes**: `strikebypass 1` while [live] (the Keys tab on screen: its own keys and a MIDI keyboard through Live,
 *   which opens only there) or [testing] (Test every key, which is also the safety check's sweep); `strikebypass 0` as soon
 *   as neither is. Always a temporary write ([PianoSettingsRepository.bypass]): the piano never saves it, and the person's
 *   own Notes on time choice (`strikecomp`, saved) is never touched, so it stands again the moment the bypass ends.
 * - **At the connection**: the piano starts every connection at 0 (from boot, or dropped back with the link that set it),
 *   so a 1 goes again once its first answer shows the fact, if live play or the test is still on; a 1 found there with
 *   neither on is someone else's, so 0 goes.
 * - **At most once per change**, as [LedRestKeeper]: a refusal is never sent again and again.
 *
 * Event-driven only: it follows the piano's state, live play and the key test, and runs nothing on a clock.
 */
class StrikeBypassKeeper(
    private val piano: Flow<PianoState>,
    /** The Keys tab on screen with the app in the foreground: live play (a MIDI keyboard through Live opens only then). */
    private val live: Flow<Boolean>,
    /** Test every key runs (also the safety check's sweep). */
    private val testing: Flow<Boolean>,
    /** Sends `strikebypass` [StrikeTiming.ON] (true) or [StrikeTiming.OFF], as a temporary write. */
    private val send: (Boolean) -> Unit,
    private val scope: CoroutineScope,
    private val log: (String) -> Unit = { Log.i(TAG, it) },
) {
    /** This connection's memory; null before the piano's first answer with the fact on it. */
    private var here: Connection? = null

    private var started = false

    fun start() {
        if (started) return
        started = true
        scope.launch {
            combine(piano, live.distinctUntilChanged(), testing.distinctUntilChanged()) { state, keys, test -> Inputs(state, keys, test) }
                .collect(::keep)
        }
    }

    /**
     * Waits (at most [timeoutMs]) until the piano holds no lag in force: at once on a piano without `!compproto=1` or whose
     * `!strikelag` reads 0 already; otherwise once the bypass this keeper sent has been read back as 0. The key test waits
     * on it before its first strike, so its microphone windows hear each key where it was struck. True when it settled.
     */
    suspend fun settled(timeoutMs: Long = SETTLE_MS): Boolean =
        withTimeoutOrNull(timeoutMs) { piano.first { StrikeTiming.lagMs((it as? PianoState.Ready)?.facts) == 0L } } != null

    private fun keep(now: Inputs) {
        val ready = now.state as? PianoState.Ready
        if (ready == null || !StrikeTiming.supported(ready.facts)) {
            here = null   // a new connection (or none) starts afresh
            return
        }
        val connection = here ?: Connection().also { here = it }
        if (!ready.lock.writable) return   // read only, or the key still being proved: nothing goes until it may
        val wanted = if (now.live || now.testing) StrikeTiming.ON else StrikeTiming.OFF
        val holds = ready.values[StrikeTiming.BYPASS]?.trim()
        if (wanted == connection.sent) return
        if (wanted == StrikeTiming.OFF && holds != StrikeTiming.ON) {
            connection.sent = wanted   // found off (or not listed): nothing to send, and a later 1 is a change again
            return
        }
        connection.sent = wanted
        log("Notes on time: ${StrikeTiming.BYPASS} $wanted (" + when {
            now.testing -> "the key test"
            now.live -> "live play"
            else -> "nothing needs notes at once"
        } + ")")
        send(wanted == StrikeTiming.ON)
    }

    private data class Inputs(val state: PianoState, val live: Boolean, val testing: Boolean)

    /** One connection's memory: the value it last sent (or found held). */
    private class Connection {
        var sent: String? = null
    }

    private companion object {
        const val TAG = "StrikeBypass"

        /** The key test waits this long at most for the bypass to be read back. */
        const val SETTLE_MS = 2_000L
    }
}
