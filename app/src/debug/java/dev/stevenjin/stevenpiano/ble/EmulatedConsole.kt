// ============================================================================
//  Steven Piano - Android player for the self-playing acoustic piano
//  Copyright (c) 2026 Steven Jin <stevenjin20090101@gmail.com>
//  Original author & creator: Steven Jin.
//  Licensed under the MIT License (see LICENSE). This copyright and attribution
//  notice MUST be preserved in all copies or substantial portions of the work.
//  Authorship provenance (Ed25519 fingerprint): eab16a502f679465  - see PROVENANCE.md
// ============================================================================

package dev.stevenjin.stevenpiano.ble

import java.util.Locale

/**
 * The piano's console as the firmware answers it over Bluetooth (`firmware/docs/BLE_SETTINGS.md`),
 * for the emulator's stand-in link and for tests: `dump` and `get`, every tunable with the
 * firmware's range and its reply, the four presets, the actions, `status`, and the refusals.
 * Plausible defaults (the firmware's own, lights on). A stand-in for the screen to talk to, not a
 * model of the instrument: replies are shortened, every out-of-range number says "out of range",
 * and nothing plays. Not thread-safe.
 * With a [lock] (v1.25 — M58), it is a 2.1.0 piano: the lock's facts close the dump, `claim`, `auth` and
 * `lock …` are the lock's, and on a claimed piano an untrusted connection gets "refused — not
 * authorised" for anything but reading, `off` and `broadcast`. Without one it is 2.0.x, as before.
 * With [ledColour] (M80, firmware 2.1.2, the default) it has the strip's colour: `ledcolor`, `ledtint`, `ledfade` and
 * `ledambient` after `rainspeed`, read back lower case, the tint never kept by `save`, and `!ledcolorproto=1` after the
 * lock's facts (where 2.1.2 lists it, after `!restartproto`, which this stand-in doesn't report). Without, none of them.
 * With [ledRest] too (M81, firmware 2.1.3, the default) it has the strip at rest: `ledrest` after `ledambient`, exactly `0`
 * or `1` ("usage: ledrest 0|1" otherwise), never kept by `save`, back to 0 when the link that set it drops
 * ([linkDropped]), and `!ledrestproto=1` after `!ledcolorproto=1`. Without (2.1.2), neither.
 * With [steps] too (M83, firmware 2.1.5, the default) it has the distinct loudness steps (BLE_SETTINGS.md › "Distinct
 * loudness steps"): `velsteps` after `velcurve` (stock 5), `steptable` and `calstrike` with the firmware's replies and
 * refusals word for word, one `calstrike` every 300 ms across all keys ([now]'s clock), refused on a key whose board doesn't
 * answer (the 24 V off) and while a firmware update runs ([updating]); and `!stepsproto=1`, `!stepkeys` after
 * `!ledrestproto=1`. Without (2.1.4), none of it.
 * With [pianist] too (M87, firmware 2.1.7, the default; `~/.claude/plans/pianist-firmware-2.1.7-brief.md` and the M87
 * changes): `velsmooth`, `strikecomp`, `holdpwm`, `holdafter` and the live-only `strikebypass` after `velsteps`; `stepdelay`
 * rows (one 0..250 ms delay per step of a key's `steptable` row; a key's new or cleared row clears its delay row); and
 * `!compproto=1`, `!strikelag` (the largest delay in any row, capped at 150, while `strikecomp=1`, `fullpower=0`,
 * `velsteps` 2..8 and no bypass allow; else 0) and `!delaykeys` after `!strays`. Every reply and refusal is 2.1.7's word
 * for word (`firmware/docs/BLE_SETTINGS.md` › "Playing like a pianist (2.1.7)", firmware acbacc0). Nothing is delayed:
 * the emulator plays nothing.
 * With [hybrid] too (M89, firmware 2.1.8, the default; `~/.claude/plans/hybrid-firmware-2.1.8-brief.md`): `strikewin`,
 * `topfull` and `i2cguard` after `strikebypass`, all off, saved; and `!hybridproto=1`, `!i2cfix`, `!strayfix`, `!chipfix`
 * after `!delaykeys` (where 2.1.8 lists them, after `!calat`, which this stand-in doesn't report). The counters stay 0
 * unless [fixed] sets them (the emulator plays nothing, so nothing is garbled). Every reply and refusal is 2.1.8's word for
 * word (`firmware/docs/BLE_SETTINGS.md` › "The hybrid (2.1.8)", `src/main.cpp`).
 */
class EmulatedConsole(
    facts: Map<String, String> = DEFAULT_FACTS,
    var lock: EmulatedLock? = null,
    var ledColour: Boolean = true,
    var ledRest: Boolean = true,
    var steps: Boolean = true,
    /** M85, firmware 2.1.6: `boardaddr` and its facts. */
    var boardAddr: Boolean = true,
    /** M87, firmware 2.1.7: playing like a pianist (smooth steps, Notes on time, the lighter hold, the bypass). */
    var pianist: Boolean = true,
    /** M89, firmware 2.1.8: the hybrid (the strike window, the top step at full power) and the board guard. */
    var hybrid: Boolean = true,
    /** The piano's millis() for `calstrike`'s 300 ms. */
    private val now: () -> Long = { System.nanoTime() / NANOS_PER_MS },
) {
    private val facts = LinkedHashMap(facts)
    private val values = LinkedHashMap<String, String>().apply { TUNABLES.forEach { put(it.name, it.default) } }

    /**
     * The boards as the emulator's power plug leaves them (v1.26 — M60): MISSING while the 24 V supply is off, OK once it
     * is up; null, the default, while no fake plug feeds it, and `!boards` is the facts' own, as before.
     */
    var railBoards: () -> String? = { null }

    /**
     * M85: each board's address as the piano looks for it (`boardaddr`, kept by the piano), and where a board really
     * answers when its switches say otherwise ([stuck]: board to address, e.g. 5 to 0x4D for the new piano's dead A3).
     */
    private val boardAddresses = IntArray(BOARD_COUNT) { BOARD_BASE + it }
    var stuck: Map<Int, Int> = emptyMap()

    /** Where board [board] really answers. */
    private fun realAddress(board: Int): Int = stuck[board] ?: (BOARD_BASE + board)

    /** `!boards` with M85's moves: a board answers where the piano looks only if that's where it really is. */
    private fun movedBoards(base: String): String {
        if (stuck.isEmpty()) return base
        return base.split(',').mapIndexed { board, state ->
            if (board < BOARD_COUNT && boardAddresses[board] != realAddress(board)) "MISSING" else state
        }.joinToString(",")
    }

    /** `!strays`: the addresses a board really answers at where the piano doesn't look. */
    private fun strays(): String =
        (0 until BOARD_COUNT).map(::realAddress).filter { it !in boardAddresses }.joinToString(",") { "%02x".format(it) }

    /** Whether a firmware update runs now (M83: `calstrike`, which drives a coil, is refused meanwhile). */
    var updating: () -> Boolean = { false }

    /** M83, firmware 2.1.5: each calibrated key's row, and when the last `calstrike` struck (the piano's ms). */
    private val rows = sortedMapOf<Int, List<Int>>()
    private var lastStrikeMs: Long? = null

    /** M87, firmware 2.1.7: each key's strike delays (ms), one per step of its `steptable` row. */
    private val delays = sortedMapOf<Int, List<Int>>()

    /** M89, firmware 2.1.8: the board guard's counters since the piano started, in `dump` order. */
    private val fixes = linkedMapOf(I2C_FIX to 0L, STRAY_FIX to 0L, CHIP_FIX to 0L)

    /** M89: the board guard's counter [name] (`i2cfix`, `strayfix` or `chipfix`) now reads [count] (tests, the emulator's property). */
    fun fixed(name: String, count: Long) {
        require(name in fixes) { "not a board guard counter: $name" }
        fixes[name] = count.coerceAtLeast(0L)
    }

    /** A new connection (the lock's trust and nonce are each connection's own). */
    fun connected() {
        lock?.connected()
    }

    /** Whether notes and the pedal from this connection play: no lock, an open piano, a trusted connection or guest play. */
    fun notesAllowed(): Boolean = lock?.notesAllowed() ?: true

    /** The piano's fact [name] (without its "!") now reads [value]: a firmware update's `!fw` and `!ota` (v1.6 — M21). */
    fun setFact(name: String, value: String) {
        facts[name] = value
    }

    /** What the piano prints back for one command line, without the "> command" echo. */
    fun handle(line: String): List<String> {
        val command = line.trim()
        if (command.isEmpty()) return emptyList()
        val name = command.substringBefore(' ')
        val argument = command.substringAfter(' ', "").trim()
        if (name in REFUSED) return listOf("  refused over Bluetooth — use the USB console")
        lock?.let { piano ->
            piano.handle(command)?.let { return it }
            if (!piano.allows(command)) return listOf(EmulatedLock.NOT_AUTHORISED)
        }
        return when {
            command == "dump" -> dump()
            name == "get" -> listOf(read(argument) ?: "  unknown setting")
            command == "status" -> status()
            command == "help" -> listOf("  dump, get <name>, status, off, save, ledtest <midi>, soft, cinematic, expressive, snappy …")
            command == "off" -> listOf("  all keys released (per-board + ALLCALL)")
            command == "panic" -> {
                values["fullpower"] = "1"
                listOf("  PANIC: all solenoids released, Full Power forced ON")
            }
            command == "save" -> listOf(SAVED)
            command in PRESETS -> preset(command)
            name == "ledtest" -> ledTest(argument)
            name == "testmin" || name == "testmax" -> strikeTest(name == "testmax", argument)
            name == "note" -> emptyList()
            name == BOARD_ADDR && boardAddr -> boardAddr(argument)   // M85, firmware 2.1.6
            name == "calstrike" && stepsHere() -> calStrike(command)   // M83, firmware 2.1.5
            name == "steptable" && stepsHere() -> stepTable(command)
            name == STEP_DELAY && pianistHere() -> stepDelay(command)   // M87, firmware 2.1.7
            name in PIANIST && pianistHere() && argument.isNotEmpty() -> pianist(name, argument)
            name in HYBRID && hybridHere() && argument.isNotEmpty() -> hybrid(name, argument)   // M89, firmware 2.1.8
            name in SOFT_RELEASE && argument.isNotEmpty() -> listOf("  unknown — soft release was removed in 2.1.4 (every key-up is a plain cut)")
            argument.isNotEmpty() && (name in values || name == "minwhite") && has(name) ->
                set(if (name == "minwhite") "min" else name, argument)
            else -> listOf("  unknown command — type 'help'")
        }
    }

    /** The value [name] holds, as `dump` writes it; facts with their "!" (the lock's too). */
    fun valueOf(name: String): String? {
        if (name == BOARD_ADDR) return if (boardAddr) boardAddresses.joinToString(",") { "%02x".format(it) } else null   // M85
        if (!name.startsWith("!")) return values[name]?.takeIf { has(name) }
        val fact = name.removePrefix("!")
        if (fact == BOARDS) return movedBoards(railBoards() ?: facts[BOARDS] ?: "")
        if (fact == BOARD_ADDR_PROTO && boardAddr) return "1"   // M85
        if (fact == STRAYS && boardAddr) return strays()
        if (fact == LED_COLOR_PROTO && ledColour) return "1"
        if (fact == LED_REST_PROTO && restsHere()) return "1"
        if (fact == STEPS_PROTO && stepsHere()) return "1"   // M83
        if (fact == STEP_KEYS && stepsHere()) return rows.size.toString()
        if (fact == COMP_PROTO && pianistHere()) return "1"   // M87
        if (fact == STRIKE_LAG && pianistHere()) return lagInForce().toString()
        if (fact == DELAY_KEYS && pianistHere()) return delays.size.toString()
        if (fact == HYBRID_PROTO && hybridHere()) return "1"   // M89
        if (fact in fixes && hybridHere()) return fixes.getValue(fact).toString()
        return facts[fact] ?: lock?.fact(fact)
    }

    private fun dump(): List<String> =
        facts.map { (name, value) -> "!$name=" + (if (name == BOARDS) valueOf("!$BOARDS") ?: value else value) } +
            lock?.facts().orEmpty().map { (name, value) -> "!$name=$value" } +
            (if (ledColour) listOf("!$LED_COLOR_PROTO=1") else emptyList()) +
            (if (restsHere()) listOf("!$LED_REST_PROTO=1") else emptyList()) +
            (if (stepsHere()) listOf("!$STEPS_PROTO=1", "!$STEP_KEYS=${rows.size}") else emptyList()) +
            (if (boardAddr) listOf("!$BOARD_ADDR_PROTO=1", "!$STRAYS=${strays()}") else emptyList()) +
            (if (pianistHere()) listOf("!$COMP_PROTO=1", "!$STRIKE_LAG=${lagInForce()}", "!$DELAY_KEYS=${delays.size}") else emptyList()) +
            (if (hybridHere()) listOf("!$HYBRID_PROTO=1") + fixes.map { (name, count) -> "!$name=$count" } else emptyList()) +
            values.filterKeys(::has).map { (name, value) -> "$name=$value" } +
            (if (boardAddr) listOf("$BOARD_ADDR=${valueOf(BOARD_ADDR)}") else emptyList()) + "end"

    /** Whether this piano has [name]: the LED colour's keys from 2.1.2 ([ledColour]), `ledrest` from 2.1.3 ([ledRest]). */
    private fun has(name: String): Boolean = when (name) {
        LED_REST -> restsHere()
        VEL_STEPS -> stepsHere()
        in PIANIST -> pianistHere()
        in HYBRID -> hybridHere()
        in LED_COLOUR -> ledColour
        else -> true
    }

    /** 2.1.3 has the strip's colour too. */
    private fun restsHere(): Boolean = ledColour && ledRest

    /** 2.1.5 has everything 2.1.3 has. */
    private fun stepsHere(): Boolean = restsHere() && steps

    /** 2.1.7 has everything 2.1.5 has (the board addresses of 2.1.6 too). */
    private fun pianistHere(): Boolean = stepsHere() && boardAddr && pianist

    /** 2.1.8 has everything 2.1.7 has. */
    private fun hybridHere(): Boolean = pianistHere() && hybrid

    /**
     * M87: the lag in force, ms: the largest delay in any row, capped at 150; 0 with no rows, or unless `strikecomp=1`,
     * `fullpower=0`, `velsteps` ≥ 2 and no bypass.
     */
    fun lagInForce(): Int {
        if (!pianistHere() || values[STRIKE_COMP] != "1" || values["fullpower"] != "0" || values[STRIKE_BYPASS] == "1") return 0
        if ((values[VEL_STEPS]?.toIntOrNull() ?: 0) < 2) return 0
        return (delays.values.flatten().maxOrNull() ?: 0).coerceAtMost(LAG_MOST_MS)
    }

    /** M87: one of 2.1.7's settings written ([PIANIST]), with its reply or refusal word for word. */
    private fun pianist(name: String, argument: String): List<String> {
        val v = argument.toLongOrNull()
        val fullPower = values["fullpower"] == "1"
        val stepsOff = (values[VEL_STEPS]?.toIntOrNull() ?: 0) < 2
        return when (name) {
            "velsmooth" -> {
                if (v == null || v !in 0L..1L) return listOf("  velsmooth out of range (0 or 1)")
                values[name] = v.toString()
                listOf(
                    "  velsmooth = $v: " + (if (v == 1L) "loudness slides between a key's steps" else "every note snaps to a step") +
                        if (fullPower || stepsOff) " (shows with fullpower 0 and velsteps 2..8)" else "",
                )
            }
            STRIKE_COMP -> {
                if (v == null || v !in 0L..1L) return listOf("  strikecomp out of range (0 or 1)")
                values[name] = v.toString()
                val lag = lagInForce()
                listOf(
                    when {
                        v == 0L -> "  strikecomp = 0: every note goes at once"
                        lag > 0 -> "  strikecomp = 1: every note waits $lag ms less its strike delay"
                        else -> "  strikecomp = 1 (not in force: needs fullpower 0, velsteps 2..8 and a stepdelay row" +
                            (if (values[STRIKE_BYPASS] == "1") "; strikebypass is 1" else "") + ")"
                    },
                )
            }
            "holdpwm" -> {
                if (v == null || v !in 0L..4095L || (v != 0L && v < HOLD_PWM_LEAST)) return listOf("  holdpwm out of range (0 or 200..4095)")
                values[name] = v.toString()
                listOf(
                    if (v == 0L) {
                        "  holdpwm = 0: a struck key stays at its strike level"
                    } else {
                        "  holdpwm = $v: a key struck harder drops to it ${values["holdafter"]} ms after the strike" +
                            if (fullPower) " (shows once fullpower is 0)" else ""
                    },
                )
            }
            "holdafter" -> {
                if (v == null || v !in 20L..500L) return listOf("  holdafter out of range (20..500 ms)")
                values[name] = v.toString()
                listOf("  holdafter = $v ms" + if (values["holdpwm"] == "0") " (holdpwm is 0: no drop)" else "")
            }
            else -> {   // strikebypass: exactly 0 or 1, live only; set over Bluetooth, it ends with the link
                if (argument != "0" && argument != "1") return listOf("  usage: strikebypass 0|1")
                values[name] = argument
                listOf("  strike bypass = $argument (live only, never saved; ends with this Bluetooth link)")
            }
        }
    }

    /**
     * M89: one of 2.1.8's settings written ([HYBRID]), with its reply or refusal word for word (`src/main.cpp`): a whole
     * number and nothing else, as the firmware's `parseLongIn` (strtol to the end) takes it.
     */
    private fun hybrid(name: String, argument: String): List<String> {
        val v = argument.toLongOrNull()
        val fullPower = values["fullpower"] == "1"
        return when (name) {
            STRIKE_WIN -> {
                if (v == null || v !in 0L..STRIKE_WIN_MOST || (v != 0L && v < STRIKE_WIN_LEAST)) return listOf("  strikewin out of range (0 or 40..300 ms)")
                values[name] = v.toString()
                listOf(
                    if (v == 0L) {
                        "  strikewin = 0: a key is held at its strike level"
                    } else {
                        "  strikewin = $v ms: a soft key goes to full power $v ms after its strike" +
                            (if (values["holdpwm"] != "0") " (holdpwm not used while this is on)" else "") +
                            if (fullPower) " (shows once fullpower is 0)" else ""
                    },
                )
            }
            TOP_FULL -> {
                if (v == null || v !in 0L..1L) return listOf("  topfull out of range (0 or 1)")
                values[name] = v.toString()
                val stepsOff = (values[VEL_STEPS]?.toIntOrNull() ?: 0) < 2
                listOf(
                    "  topfull = $v: " + (if (v == 1L) "the top loudness step strikes at full power" else "the top step strikes at its own PWM") +
                        if (v == 1L && (fullPower || stepsOff)) " (shows with fullpower 0 and velsteps 2..8)" else "",
                )
            }
            else -> {   // i2cguard
                if (v == null || v !in 0L..1L) return listOf("  i2cguard out of range (0 or 1)")
                values[name] = v.toString()
                listOf(
                    "  i2cguard = $v: " +
                        if (v == 1L) "every coil write is read back, and the boards are scrubbed for stray outputs" else "writes as before, no read-back",
                )
            }
        }
    }

    /** M89, for the emulator's log: the hybrid as the piano holds it, and the guard's counters. */
    fun hybridLine(): String =
        "strikewin ${values[STRIKE_WIN]}, topfull ${values[TOP_FULL]}, i2cguard ${values[I2C_GUARD]} (fullpower ${values["fullpower"]}, " +
            "velsteps ${values[VEL_STEPS]}, holdpwm ${values["holdpwm"]}); fixed: " + fixes.entries.joinToString(", ") { (name, count) -> "!$name=$count" }

    /** M87, for the emulator's log: Notes on time as the piano holds it, and the lag it gives. */
    fun pianistLine(): String =
        "strikecomp ${values[STRIKE_COMP]}, fullpower ${values["fullpower"]}, velsteps ${values[VEL_STEPS]}, strikebypass " +
            "${values[STRIKE_BYPASS]}, delay rows on ${delays.size} key" + (if (delays.size == 1) "" else "s") +
            " (largest ${delays.values.flatten().maxOrNull() ?: 0} ms): !strikelag=${lagInForce()}; velsmooth ${values["velsmooth"]}, " +
            "holdpwm ${values["holdpwm"]}, holdafter ${values["holdafter"]}"

    /**
     * M87, the emulator's `debug.stevenpiano.strikelag`: key 60 given a five-step row and a delay row whose largest is [ms],
     * as a bench test would leave it, so Notes on time has a lag to give (once it is on, Full power off, the steps on).
     */
    fun seedDelays(ms: Int) {
        val most = ms.coerceIn(0, STEP_DELAY_MOST)
        rows[SEED_KEY] = listOf(1800, 2300, 2800, 3400, 4095)
        delays[SEED_KEY] = listOf(most, most * 3 / 4, most / 2, most / 3, most / 4)
    }
    /** The keys holding a calibration row and their PWMs (M83), for the emulator's log. */
    fun stepRows(): Map<Int, List<Int>> = rows.toMap()

    /**
     * `boardaddr <board> <hex>|default` (M85) as 2.1.6 answers it: `usage:` unless a board 0..6 and an address 40..77 or
     * `default`; refused while an update runs, on a clash with another board, or on a reserved address; else taken and
     * kept, answering whether a board is there. (The emulator has no coils on to refuse for.)
     */
    private fun boardAddr(argument: String): List<String> {
        val usage = listOf("  usage: boardaddr [<board 0..6> <hex 40..77>|default]")
        val parts = argument.split(' ').filter { it.isNotEmpty() }
        val board = parts.getOrNull(0)?.toIntOrNull()?.takeIf { it in 0 until BOARD_COUNT } ?: return usage
        if (parts.size != 2) return usage
        if (updating()) return listOf("  boardaddr refused: updating firmware")
        val address = if (parts[1].equals("default", true)) {
            BOARD_BASE + board
        } else {
            parts[1].removePrefix("0x").removePrefix("0X").toIntOrNull(16) ?: return usage
        }
        // 2.1.6's refusals word for word (BLE_SETTINGS.md › "A board at another address"); a board's own default gets no pass.
        val refusal = when {
            address in 0x78..0x7F -> "0x78..0x7F are reserved on the I2C bus"
            address !in 0x40..0x77 -> "a power board answers at 0x40..0x77 only"
            address == 0x70 -> "0x70 is All Call (every board answers it)"
            address == 0x71 || address == 0x72 || address == 0x74 -> "0x71, 0x72 and 0x74 are the boards' group addresses"
            address == 0x47 -> "that is the pedal board's address"
            else -> (0 until BOARD_COUNT).firstOrNull { it != board && boardAddresses[it] == address }
                ?.let { "board $it already answers at 0x%02X".format(address) }
        }
        if (refusal != null) return listOf("  boardaddr refused: $refusal")
        boardAddresses[board] = address
        val answers = realAddress(board) == address
        return listOf("  boardaddr $board = 0x%02X: ".format(address) + if (answers) "OK (it answers)" else "MISSING (nothing answers there)")
    }

    /**
     * `calstrike <note> <pwm>` (M83) as 2.1.5 answers it: refused while an update runs; `usage:` unless exactly a note
     * 0..127 and a PWM 1..4096; "too soon" within 300 ms of the last strike, any key; "busy or has no board" on a key whose
     * power board doesn't answer (the 24 V off) or off the piano's 84; else struck for 100 ms.
     */
    private fun calStrike(command: String): List<String> {
        if (updating()) return listOf("  refused — updating firmware")
        val parts = command.removePrefix("calstrike ").split(' ')
        val note = parts.getOrNull(0)?.toIntOrNull()
        val pwm = parts.getOrNull(1)?.toIntOrNull()
        if (parts.size != 2 || note == null || pwm == null || note !in 0..127 || pwm !in 1..4096) {
            return listOf("  usage: calstrike <note 0..127> <pwm 1..4096>")
        }
        val t = now()
        val last = lastStrikeMs
        if (last != null && t - last < CAL_STRIKE_GAP_MS) return listOf("  calstrike refused: too soon (one every $CAL_STRIKE_GAP_MS ms)")
        if (!boardAnswers(note)) return listOf("  calstrike refused: that key is busy or has no board")
        lastStrikeMs = t
        return listOf("  calstrike $note at $pwm: struck for $CAL_STRIKE_MS ms")
    }

    /** Whether [note]'s power board answers: one of the piano's 84, its board OK in `!boards`. */
    private fun boardAnswers(note: Int): Boolean {
        if (note !in KEYS) return false
        val boards = (valueOf("!$BOARDS") ?: "").split(',')
        return boards.getOrNull((note - KEYS.first) / 12)?.trim() == "OK"
    }

    /** `steptable …` (M83) as 2.1.5 answers it: print, clear one, clear all, or set 2..8 rising PWMs 1..4095. */
    private fun stepTable(command: String): List<String> {
        val usage = listOf("  usage: steptable <note> [p1..pN rising 1..4095 | clear] | steptable clear")
        if (command == "steptable clear") {
            rows.clear()
            delays.clear()   // M87: a key's row set or cleared clears its delay row
            return listOf("  steptable cleared: every key spreads its steps over min..max")
        }
        val tokens = command.removePrefix("steptable").split(' ').filter { it.isNotEmpty() }
        val note = tokens.firstOrNull()?.toIntOrNull()?.takeIf { it in 0..127 } ?: return usage
        val rest = tokens.drop(1)
        if (rest.isEmpty()) {
            val row = rows[note] ?: return listOf("  steptable $note: not calibrated")
            return listOf("  steptable $note:" + row.joinToString("") { " $it" })
        }
        if (rest == listOf("clear")) {
            rows.remove(note)
            delays.remove(note)   // M87
            return listOf("  steptable $note cleared")
        }
        val pwms = ArrayList<Int>()
        for (token in rest) {
            val pwm = token.toIntOrNull()
            if (pwms.size >= VEL_STEPS_MAX || pwm == null || pwm !in 1..4095 || (pwms.isNotEmpty() && pwm <= pwms.last())) return usage
            pwms += pwm
        }
        if (pwms.size < 2) return usage
        rows[note] = pwms
        delays.remove(note)   // M87: the delays were measured at the old row's PWMs
        return listOf("  steptable $note = ${pwms.size} steps (saved by save or the auto-save)")
    }

    /**
     * `stepdelay …` (M87, firmware 2.1.7): print one (`  stepdelay 60: 62 48 39 31`, or `none`), clear one, clear all, or set
     * one delay 0..250 ms per step of the key's `steptable` row (refused without a row of that length), word for word.
     */
    private fun stepDelay(command: String): List<String> {
        val usage = listOf("  usage: stepdelay <note> [d1..dN 0..250, one per step | clear] | stepdelay clear")
        if (command == "stepdelay clear") {
            delays.clear()
            return listOf("  stepdelay cleared: no key has strike delays")
        }
        val tokens = command.removePrefix(STEP_DELAY).split(' ').filter { it.isNotEmpty() }
        val note = tokens.firstOrNull()?.toIntOrNull()?.takeIf { it in 0..127 } ?: return usage
        val rest = tokens.drop(1)
        if (rest.isEmpty()) {
            val row = delays[note] ?: return listOf("  stepdelay $note: none")
            return listOf("  stepdelay $note:" + row.joinToString("") { " $it" })
        }
        if (rest.first() == "clear") {
            if (rest.size > 1) return usage
            delays.remove(note)
            return listOf("  stepdelay $note cleared")
        }
        val ms = rest.map { it.toIntOrNull() ?: return usage }
        if (ms.size > VEL_STEPS_MAX || ms.any { it !in 0..STEP_DELAY_MOST }) return usage
        if (rows[note]?.size != ms.size) return listOf("  stepdelay refused: key $note has no steptable row of that length")
        delays[note] = ms
        return listOf("  stepdelay $note = ${ms.size} delays (saved by save or the auto-save)")
    }

    /**
     * The link that set `ledrest` dropped (M81, firmware 2.1.3): it goes back to 0, as the piano lets the strip down to the
     * notes. True when it was 1 (the emulator's log says so).
     */
    fun linkDropped(): Boolean {
        val was = values[LED_REST] == "1"
        values[LED_REST] = "0"
        if (values[STRIKE_BYPASS] == "1") bypassDropped = true
        values[STRIKE_BYPASS] = "0"   // M87: the bypass ends with the link that set it too
        return was
    }

    /** M87: whether the last [linkDropped] ended a `strikebypass 1` (read once, for the emulator's log). */
    fun bypassEnded(): Boolean = bypassDropped.also { bypassDropped = false }

    private var bypassDropped = false

    /** What the strip shows now, in words, for the emulator's log (M80): the tint over the colour, and the fade to it. */
    fun stripColour(): String {
        val tint = values["ledtint"]
        val shown = if (tint == null || tint == "off") "ledcolor ${values["ledcolor"]}" else "ledtint $tint over ledcolor ${values["ledcolor"]}"
        val rest = if (!restsHere()) "" else if (values[LED_REST] == "1") ", at rest: solid" else ", at rest: notes only"
        return "$shown, fading over ${values["ledfade"]} ms, glow ${values["ledambient"]}, mode ${values["ledmode"]}, palette ${values["reactcolor"]}$rest"
    }

    /** `get`'s line: a setting as `name=value`; a fact as `!name=value`, named with its "!" or without (v1.26 — M60: as the firmware). */
    private fun read(name: String): String? {
        valueOf(name)?.let { return "$name=$it" }
        if (!name.startsWith("!")) valueOf("!$name")?.let { return "!$name=$it" }
        return null
    }

    private fun set(name: String, argument: String): List<String> {
        val tunable = TUNABLES.first { it.name == name }
        return when (val range = tunable.range) {
            Range.Switch -> {
                val on = (argument.toIntOrNull() ?: 0) != 0   // the firmware's atoi: anything else reads as 0
                values[name] = if (on) "1" else "0"
                when {
                    // M83b: Full power's replies word for word (BLE_SETTINGS.md › "Distinct loudness steps" quotes them).
                    name == "fullpower" && on -> listOf("  fullpower = ON — every NoteOn drives FULL_ON. Max force, no hum, no velocity.")
                    name == "fullpower" -> listOf("  fullpower = OFF — velocity-mapped PWM with min/max/velmult.")
                    else -> listOf("  $name = ${if (on) "ON" else "OFF"}")
                }
            }
            is Range.Whole -> {
                val v = argument.toIntOrNull() ?: 0
                val allowed = v in range.low..range.high || (range.zeroIsOff && v == 0)
                when {
                    range.clamps -> {
                        values[name] = v.coerceIn(range.low, range.high).toString()
                        listOf("  $name = ${values[name]} (clamped to ${range.low}..${range.high})")
                    }
                    !allowed -> listOf("  $name out of range (${if (range.zeroIsOff) "0 = off, or " else ""}${range.low}..${range.high}${range.unit})")
                    else -> {
                        values[name] = v.toString()
                        buildList {
                            if (name == "volume" && v < 100 && values["fullpower"] == "1") {
                                values["fullpower"] = "0"
                                add("[vol] Full Power turned OFF — required for soft playing (it forces every note to max force)")
                            }
                            add("  $name = $v")
                        }
                    }
                }
            }
            is Range.Decimal -> {
                val v = argument.toFloatOrNull() ?: 0f
                if (v < range.low || v > range.high) {
                    listOf("  $name out of range (${range.low}..${range.high})")
                } else {
                    values[name] = two(v)
                    listOf("  $name = ${two(v)}")
                }
            }
            // M80, firmware 2.1.2: six hex digits (any case, read back lower case), the tint `off` too.
            is Range.Hex -> {
                val hex = argument.lowercase(Locale.ROOT)
                if (HEX.matches(hex) || (range.off && hex == "off")) {
                    values[name] = hex
                    listOf("  $name = $hex")
                } else {
                    listOf(if (range.off) "  usage: $name RRGGBB|off" else "  usage: $name RRGGBB (6 hex digits)")
                }
            }
            // M83, firmware 2.1.5: 0 (the smooth curve) or 2..8, in the firmware's own words.
            Range.Steps -> {
                val v = argument.toIntOrNull()
                if (v == null || v !in 0..VEL_STEPS_MAX || v == 1) {
                    listOf("  velsteps out of range (0 or 2..$VEL_STEPS_MAX)")
                } else {
                    values[name] = v.toString()
                    if (v == 0) {
                        listOf("  velsteps = 0: the smooth velocity curve")
                    } else {
                        listOf("  velsteps = $v: every note snaps to one of $v fixed loudness steps" + if (values["fullpower"] == "1") " (shows once fullpower is 0)" else "")
                    }
                }
            }
            // M81, firmware 2.1.3: exactly 0 or 1, live only.
            Range.Rest -> if (argument == "0" || argument == "1") {
                values[name] = argument
                val elsewhere = if (values["ledmode"] == "3") "" else "; it shows in reactive mode only"
                listOf("  LED rest = $argument (live only, never saved; ends with this Bluetooth link)$elsewhere")
            } else {
                listOf("  usage: $name 0|1")
            }
            Range.Pianist -> emptyList()   // M87: [pianist] answers these
            Range.Hybrid -> emptyList()   // M89: [hybrid] answers these
            Range.Refused -> listOf("  refused over Bluetooth — use the USB console")
        }
    }

    private fun preset(name: String): List<String> {
        val changes = when (name) {
            // Firmware 2.1.4 removed soft release: no preset touches it.
            "soft" -> mapOf("fullpower" to "0", "volume" to "55")
            "cinematic" -> mapOf(
                "fullpower" to "0", "minstrike" to "45", "gap" to "22", "restrike" to "0", "leds" to "1", "ledmode" to "3",
            )
            "expressive" -> mapOf(
                "fullpower" to "0", "min" to "2400", "max" to "4095", "velcurve" to "1.70", "humanvel" to "6",
                "humantime" to "12", "volume" to "100",
            )
            else -> mapOf("leds" to "0", "fullpower" to "1", "gap" to "0", "minstrike" to "20", "restrike" to "0")
        }
        values.putAll(changes)
        return listOf(SAVED, "  ${name.uppercase(Locale.ROOT)} preset applied + saved")
    }

    private fun ledTest(argument: String): List<String> {
        val note = argument.toIntOrNull() ?: 0
        if (note !in 0..127) return listOf("  usage: ledtest <midi 0..127>")
        return listOf("  ledtest: note $note (${noteName(note)}) → LED ${(note - 24).coerceAtLeast(0)} lit white for 4 s — align it under the key")
    }

    private fun strikeTest(max: Boolean, argument: String): List<String> {
        val note = if (argument.isEmpty()) 60 else argument.toIntOrNull() ?: 0
        if (note !in 0..127) return listOf("  usage: testmin|testmax [midi]")
        val pwm = if (max) values["max"] else values["min"]
        return listOf("  ${if (max) "MAX" else "MIN"} on ${noteName(note)} at pwm=$pwm")
    }

    private fun status(): List<String> {
        fun v(name: String) = values.getValue(name)
        fun onOff(name: String) = if (v(name) == "1") "ON" else "OFF"
        return listOf(
            "",
            "  PWM settings: min=${v("min")}  max=${v("max")}  hold=${v("hold")} ms  velmult=${v("velmult")}",
            "  volume=${v("volume")}%  fullpower=${onOff("fullpower")}  velcurve=${v("velcurve")}",
            "  freq=${v("freq")} Hz   gap=${v("gap")} ms   minstrike=${v("minstrike")} ms",
            "  leds=${onOff("leds")}   led: bright=${v("ledbright")}/255 count=${v("ledcount")} offset=${v("ledoffset")}",
            "  pedal servo: ${if (v("pedalon") == "1") "ENABLED" else "disabled"}  board=${facts["pedalboard"]}",
            "  i2cFails=${facts["i2cfails"]} (rises during PWM-EMI storms; steady 0 is healthy)",
        ) + (if (hybridHere()) listOf(hybridStatus()) else emptyList()) + "  boards:" +
            (valueOf("!$BOARDS") ?: "").split(',').mapIndexed { i, state -> "    [$i] (MIDI ${24 + 12 * i}-${35 + 12 * i}): $state" }
    }

    /** M89: `status`'s hybrid line, as 2.1.8 prints it (no read fails here: the emulator reads nothing back). */
    private fun hybridStatus(): String {
        val window = values.getValue(STRIKE_WIN)
        return "  hybrid (2.1.8): strikewin=$window ms" + (if (window != "0") " (holdpwm not used)" else " (off)") +
            "  topfull=${values[TOP_FULL]}  i2cguard=${values[I2C_GUARD]}  fixed: writes=${fixes[I2C_FIX]} strays=${fixes[STRAY_FIX]} " +
            "chips=${fixes[CHIP_FIX]}  readfails=0"
    }

    private sealed interface Range {
        data object Switch : Range

        data class Whole(val low: Int, val high: Int, val zeroIsOff: Boolean = false, val clamps: Boolean = false, val unit: String = "") : Range

        /** Six hex digits; [off]: or `off` (the tint). */
        data class Hex(val off: Boolean = false) : Range

        /** M81: exactly `0` or `1` (`ledrest`; not the switches' atoi). */
        data object Rest : Range

        /** M83: `velsteps`, 0 or 2..8. */
        data object Steps : Range

        /** M87, firmware 2.1.7: answered by [pianist], word for word. */
        data object Pianist : Range

        /** M89, firmware 2.1.8: answered by [hybrid], word for word. */
        data object Hybrid : Range

        data class Decimal(val low: Float, val high: Float) : Range

        data object Refused : Range
    }

    private class Tunable(val name: String, val default: String, val range: Range)

    companion object {
        private const val SAVED = "[settings] saved to NVS"
        private const val BOARDS = "boards"

        /** The LED colour's keys and fact (M80, firmware 2.1.2). */
        private val LED_COLOUR = setOf("ledcolor", "ledtint", "ledfade", "ledambient")
        private const val LED_COLOR_PROTO = "ledcolorproto"

        /** The strip at rest's key and fact (M81, firmware 2.1.3). */
        private const val LED_REST = "ledrest"
        private const val LED_REST_PROTO = "ledrestproto"

        /** M85, firmware 2.1.6: the boards' addresses, their fact, and what answers where no board is looked for. */
        private const val BOARD_ADDR = "boardaddr"
        private const val BOARD_ADDR_PROTO = "boardaddrproto"
        private const val STRAYS = "strays"
        private const val BOARD_COUNT = 7
        private const val BOARD_BASE = 0x40

        /** The distinct loudness steps' key and facts (M83, firmware 2.1.5), and its limits (config.h). */
        private const val VEL_STEPS = "velsteps"
        private const val STEPS_PROTO = "stepsproto"
        private const val STEP_KEYS = "stepkeys"
        private const val VEL_STEPS_MAX = 8
        private const val CAL_STRIKE_MS = 100
        private const val CAL_STRIKE_GAP_MS = 300L
        private const val NANOS_PER_MS = 1_000_000L

        /** M87, firmware 2.1.7: its keys, its command, its facts and its limits. */
        private const val STRIKE_COMP = "strikecomp"
        private const val STRIKE_BYPASS = "strikebypass"
        private val PIANIST = setOf("velsmooth", STRIKE_COMP, "holdpwm", "holdafter", STRIKE_BYPASS)
        private const val STEP_DELAY = "stepdelay"
        private const val COMP_PROTO = "compproto"
        private const val STRIKE_LAG = "strikelag"
        private const val DELAY_KEYS = "delaykeys"
        private const val STEP_DELAY_MOST = 250
        private const val LAG_MOST_MS = 150
        private const val HOLD_PWM_LEAST = 200L
        private const val SEED_KEY = 60
        private val KEYS = 24..107
        private val HEX = Regex("^[0-9a-f]{6}$")

        /** M89, firmware 2.1.8: its keys, its facts and the strike window's limits. */
        private const val STRIKE_WIN = "strikewin"
        private const val TOP_FULL = "topfull"
        private const val I2C_GUARD = "i2cguard"
        private val HYBRID = setOf(STRIKE_WIN, TOP_FULL, I2C_GUARD)
        private const val HYBRID_PROTO = "hybridproto"
        const val I2C_FIX = "i2cfix"
        const val STRAY_FIX = "strayfix"
        const val CHIP_FIX = "chipfix"
        private const val STRIKE_WIN_LEAST = 40L
        private const val STRIKE_WIN_MOST = 300L

        /** The read-only facts in `dump` order, as the emulator reports them. */
        val DEFAULT_FACTS: Map<String, String> = linkedMapOf(
            "proto" to "1",
            "fw" to "emulator",
            "ble" to "1",
            "boards" to "OK,OK,OK,OK,OK,OK,OK",
            "i2cfails" to "0",
            "pedalboard" to "absent",
            "uptime" to "123",
        )

        private val PRESETS = setOf("soft", "cinematic", "expressive", "snappy")

        /** Soft release's keys: firmware 2.1.4 removed them, and answers a write with its own refusal. */
        private val SOFT_RELEASE = setOf("softrelease", "releasepwm", "releasems")

        private val REFUSED = setOf(
            "fire", "rawnote", "sweep", "pwm", "ramp", "reset", "blereset", "pedaltest",
            "keyforce", "keyforce_all", "keyforce_white", "keyforce_black", "waterfall",
        )

        /** Every tunable in `dump` order, with the firmware's default and range (BLE_SETTINGS.md › 4). */
        private val TUNABLES = listOf(
            Tunable("leds", "1", Range.Switch),
            Tunable("ledmode", "3", Range.Whole(0, 3)),
            Tunable("ledbright", "160", Range.Whole(0, 255)),
            Tunable("ledcount", "73", Range.Whole(1, 300)),
            Tunable("ledoffset", "0", Range.Whole(-300, 300)),
            Tunable("ledscale", "100", Range.Whole(10, 400)),
            Tunable("ledtail", "0", Range.Whole(0, 255)),
            Tunable("ledreverse", "0", Range.Switch),
            Tunable("reactcolor", "0", Range.Whole(0, 7)),
            Tunable("ledglow", "1", Range.Whole(0, 10)),
            Tunable("velbright", "0", Range.Switch),
            Tunable("decay", "6", Range.Whole(1, 40)),
            Tunable("rainspeed", "1", Range.Whole(1, 40)),
            // M80, firmware 2.1.2: the strip's colour, its tint (never saved), the fade and the glow.
            Tunable("ledcolor", "ffb066", Range.Hex()),
            Tunable("ledtint", "off", Range.Hex(off = true)),
            Tunable("ledfade", "1500", Range.Whole(0, 5000, unit = " ms")),
            Tunable("ledambient", "0", Range.Whole(0, 64)),
            Tunable("ledrest", "0", Range.Rest),   // M81, firmware 2.1.3: live only, 0 at boot
            Tunable("dimsecs", "60", Range.Whole(0, 3600)),
            Tunable("dimfloor", "0", Range.Whole(0, 255)),
            Tunable("keyviz", "1", Range.Switch),
            Tunable("fullpower", "1", Range.Switch),
            Tunable("volume", "100", Range.Whole(0, 100)),
            Tunable("velcurve", "1.60", Range.Decimal(0.4f, 3.0f)),
            Tunable("velsteps", "5", Range.Steps),   // M83, firmware 2.1.5: stock 5
            // M87, firmware 2.1.7: all off by default; the bypass live only, 0 at boot.
            Tunable("velsmooth", "0", Range.Pianist),
            Tunable("strikecomp", "0", Range.Pianist),
            Tunable("holdpwm", "0", Range.Pianist),
            Tunable("holdafter", "80", Range.Pianist),
            Tunable("strikebypass", "0", Range.Pianist),
            // M89, firmware 2.1.8: all off by default, all saved.
            Tunable("strikewin", "0", Range.Hybrid),
            Tunable("topfull", "0", Range.Hybrid),
            Tunable("i2cguard", "0", Range.Hybrid),
            Tunable("velmult", "1.00", Range.Decimal(0.1f, 5.0f)),
            Tunable("min", "1500", Range.Whole(0, 4095)),
            Tunable("minblack", "0", Range.Whole(0, 4095)),
            Tunable("max", "4095", Range.Whole(0, 4095)),
            Tunable("humanvel", "0", Range.Whole(0, 30)),
            Tunable("humantime", "0", Range.Whole(0, 40)),
            Tunable("burstgap", "110", Range.Whole(0, 600)),
            Tunable("burstboost", "60", Range.Whole(0, 100)),
            Tunable("minstrike", "60", Range.Whole(0, 500)),
            Tunable("isostrike", "95", Range.Whole(0, 500)),
            Tunable("isogap", "180", Range.Whole(0, 2000)),
            Tunable("gap", "30", Range.Whole(0, 300)),
            Tunable("hold", "2000", Range.Whole(50, 4000, clamps = true)),
            Tunable("restrike", "0", Range.Whole(40, 1000, zeroIsOff = true)),
            Tunable("freq", "1500", Range.Whole(24, 1526)),
            Tunable("keyforce_white", "1.00", Range.Refused),
            Tunable("keyforce_black", "1.00", Range.Refused),
            Tunable("pedalon", "0", Range.Switch),
            Tunable("pedalhalf", "0", Range.Switch),
            Tunable("pedalup", "205", Range.Whole(80, 600)),
            Tunable("pedaldown", "410", Range.Whole(80, 600)),
        )

        private val NAMES = arrayOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")

        private fun noteName(note: Int): String = NAMES[note % 12] + (note / 12 - 1)

        private fun two(v: Float): String = "%.2f".format(Locale.ROOT, v)
    }
}
