// ============================================================================
//  Steven Piano - Android player for the self-playing acoustic piano
//  Copyright (c) 2026 Steven Jin <stevenjin20090101@gmail.com>
//  Original author & creator: Steven Jin.
//  Licensed under the MIT License (see LICENSE). This copyright and attribution
//  notice MUST be preserved in all copies or substantial portions of the work.
//  Authorship provenance (Ed25519 fingerprint): eab16a502f679465  - see PROVENANCE.md
// ============================================================================

package dev.stevenjin.stevenpiano.ble

import android.os.Handler
import android.os.Looper
import android.util.Log
import dev.stevenjin.stevenpiano.SystemProperty
import dev.stevenjin.stevenpiano.audio.EmulatedStrikes
import dev.stevenjin.stevenpiano.diag.LinkLog
import dev.stevenjin.stevenpiano.firmware.FakeOta
import dev.stevenjin.stevenpiano.midi.MidiBatch
import dev.stevenjin.stevenpiano.power.EmulatedPlug
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The emulator has no piano: in debug builds there this link stands in (`Emulator.pianoLink`; `src/debug` only since
 * v1.24 — M57, so release builds have none of it). It "finds" the piano
 * after a moment, then logs every message it is given (`adb logcat -s PianoLink`), so the
 * stop sequence can be checked: `B0 40 00` then `B0 7B 00`.
 *
 * It has the piano's console too, answered by an [EmulatedConsole] a moment later, so the
 * Piano tab's settings work on the emulator; every line both ways is logged ("console > ledbright 40",
 * "console < ledbright=40"). The emulated piano keeps its values across connections, as a
 * powered piano does. [consoleMode] is asked on each connection: `adb shell setprop
 * debug.stevenpiano.console none` connects to a piano without a console (older firmware), `mute`
 * to one whose console never answers; anything else, the full console. `debug.stevenpiano.piano
 * away` is a piano switched off: the scan ends unfound after the real one's 12 s. Its connections (not the
 * MIDI it logs) also go to [LinkLog], so the diagnostics share has a link log on the emulator too.
 * The firmware (v1.6 — M21): with `debug.stevenpiano.fakeota` naming a [FakeOta] scenario, the
 * emulated piano reports its version and has the update service ([EmulatedOta]), and after an
 * update's OK it restarts: it drops for [BOOT_MS] and comes back as the scenario says, pending its
 * self-test and confirmed [CONFIRM_MS] later. Without the property it has neither, as firmware
 * older than 2.0.0.
 * The Bluetooth lock (v1.25 — M58): the emulated piano has firmware 2.1.0's lock ([EmulatedLock]), fresh from
 * its update: open, so the app claims it as it connects. `adb shell setprop debug.stevenpiano.lock` asks for
 * another as the next connection starts: `claimed` (by another device: read only), `pairing` (claimed by
 * another, its window open: the app claims it), `open`, or `none` (firmware 2.0.x, no lock). Each connection
 * has its own number and starts untrusted; a Note On or the pedal down from a connection the piano doesn't
 * trust is logged as not played. Its address is [ADDRESS], from the documentation range.
 * The 24 V smart plug (v1.26 — M60): with a fake plug ([EmulatedPlug], `debug.stevenpiano.plug`) the emulated piano's boards
 * follow its relay, MISSING while the supply is off; without one they always answer, as before.
 * The strip's colour (M80, firmware 2.1.2): the emulated piano takes `ledcolor`, `ledtint`, `ledfade` and `ledambient` and
 * says `!ledcolorproto=1`; each of those lines is logged again with what the strip would show ("LED strip: ledtint 3a7bd5
 * over ledcolor ffb066, fading over 1500 ms, …", `adb logcat -s PianoLink`). `adb shell setprop debug.stevenpiano.ledcolor
 * none` makes the next connection a piano without them (2.1.1 and earlier).
 * The strip at rest (M81, firmware 2.1.3): it takes `ledrest 0|1` and says `!ledrestproto=1`; each `ledrest` line is logged
 * with what the strip would show ("LED strip: ledrest 1 … at rest: solid"), and when the link drops a 1 goes back to 0 and
 * says so ("LED strip: the link that set ledrest dropped: ledrest 0, …"). `adb shell setprop debug.stevenpiano.ledrest
 * none` makes the next connection a 2.1.2 piano, without it.
 * The distinct loudness steps (M83, firmware 2.1.5): it takes `velsteps`, `steptable` and `calstrike` with the firmware's
 * replies and refusals word for word and its 300 ms between strikes, and says `!stepsproto=1` and `!stepkeys`; each of those
 * lines is logged again with its reply ("Loudness steps: calstrike 60 2400 → calstrike 60 at 2400: struck for 100 ms",
 * `adb logcat -s PianoLink`), and every struck key goes to the emulator's microphone ([EmulatedStrikes]), which answers it
 * with a loudness from a made-up curve of that key's. `adb shell setprop debug.stevenpiano.steps none` makes the next
 * connection a 2.1.4 piano, without them.
 * Playing like a pianist (M87, firmware 2.1.7): it takes `velsmooth`, `strikecomp`, `holdpwm`, `holdafter`, `strikebypass`
 * and `stepdelay`, and says `!compproto=1`, `!strikelag` and `!delaykeys`; each of those lines (and `fullpower`, `velsteps`,
 * `steptable`, which move the lag) is logged with its reply and the lag it leaves ("Pianist: strikecomp 1 → … !strikelag=62",
 * `adb logcat -s PianoLink`), and a bypass the link ends says so. `adb shell setprop debug.stevenpiano.strikelag 62` gives
 * key 60 a steptable row and a delay row whose largest is 62 ms as the next connection starts (a bench test's result), so
 * Notes on time has a lag once it is on with Full power off; `debug.stevenpiano.pianist none` makes it a 2.1.6 piano.
 * The hybrid and the board guard (M89, firmware 2.1.8): it takes `strikewin`, `topfull` and `i2cguard` and says
 * `!hybridproto=1`, `!i2cfix`, `!strayfix` and `!chipfix`; each of those lines is logged with its reply and what the piano
 * holds ("Hybrid: strikewin 100 → … fixed: !i2cfix=0, …", `adb logcat -s PianoLink`). The counters stay 0, as nothing is
 * garbled here: `adb shell setprop debug.stevenpiano.guardfix 12,1,0` sets `!i2cfix`, `!strayfix`, `!chipfix` as the next
 * connection starts (one in amber on the pages); `debug.stevenpiano.hybrid none` makes it a 2.1.7 piano.
 */
class EmulatedPianoLink(
    private val consoleMode: () -> ConsoleMode = ::consoleModeFromProperty,
    private val fakeOta: () -> FakeOta? = FakeOta::fromProperty,
    private val lockMode: () -> String? = ::lockModeFromProperty,
) : PianoLink {
    /** Which piano the emulator pretends to reach. */
    enum class ConsoleMode { Full, None, Mute }

    private val _state = MutableStateFlow<LinkState>(LinkState.Disconnected)
    override val state: StateFlow<LinkState> = _state.asStateFlow()
    private val main = Handler(Looper.getMainLooper())
    private val emulated = EmulatedConsole().apply {
        railBoards = { EmulatedPlug.boards() }   // v1.26 — M60: the 24 V on the fake plug
        updating = { (ota as? EmulatedOta)?.sessionOpen == true }   // M83: no calstrike during an update
        // M85: `adb shell setprop debug.stevenpiano.stuckboard 5:4d` before the app starts: board 5 answers only at 0x4D,
        // as the new piano's C6 with its dead A3 switch.
        stuck = SystemProperty.read(STUCK_BOARD_PROPERTY).split(':').let { parts ->
            val board = parts.getOrNull(0)?.trim()?.toIntOrNull()
            val address = parts.getOrNull(1)?.trim()?.removePrefix("0x")?.toIntOrNull(16)
            if (board != null && address != null) mapOf(board to address) else emptyMap()
        }
    }
    private val replies = MutableSharedFlow<String>(extraBufferCapacity = REPLY_BUFFER_LINES)

    @Volatile
    private var mode = ConsoleMode.Full

    @Volatile
    override var console: ConsoleChannel? = null
        private set

    private val channel = object : ConsoleChannel {
        override val lines: SharedFlow<String> = replies.asSharedFlow()

        override fun sendLine(text: String) {
            if (console !== this || PianoConsole.encode(text) == null) return
            Log.d(TAG, "console > $text")
            if (mode == ConsoleMode.Mute) return
            val answer = synchronized(emulated) { emulated.handle(text) }
            val key = text.substringBefore(' ')
            if (key in HYBRID_KEYS && !text.startsWith("get ")) {
                // M89: the hybrid and the board guard, logged with the reply and what the piano holds now.
                Log.i(TAG, "Hybrid: $text → ${answer.firstOrNull()?.trim().orEmpty()}; " + synchronized(emulated) { emulated.hybridLine() })
            }
            if (key in PIANIST_KEYS && !text.startsWith("get ")) {
                // M87: Notes on time and its neighbours, logged with the reply and the lag the piano holds now.
                Log.i(TAG, "Pianist: $text → ${answer.firstOrNull()?.trim().orEmpty()}; " + synchronized(emulated) { emulated.pianistLine() })
            }
            if (key in STEPS_KEYS) {
                // M83: the loudness steps, logged with the reply; a strike sounds in the emulator's microphone.
                val reply = answer.firstOrNull()?.trim().orEmpty()
                Log.i(TAG, "Loudness steps: $text → $reply")
                STRUCK.matchEntire(reply)?.let { EmulatedStrikes.struck(it.groupValues[1].toInt(), it.groupValues[2].toInt()) }
                if (text == "save" || text.startsWith("velsteps")) Log.i(TAG, "Loudness steps: rows on ${synchronized(emulated) { emulated.stepRows().size }} keys")
            } else if (key == LED_REST_KEY) {
                Log.i(TAG, "LED strip: $text (${answer.firstOrNull()?.trim()}), " + synchronized(emulated) { emulated.stripColour() })
            } else if (key in LED_COLOUR_KEYS) {
                Log.i(TAG, "LED strip: " + synchronized(emulated) { emulated.stripColour() })
            }
            main.postDelayed({
                if (console === this) {
                    answer.forEach { line ->
                        Log.d(TAG, "console < $line")
                        replies.tryEmit(line)
                    }
                }
            }, REPLY_MS)
        }
    }

    private val version = MutableStateFlow<String?>(null)
    override val firmwareVersion: StateFlow<String?> = version.asStateFlow()

    @Volatile
    override var ota: OtaChannel? = null
        private set

    /** The fake update scenario this connection plays, if any. */
    private var scenario: FakeOta? = null

    /** Which lock the emulated piano has ([lockMode]'s word as last applied), and the connections made. */
    private var lockApplied: String? = UNSET
    private var connections = 0L

    @Volatile
    override var address: String? = null
        private set

    /** A new connection: the lock the property asks for (when it changed), untrusted, and its number. */
    private fun connectedAgain(): LinkState.Connected {
        val word = lockMode()
        synchronized(emulated) {
            if (word != lockApplied) {
                lockApplied = word
                emulated.lock = if (word == NO_LOCK) null else EmulatedLock(EmulatedLock.Mode.named(word) ?: EmulatedLock.Mode.Open)
                LinkLog.shared.add("The emulated piano's lock: " + (word ?: EmulatedLock.Mode.Open.key))
            }
            emulated.connected()
        }
        address = ADDRESS
        return LinkState.Connected(PianoBluetooth.NAME, LOGGED_MTU, connection = ++connections)
    }

    private val found = Runnable {
        mode = consoleMode()
        synchronized(emulated) {
            emulated.ledColour = SystemProperty.read(LED_COLOUR_PROPERTY).trim() != NO_LED_COLOUR
            emulated.ledRest = SystemProperty.read(LED_REST_PROPERTY).trim() != NO_LED_REST   // M81
            emulated.steps = SystemProperty.read(STEPS_PROPERTY).trim() != NO_STEPS   // M83
            emulated.pianist = SystemProperty.read(PIANIST_PROPERTY).trim() != NO_PIANIST   // M87
            SystemProperty.read(STRIKE_LAG_PROPERTY).trim().toIntOrNull()?.let { ms ->
                emulated.seedDelays(ms)
                Log.i(TAG, "Pianist: key 60 seeded with a delay row (debug.stevenpiano.strikelag $ms): " + emulated.pianistLine())
            }
            emulated.hybrid = SystemProperty.read(HYBRID_PROPERTY).trim() != NO_HYBRID   // M89
            val counts = SystemProperty.read(GUARD_FIX_PROPERTY).split(',').map { it.trim().toLongOrNull() }
            if (counts.size == GUARD_COUNTERS.size && counts.all { it != null }) {
                GUARD_COUNTERS.zip(counts).forEach { (name, count) -> emulated.fixed(name, count!!) }
                Log.i(TAG, "Hybrid: the board guard's counters set (debug.stevenpiano.guardfix): " + emulated.hybridLine())
            }
        }
        console = if (mode == ConsoleMode.None) null else channel
        val fake = fakeOta()
        scenario = fake
        val running = fake?.running
        if (fake != null) {
            synchronized(emulated) {
                emulated.setFact("fw", running ?: "emulator")
                if (running != null) emulated.setFact("ota", "none")
            }
        }
        comeUp(running)
        Log.d(TAG, "Connected (emulated), console: ${mode.name.lowercase()}, firmware: ${running ?: "no version"}")
        LinkLog.shared.add("Connected to Steven Piano (emulated), console: ${mode.name.lowercase()}" + (fake?.let { ", firmware update scenario ${it.key}" } ?: ""))
        _state.value = connectedAgain()
    }

    /** The piano's version and update service for this connection: firmware 2.0.0 and later have both. */
    private fun comeUp(running: String?) {
        val fake = scenario
        version.value = running
        ota = if (running != null && fake != null) EmulatedOta(main, fake.script, onDrop = ::droppedMidUpdate, onRestart = ::restartAfterUpdate) else null
    }

    /** The scenario's disconnect: the piano goes, and is back [DROP_BACK_MS] later on the firmware it had. */
    private fun droppedMidUpdate() {
        goAway("The connection dropped mid-update (emulated)")
        main.postDelayed({ comeBack(scenario?.running, "none") }, DROP_BACK_MS)
    }

    /** After OK: the piano drops in [inMs], restarts, and is back [BOOT_MS] later as the scenario says. */
    private fun restartAfterUpdate(inMs: Int) {
        main.postDelayed({
            goAway("The piano restarts after its update (emulated)")
            val after = scenario?.afterRestart ?: return@postDelayed
            main.postDelayed({ comeBack(after.first, after.second) }, BOOT_MS)
        }, inMs.toLong())
    }

    private fun goAway(line: String) {
        LinkLog.shared.add(line)
        restEnds()
        console = null
        ota = null
        version.value = null
        address = null
        _state.value = LinkState.Reconnecting(1)
    }

    /** Back, running [running] with `!ota` [otaFact]; a pending image confirms itself [CONFIRM_MS] later. */
    private fun comeBack(running: String?, otaFact: String) {
        if (_state.value !is LinkState.Reconnecting) return
        synchronized(emulated) {
            emulated.setFact("fw", running ?: "emulator")
            emulated.setFact("ota", otaFact)
        }
        if (otaFact == "pending") {
            main.postDelayed({ synchronized(emulated) { emulated.setFact("ota", "confirmed") } }, CONFIRM_MS)
        }
        console = if (mode == ConsoleMode.None) null else channel
        comeUp(running)
        LinkLog.shared.add("Connected to Steven Piano (emulated) again, firmware ${running ?: "no version"}")
        _state.value = connectedAgain()
    }

    override fun expectRestart(withinMs: Long) {
        LinkLog.shared.add("The piano restarts after its update (emulated): a drop in the next ${withinMs / 1000} s is expected")
    }

    override fun connect(address: String?) {
        if (_state.value is LinkState.Connected) return
        LinkLog.shared.add("Connect (emulated): ${address ?: "no piano remembered yet"}")
        _state.value = LinkState.Scanning
        main.removeCallbacks(found)
        main.removeCallbacks(notFound)
        // `debug.stevenpiano.piano away`: the piano is switched off; the scan ends unfound, as the real one's timeout.
        main.postDelayed(if (pianoAway()) notFound else found, if (pianoAway()) SCAN_TIMEOUT_MS else SCAN_MS)
    }

    private val notFound = Runnable {
        LinkLog.shared.add("Not found (emulated): debug.stevenpiano.piano is away")
        _state.value = LinkError.NotFound().toState()
    }

    override fun disconnect() {
        main.removeCallbacks(found)
        main.removeCallbacks(notFound)
        if (_state.value != LinkState.Disconnected) LinkLog.shared.add("Disconnected (emulated)")
        restEnds()
        console = null
        ota = null
        version.value = null
        address = null
        _state.value = LinkState.Disconnected
    }

    /** M81: the link dropped, so a `ledrest 1` it set ends (firmware 2.1.3): the strip back to the notes. */
    private fun restEnds() {
        val (strip, bypass) = synchronized(emulated) { (if (emulated.linkDropped()) emulated.stripColour() else null) to emulated.bypassEnded() }
        if (bypass) Log.i(TAG, "Pianist: the link that set strikebypass dropped: strikebypass 0, " + synchronized(emulated) { emulated.pianistLine() })
        if (strip != null) Log.i(TAG, "LED strip: the link that set ledrest dropped: ledrest 0, $strip")
    }

    override fun send(batch: MidiBatch, dropPending: Boolean) {
        if (_state.value !is LinkState.Connected) return
        val plays = synchronized(emulated) { emulated.notesAllowed() }
        for (i in 0 until batch.size) {
            val status = batch.status(i)
            val data1 = batch.data1(i)
            val data2 = batch.data2(i)
            val message = "%02X %02X %02X".format(status, data1, data2)
            // What a piano that doesn't trust this connection drops (BLE_LOCK.md): logged, so the gate's work can be seen.
            val dropped = !plays && !LockGate.releases(status, data1, data2)
            Log.d(TAG, if (dropped) "$message (not played: the piano doesn't trust this connection)" else message)
        }
    }

    override fun flush(timeoutMs: Long): Boolean = true

    /** There is no piano to silence: the call is logged, so the crash path can be seen on the emulator. */
    override fun emergencySilence(timeoutMs: Long): Boolean {
        Log.d(TAG, "Emergency silence (${timeoutMs} ms): B0 40 00, B0 7B 00")
        return _state.value is LinkState.Connected
    }

    companion object {
        /** M85: a board answering at another address than its own, "board:hex" (e.g. "5:4d"). */
        private const val STUCK_BOARD_PROPERTY = "debug.stevenpiano.stuckboard"

        private const val TAG = "PianoLink"
        private const val LOGGED_MTU = 255
        private const val SCAN_MS = 1_500L
        private const val REPLY_MS = 40L
        private const val REPLY_BUFFER_LINES = 512
        private const val CONSOLE_PROPERTY = "debug.stevenpiano.console"
        private const val PIANO_PROPERTY = "debug.stevenpiano.piano"

        /** `debug.stevenpiano.lock`: the emulated piano's lock, `open` (or unset), `claimed`, `pairing`, or `none` (2.0.x). */
        private const val LOCK_PROPERTY = "debug.stevenpiano.lock"
        private const val NO_LOCK = "none"

        /** `debug.stevenpiano.ledcolor none`: a piano without the strip's colour (M80); unset, the 2.1.2 piano. */
        private const val LED_COLOUR_PROPERTY = "debug.stevenpiano.ledcolor"
        private const val NO_LED_COLOUR = "none"
        private val LED_COLOUR_KEYS = setOf("ledcolor", "ledtint", "ledfade", "ledambient")

        /** `debug.stevenpiano.ledrest none`: a piano without the strip at rest (M81, 2.1.2); unset, the 2.1.3 piano. */
        private const val LED_REST_PROPERTY = "debug.stevenpiano.ledrest"
        private const val NO_LED_REST = "none"
        private const val LED_REST_KEY = "ledrest"

        /** `debug.stevenpiano.steps none`: a piano without the loudness steps (M83, 2.1.4); unset, the 2.1.5 piano. */
        private const val STEPS_PROPERTY = "debug.stevenpiano.steps"
        private const val NO_STEPS = "none"
        private val STEPS_KEYS = setOf("velsteps", "steptable", "calstrike", "fullpower", "save")
        private val STRUCK = Regex("""^calstrike (\d+) at (\d+): struck for \d+ ms$""")

        /** M87: `debug.stevenpiano.pianist none`: a 2.1.6 piano; `debug.stevenpiano.strikelag <ms>`: key 60's delay row seeded. */
        private const val PIANIST_PROPERTY = "debug.stevenpiano.pianist"
        private const val NO_PIANIST = "none"
        private const val STRIKE_LAG_PROPERTY = "debug.stevenpiano.strikelag"
        private val PIANIST_KEYS = setOf("velsmooth", "strikecomp", "holdpwm", "holdafter", "strikebypass", "stepdelay", "fullpower", "velsteps", "steptable")
        private const val UNSET = "(unset)"

        /** M89: `debug.stevenpiano.hybrid none`: a 2.1.7 piano; `debug.stevenpiano.guardfix <i2cfix>,<strayfix>,<chipfix>`: the counters. */
        private const val HYBRID_PROPERTY = "debug.stevenpiano.hybrid"
        private const val NO_HYBRID = "none"
        private const val GUARD_FIX_PROPERTY = "debug.stevenpiano.guardfix"
        private val GUARD_COUNTERS = listOf(EmulatedConsole.I2C_FIX, EmulatedConsole.STRAY_FIX, EmulatedConsole.CHIP_FIX)
        private val HYBRID_KEYS = setOf("strikewin", "topfull", "i2cguard")

        /** The emulated piano's Bluetooth address, from the range RFC 7042 keeps for documentation. */
        const val ADDRESS = "00:00:5E:00:53:01"

        private fun lockModeFromProperty(): String? = SystemProperty.read(LOCK_PROPERTY).trim().ifEmpty { null }

        /** The real scan's timeout (PianoScanner), for the piano that stays away. */
        private const val SCAN_TIMEOUT_MS = 12_000L

        /** `debug.stevenpiano.piano away`: no piano to find (on the emulator). Read with getprop each time. */
        private fun pianoAway(): Boolean = SystemProperty.read(PIANO_PROPERTY) == "away"

        /** How long the emulated piano is away while it restarts after an update. */
        private const val BOOT_MS = 4_000L

        /** How long after coming back a pending image confirms itself (the firmware's self-test: 30 s from boot). */
        private const val CONFIRM_MS = 25_000L

        /** How long the emulated piano is away after the scenario's disconnect. */
        private const val DROP_BACK_MS = 3_000L

        /** `debug.stevenpiano.console`: "none", "mute", or unset for the full console. Read with getprop (debug builds only). */
        private fun consoleModeFromProperty(): ConsoleMode {
            val value = SystemProperty.read(CONSOLE_PROPERTY)
            return when (value) {
                "none" -> ConsoleMode.None
                "mute" -> ConsoleMode.Mute
                else -> ConsoleMode.Full
            }
        }
    }
}
