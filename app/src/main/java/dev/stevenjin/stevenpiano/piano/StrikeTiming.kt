// ============================================================================
//  Steven Piano - Android player for the self-playing acoustic piano
//  Copyright (c) 2026 Steven Jin <stevenjin20090101@gmail.com>
//  Original author & creator: Steven Jin.
//  Licensed under the MIT License (see LICENSE). This copyright and attribution
//  notice MUST be preserved in all copies or substantial portions of the work.
//  Authorship provenance (Ed25519 fingerprint): eab16a502f679465  - see PROVENANCE.md
// ============================================================================

package dev.stevenjin.stevenpiano.piano

/**
 * Playing like a pianist (M87, piano firmware 2.1.7; `firmware/docs/BLE_SETTINGS.md` › "Playing like a pianist (2.1.7)"),
 * as the app speaks it, in one place: the four saved switches, the live-only bypass, the facts, and what the lag in force
 * is. The app reads only `name=value` lines and the facts here; no success reply is parsed (none carries a refusal's
 * words), so the firmware's wording changes nothing else. Pure.
 *
 * - `velsmooth 0|1`: a calibrated key's loudness runs smoothly through its `steptable` points instead of snapping.
 * - `strikecomp 0|1` (Notes on time) with per-key `stepdelay` rows from the bench: every note is delayed by a lag L minus
 *   its own strike delay, so soft and loud notes sound together. In force only with `strikecomp=1`, `fullpower=0`,
 *   `velsteps` 2..8, at least one delay row, and no bypass; then `!strikelag` says L (0..150 ms), else 0.
 * - `holdpwm 0|200..4095`, `holdafter 20..500`: less current once the key is down. Off until the bench has watched the
 *   I²C errors with it on: the app never sends it but for a person's own change on the page.
 * - `strikebypass 0|1` (live only, never saved, 0 at boot, ending with the link that set it; the last writer owns it):
 *   while 1, nothing is deferred and `!strikelag` reads 0. The tablet holds it at 1 while live play or the key test needs
 *   notes on the instant ([StrikeBypassKeeper]); never a row of the table, never on the web panel (as `ledrest`).
 * - Facts: `!compproto=1` (the piano has all this), `!strikelag` (L in force, else 0), `!delaykeys` (keys with a delay row).
 */
object StrikeTiming {
    /** The facts. */
    const val PROTO = "compproto"
    const val LAG = "strikelag"
    const val DELAY_KEYS = "delaykeys"

    /** The saved settings (rows of the table, shown only while the piano lists them). */
    const val SMOOTH = "velsmooth"
    const val COMP = "strikecomp"
    const val HOLD_PWM = "holdpwm"
    const val HOLD_AFTER = "holdafter"

    /** Lighter hold's force: 0 (off) or 200..4095; Hold after: 20..500 ms. */
    const val HOLD_PWM_LEAST = 200
    const val HOLD_PWM_MOST = 4095
    const val HOLD_AFTER_LEAST = 20
    const val HOLD_AFTER_MOST = 500

    /** The live-only bypass, and its two values (exactly these: anything else is "usage: strikebypass 0|1"). */
    const val BYPASS = "strikebypass"
    const val ON = "1"
    const val OFF = "0"

    /** The firmware caps L at this; a larger `!strikelag` is taken as this (the app never trusts a number past the cap). */
    const val LAG_MOST_MS = 150L

    /** The piano has it all: its dump says `!compproto=1`. */
    fun supported(facts: Map<String, String>?): Boolean = facts?.get(PROTO)?.trim() == "1"

    /** Whether [value] is what the piano takes for the bypass: exactly `0` or `1`. */
    fun accepts(value: String): Boolean = value == ON || value == OFF

    /**
     * The lag in force, ms (`!strikelag`, 0..[LAG_MOST_MS]): how long after the app sends a note the piano plays it, at
     * most. 0 on a piano without `!compproto=1`, before it says, or for anything that isn't a whole number.
     */
    fun lagMs(facts: Map<String, String>?): Long {
        if (!supported(facts)) return 0L
        val said = facts?.get(LAG)?.trim()?.toLongOrNull() ?: return 0L
        return said.coerceIn(0L, LAG_MOST_MS)
    }

    /** How many keys hold a delay row (`!delaykeys`); null before the piano says. */
    fun delayKeys(facts: Map<String, String>?): Int? = facts?.get(DELAY_KEYS)?.trim()?.toIntOrNull()

    /** What Notes on time does now, for its line ([why]). */
    sealed interface Now {
        /** Switched off: the switch's own note. */
        data object Off : Now

        /** In force: every note sounds [lagMs] after it is sent. */
        data class Lag(val lagMs: Long) : Now

        /** Full power is on: every note strikes at full strength, so there is nothing to time. */
        data object FullPower : Now

        /** The steps are off (`velsteps 0`, the smooth curve). */
        data object NoSteps : Now

        /** No key has a delay row yet (`!delaykeys` 0): the bench hasn't measured them. */
        data object NotMeasured : Now

        /** Live play or the key test holds the bypass now. */
        data object Bypassed : Now
    }

    /**
     * What Notes on time does on a piano holding [values] and saying [facts] (null: not read). The order is the one a person
     * would fix it in: Full power, then the steps, then the bench's measurements; the bypass last, as it passes by itself.
     */
    fun why(values: Map<String, String>?, facts: Map<String, String>?): Now {
        if (values?.get(COMP)?.trim() != "1") return Now.Off
        val lag = lagMs(facts)
        if (lag > 0) return Now.Lag(lag)
        return when {
            values["fullpower"]?.trim() != "0" -> Now.FullPower
            (values[LoudnessSteps.STEPS]?.trim()?.toIntOrNull() ?: 0) < LoudnessSteps.LEAST -> Now.NoSteps
            (delayKeys(facts) ?: 0) <= 0 -> Now.NotMeasured
            values[BYPASS]?.trim() == ON -> Now.Bypassed
            else -> Now.NotMeasured   // every condition met and the piano says 0: its rows give no lag (all 0 ms)
        }
    }

    /** Whether [name]'s row shows beside the others for [values]: Hold after only while Lighter hold is on. */
    fun shows(name: String, values: Map<String, String>?): Boolean {
        if (name != HOLD_AFTER) return true
        val force = values?.get(HOLD_PWM)?.trim()?.toIntOrNull() ?: return false
        return force > 0
    }
}
