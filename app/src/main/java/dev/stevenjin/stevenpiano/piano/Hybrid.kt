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
 * The hybrid and the board guard (M89, piano firmware 2.1.8; `firmware/docs/BLE_SETTINGS.md` › "The hybrid (2.1.8)"), as the
 * app speaks it, in one place. On 2026-12-05 the Brooks piano ran with Full power off and its power boards crashed: PWM
 * switching garbles I²C, and a board that takes a garbled message can switch outputs on by itself. The app reads only
 * `name=value` lines and the facts here; no success reply is parsed (none carries a refusal's words), so the firmware's
 * wording changes nothing else. Pure.
 *
 * - `strikewin 0|40..300` (saved, 0 off): with Full power off, a note struck below full goes to full power this many ms
 *   after its strike, so PWM switches only while the hammer is thrown. It takes precedence over `holdpwm` (Lighter hold
 *   does nothing while it is on). 100 ms is the listening calibration's strike.
 * - `topfull 0|1` (saved): with Full power off and the steps on, the top loudness step strikes at full power.
 * - `i2cguard 0|1` (saved): every coil write is read back and written again when it landed wrong (`!i2cfix`); a scrub
 *   switches off outputs on that shouldn't be (`!strayfix`) and re-initialises a board whose mode reads wrong twice in a
 *   row (`!chipfix`, which cuts every note sounding on that board).
 * - Facts: `!hybridproto=1` (the piano has all this), then the three counters, each since the piano started.
 */
object Hybrid {
    /** The facts. */
    const val PROTO = "hybridproto"
    const val WRITES_FIXED = "i2cfix"
    const val STRAYS_FIXED = "strayfix"
    const val BOARDS_FIXED = "chipfix"

    /** The guard's counters, in the order the pages show them (after I²C errors). */
    val COUNTERS: List<String> = listOf(WRITES_FIXED, STRAYS_FIXED, BOARDS_FIXED)

    /** The saved settings (rows of the table, shown only while the piano lists them). */
    const val STRIKE_WIN = "strikewin"
    const val TOP_FULL = "topfull"
    const val GUARD = "i2cguard"

    /** The strike window: 0 (off) or 40..300 ms. */
    const val STRIKE_WIN_LEAST = 40
    const val STRIKE_WIN_MOST = 300

    /** v1.53: the strike window that comes with Full power off ([windowDue]): the calibration's own strike, ms. */
    const val STRIKE_WIN_USUAL = 100

    /** The piano has it all: its dump says `!hybridproto=1`. */
    fun supported(facts: Map<String, String>?): Boolean = facts?.get(PROTO)?.trim() == "1"

    /** A counter as a whole number of 0 or more; null on a piano without the hybrid, before it says, or for anything else. */
    fun count(facts: Map<String, String>?, name: String): Long? {
        if (!supported(facts)) return null
        return facts?.get(name)?.trim()?.toLongOrNull()?.takeIf { it >= 0 }
    }

    /**
     * Whether counter [name] needs attention: a stray output switched off, or a board re-initialised, since the piano
     * started (above 0). Both are a sign of the PWM trouble; a write corrected is the guard doing its job, never amber.
     */
    fun attention(facts: Map<String, String>?, name: String): Boolean =
        name != WRITES_FIXED && name in COUNTERS && (count(facts, name) ?: 0L) > 0L

    /** Strays switched off and boards re-initialised since the piano started (0 each when it doesn't say). */
    fun strays(facts: Map<String, String>?): Long = count(facts, STRAYS_FIXED) ?: 0L

    fun boards(facts: Map<String, String>?): Long = count(facts, BOARDS_FIXED) ?: 0L

    /**
     * v1.53 (Steven: with PWM, "holding down would just be full power"): whether Full power going off should bring the strike
     * window on with it: a piano that has it, and it is off. Someone can still switch it off afterwards.
     */
    fun windowDue(values: Map<String, String>, facts: Map<String, String>): Boolean = supported(facts) && values[STRIKE_WIN]?.trim() == "0"

    /** Whether the strike window is on for [values]: Lighter hold (`holdpwm`) does nothing meanwhile. */
    fun windowOn(values: Map<String, String>?): Boolean = (values?.get(STRIKE_WIN)?.trim()?.toIntOrNull() ?: 0) > 0
}
