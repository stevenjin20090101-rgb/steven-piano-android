// ============================================================================
//  Steven Piano - Android player for the self-playing acoustic piano
//  Copyright (c) 2026 Steven Jin <stevenjin20090101@gmail.com>
//  Original author & creator: Steven Jin.
//  Licensed under the MIT License (see LICENSE). This copyright and attribution
//  notice MUST be preserved in all copies or substantial portions of the work.
//  Authorship provenance (Ed25519 fingerprint): eab16a502f679465  - see PROVENANCE.md
// ============================================================================

package dev.stevenjin.stevenpiano.power

import dev.stevenjin.stevenpiano.midi.KeyMap
import java.util.Locale
import kotlin.math.roundToInt

/** One `apower` reading as the floor watch weighs it (v1.30 — M67; [PowerWatch.sample] makes it). */
data class PowerSample(
    /** When it was asked ([RailKeeper]'s clock, ms). */
    val at: Long,
    /** The 24 V supply's draw, W. */
    val watts: Double,
    /** The most keys the router held, time-averaged over any second the reading may cover ([HeldKeys.held]). */
    val heldMost: Double,
    /** The fewest, over the same seconds. */
    val heldLeast: Double,
    /** The router's sustain pedal down at any moment the reading may cover: its motor draws 10–30 W then. */
    val pedalDown: Boolean,
    /** The piano's Full power; in PWM drive each coil draws its note's duty of [PowerWatch.COIL_WATTS], unknown here. */
    val fullPower: Boolean = true,
)

/** What the power watch makes of its readings (v1.30 — M67). */
sealed interface PowerVerdict {
    data object Fine : PowerVerdict

    /** A coil on that the music isn't holding (the floor watch), or left on after the piece: [why], for the log. */
    data class Stuck(val why: String) : PowerVerdict

    /** The supply draws [watts] at rail-up with nothing sent: a channel may be shorted. */
    data class Overdraw(val watts: Double) : PowerVerdict

    /**
     * The supply draws [watts] at rail-up with nothing sent, more than T above the plug's [usual] idle (v1.31 — M68): a
     * channel may have been on since before the rail came up.
     */
    data class AboveUsual(val watts: Double, val usual: Double) : PowerVerdict

    /**
     * v1.39 — M76 ([BoardWatch]): a whole board's worth on that nothing explains: [above] W more than the [idle] (idle) or
     * than the notes explain (playing, [idle] null); [why], for the log.
     */
    data class BoardOn(val above: Double, val idle: Double?, val why: String) : PowerVerdict

    /** v1.39 — M76 ([BoardWatch]): with nothing playing, [above] W more than the [idle] for [ms]: a key on. */
    data class CoilOn(val above: Double, val idle: Double, val ms: Long, val why: String) : PowerVerdict
}

/**
 * The power watch (v1.30 — M67; `firmware/docs/SMART_PLUG.md` › rule 11): a key stuck on (an I²C hiccup that lost a
 * release, the firmware none the wiser) seen in the 24 V supply's draw at the wall, the plug's `apower`, which owes
 * nothing to the link that failed. Pure, one per rail-up: the keeper ([RailKeeper]) reads the plug and the piano and acts.
 * Since v1.36 (M72) the draw is the SwitchBot's, from its adverts ([PlugAdverts]); the timing below ([LAG_MS]) was the
 * Shelly's `apower`, and the SwitchBot's under load is the bench's to confirm.
 *
 * - **Idle** (the pedal up): the reading at rail-up, every channel verified off and nothing sent; then the lowest reading
 *   with no key held and the pedal up. Above [CAP_WATTS] at rail-up, a channel may be shorted ([railUp]).
 * - **The floor watch** ([reading]): residual = reading − (idle + the keys held × [COIL_WATTS]). Which second `apower`
 *   averaged is the plug's own (up to [LAG_MS] before it was asked), so each reading has its residual at the most and at
 *   the fewest keys held over those seconds: over [STUCK_WATTS] even at the most, it counts; at or under it even at the
 *   fewest, the run starts again; between, the music's timing leaves it undecided and it waits. [RUN_READINGS] readings
 *   counted in a row, spanning [RUN_MS], are a coil on that the music isn't holding: long legato and big chords never do it,
 *   their keys being subtracted whichever second the plug measured. A reading with the pedal down is skipped and the run
 *   starts again; so in PWM drive (Full power off), whose coils draw their notes' duty, unknown here. **Since v1.39 (M76)
 *   its verdict is logged only, never a CUT**: it tripped falsely mid-piece on the real piano (the adverts' timing and
 *   scale unproven); while playing only [BoardWatch]'s 100 W rule and `!i2cfails` cut.
 * - **After the piece** ([afterPiece]; v1.39 — M76): `!active` above 0, or more `!i2cfails` than at the rail-up
 *   ([failsAtRailUp]), at once; on the draw only three fresh adverts all at least 40 W above idle.
 * - **The usual idle** (v1.31 — M68; [againstUsual]): a coil already on at rail-up (a shorted MOSFET) would be learned as
 *   idle above, and one channel stays under [CAP_WATTS]. So the plug's last [USUAL_KEPT] idle readings that didn't trip
 *   are kept with its pairing (since v1.39, one per rail-up, at least 5 s after the piano's link came up); with
 *   [USUAL_LEAST] of them, a rail-up's reading [USUAL_ABOVE_WATTS] or more above their median trips.
 */
class PowerWatch(railUpWatts: Double?) {
    /** The supply's draw with no key held and the pedal up, W; null before a reading (a supply drawing none isn't powered). */
    var idle: Double? = railUpWatts?.takeIf { it.isFinite() && it >= RailKeeper.WELDED_WATTS }
        private set

    /** The piano's `!i2cfails` at this rail-up; null when it didn't say. */
    var failsAtRailUp: Long? = null

    /** The floor watch's readings weighed, and the highest residual among them at the most keys held (W): for the log. */
    var readings = 0
        private set
    var highest: Double? = null
        private set

    /** The readings counted in a row: when each was asked, and its residual at the most keys held. */
    private val runAt = ArrayList<Long>()
    private val runResidual = ArrayList<Double>()

    /** The floor watch: one reading during a piece. [PowerVerdict.Stuck] once the run is long enough. */
    fun reading(sample: PowerSample): PowerVerdict {
        if (sample.pedalDown || !sample.watts.isFinite()) return restart()
        if (sample.heldMost <= 0.0 && sample.watts >= RailKeeper.WELDED_WATTS) idle = idle?.let { minOf(it, sample.watts) } ?: sample.watts
        if (!sample.fullPower) return restart()
        val base = idle ?: return restart()
        val low = sample.watts - base - sample.heldMost * COIL_WATTS   // the residual had the plug measured the busiest second
        val high = sample.watts - base - sample.heldLeast * COIL_WATTS   // and the quietest
        readings++
        highest = maxOf(highest ?: low, low)
        if (high <= STUCK_WATTS) return restart()
        if (low <= STUCK_WATTS) return PowerVerdict.Fine   // undecided: it waits
        runAt += sample.at
        runResidual += low
        val span = sample.at - runAt.first()
        if (runAt.size < RUN_READINGS || span < RUN_MS) return PowerVerdict.Fine
        return PowerVerdict.Stuck(
            "${runAt.size} readings over ${seconds(span)} s with the pedal up, ${watts(runResidual.min())}–" +
                "${watts(runResidual.max())} W above the music (idle ${watts(base)} W, T ${watts(STUCK_WATTS)} W)",
        )
    }

    /** No piece plays: the floor watch's run starts again with the next. */
    fun pause() {
        restart()
    }

    /**
     * The check after the piece (v1.39 — M76, after a false trip on the real piano): the piano's `!active` above 0, or more
     * `!i2cfails` than at the rail-up (fewer: the controller restarted), at once: the direct signals. On the draw only when
     * there are [RailKeeper.AFTER_READINGS] fresh [readings] (adverts that came after the piece's last notes), all at
     * least [BoardWatch.BOARD_IDLE_WATTS] above [idle] (the board-trip rule, v1.40 — M78 the 80 W leeway; a coil's 6 W
     * proved too tight for the plug's adverts). The trip's words with their numbers, or null when it passed.
     */
    fun afterPiece(readings: List<Double>, active: Int?, fails: Long?, idle: Double?): RailMessage? {
        if (active != null && active > 0) return RailMessage.KeysOn(active)
        val before = failsAtRailUp
        if (fails != null && before != null && fails > before) return RailMessage.BoardLost(before, fails, afterPiece = true)
        val base = idle ?: return null
        if (readings.size < RailKeeper.AFTER_READINGS || readings.any { it - base < BoardWatch.BOARD_IDLE_WATTS }) return null
        return RailMessage.AfterPiece((readings.min() - base).roundToInt(), base.roundToInt())
    }

    private fun restart(): PowerVerdict {
        runAt.clear()
        runResidual.clear()
        return PowerVerdict.Fine
    }

    companion object {
        /** One coil at Full power: 0.5 A at 24 V. In PWM drive about its duty times this. */
        const val COIL_WATTS = 12.0

        /**
         * T at Full power: half a coil. The bench refines it (SMART_PLUG.md › check 12: a 47 Ω / 25 W dummy load on the
         * 24 V is the 12 W step of one coil).
         */
        const val STUCK_WATTS = 6.0

        /** T in PWM drive: half a coil at its softest strike's duty (`min` 1500 of 4095: 2.2 W) is below this floor. */
        const val STUCK_FLOOR_WATTS = 3.0

        /**
         * The rail-up's sanity cap: more than this with nothing sent is a board on (a PCA latched high: 16 coils, about
         * 144 W). v1.39: 30 W → 100 W, as the controller now boots on the plug and the pedal's motor settles at rail-up
         * (a false trip on the real piano); a single shorted channel is left to the idle watch (10 W for 30 s: since v1.40 —
         * M78 logged only) and the piano's own `!active`.
         */
        const val CAP_WATTS = 100.0

        /** The floor watch trips on this many readings counted in a row, spanning at least [RUN_MS]. */
        const val RUN_READINGS = 8
        const val RUN_MS = 16_000L

        /**
         * `apower` is about a second's mean ([HELD_MS]), refreshed about once a second, so the second it averaged ended up
         * to this long before it was asked: the keys held are weighed over each second ending that far back, a quarter
         * second apart ([LAG_STEP_MS]).
         */
        const val LAG_MS = 1_000L
        const val LAG_STEP_MS = 250L
        const val HELD_MS = 1_000L

        /** The pedal is looked at from this long before a reading was asked: the seconds it may cover, and the motor's move. */
        const val PEDAL_MS = 2_500L

        /**
         * The floor watch looks every 1.5–2.5 s (2 s on average), stepping by the golden ratio through the spread so music
         * with a steady beat can't keep in step with it.
         */
        fun lookIn(n: Int): Long = LOOK_LEAST_MS + Math.floorMod(n.toLong() * LOOK_STRIDE, LOOK_SPREAD)

        private const val LOOK_LEAST_MS = 1_500L
        private const val LOOK_SPREAD = 1_001L
        private const val LOOK_STRIDE = 619L

        /** T, above which a draw is a coil on: [STUCK_WATTS] at Full power, [STUCK_FLOOR_WATTS] in PWM drive. */
        fun threshold(fullPower: Boolean): Double = if (fullPower) STUCK_WATTS else STUCK_FLOOR_WATTS

        /** The rail-up's reading, nothing sent yet: above [CAP_WATTS], [PowerVerdict.Overdraw]. */
        fun railUp(watts: Double?): PowerVerdict = if (watts != null && watts > CAP_WATTS) PowerVerdict.Overdraw(watts) else PowerVerdict.Fine

        /** The usual idle (v1.31 — M68): the plug's last this many rail-up readings that didn't trip are kept, this many judge. */
        const val USUAL_KEPT = 5
        const val USUAL_LEAST = 3

        /** The plug's usual idle: the median of its kept [readings], W; null with fewer than [USUAL_LEAST], too few to say. */
        fun usual(readings: List<Double>): Double? {
            val sorted = readings.filter { it.isFinite() }.sorted()
            if (sorted.size < USUAL_LEAST) return null
            val mid = sorted.size / 2
            return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2
        }

        /**
         * The rail-up's reading [watts], nothing sent yet, against the plug's [usual] idle (v1.31 — M68): more than T above
         * it, [PowerVerdict.AboveUsual]; unread, or too few [readings] kept, [PowerVerdict.Fine].
         */
        fun againstUsual(watts: Double?, readings: List<Double>, @Suppress("UNUSED_PARAMETER") fullPower: Boolean): PowerVerdict {
            val usual = usual(readings) ?: return PowerVerdict.Fine
            return if (watts != null && watts >= usual + USUAL_ABOVE_WATTS) PowerVerdict.AboveUsual(watts, usual) else PowerVerdict.Fine
        }

        /**
         * v1.40 — M78 (Steven): the one leeway of every power trip. The 24 V is cut only when the draw is at least this much
         * more than what is explained: the idle, plus the notes and the pedal while playing. A stuck board (16 coils, about
         * 144 W) clears it easily; a coil, a pedal's motor or a plug's reading off by a few watts never does. The rail-up's
         * [CAP_WATTS] stays absolute, for the controller booting; `!active`, `!i2cfails` and a coil on stay instant.
         */
        const val LEEWAY_WATTS = 80.0

        /**
         * v1.39 — M76: the rail-up trips on the usual idle only this far above it (was T, 6 W): the reading at rail-up now
         * has the piano's controller booting in it, and the plug's adverts are the bench's to prove. v1.40 — M78: the
         * uniform [LEEWAY_WATTS] (was 40 W).
         */
        const val USUAL_ABOVE_WATTS = LEEWAY_WATTS

        /** The floor watch's sample of [watts], asked at [asked] and answered at [answered] (ms), with the router's keys and pedal. */
        fun sample(
            asked: Long,
            answered: Long,
            watts: Double,
            held: (from: Long, to: Long) -> Double,
            pedalDown: (from: Long, to: Long) -> Boolean,
            fullPower: Boolean,
            /** v1.39 — M76: how far back the second the reading averaged may have ended ([BoardWatch.LAG_MS] for the board rule). */
            lagMs: Long = LAG_MS,
        ): PowerSample {
            var most = 0.0
            var least = Double.MAX_VALUE
            var back = 0L
            while (back <= lagMs) {
                val keys = held(asked - back - HELD_MS, asked - back)
                most = maxOf(most, keys)
                least = minOf(least, keys)
                back += LAG_STEP_MS
            }
            return PowerSample(asked, watts, most, least, pedalDown(asked - maxOf(PEDAL_MS, lagMs + HELD_MS), answered), fullPower)
        }

        /** "9.1", or "—" for none: a draw in the log. */
        fun watts(watts: Double?): String = watts?.let { String.format(Locale.ROOT, "%.1f", it) } ?: "—"

        private fun seconds(ms: Long): String = String.format(Locale.ROOT, "%.1f", ms / 1_000.0)
    }
}

/**
 * The keys the router holds, over time (v1.30 — M67): what the power watch weighs the supply's draw against. The player
 * tells it after each step that changed them ([record], the scheduler's thread); the rail's keeper reads it ([held],
 * [pedalDown], [struckSince]; the main thread). A key counts from its strike for at least [MIN_ON_MS] (the firmware's
 * shortest strike, `minstrike`) and at most the piano's longest hold: its hold watchdog lets every coil go then, whatever
 * the music holds, so a coil on for longer is the fault itself. [now] is the keeper's clock, ms. Thread-safe; nothing is
 * allocated as it goes.
 *
 * M87 (piano firmware 2.1.7, Notes on time): with a lag L in force ([lagMs]: the piano's `!strikelag`, read as each step
 * is recorded), the piano defers each note-on by 0..L (L less that key's own strike delay) and its note-off by the same,
 * never earlier. So a note is counted from its note-on as sent until its note-off as sent plus the L in force when it was
 * sent (its longest-hold cap moved by L too): the latest its coil may be on. A coil on past that is unexplained, as
 * before; a stretch of the pedal likewise until L after it came up. Never shorter than without the lag; with L = 0
 * exactly as before.
 */
class HeldKeys(
    /** M87: the lag in force now, ms (0..150; 0 on a piano without Notes on time). First, so `HeldKeys { clock }` is [now]. */
    private val lagMs: () -> Long = { 0L },
    private val now: () -> Long,
) {
    /** When each of the 84 keys went down; [NONE] while it is up. */
    private val downAt = LongArray(KeyMap.KEY_COUNT) { NONE }

    /** M87: the lag in force when each key went down (its coil may come on, and go off, up to this much later). */
    private val downLate = LongArray(KeyMap.KEY_COUNT)

    /** The strokes that ended, oldest first (a ring): when each key went down, and up, and the lag it went down with. */
    private val strokeFrom = LongArray(STROKES)
    private val strokeTo = LongArray(STROKES)
    private val strokeLate = LongArray(STROKES)
    private var strokeFirst = 0
    private var strokes = 0

    /** The pedal's stretches down that ended (a ring), and since when it is down now ([NONE]: up); M87: and their lags. */
    private val pedalFrom = LongArray(PEDALS)
    private val pedalTo = LongArray(PEDALS)
    private val pedalLate = LongArray(PEDALS)
    private var pedalFirst = 0
    private var pedals = 0
    private var pedalSince = NONE
    private var pedalSinceLate = 0L

    private var low = 0L
    private var high = 0L
    private var lastStrike = NONE

    /** The router's keys now ([low]: keys 24–87 as bits `key − 24`; [high]: 88–107 as bits `key − 88`) and its pedal. */
    @Synchronized
    fun record(low: Long, high: Long, pedalDown: Boolean) {
        val t = now()
        val late = lagMs().coerceIn(0L, LAG_MOST_MS)
        flip(this.low xor low, low, 0, t, late)
        flip(this.high xor high, high, Long.SIZE_BITS, t, late)
        this.low = low
        this.high = high
        if (pedalDown && pedalSince == NONE) {
            pedalSince = t
            pedalSinceLate = late
        }
        if (!pedalDown && pedalSince != NONE) {
            if (pedals == PEDALS) drop(pedal = true)
            val j = (pedalFirst + pedals++) % PEDALS
            pedalFrom[j] = pedalSince
            pedalTo[j] = t
            pedalLate[j] = maxOf(pedalSinceLate, late)
            pedalSince = NONE
        }
        while (strokes > 0 && strokeTo[strokeFirst] + MIN_ON_MS + strokeLate[strokeFirst] < t - KEPT_MS) drop(pedal = false)
        while (pedals > 0 && pedalTo[pedalFirst] + pedalLate[pedalFirst] < t - KEPT_MS) drop(pedal = true)
    }

    /**
     * The keys held over [from]..[to], time-averaged: each from its strike, [MIN_ON_MS] at least, [longestMs] at most; M87:
     * each until the lag it was sent with past its end (the averaging window is never widened, so nothing is diluted).
     */
    @Synchronized
    fun held(from: Long, to: Long, longestMs: Long): Double {
        if (to <= from) return 0.0
        var ms = 0L
        for (i in 0 until strokes) {
            val j = (strokeFirst + i) % STROKES
            val down = strokeFrom[j]
            ms += overlap(down, minOf(maxOf(strokeTo[j], down + MIN_ON_MS), down + longestMs) + strokeLate[j], from, to)
        }
        for (key in downAt.indices) {
            val down = downAt[key]
            if (down != NONE) ms += overlap(down, down + longestMs + downLate[key], from, to)
        }
        return ms.toDouble() / (to - from)
    }

    /** Whether the pedal was down at any moment of [from]..[to]; M87: a stretch counts until its lag past its end. */
    @Synchronized
    fun pedalDown(from: Long, to: Long): Boolean {
        if (pedalSince != NONE && pedalSince <= to) return true
        for (i in 0 until pedals) {
            val j = (pedalFirst + i) % PEDALS
            if (pedalFrom[j] <= to && pedalTo[j] + pedalLate[j] >= from) return true
        }
        return false
    }

    /** Whether a key was struck at or after [at]. */
    @Synchronized
    fun struckSince(at: Long): Boolean = lastStrike != NONE && lastStrike >= at

    /**
     * A strike outside the router (M83, the loudness steps' `calstrike`, which goes over the piano's console): one key held
     * from [from] to [to] (the keeper's clock, ms; [dev.stevenjin.stevenpiano.piano.LoudnessSteps.heldSpan]: its 100 ms and
     * the release lag), counted as a stroke that ended, and as a strike at [from]; no more. Anything held past [to] is the
     * fault the watches look for.
     */
    @Synchronized
    fun struckOutside(from: Long, to: Long) {
        if (to <= from) return
        if (strokes == STROKES) drop(pedal = false)
        val j = (strokeFirst + strokes++) % STROKES
        strokeFrom[j] = from
        strokeTo[j] = to
        strokeLate[j] = 0L   // M87: the console's strikes never wait in the delay line
        if (lastStrike == NONE || from > lastStrike) lastStrike = from
        val t = now()
        while (strokes > 0 && strokeTo[strokeFirst] + MIN_ON_MS + strokeLate[strokeFirst] < t - KEPT_MS) drop(pedal = false)
    }

    private fun flip(changed: Long, bits: Long, first: Int, t: Long, late: Long) {
        var left = changed
        while (left != 0L) {
            val bit = java.lang.Long.numberOfTrailingZeros(left)
            left = left and (left - 1)
            val key = first + bit
            if (key >= downAt.size) continue
            if (bits and (1L shl bit) != 0L) {
                downAt[key] = t
                downLate[key] = late
                lastStrike = t
            } else if (downAt[key] != NONE) {
                if (strokes == STROKES) drop(pedal = false)
                val j = (strokeFirst + strokes++) % STROKES
                strokeFrom[j] = downAt[key]
                strokeTo[j] = t
                strokeLate[j] = downLate[key]   // its note-off is deferred by what its note-on was
                downAt[key] = NONE
            }
        }
    }

    /** The oldest stroke, or pedal stretch, forgotten. */
    private fun drop(pedal: Boolean) {
        if (pedal) {
            pedalFirst = (pedalFirst + 1) % PEDALS
            pedals--
        } else {
            strokeFirst = (strokeFirst + 1) % STROKES
            strokes--
        }
    }

    private fun overlap(a: Long, b: Long, from: Long, to: Long): Long = (minOf(b, to) - maxOf(a, from)).coerceAtLeast(0L)

    companion object {
        /** The firmware keeps a coil on at least this long (`minstrike`, its default). */
        const val MIN_ON_MS = 60L

        /** The longest hold the firmware allows (`hold` is clamped to it): the hold taken when the piano doesn't say. */
        const val HOLD_CEILING_MS = 4_000L

        /** M87: the most a note waits in the piano's delay line (firmware 2.1.7 caps `!strikelag` at 150 ms). */
        const val LAG_MOST_MS = 150L

        /** What is kept: the last 10 s (the watch looks about 2.5 s back), 1024 strokes and 64 pedal stretches at most. */
        private const val KEPT_MS = 10_000L
        private const val STROKES = 1024
        private const val PEDALS = 64
        private const val NONE = Long.MIN_VALUE
    }
}

/**
 * The router's keys and pedal as the rail's power watch weighs them ([PowerHost.held], [PowerHost.pedalDown],
 * [PowerHost.struckSince]): [keys] with the piano's longest hold ([longestMs]) applied, and (M87) the pedal only on a piano
 * that has one ([hasPedal]: `pedalon=1`). With `pedalon=0` no motor draws, so a file's CC64 never makes the watches look
 * away (the floor watch skipping its reading, the board rule allowing the motor's watts): only a piano with its pedal on
 * explains a draw by it.
 */
class WatchedKeys(private val keys: HeldKeys, private val longestMs: () -> Long, private val hasPedal: () -> Boolean) {
    fun held(from: Long, to: Long): Double = keys.held(from, to, longestMs())

    fun pedalDown(from: Long, to: Long): Boolean = hasPedal() && keys.pedalDown(from, to)

    fun struckSince(at: Long): Boolean = keys.struckSince(at)
}
