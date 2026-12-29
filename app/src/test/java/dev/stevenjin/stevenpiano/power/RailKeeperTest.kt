// ============================================================================
//  Steven Piano - Android player for the self-playing acoustic piano
//  Copyright (c) 2026 Steven Jin <stevenjin20090101@gmail.com>
//  Original author & creator: Steven Jin.
//  Licensed under the MIT License (see LICENSE). This copyright and attribution
//  notice MUST be preserved in all copies or substantial portions of the work.
//  Authorship provenance (Ed25519 fingerprint): eab16a502f679465  - see PROVENANCE.md
// ============================================================================

package dev.stevenjin.stevenpiano.power

import dev.stevenjin.stevenpiano.ble.FakePianoLink
import dev.stevenjin.stevenpiano.diag.BatteryReading
import dev.stevenjin.stevenpiano.midi.MidiBatch
import kotlin.math.roundToInt
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The 24 V rail's routine (v1.26 — M60; SMART_PLUG.md › The app's routine), piano safety: on a fake clock, with a fake
 * plug whose relay feeds fake boards (they answer 900 ms after the supply comes up, as firmware 2.1.0's re-probe does)
 * and a piano that can fall silent or lose a board. Every call the keeper makes is in [Bench.log], in order, with its time.
 * Since v1.36 (M72) the fake plug has no timer, as the SwitchBot hasn't: an ARM holds until a CUT.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RailKeeperTest {
    /** One thing the keeper did: its [kind] ("CHECK", "ARM", "CUT", "STOP", "STOP PLAYING", …), whether a CHECK was [good]. */
    data class Event(val at: Long, val kind: String, val good: Boolean? = null, val answered: Int? = null)

    /** The plug, its relay, the supply and the seven boards behind it, and the piano's console. */
    inner class Bench(private val test: TestScope) {
        val log = mutableListOf<Event>()
        var output = false
        private var armedAt = 0L
        private var toggleS = 0
        private var onSince = 0L
        val link = MutableStateFlow(true)
        var connected: Boolean
            get() = link.value
            set(value) {
                link.value = value
            }
        var silent = false
        var missing = setOf<Int>()
        var controllerFed = false
        var armWorks = true
        var cutWorks = true
        val available = MutableStateFlow(true)
        var keeper: RailKeeper? = null
        val guestCalls = mutableListOf<String>()

        /**
         * v1.38 — M75: the piano's controller on the plug too. Each ask to connect is "WAKE" in the log; with [bootMs] set,
         * the link comes up that long after an ask made while the plug is on (null: it never does).
         */
        var bootMs: Long? = null

        fun wakeLink() {
            log += Event(now(), "WAKE")
            val boot = bootMs ?: return
            if (!outputNow()) return
            test.backgroundScope.launch {
                delay(boot)
                if (outputNow()) connected = true
            }
        }

        fun now(): Long = test.currentTime

        /** v1.29 — M66: switched on by another phone, no timer. */
        fun switchOnFromOutside() {
            if (!outputNow()) onSince = now()
            output = true
            armedAt = now()
            toggleS = Int.MAX_VALUE / 1_000
        }

        /** v1.29 — M66: what the next settings look finds changed (and puts back). */
        var settingsChanged = false

        /** v1.30 — M67: what the supply draws beyond its idle while the plug is on (a coil stuck on: 12 W). */
        var extraWatts = 0.0

        /** v1.39 — M76: whether the plug answers a status over GATT. */
        var statusWorks = true

        /** v1.39 — M76: the adverts stopped at this one (null: one now at every reading, the supply as it is). */
        var lastAdvert: PlugReading? = null

        /** What the keeper logged. */
        val logs = mutableListOf<String>()

        /** v1.39 — M76: the plug switched off by someone (its button), and the piano's controller with it. */
        fun switchOffFromOutside() {
            output = false
            connected = false
        }

        private fun outputNow(): Boolean {
            if (output && now() - armedAt >= toggleS * 1_000L) output = false
            return output
        }

        val plug = object : RailPlug {
            override suspend fun arm(seconds: Int): Boolean {
                delay(RPC_MS)
                if (!armWorks) {
                    log += Event(now(), "ARM FAILED")
                    return false
                }
                if (!outputNow()) onSince = now()
                output = true
                armedAt = now()
                toggleS = Int.MAX_VALUE / 1_000   // v1.36 — M72: the SwitchBot ignores the seconds; no timer
                log += Event(now(), "ARM")
                return true
            }

            override suspend fun cut(): Boolean {
                delay(RPC_MS)
                if (!cutWorks) {
                    log += Event(now(), "CUT FAILED")
                    return false
                }
                output = false
                log += Event(now(), "CUT")
                return true
            }

            override suspend fun status(): PlugStatus? {
                delay(RPC_MS)
                log += Event(now(), "STATUS")
                if (!statusWorks) return null
                return PlugStatus(outputNow(), watts = if (outputNow()) IDLE_WATTS + extraWatts else 0.0)
            }

            /** v1.39 — M76: the latest advert's draw and when it came, no connection ("WATTS"): one now, unless [lastAdvert] holds. */
            override suspend fun reading(): PlugReading {
                log += Event(now(), "WATTS")
                return lastAdvert ?: PlugReading(if (outputNow()) IDLE_WATTS + extraWatts else 0.0, now())
            }

            override suspend fun putBack(): Boolean {
                delay(RPC_MS)
                log += Event(now(), "SETTINGS")
                return settingsChanged.also { settingsChanged = false }
            }
        }

        /** The piano's `get boards`: 60 ms when it answers, 2 s and null when it doesn't (or at once without a link). */
        suspend fun check(): Boards? {
            if (!connected) {
                log += Event(now(), "CHECK", good = false)
                return null
            }
            if (silent) {
                delay(CHECK_TIMEOUT_MS)
                log += Event(now(), "CHECK", good = false)
                return null
            }
            delay(CHECK_MS)
            val up = outputNow() && now() - onSince >= BOARDS_UP_MS
            val boards = Boards((0 until Boards.TOTAL).map { it !in missing && (up || controllerFed) })
            val baseline = keeper?.baseline?.value
            log += Event(now(), "CHECK", good = baseline == null || boards.holds(baseline), answered = boards.answered)
            return boards
        }

        val guest = object : GuestLink {
            override fun letGo() {
                guestCalls += "let go"
                connected = false
            }

            override suspend fun reconnect(): Boolean {
                delay(RECONNECT_MS)
                guestCalls += "reconnect"
                connected = true
                return true
            }

            override fun endOnPiano() {
                guestCalls += "lock guest 0"
            }
        }

        /**
         * The power watch's other readings (v1.30 — M67): the router holding [heldKeys] keys with its pedal up, keys struck
         * this rail-up ([struck]), the piano's `!active` and `!i2cfails` ([active], [fails]; "ASK …" in the log), Full power;
         * a safety check made due is "CHECK DUE".
         */
        inner class Watch : PowerHost {
            var heldKeys = 0.0
            var pedal = false
            var struck = true
            var active = "0"
            var fails = "0"
            var due = 0

            override fun held(from: Long, to: Long): Double = heldKeys

            override fun pedalDown(from: Long, to: Long): Boolean = pedal

            override fun struckSince(at: Long): Boolean = struck

            override suspend fun ask(fact: String): String? {
                log += Event(now(), "ASK $fact")
                return when (fact) {
                    RailKeeper.ACTIVE -> active
                    RailKeeper.I2C_FAILS -> fails
                    else -> null
                }
            }

            override val fullPower: Boolean = true

            override fun checkDue() {
                due++
                log += Event(now(), "CHECK DUE")
            }

            /** v1.31 — M68: the plug's usual idle as kept (the last 5), and the trips above it. */
            val usual = mutableListOf<Double>()
            var above = 0

            override fun usualIdle(): List<Double> = usual.toList()

            override fun keepIdle(watts: Double) {
                usual += watts
                if (usual.size > PowerWatch.USUAL_KEPT) usual.removeAt(0)
            }

            override fun aboveUsual() {
                above++
            }
        }

        fun keeper(power: PowerHost? = null, graceMs: () -> Long = { 0L }, cool: CoolStore? = null): RailKeeper = RailKeeper(
            scope = test.backgroundScope,
            plug = plug,
            check = ::check,
            connected = link,
            stopSequence = { log += Event(now(), "STOP") },
            stopPlaying = { log += Event(now(), "STOP PLAYING") },
            available = available,
            now = ::now,
            guest = guest,
            power = power,
            wakeLink = ::wakeLink,
            graceMs = graceMs,
            log = { logs += it },
            cool = cool,
            wall = ::now,
        ).also {
            keeper = it
            it.start()
            test.runCurrent()
        }

        /**
         * What the keeper did from [from], in order; the welded-relay look after a CUT, the watch's ("STATUS", "SETTINGS") and the
         * power watch's asks ("ASK …", v1.30 — M67) left out.
         */
        fun kinds(from: Long = 0L): List<String> =
            log.filter { it.at >= from && it.kind != "STATUS" && it.kind != "WATTS" && it.kind != "SETTINGS" && it.kind != "WAKE" && !it.kind.startsWith("ASK") }.map { it.kind }

        fun arms(from: Long = 0L, until: Long = Long.MAX_VALUE): List<Event> = log.filter { it.kind == "ARM" && it.at in from until until }
    }

    /** v1.40 — M78: the cool-down's store, the plug's on the wall clock: kept across keepers (a restart of the app). */
    class MemoryCool(var until: Long? = null) : CoolStore {
        override suspend fun coolUntil(): Long? = until

        override suspend fun setCoolUntil(wallMs: Long?) {
            until = wallMs
        }
    }

    /**
     * The rule: every ARM outside [exempt] comes right after a good CHECK (its own: no ARM between them, 3 s at most). A
     * CHECK at rail-up is good when the piano answered; after the baseline, when every baseline board did.
     */
    private fun Bench.assertEveryArmChecked(exempt: List<LongRange> = emptyList()) {
        for ((i, event) in log.withIndex()) {
            if (event.kind != "ARM" || exempt.any { event.at in it }) continue
            val before = log.subList(0, i).lastOrNull { it.kind == "CHECK" || it.kind == "ARM" }
            assertTrue("the ARM at ${event.at} ms follows its own CHECK: $before", before?.kind == "CHECK")
            assertTrue("the CHECK before the ARM at ${event.at} ms was good", before?.good == true)
            assertTrue("the CHECK just before it", event.at - before!!.at <= JUST_BEFORE_MS)
        }
    }

    private fun TestScope.upFor(bench: Bench, keeper: RailKeeper) {
        keeper.wanted(RailKeeper.PLAY, true)
        advanceTimeBy(RAIL_UP_SETTLE_MS)
        runCurrent()
        assertEquals(RailPhase.Up, keeper.phase.value)
        assertFalse(keeper.notesHeld.value)
        bench.log.clear()
    }

    // ---- Without the plug ---------------------------------------------------------------------------------------

    @Test
    fun `feature off - no calls at all, nothing held, and repower answers false`() = runTest {
        val bench = Bench(this)
        bench.available.value = false
        val watch = bench.Watch()   // v1.30 — M67: nor the power watch's
        val keeper = bench.keeper(watch)
        keeper.wanted(RailKeeper.PLAY, true)
        keeper.wanted("safety", true)
        keeper.keysOnScreen(true)
        keeper.keyPressed()
        keeper.updateRunning(true)
        keeper.startGuest(60)
        advanceTimeBy(15 * 60_000L)
        assertFalse(keeper.repower())
        keeper.cutNow()
        keeper.release()
        keeper.endGuest()
        advanceTimeBy(60_000L)
        assertEquals("not one call to the plug or the piano", emptyList<Event>(), bench.log)
        assertEquals("no safety check made due", 0, watch.due)
        assertTrue(bench.guestCalls.isEmpty())
        assertFalse("notes go as they always did", keeper.notesHeld.value)
        assertEquals(RailPhase.Off, keeper.phase.value)
        assertNull(keeper.message.value)
    }

    // ---- Rail-up -------------------------------------------------------------------------------------------------

    @Test
    fun `rail-up - a good CHECK, ARM, then the CHECK every 500 ms, and notes held until every board answers`() = runTest {
        val bench = Bench(this)
        val keeper = bench.keeper()
        assertTrue("with the plug, nothing goes while the rail is off", keeper.notesHeld.value)
        keeper.wanted(RailKeeper.PLAY, true)
        runCurrent()
        assertEquals(RailPhase.Waking, keeper.phase.value)
        assertEquals(RailMessage.Waking, keeper.message.value)
        advanceTimeBy(CHECK_MS + RPC_MS + 1)
        assertEquals(listOf("CHECK", "ARM"), bench.kinds())
        assertEquals("the CHECK before ARM finds the boards off with the rail", 0, bench.log.first().answered)
        val armedAt = bench.arms().single().at
        advanceTimeBy(500)
        assertTrue("the boards not up yet: notes still wait", keeper.notesHeld.value)
        assertEquals(RailPhase.Waking, keeper.phase.value)
        advanceTimeBy(BOARDS_UP_MS)
        runCurrent()
        assertEquals(RailPhase.Up, keeper.phase.value)
        assertFalse("every board answered: notes go", keeper.notesHeld.value)
        assertEquals((0 until 7).toSet(), keeper.baseline.value)
        assertNull("no message once up", keeper.message.value)
        val checks = bench.log.filter { it.kind == "CHECK" && it.at > armedAt }
        assertEquals("every 500 ms after ARM until all seven", listOf(armedAt + 500 + CHECK_MS, armedAt + 1000 + CHECK_MS), checks.map { it.at })
        assertEquals(listOf(0, 7), checks.map { it.answered })
        bench.assertEveryArmChecked()
    }

    @Test
    fun `rail-up holds notes at the gate - only what releases goes until the baseline`() = runTest {
        val bench = Bench(this)
        val keeper = bench.keeper()
        val link = FakePianoLink()
        val gate = RailGate(link, keeper.notesHeld)
        keeper.wanted(RailKeeper.PLAY, true)
        advanceTimeBy(300)
        gate.send(batch(0x90, 60, 90, 0x80, 61, 0, 0xB0, 64, 127, 0xB0, 64, 0, 0xB0, 123, 0), dropPending = false)
        gate.sendLive(batch(0x90, 62, 90))
        assertEquals("a Note On and the pedal down wait; Note Off, the pedal up and CC123 go", listOf("80 3D 00", "B0 40 00", "B0 7B 00"), link.messages)
        assertTrue("the crash handler's stop always goes", gate.emergencySilence(100))
        advanceTimeBy(2_000)
        runCurrent()
        assertFalse(keeper.notesHeld.value)
        link.clear()
        gate.send(batch(0x90, 60, 90), dropPending = false)
        assertEquals(listOf("90 3C 5A"), link.messages)
    }

    @Test
    fun `a trunk fault at rail-up - the boards that answered in 10 s are the baseline, and it is said`() = runTest {
        val bench = Bench(this)
        bench.missing = setOf(4)
        val keeper = bench.keeper()
        keeper.wanted(RailKeeper.PLAY, true)
        advanceTimeBy(RailKeeper.RAIL_UP_MS + 1_000)
        runCurrent()
        assertEquals(RailPhase.Up, keeper.phase.value)
        assertEquals((0 until 7).toSet() - 4, keeper.baseline.value)
        assertEquals(RailMessage.TrunkFault(6, 7, cut = false), keeper.message.value)
        assertFalse("the six play", keeper.notesHeld.value)
        advanceTimeBy(60_000)
        assertTrue("it is kept with six", bench.arms().size >= 6)
        bench.assertEveryArmChecked()
    }

    @Test
    fun `no board at all after 10 s - CUT, and said`() = runTest {
        val bench = Bench(this)
        bench.missing = (0 until 7).toSet()
        val keeper = bench.keeper()
        keeper.wanted(RailKeeper.PLAY, true)
        advanceTimeBy(RailKeeper.RAIL_UP_MS + 3_000)
        assertEquals(RailPhase.Off, keeper.phase.value)
        assertEquals(RailMessage.TrunkFault(0, 7, cut = true), keeper.message.value)
        assertEquals(listOf("STOP PLAYING", "STOP", "CUT"), bench.kinds().takeLast(3))
    }

    @Test
    fun `boards that answer with the rail off prove nothing - a fixed 1_5 s after ARM`() = runTest {
        val bench = Bench(this)
        bench.controllerFed = true
        val keeper = bench.keeper()
        keeper.wanted(RailKeeper.PLAY, true)
        advanceTimeBy(1_000)
        assertEquals(RailPhase.Waking, keeper.phase.value)
        val armedAt = bench.arms().single().at
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(RailPhase.Up, keeper.phase.value)
        val check = bench.log.last { it.kind == "CHECK" }
        assertEquals(armedAt + RailKeeper.CONTROLLER_FED_MS + CHECK_MS, check.at)
    }

    @Test
    fun `the piano off (its controller on the plug) - Play ARMs first, wakes the link, then the CHECK, and only then notes (v1_38 M75)`() = runTest {
        val bench = Bench(this)
        bench.connected = false   // the plug off: the piano with it
        bench.bootMs = 4_000L
        val keeper = bench.keeper()
        assertTrue("with the plug, notes wait while the piano is off", keeper.notesHeld.value)
        keeper.wanted(RailKeeper.PLAY, true)
        runCurrent()
        assertEquals(RailPhase.Waking, keeper.phase.value)
        assertEquals(RailMessage.Waking, keeper.message.value)
        advanceTimeBy(2 * RPC_MS + 1)
        assertEquals("ARM first, no CHECK before it", listOf("ARM"), bench.kinds())
        assertEquals("the ARM confirmed by a status, then the link asked for at once", listOf("ARM", "STATUS", "WAKE"), bench.log.map { it.kind })
        advanceTimeBy(3_000)
        assertTrue("the link not up yet: notes still wait", keeper.notesHeld.value)
        advanceTimeBy(1_200)
        assertTrue(bench.connected)
        assertEquals(RailPhase.Up, keeper.phase.value)
        assertFalse("the CHECK answered with every board: notes go", keeper.notesHeld.value)
        assertEquals(listOf("ARM", "CHECK"), bench.kinds())
        assertEquals((0 until 7).toSet(), keeper.baseline.value)
        assertNull(keeper.message.value)

        // No link within 30 s: CUT, and said; nothing more.
        val dead = Bench(this)
        dead.connected = false
        val second = dead.keeper()
        second.wanted(RailKeeper.PLAY, true)
        advanceTimeBy(RailKeeper.WAKE_LINK_MS - 1_000)
        assertEquals(RailPhase.Waking, second.phase.value)
        assertTrue("the link asked for again meanwhile", dead.log.count { it.kind == "WAKE" } >= 5)
        advanceTimeBy(2_000)
        assertEquals(listOf("ARM", "STOP PLAYING", "STOP", "CUT"), dead.kinds())
        assertEquals(RailMessage.PianoDidntStart, second.message.value)
        assertEquals(RailPhase.Off, second.phase.value)
        assertFalse(dead.output)
        advanceTimeBy(10 * 60_000L)
        assertEquals("the want ended with it: no ARM again until Play", 1, dead.arms().size)
    }

    @Test
    fun `waking - an ARM the plug says off is tried again a second later, and three offs end it (v1_38 M75)`() = runTest {
        val bench = Bench(this)
        bench.connected = false
        bench.armWorks = false
        val keeper = bench.keeper()
        keeper.wanted(RailKeeper.PLAY, true)
        advanceTimeBy(1_000 + RPC_MS)
        bench.armWorks = true   // the second try takes
        bench.bootMs = 2_000L
        advanceTimeBy(4_000)
        assertEquals(RailPhase.Up, keeper.phase.value)
        assertEquals(listOf("ARM FAILED", "ARM", "CHECK"), bench.kinds())

        val never = Bench(this)
        never.connected = false
        never.armWorks = false
        val second = never.keeper()
        second.wanted(RailKeeper.PLAY, true)
        advanceTimeBy(5_000)
        assertEquals(listOf("ARM FAILED", "ARM FAILED", "ARM FAILED", "STOP PLAYING", "STOP", "CUT"), never.kinds())
        assertEquals(RailMessage.PlugLost, second.message.value)
        assertTrue("no notes: held", second.notesHeld.value)
    }

    @Test
    fun `Turn the piano on - wanted, up through the same rail-up, off CUTs, and 30 minutes without a note CUT (v1_38 M75)`() = runTest {
        val bench = Bench(this)
        bench.connected = false
        bench.bootMs = 3_000L
        val keeper = bench.keeper()
        keeper.manual(true)
        advanceTimeBy(5_000)
        assertEquals(RailPhase.Up, keeper.phase.value)
        assertEquals(currentTime - 5_000 + RailKeeper.MANUAL_IDLE_MS, keeper.manualUntil.value)
        keeper.manual(false)
        advanceTimeBy(2_000)
        assertEquals(listOf("ARM", "CHECK", "STOP", "CUT"), bench.kinds())
        assertEquals(RailPhase.Off, keeper.phase.value)
        assertNull(keeper.manualUntil.value)

        bench.log.clear()
        keeper.manual(true)
        advanceTimeBy(5_000)
        assertEquals(RailPhase.Up, keeper.phase.value)
        advanceTimeBy(20 * 60_000L)
        keeper.keyPressed()   // a note: the 30 minutes start again
        advanceTimeBy(25 * 60_000L)
        assertEquals("still on, 25 minutes after the note", RailPhase.Up, keeper.phase.value)
        advanceTimeBy(5 * 60_000L + 2_000)
        assertEquals(RailPhase.Off, keeper.phase.value)
        assertEquals("CUT once, after 30 minutes without a note", 1, bench.kinds().count { it == "CUT" })
    }

    @Test
    fun `the piano gone mid-piece - two failed CHECKs, the stop and CUT`() = runTest {
        val bench = Bench(this)
        val keeper = bench.keeper()
        upFor(bench, keeper)
        bench.connected = false
        advanceTimeBy(15_000)
        assertEquals(listOf("CHECK", "CHECK", "STOP PLAYING", "STOP", "CUT"), bench.kinds())
        assertEquals(RailMessage.PianoSilent, keeper.message.value)
        assertTrue(bench.arms().isEmpty())
    }

    @Test
    fun `the safety check's restart - the piano gone inside its window is no failure, and the rail-up follows it back (v1_27 M64)`() = runTest {
        val bench = Bench(this)
        val keeper = bench.keeper()
        upFor(bench, keeper)
        keeper.wanted("safety", true)
        keeper.expectRestart(60_000)
        bench.connected = false   // `restarting`: the piano lets go of the link
        advanceTimeBy(10_000)   // the keep's CHECK, and the retry 2 s after it, fall in here
        assertTrue("no stop while the piano restarts: ${bench.kinds()}", bench.kinds().none { it == "STOP PLAYING" || it == "STOP" })
        // v1.36 — M72: no plug timer to bound the rail meanwhile, so it is CUT, quietly, once.
        assertEquals("the 24 V CUT, quietly", 1, bench.kinds().count { it == "CUT" })
        assertFalse(bench.output)
        assertNull("nothing said", keeper.message.value)
        assertEquals(RailPhase.Off, keeper.phase.value)
        val back = currentTime
        bench.connected = true
        advanceTimeBy(3_000)
        assertEquals("the wants kept: up again with the piano", RailPhase.Up, keeper.phase.value)
        assertEquals(listOf("CHECK", "ARM"), bench.kinds(from = back).take(2))
        assertEquals((0 until 7).toSet(), keeper.baseline.value)
        bench.assertEveryArmChecked()

        // The check stopped while the piano restarts: nothing wants the rail, so the usual stop, not the plug's timer.
        keeper.expectRestart(60_000)
        bench.connected = false
        advanceTimeBy(12_000)
        assertEquals(RailPhase.Off, keeper.phase.value)
        val ended = currentTime
        keeper.wanted("safety", false)
        keeper.wanted(RailKeeper.PLAY, false)
        advanceTimeBy(2_000)
        assertEquals(listOf("STOP", "CUT"), bench.kinds(from = ended))
        assertEquals("calm, not a failure", RailMessage.Off, keeper.message.value)
    }

    @Test
    fun `the same silence outside the restart's window still fails and cuts - the window over, or the piano back (v1_27 M64)`() = runTest {
        val late = Bench(this)
        val keeper = late.keeper()
        upFor(late, keeper)
        keeper.expectRestart(5_000)
        advanceTimeBy(6_000)
        late.connected = false
        advanceTimeBy(15_000)
        assertEquals(listOf("CHECK", "CHECK", "STOP PLAYING", "STOP", "CUT"), late.kinds())
        assertEquals(RailMessage.PianoSilent, keeper.message.value)

        val again = Bench(this)
        val second = again.keeper()
        upFor(again, second)
        second.expectRestart(60_000)
        again.connected = false
        advanceTimeBy(10_000)
        again.connected = true   // back from its restart: the expectation is spent
        advanceTimeBy(3_000)
        assertEquals(RailPhase.Up, second.phase.value)
        again.log.clear()
        again.connected = false   // gone again inside the minute: a dead piano now
        advanceTimeBy(15_000)
        assertEquals(listOf("CHECK", "CHECK", "STOP PLAYING", "STOP", "CUT"), again.kinds())
        assertEquals(RailMessage.PianoSilent, second.message.value)
    }

    // ---- While wanted --------------------------------------------------------------------------------------------

    @Test
    fun `never ARM without a good CHECK - a long evening of play, the Keys tab, a flaky piano and a lost board`() = runTest {
        val bench = Bench(this)
        val keeper = bench.keeper()
        keeper.wanted(RailKeeper.PLAY, true)
        advanceTimeBy(3 * 60_000L)
        bench.silent = true   // one CHECK goes unanswered, then it answers again
        advanceTimeBy(9_000)
        bench.silent = false
        advanceTimeBy(60_000)
        keeper.wanted(RailKeeper.PLAY, false)
        advanceTimeBy(5_000)
        keeper.keysOnScreen(true)
        advanceTimeBy(2 * 60_000L)
        bench.missing = setOf(2)   // a board lost: no ARM, then the cut
        advanceTimeBy(30_000)
        keeper.keyPressed()
        bench.missing = emptySet()
        advanceTimeBy(60_000)
        assertTrue("it ran", bench.arms().size > 20)
        bench.assertEveryArmChecked()
    }

    @Test
    fun `while up - CHECK then ARM every 10 s`() = runTest {
        val bench = Bench(this)
        val keeper = bench.keeper()
        upFor(bench, keeper)
        advanceTimeBy(60_000)
        val arms = bench.arms()
        assertEquals(6, arms.size)
        for ((a, b) in arms.zipWithNext()) assertEquals("10 s apart, the CHECK's 60 ms on each", RailKeeper.KEEP_EVERY_MS + CHECK_MS + RPC_MS, b.at - a.at)
        bench.assertEveryArmChecked()
    }

    @Test
    fun `two failed CHECKs in a row - stop playback, the stop sequence, then CUT, and the piano stopped answering`() = runTest {
        val bench = Bench(this)
        val keeper = bench.keeper()
        upFor(bench, keeper)
        bench.silent = true
        advanceTimeBy(30_000)
        assertEquals(listOf("CHECK", "CHECK", "STOP PLAYING", "STOP", "CUT"), bench.kinds())
        assertTrue("not one ARM after the first failed CHECK", bench.arms().isEmpty())
        assertEquals(RailMessage.PianoSilent, keeper.message.value)
        assertEquals(RailPhase.Off, keeper.phase.value)
        assertTrue(keeper.notesHeld.value)
        val (first, second) = bench.log.filter { it.kind == "CHECK" }
        assertEquals("the second tried 2 s after the first", RailKeeper.RETRY_MS + CHECK_TIMEOUT_MS, second.at - first.at)
        bench.log.clear()
        advanceTimeBy(5 * 60_000L)
        assertTrue("what wanted it is ended: nothing comes back by itself (the watch's reads aside)", bench.kinds().isEmpty())
    }

    @Test
    fun `one failed CHECK then a good one - kept up, no stop`() = runTest {
        val bench = Bench(this)
        val keeper = bench.keeper()
        upFor(bench, keeper)
        bench.silent = true
        val armedAt = keeper.armedAt.value!!
        advanceTimeBy(armedAt + RailKeeper.KEEP_EVERY_MS + CHECK_TIMEOUT_MS + 100 - currentTime)
        assertEquals("one CHECK unanswered", listOf("CHECK"), bench.kinds())
        bench.silent = false
        advanceTimeBy(5_000)
        assertEquals(listOf("CHECK", "CHECK", "ARM"), bench.kinds())
        assertEquals(RailPhase.Up, keeper.phase.value)
        bench.assertEveryArmChecked()
    }

    @Test
    fun `two failed ARMs in a row - stop playback, and lost the power plug`() = runTest {
        val bench = Bench(this)
        val keeper = bench.keeper()
        upFor(bench, keeper)
        bench.armWorks = false
        advanceTimeBy(20_000)
        assertEquals(listOf("CHECK", "ARM FAILED", "CHECK", "ARM FAILED", "STOP PLAYING", "STOP", "CUT FAILED").take(6), bench.kinds().take(6))
        assertTrue("stopped", "STOP PLAYING" in bench.kinds())
        assertEquals(RailMessage.PlugLost, keeper.message.value)
        assertEquals(RailPhase.Off, keeper.phase.value)
        bench.assertEveryArmChecked()
    }

    @Test
    fun `a baseline board lost - no ARM, and the second CHECK cuts`() = runTest {
        val bench = Bench(this)
        val keeper = bench.keeper()
        upFor(bench, keeper)
        bench.missing = setOf(3)
        advanceTimeBy(20_000)
        assertEquals(listOf("CHECK", "CHECK", "STOP PLAYING", "STOP", "CUT"), bench.kinds())
        assertTrue("no ARM with a board gone", bench.arms().isEmpty())
        assertEquals(RailMessage.TrunkFault(6, 7, cut = true), keeper.message.value)
    }

    // ---- Stop --------------------------------------------------------------------------------------------------------

    @Test
    fun `stop - the stop sequence, a second, then CUT, and 24 V off for a few seconds`() = runTest {
        val bench = Bench(this)
        val keeper = bench.keeper()
        upFor(bench, keeper)
        val stoppedAt = currentTime
        keeper.wanted(RailKeeper.PLAY, false)
        advanceTimeBy(2_000)
        assertEquals(listOf("STOP", "CUT"), bench.kinds())
        val (stop, cut) = bench.log
        assertEquals("the stop sequence first, at once", stoppedAt, stop.at)
        assertEquals("CUT a second later", stop.at + RailKeeper.STOP_TO_CUT_MS + RPC_MS, cut.at)
        assertEquals(RailPhase.Off, keeper.phase.value)
        assertEquals(RailMessage.Off, keeper.message.value)
        advanceTimeBy(RailKeeper.CALM_MS + (RailKeeper.WELD_SETTLE_MS + RailKeeper.WELD_APART_MS + 1_000))
        assertNull("calm: it goes by itself", keeper.message.value)
        assertFalse("the relay let go", keeper.welded.value)
    }

    @Test
    fun `wanted again within the second - no CUT, the rail stays up`() = runTest {
        val bench = Bench(this)
        val keeper = bench.keeper()
        upFor(bench, keeper)
        keeper.wanted(RailKeeper.PLAY, false)
        advanceTimeBy(500)
        keeper.wanted(RailKeeper.PLAY, true)
        advanceTimeBy(30_000)
        assertFalse("CUT" in bench.kinds())
        assertEquals(RailPhase.Up, keeper.phase.value)
        bench.assertEveryArmChecked()
    }

    @Test
    fun `a relay that stays on after a CUT is seen`() = runTest {
        val bench = Bench(this)
        val keeper = bench.keeper()
        upFor(bench, keeper)
        val welded = object : RailPlug by bench.plug {
            override suspend fun status(): PlugStatus = PlugStatus(output = false, watts = IDLE_WATTS)

            override suspend fun reading(): PlugReading = PlugReading(IDLE_WATTS, currentTime)   // still drawing, fresh
        }
        val keeper2 = RailKeeper(backgroundScope, welded, bench::check, MutableStateFlow(true), {}, {}, bench.available, { currentTime })
        keeper2.start()
        keeper2.wanted(RailKeeper.PLAY, true)
        advanceTimeBy(3_000)
        keeper2.wanted(RailKeeper.PLAY, false)
        advanceTimeBy(RailKeeper.STOP_TO_CUT_MS + (RailKeeper.WELD_SETTLE_MS + RailKeeper.WELD_APART_MS + 1_000) + 500)
        assertTrue("the supply still draws after the CUT", keeper2.welded.value)
        assertFalse(keeper.welded.value)
    }

    @Test
    fun `a stuck relay stops all play - every want refused, nothing ARMs, until an off advert reads it let go (v1_47)`() = runTest {
        val bench = Bench(this)
        var drawing = true   // the supply still drawing after the CUT: a relay stuck closed
        val plug = object : RailPlug by bench.plug {
            override suspend fun reading(): PlugReading = PlugReading(if (drawing) IDLE_WATTS else 0.0, currentTime)
        }
        val keeper = RailKeeper(backgroundScope, plug, bench::check, MutableStateFlow(true), {}, {}, bench.available, { currentTime }).also { it.start() }
        keeper.wanted(RailKeeper.PLAY, true)
        advanceTimeBy(3_000)
        keeper.wanted(RailKeeper.PLAY, false)
        advanceTimeBy(RailKeeper.STOP_TO_CUT_MS + RailKeeper.WELD_SETTLE_MS + RailKeeper.WELD_APART_MS + 1_000)
        assertTrue(keeper.welded.value)
        assertEquals(PlugUnsafe.STUCK, keeper.plugUnsafe())
        val stuck = currentTime
        keeper.wanted(RailKeeper.PLAY, true)
        keeper.keysOnScreen(true)
        keeper.manual(true)
        advanceTimeBy(20_000)
        assertTrue("nothing ARMs", bench.arms(from = stuck).isEmpty())
        assertEquals(RailMessage.PlugRefused(PlugUnsafe.STUCK), keeper.message.value)
        assertTrue(keeper.notesHeld.value)
        // Fixed (or a false alarm): an off advert, the supply drawing nothing well after the CUT.
        drawing = false
        keeper.advert(false)
        advanceTimeBy(1_000)
        assertFalse("let go after all", keeper.welded.value)
        assertNull(keeper.plugUnsafe())
    }

    @Test
    fun `a stuck relay is two fresh readings well after the CUT - a meter trailing the switch is no verdict (v1_47)`() = runTest {
        val bench = Bench(this)
        var cutAt: Long? = null
        val plug = object : RailPlug by bench.plug {
            override suspend fun cut(): Boolean = bench.plug.cut().also { cutAt = currentTime }

            // The plug's meter trails its switch: the supply's old draw for 4 s after the CUT, then nothing.
            override suspend fun reading(): PlugReading =
                PlugReading(if (cutAt?.let { currentTime - it < 4_000 } != false) IDLE_WATTS else 0.0, currentTime)
        }
        val keeper = RailKeeper(backgroundScope, plug, bench::check, MutableStateFlow(true), {}, {}, bench.available, { currentTime }).also { it.start() }
        keeper.wanted(RailKeeper.PLAY, true)
        advanceTimeBy(3_000)
        keeper.wanted(RailKeeper.PLAY, false)
        advanceTimeBy(RailKeeper.STOP_TO_CUT_MS + RailKeeper.WELD_SETTLE_MS + RailKeeper.WELD_APART_MS + 1_000)
        assertFalse("not stuck: the 4 s of trailing reading came before the verdict's", keeper.welded.value)
        assertNull(keeper.plugUnsafe())
    }

    @Test
    fun `a welded relay - apower after a CUT above half the idle draw read at rail-up, at least 2 W (v1_26 M62)`() = runTest {
        val bench = Bench(this)
        var idle: Double? = 20.0   // the supply's draw at rail-up, the piano silent (null: the plug didn't say)
        var after = 9.0   // what it still draws after the CUT
        var cut = false
        val plug = object : RailPlug {
            override suspend fun arm(seconds: Int): Boolean = bench.plug.arm(seconds).also { cut = false }

            override suspend fun cut(): Boolean = bench.plug.cut().also { cut = true }

            override suspend fun status(): PlugStatus? = if (cut) PlugStatus(output = false, watts = after) else idle?.let { PlugStatus(output = true, watts = it) }

            override suspend fun reading(): PlugReading? = (if (cut) after else idle)?.let { PlugReading(it, currentTime) }
        }
        fun keeper(): RailKeeper = RailKeeper(backgroundScope, plug, bench::check, MutableStateFlow(true), {}, {}, bench.available, { currentTime }).also { it.start() }
        fun pieceThenCut(keeper: RailKeeper) {
            keeper.wanted(RailKeeper.PLAY, true)
            advanceTimeBy(3_000)
            assertEquals(RailPhase.Up, keeper.phase.value)
            keeper.wanted(RailKeeper.PLAY, false)
            advanceTimeBy(RailKeeper.STOP_TO_CUT_MS + (RailKeeper.WELD_SETTLE_MS + RailKeeper.WELD_APART_MS + 1_000) + 500)
        }
        val keeper = keeper()
        pieceThenCut(keeper)
        assertFalse("9 W after the CUT, under half of the 20 W idle: the relay let go", keeper.welded.value)
        after = 11.0
        pieceThenCut(keeper)
        assertTrue("11 W after the CUT, over half of the 20 W idle: stuck", keeper.welded.value)
        // No idle reading at rail-up: 2 W.
        idle = null
        after = 3.0
        val fresh = keeper()
        pieceThenCut(fresh)
        assertTrue("3 W after the CUT, over 2 W", fresh.welded.value)
    }

    // ---- The update exception ------------------------------------------------------------------------------------

    @Test
    fun `the update - ARM every 10 s without a CHECK from BEGIN, until its outcome`() = runTest {
        val bench = Bench(this)
        bench.silent = true   // the piano restarts during the update and can't answer
        val keeper = bench.keeper()
        val begin = currentTime
        keeper.updateRunning(true)
        advanceTimeBy(95_000)
        assertTrue("no CHECK during the update", bench.log.none { it.kind == "CHECK" })
        val arms = bench.arms()
        assertEquals(10, arms.size)
        assertEquals("the first at BEGIN", begin + RPC_MS, arms.first().at)
        assertEquals(RailPhase.Kept, keeper.phase.value)
        assertFalse(keeper.notesHeld.value)
        keeper.updateRunning(false)   // its outcome: confirmed
        advanceTimeBy(3_000)
        assertEquals(listOf("STOP", "CUT"), bench.kinds().takeLast(2))
        assertEquals(RailPhase.Off, keeper.phase.value)
    }

    @Test
    fun `the update - the unchecked ARMs stop after 3 minutes, and the CHECK rules again`() = runTest {
        val bench = Bench(this)
        bench.silent = true
        val keeper = bench.keeper()
        val begin = currentTime
        keeper.updateRunning(true)
        advanceTimeBy(5 * 60_000L)
        val cap = begin + RailKeeper.UPDATE_CAP_MS
        assertTrue("unchecked only within the 3 minutes", bench.arms().all { it.at <= cap + RPC_MS })
        assertTrue(bench.arms().size >= 17)
        bench.assertEveryArmChecked(exempt = listOf(begin..cap + RPC_MS))
        assertEquals("the piano never answered: cut", RailMessage.PianoSilent, keeper.message.value)
        assertTrue("CUT" in bench.kinds())
    }

    // ---- Guest play ----------------------------------------------------------------------------------------------

    @Test
    fun `guest play - unchecked only for the tablet's own window, 60 minutes at most, ending with the full sequence`() = runTest {
        val bench = Bench(this)
        val keeper = bench.keeper()
        val start = currentTime
        keeper.startGuest(240)
        runCurrent()
        assertEquals("capped at 60 minutes", start + 60 * 60_000L, keeper.guestUntil.value)
        assertEquals(listOf("let go"), bench.guestCalls)
        advanceTimeBy(59 * 60_000L)
        assertTrue("no CHECK: the iPad has the piano", bench.log.none { it.kind == "CHECK" })
        assertTrue("armed every 10 s", bench.arms().size >= 350)
        assertEquals(RailPhase.Kept, keeper.phase.value)
        val end = start + 60 * 60_000L
        advanceTimeBy(2 * 60_000L)
        assertTrue("no unchecked ARM after the window", bench.arms().none { it.at > end + RPC_MS })
        assertEquals(listOf("let go", "reconnect", "lock guest 0"), bench.guestCalls)
        val after = bench.log.filter { it.at >= end }.map { it.kind }
        assertEquals("then the stop sequence and CUT", listOf("STOP", "CUT"), after.filter { it == "STOP" || it == "CUT" })
        assertTrue(after.indexOf("STOP") < after.indexOf("CUT"))
        assertEquals(RailPhase.Off, keeper.phase.value)
        assertNull(keeper.guestUntil.value)
    }

    @Test
    fun `End guest play - reconnect, lock guest 0, the stop sequence, then CUT`() = runTest {
        val bench = Bench(this)
        val keeper = bench.keeper()
        keeper.startGuest(60)
        advanceTimeBy(20 * 60_000L)
        bench.log.clear()
        val job = launch { keeper.endGuest() }
        advanceTimeBy(RECONNECT_MS + 3_000)
        job.join()
        assertEquals(listOf("let go", "reconnect", "lock guest 0"), bench.guestCalls)
        assertEquals(listOf("STOP", "CUT"), bench.kinds().filter { it == "STOP" || it == "CUT" })
        assertTrue("no ARM after End guest play", bench.arms().isEmpty())
        advanceTimeBy(60 * 60_000L)
        assertTrue(bench.arms().isEmpty())
    }

    @Test
    fun `a guest window the tablet didn't start - one ARM to wake the piano, then CUT when its link never comes (v1_38 M75)`() = runTest {
        val bench = Bench(this)
        bench.connected = false   // the iPad holds the piano
        val keeper = bench.keeper()
        keeper.wanted("panel", true)
        advanceTimeBy(30 * 60_000L)
        assertEquals("never kept up without the piano's CHECK", 1, bench.arms().size)
        assertEquals(RailMessage.PianoDidntStart, keeper.message.value)
        assertFalse(bench.output)
    }

    // ---- The Keys tab --------------------------------------------------------------------------------------------

    @Test
    fun `the Keys tab - up while open, cut after 10 minutes without a key, the next key wakes it`() = runTest {
        val bench = Bench(this)
        val keeper = bench.keeper()
        val opened = currentTime
        keeper.keysOnScreen(true)
        advanceTimeBy(3_000)
        assertEquals(RailPhase.Up, keeper.phase.value)
        advanceTimeBy(9 * 60_000L)
        keeper.keyPressed()   // at about 9 minutes
        advanceTimeBy(9 * 60_000L)
        assertEquals("a key 9 minutes in: still up at 18", RailPhase.Up, keeper.phase.value)
        advanceTimeBy(2 * 60_000L)
        assertEquals("10 minutes without a key: cut", RailPhase.Off, keeper.phase.value)
        val cut = bench.log.last { it.kind == "CUT" }
        assertTrue(cut.at in opened + 19 * 60_000L..opened + 20 * 60_000L)
        assertEquals("STOP", bench.log[bench.log.indexOf(cut) - 1].kind)
        keeper.keyPressed()
        runCurrent()
        assertEquals("the next key wakes it", RailPhase.Waking, keeper.phase.value)
        assertEquals(RailMessage.Waking, keeper.message.value)
        advanceTimeBy(3_000)
        assertEquals(RailPhase.Up, keeper.phase.value)
        keeper.keysOnScreen(false)
        advanceTimeBy(2_000)
        assertEquals(RailPhase.Off, keeper.phase.value)
        bench.assertEveryArmChecked()
    }

    // ---- RailPower ------------------------------------------------------------------------------------------------

    @Test
    fun `repower - the stop sequence, CUT, 3 s, then the rail-up, true when every baseline board answers`() = runTest {
        val bench = Bench(this)
        val keeper = bench.keeper()
        upFor(bench, keeper)
        var answer: Boolean? = null
        val job = launch { answer = keeper.repower() }
        advanceTimeBy(10_000)
        job.join()
        assertEquals(true, answer)
        val kinds = bench.kinds()
        assertEquals(listOf("STOP", "CUT", "CHECK", "ARM"), kinds.take(4))
        val cut = bench.log[1]
        val check = bench.log[2]
        assertTrue("3 s off", check.at - cut.at >= RailKeeper.REPOWER_OFF_MS)
        assertEquals(RailPhase.Up, keeper.phase.value)
        bench.assertEveryArmChecked()
        // A board that doesn't come back: false.
        bench.missing = setOf(6)
        val again = launch { answer = keeper.repower() }
        advanceTimeBy(20_000)
        again.join()
        assertEquals(false, answer)
    }

    @Test
    fun `cutNow - what plays stops, the stop sequence, then CUT at once`() = runTest {
        val bench = Bench(this)
        val keeper = bench.keeper()
        upFor(bench, keeper)
        val job = launch { keeper.cutNow() }
        advanceTimeBy(RPC_MS + 1)
        job.join()
        assertEquals(listOf("STOP PLAYING", "STOP", "CUT"), bench.kinds())
        assertEquals(RailPhase.Off, keeper.phase.value)
        advanceTimeBy(60_000)
        assertTrue("nothing brings it back by itself", bench.arms().isEmpty())
    }

    @Test
    fun `the switch off mid-piece - the stop, CUT, then nothing more`() = runTest {
        val bench = Bench(this)
        val keeper = bench.keeper()
        upFor(bench, keeper)
        bench.available.value = false
        advanceTimeBy(3_000)
        assertEquals(listOf("STOP PLAYING", "STOP", "CUT"), bench.log.map { it.kind })
        assertFalse(keeper.notesHeld.value)
        bench.log.clear()
        advanceTimeBy(10 * 60_000L)
        assertTrue(bench.log.isEmpty())
    }

    // ---- The plug watch (v1.29 — M66) ------------------------------------------------------------------------------

    @Test
    fun `the plug watch - a plug found on while idle is CUT and said, changed settings put back, and nothing extra while a piece plays`() = runTest {
        val bench = Bench(this)
        val keeper = bench.keeper()
        advanceTimeBy(RailKeeper.WATCH_EVERY_MS + 1_000)
        assertEquals("one small read a minute, and the settings the first time", listOf("STATUS", "SETTINGS"), bench.log.map { it.kind })
        assertNull("nothing changed: nothing said", keeper.message.value)

        bench.switchOnFromOutside()
        val on = currentTime
        advanceTimeBy(RailKeeper.WATCH_EVERY_MS)
        assertFalse("switched back off", bench.output)
        assertEquals(listOf("CUT"), bench.kinds(from = on))
        assertEquals(RailMessage.SwitchedOn, keeper.message.value)
        val cut = bench.log.last { it.kind == "CUT" }
        assertTrue("its settings put back first", bench.log.indexOfLast { it.kind == "SETTINGS" } < bench.log.indexOf(cut))
        advanceTimeBy((RailKeeper.WELD_SETTLE_MS + RailKeeper.WELD_APART_MS + 1_000) + 500)
        assertFalse("the weld look after it, as after any CUT", keeper.welded.value)
        keeper.dismissMessage()

        bench.settingsChanged = true
        advanceTimeBy(RailKeeper.SETTINGS_EVERY_MS)
        assertEquals(RailMessage.SettingsPutBack, keeper.message.value)
        keeper.dismissMessage()

        upFor(bench, keeper)
        advanceTimeBy(3 * RailKeeper.WATCH_EVERY_MS)
        assertTrue("nothing extra while a piece plays", bench.log.none { it.kind == "STATUS" || it.kind == "SETTINGS" })
        keeper.wanted(RailKeeper.PLAY, false)
        advanceTimeBy(5_000)
        bench.log.clear()
        keeper.updateRunning(true)
        advanceTimeBy(RailKeeper.UPDATE_CAP_MS)
        keeper.updateRunning(false)
        assertTrue("never in the update's window", bench.log.none { it.kind == "SETTINGS" })
    }

    // ---- The power watch (v1.30 — M67) -----------------------------------------------------------------------------

    @Test
    fun `the floor watch - a coil's 12 W mid-piece is logged only, never a CUT (v1_39 M76, after a false trip on the real piano)`() = runTest {
        val bench = Bench(this)
        val watch = bench.Watch()
        val keeper = bench.keeper(watch)
        upFor(bench, keeper)
        advanceTimeBy(12_000)
        assertNull("readings at idle, no key held: nothing", keeper.message.value)
        assertTrue("about every second", bench.log.count { it.kind == "WATTS" } in 10..13)
        val stuck = currentTime
        bench.extraWatts = PowerWatch.COIL_WATTS   // what the floor watch took for a coil the music isn't holding
        advanceTimeBy(60_000)
        assertNull("no trip", keeper.message.value)
        assertEquals(RailPhase.Up, keeper.phase.value)
        assertFalse(bench.kinds(from = stuck).contains("CUT"))
        assertEquals(0, watch.due)
        assertTrue("logged", bench.logs.any { "log only, no CUT" in it })
    }

    @Test
    fun `the floor watch - with the pedal down the readings are skipped, and the router's keys are subtracted`() = runTest {
        val bench = Bench(this)
        val watch = bench.Watch()
        val keeper = bench.keeper(watch)
        upFor(bench, keeper)
        watch.pedal = true
        bench.extraWatts = PowerWatch.COIL_WATTS
        advanceTimeBy(40_000)
        assertNull("pedal down: no verdict", keeper.message.value)
        watch.pedal = false
        watch.heldKeys = 1.0   // the music holds one key: its 12 W are the music's
        advanceTimeBy(40_000)
        assertNull(keeper.message.value)
        assertEquals(RailPhase.Up, keeper.phase.value)
        assertEquals(0, watch.due)
    }

    @Test
    fun `after the piece - three fresh adverts and the piano's facts before the CUT, never a stale one, 80 W above idle to trip (v1_40 M78)`() = runTest {
        val bench = Bench(this)
        val watch = bench.Watch()
        val keeper = bench.keeper(watch)
        upFor(bench, keeper)
        advanceTimeBy(5_000)
        val stopped = currentTime
        keeper.wanted(RailKeeper.PLAY, false)
        advanceTimeBy(6_000)
        assertEquals("a quiet piano: the CUT after the check", listOf("STOP", "CUT"), bench.kinds(from = stopped))
        val after = bench.log.filter { it.at >= stopped && it.kind != "CHECK" && it.kind != "ARM" }
        assertEquals(listOf("STOP", "ASK active", "ASK i2cfails", "WATTS"), after.map { it.kind }.take(4))
        assertTrue("the facts 1.5 s after the stop", after[1].at - stopped >= RailKeeper.AFTER_FRESH_MS)
        val cut = after.first { it.kind == "CUT" }.at - stopped
        assertTrue("three fresh readings about a second apart, then the CUT ($cut ms)", cut in 3_000L..3_500L)
        assertEquals(RailMessage.Off, keeper.message.value)
        assertEquals(0, watch.due)
        assertTrue("logged with the readings and the idle", bench.logs.any { "after the piece: 6.4 W, 6.4 W, 6.4 W (idle 6.4 W" in it })

        // Fresh readings 45 W above idle: no trip (it was in 1.39; under the 80 W leeway since 1.40 — M78).
        upFor(bench, keeper)
        bench.extraWatts = 45.0
        val eight = currentTime
        keeper.wanted(RailKeeper.PLAY, false)
        advanceTimeBy(6_000)
        assertEquals(listOf("STOP", "CUT"), bench.kinds(from = eight))
        assertEquals(RailMessage.Off, keeper.message.value)

        // A stale "playing" advert right after the stop (the adverts trail the switch): never a trip.
        bench.extraWatts = 0.0
        upFor(bench, keeper)
        val stale = currentTime
        bench.lastAdvert = PlugReading(IDLE_WATTS + 150.0, stale)
        keeper.wanted(RailKeeper.PLAY, false)
        advanceTimeBy(9_000)
        assertEquals(listOf("STOP", "CUT"), bench.kinds(from = stale))
        assertEquals(RailMessage.Off, keeper.message.value)
        assertTrue(bench.logs.any { "after the piece: no fresh reading" in it })
        bench.lastAdvert = null

        // 85 W above idle on all three: a trip, its numbers said.
        upFor(bench, keeper)
        bench.extraWatts = 85.0
        val high = currentTime
        keeper.wanted(RailKeeper.PLAY, false)
        advanceTimeBy(6_000)
        assertEquals(listOf("STOP", "STOP PLAYING", "STOP", "CUT", "CHECK DUE"), bench.kinds(from = high))
        assertEquals(RailMessage.AfterPiece(85, 6), keeper.message.value)
        assertEquals("24 V cut: 85 W more than the piano's idle (6 W) after the piece", dev.stevenjin.stevenpiano.ui.PowerCopy.message(keeper.message.value!!))
        assertEquals(1, watch.due)

        // !active = 1, and !i2cfails up since the rail-up: at once, with or without the draw.
        bench.extraWatts = 0.0
        for ((active, fails) in listOf("1" to "0", "0" to "5")) {
            keeper.dismissMessage()
            watch.active = "0"
            watch.fails = "0"
            upFor(bench, keeper)
            watch.active = active
            watch.fails = fails
            keeper.wanted(RailKeeper.PLAY, false)
            advanceTimeBy(4_000)
            val said = keeper.message.value
            assertEquals("!active $active, !i2cfails 0 → $fails", if (active == "1") RailMessage.KeysOn(1) else RailMessage.BoardLost(0, 5, afterPiece = true), said)
        }
        assertEquals(3, watch.due)

        // Nothing struck since the rail-up (the Keys tab opened and closed): the stop as before.
        keeper.dismissMessage()
        watch.active = "1"
        watch.struck = false
        upFor(bench, keeper)
        val idle = currentTime
        keeper.wanted(RailKeeper.PLAY, false)
        advanceTimeBy(3_000)
        assertEquals(listOf("STOP", "CUT"), bench.log.filter { it.at >= idle }.map { it.kind }.filter { it == "STOP" || it == "CUT" || it.startsWith("ASK") })
        assertEquals(RailMessage.Off, keeper.message.value)
    }

    @Test
    fun `the rail-up cap - above 100 W twice a second apart with nothing sent, CUT, said and the check due, notes held throughout`() = runTest {
        val bench = Bench(this)
        val watch = bench.Watch()
        val keeper = bench.keeper(watch)
        val held = mutableListOf<Boolean>()
        backgroundScope.launch { keeper.notesHeld.collect { held += it } }
        bench.extraWatts = 100.0
        keeper.wanted(RailKeeper.PLAY, true)
        advanceTimeBy(5_000)
        assertEquals(RailMessage.Overdraw((IDLE_WATTS + 100.0).roundToInt()), keeper.message.value)
        assertEquals(listOf("CHECK", "ARM", "CHECK", "CHECK", "STOP PLAYING", "STOP", "CUT", "CHECK DUE"), bench.kinds())
        assertTrue("no note went", held.all { it })
        assertEquals(1, watch.due)

        // A supply still waking: above the cap at the first look only.
        keeper.dismissMessage()
        bench.log.clear()
        keeper.wanted(RailKeeper.PLAY, false)
        advanceTimeBy(1_000)
        keeper.wanted(RailKeeper.PLAY, true)
        launch {
            delay(1_800)   // after the first look (about 1.3 s in), before the second a second later
            bench.extraWatts = 0.0
        }
        advanceTimeBy(5_000)
        assertEquals(RailPhase.Up, keeper.phase.value)
        assertNull(keeper.message.value)
        assertEquals(1, watch.due)
        bench.assertEveryArmChecked()
    }

    // ---- The usual idle (v1.31 — M68) -------------------------------------------------------------------------------

    @Test
    fun `the usual idle - a rail-up 12 W above it is no trip now, and it learns only 5 s after the link from an idle reading (v1_39 M76)`() = runTest {
        val bench = Bench(this)
        val watch = bench.Watch().apply { struck = false }
        watch.usual += listOf(IDLE_WATTS, IDLE_WATTS, IDLE_WATTS)
        val keeper = bench.keeper(watch)
        bench.extraWatts = PowerWatch.COIL_WATTS   // a coil's worth above the usual: tripped before 1.39, under 80 W now
        keeper.wanted(RailKeeper.HOURS, true)
        advanceTimeBy(3_000)
        assertEquals(RailPhase.Up, keeper.phase.value)
        assertNull(keeper.message.value)
        assertEquals("not kept at rail-up", 3, watch.usual.size)
        bench.extraWatts = 0.0
        advanceTimeBy(10_000)
        assertEquals("kept once, from an idle reading 5 s after the link", listOf(IDLE_WATTS, IDLE_WATTS, IDLE_WATTS, IDLE_WATTS), watch.usual)
        assertEquals(PowerVerdict.Fine, PowerWatch.againstUsual(IDLE_WATTS + 79.0, watch.usual, fullPower = true))
        assertTrue(PowerWatch.againstUsual(IDLE_WATTS + 80.0, watch.usual, fullPower = true) is PowerVerdict.AboveUsual)
    }

    // ---- v1.39 — M76: the On hours, the stuck board, the plug's 5 s check, the grace ------------------------------------

    @Test
    fun `On hours - within, the rail stays up through a piece, outside, off, a tablet Play wakes it, at 22_00 the playing piece ends, then CUT (v1_39 M76)`() = runTest {
        var outside = false
        val bench = Bench(this)
        val watch = bench.Watch()
        val keeper = bench.keeper(watch, graceMs = { if (outside) RailKeeper.GRACE_MS else 0L })
        keeper.wanted(RailKeeper.HOURS, true)   // within the hours: the standing want
        advanceTimeBy(RAIL_UP_SETTLE_MS)
        assertEquals(RailPhase.Up, keeper.phase.value)
        keeper.wanted(RailKeeper.PLAY, true)
        advanceTimeBy(20_000)
        val ended = currentTime
        keeper.wanted(RailKeeper.PLAY, false)
        advanceTimeBy(60_000)
        assertEquals("within: still up after the piece", RailPhase.Up, keeper.phase.value)
        assertFalse("not one CUT", bench.kinds(from = ended).contains("CUT"))
        assertTrue("the check after the piece all the same", bench.log.any { it.at >= ended && it.kind == "ASK active" })

        // 22:00 mid-piece: it plays on, ends, then the normal stop and CUT (no grace: it began within the hours).
        keeper.wanted(RailKeeper.PLAY, true)
        advanceTimeBy(10_000)
        outside = true
        keeper.wanted(RailKeeper.HOURS, false)
        advanceTimeBy(30_000)
        assertEquals("the piece finishes", RailPhase.Up, keeper.phase.value)
        val last = currentTime
        keeper.wanted(RailKeeper.PLAY, false)
        advanceTimeBy(4_000)
        assertEquals(listOf("STOP", "CUT"), bench.kinds(from = last))
        assertEquals("outside: off", RailPhase.Off, keeper.phase.value)
        advanceTimeBy(10 * 60_000L)
        assertTrue("and stays off", bench.arms(from = last).isEmpty())

        // Outside the hours, the piano off with the plug: a Play at the tablet wakes it.
        bench.connected = false
        bench.bootMs = 3_000L
        keeper.wanted(RailKeeper.PLAY, true)
        advanceTimeBy(6_000)
        assertEquals(RailPhase.Up, keeper.phase.value)
        assertFalse(keeper.notesHeld.value)
    }

    @Test
    fun `the grace between pieces - outside the hours a passed check keeps the rail 2 min, then CUT, a failed check CUTs at once (v1_39 M76)`() = runTest {
        val bench = Bench(this)
        val watch = bench.Watch()
        val keeper = bench.keeper(watch, graceMs = { RailKeeper.GRACE_MS })
        upFor(bench, keeper)
        advanceTimeBy(10_000)
        val ended = currentTime
        keeper.wanted(RailKeeper.PLAY, false)
        advanceTimeBy(RailKeeper.GRACE_MS - 5_000)
        assertEquals("kept for the next piece", RailPhase.Up, keeper.phase.value)
        assertFalse(bench.kinds(from = ended).contains("CUT"))
        advanceTimeBy(15_000)
        assertEquals(RailPhase.Off, keeper.phase.value)
        val cut = bench.log.single { it.at >= ended && it.kind == "CUT" }.at - ended
        assertTrue("CUT about 2 min after the piece's check ($cut ms)", cut in RailKeeper.GRACE_MS..RailKeeper.GRACE_MS + 8_000)

        // The next piece within the grace earns its own; a check that fails CUTs at once.
        upFor(bench, keeper)
        keeper.wanted(RailKeeper.PLAY, false)
        advanceTimeBy(60_000)
        keeper.wanted(RailKeeper.PLAY, true)
        advanceTimeBy(10_000)
        bench.extraWatts = 85.0   // more than the 80 W leeway left on (v1.40 — M78)
        val second = currentTime
        keeper.wanted(RailKeeper.PLAY, false)
        advanceTimeBy(5_000)
        assertEquals(RailMessage.AfterPiece(85, 6), keeper.message.value)
        assertEquals(listOf("STOP", "STOP PLAYING", "STOP", "CUT", "CHECK DUE"), bench.kinds(from = second))
        assertEquals(RailPhase.Off, keeper.phase.value)
    }

    @Test
    fun `the stuck board at idle - 80 W above idle CUTs at once and makes the check due, a coil's 10 W for 30 s is logged only (v1_40 M78)`() = runTest {
        val bench = Bench(this)
        val watch = bench.Watch().apply { struck = false }   // idle: no note, no key, the pedal up
        val keeper = bench.keeper(watch)
        keeper.wanted(RailKeeper.HOURS, true)
        advanceTimeBy(10_000)
        assertEquals(RailPhase.Up, keeper.phase.value)
        val board = currentTime
        bench.extraWatts = BoardWatch.BOARD_IDLE_WATTS + 1.0
        advanceTimeBy(3_000)
        assertEquals(RailMessage.BoardOn(81, 6, playing = false), keeper.message.value)
        assertEquals("CUT first, then the stop", listOf("CUT", "STOP PLAYING", "STOP", "CHECK DUE"), bench.kinds(from = board).filter { it != "CHECK" && it != "ARM" })
        assertTrue("within 3 s", bench.log.single { it.kind == "CUT" }.at - board <= 3_000)
        assertEquals(1, watch.due)

        // Under the leeway: 79 W above idle never cuts; a coil's 11 W for 30 s is logged only (v1.40 — M78).
        keeper.dismissMessage()
        bench.extraWatts = 0.0
        keeper.wanted(RailKeeper.HOURS, true)
        advanceTimeBy(10_000)
        assertEquals(RailPhase.Up, keeper.phase.value)
        val under = currentTime
        bench.extraWatts = BoardWatch.BOARD_IDLE_WATTS - 1.0
        advanceTimeBy(60_000)
        assertNull("79 W above idle: never", keeper.message.value)
        bench.extraWatts = 0.0
        advanceTimeBy(30_000)
        bench.extraWatts = BoardWatch.COIL_IDLE_WATTS + 1.0
        advanceTimeBy(40_000)
        assertNull("a coil's worth for 30 s: no CUT", keeper.message.value)
        assertEquals(RailPhase.Up, keeper.phase.value)
        assertFalse(bench.kinds(from = under).contains("CUT"))
        assertTrue("logged, with its numbers", bench.logs.any { "log only, no CUT" in it && "11.0 W above the idle" in it })
        assertEquals(1, watch.due)
    }

    @Test
    fun `the stuck board while playing - 144 W the notes don't explain trips within 6 s, and 180 W too (v1_39 M76)`() = runTest {
        for (board in listOf(144.0, 180.0)) {
            val bench = Bench(this)
            val watch = bench.Watch().apply { heldKeys = 4.0 }   // a moderate passage: four keys
            val keeper = bench.keeper(watch)
            upFor(bench, keeper)
            bench.extraWatts = 4 * PowerWatch.COIL_WATTS   // the music's own draw: explained
            advanceTimeBy(20_000)
            assertNull("the music explains its draw", keeper.message.value)
            val stuck = currentTime
            bench.extraWatts = 4 * PowerWatch.COIL_WATTS + board
            advanceTimeBy(8_000)
            assertEquals("+$board W", RailMessage.BoardOn(board.toInt(), null, playing = true), keeper.message.value)
            val cut = bench.log.single { it.kind == "CUT" }.at - stuck - RPC_MS   // logged at the plug's reply
            assertTrue("+$board W: CUT within 6 s ($cut ms)", cut in BoardWatch.UNEXPLAINED_MS - 500..6_000L)
            assertEquals(listOf("CUT", "STOP PLAYING", "STOP", "CHECK DUE"), bench.kinds(from = stuck).filter { it != "CHECK" && it != "ARM" })
            assertEquals(1, watch.due)
        }
    }

    @Test
    fun `the loudness steps' calibration is watched as a piece - a board on trips within 6 s, !i2cfails read every 5 s (M83)`() = runTest {
        // Its strikes, a third of the time, explained by the keys they count as held; a board latched on is not.
        val bench = Bench(this)
        val watch = bench.Watch().apply { heldKeys = 0.4 }
        val keeper = bench.keeper(watch)
        keeper.wanted(RailKeeper.STEPS, true)
        advanceTimeBy(RAIL_UP_SETTLE_MS)
        runCurrent()
        assertEquals(RailPhase.Up, keeper.phase.value)
        bench.log.clear()
        bench.extraWatts = 0.4 * PowerWatch.COIL_WATTS
        advanceTimeBy(20_000)
        assertNull("the strikes explain their draw", keeper.message.value)
        val stuck = currentTime
        bench.extraWatts = 0.4 * PowerWatch.COIL_WATTS + 144.0
        advanceTimeBy(8_000)
        assertEquals(RailMessage.BoardOn(144, null, playing = true), keeper.message.value)
        assertTrue("CUT within 6 s", bench.log.single { it.kind == "CUT" }.at - stuck <= 6_000L + RPC_MS)
        assertEquals(1, watch.due)

        val again = Bench(this)
        val facts = again.Watch()
        val calibrating = again.keeper(facts)
        calibrating.wanted(RailKeeper.STEPS, true)
        advanceTimeBy(RAIL_UP_SETTLE_MS + 7_000)
        assertEquals(RailPhase.Up, calibrating.phase.value)
        val lost = currentTime
        facts.fails = "1"
        advanceTimeBy(6_000)
        assertEquals(RailMessage.BoardLost(0, 1), calibrating.message.value)
        assertTrue("read every 5 s, as mid-piece", again.log.single { it.kind == "CUT" }.at - lost <= 5_500)
    }

    @Test
    fun `!i2cfails up - mid-piece within 5 s, and idle within 30 s - CUT at once and the check due (v1_39 M76)`() = runTest {
        val bench = Bench(this)
        val watch = bench.Watch()
        val keeper = bench.keeper(watch)
        upFor(bench, keeper)
        advanceTimeBy(7_000)
        val lost = currentTime
        watch.fails = "1"
        advanceTimeBy(6_000)
        assertEquals(RailMessage.BoardLost(0, 1), keeper.message.value)
        assertEquals(listOf("CUT", "STOP PLAYING", "STOP", "CHECK DUE"), bench.kinds(from = lost).filter { it != "CHECK" && it != "ARM" })
        assertTrue("read every 5 s mid-piece", bench.log.single { it.kind == "CUT" }.at - lost <= 5_500)

        keeper.dismissMessage()
        watch.fails = "0"
        keeper.wanted(RailKeeper.HOURS, true)
        advanceTimeBy(10_000)
        assertEquals(RailPhase.Up, keeper.phase.value)
        val idle = currentTime
        watch.fails = "3"
        advanceTimeBy(31_000)
        assertEquals(RailMessage.BoardLost(0, 3), keeper.message.value)
        assertEquals(RailPhase.Off, keeper.phase.value)
        assertTrue("read every 30 s idle", bench.log.last { it.kind == "CUT" }.at - idle <= 31_000)
        assertEquals(2, watch.due)
    }

    @Test
    fun `the plug's 5 s check - found off mid-piece, the notes held, ARM again, the link, then on, an off advert the same, three unanswered stop it (v1_39 M76)`() = runTest {
        val bench = Bench(this)
        val watch = bench.Watch()
        val keeper = bench.keeper(watch)
        upFor(bench, keeper)
        bench.bootMs = 3_000L
        val held = mutableListOf<Boolean>()
        backgroundScope.launch { keeper.notesHeld.collect { held += it } }
        advanceTimeBy(2_000)
        val off = currentTime
        bench.switchOffFromOutside()   // the plug's button: the piano off with it
        advanceTimeBy(5_500)
        assertEquals("found off within 5 s: notes held, waking", RailPhase.Waking, keeper.phase.value)
        assertTrue(keeper.notesHeld.value)
        advanceTimeBy(6_000)
        assertEquals("back up, the piece resumes", RailPhase.Up, keeper.phase.value)
        assertFalse(keeper.notesHeld.value)
        assertEquals(listOf("ARM", "CHECK"), bench.kinds(from = off).take(2))
        assertFalse("nothing stopped", bench.kinds(from = off).contains("STOP PLAYING"))
        assertEquals(listOf(false, true, false), held)

        // An "off" advert: the plug's status at once.
        advanceTimeBy(3_000)
        val advert = currentTime
        bench.switchOffFromOutside()
        keeper.advert(false)
        advanceTimeBy(500)
        assertEquals("at once, not at the next 5 s", RailPhase.Waking, keeper.phase.value)
        advanceTimeBy(6_000)
        assertEquals(RailPhase.Up, keeper.phase.value)
        assertFalse(bench.kinds(from = advert).contains("STOP PLAYING"))

        // The plug not answering: three checks in a row, then the music stops.
        val silent = currentTime
        bench.statusWorks = false
        advanceTimeBy(16_000)
        assertEquals(RailMessage.PlugLost, keeper.message.value)
        assertEquals(listOf("STOP PLAYING", "STOP", "CUT"), bench.kinds(from = silent).filter { it != "CHECK" && it != "ARM" })
    }

    // ---- v1.40 — M78: the cool-down after a fault CUT ----------------------------------------------------------------------

    @Test
    fun `a fault CUT - the cool-down (10 minutes from v1_45), kept - Play, Turn on, the On hours and the rest ARM nothing, an on advert is CUT, then a want ARMs again (v1_40 M78)`() = runTest {
        val bench = Bench(this)
        val watch = bench.Watch().apply { struck = false }
        val store = MemoryCool()
        val keeper = bench.keeper(watch, cool = store)
        keeper.wanted(RailKeeper.HOURS, true)
        advanceTimeBy(10_000)
        assertEquals(RailPhase.Up, keeper.phase.value)
        val fault = currentTime
        bench.extraWatts = 144.0   // a board left on at idle
        advanceTimeBy(3_000)
        assertEquals(RailMessage.BoardOn(144, 6, playing = false), keeper.message.value)
        assertEquals(1, watch.due)
        val until = keeper.coolUntil.value!!
        assertEquals("kept", until, store.until)
        assertTrue("10 min from the CUT", until - fault in RailKeeper.COOL_MS..RailKeeper.COOL_MS + 3_000)
        assertTrue(bench.logs.any { "cooling down 10 min after the fault" in it })

        // Everything that may switch the plug on is refused: no ARM.
        keeper.dismissMessage()
        bench.extraWatts = 0.0
        val cooling = currentTime
        keeper.wanted(RailKeeper.PLAY, true)   // Play (the safety gate refuses it first in the app)
        keeper.manual(true)   // Turn the piano on, and the panel's
        keeper.wanted(RailKeeper.HOURS, true)   // the On hours
        keeper.keysOnScreen(true)   // Keys
        keeper.keyPressed()
        keeper.wanted("safety", true)   // the safety check
        keeper.wantFor(RailKeeper.UPDATE_WAKE, 60_000)   // the firmware update waking the piano
        advanceTimeBy(4 * 60_000L)
        assertTrue("no ARM while cooling", bench.arms(from = cooling).isEmpty())
        assertNull("Turn the piano on refused", keeper.manualUntil.value)
        assertEquals(RailPhase.Off, keeper.phase.value)
        assertTrue(bench.logs.any { "play refused: cooling down after a fault" in it })

        // The plug on by itself (or the SwitchBot app): CUT.
        val on = currentTime
        bench.switchOnFromOutside()
        keeper.advert(true)
        advanceTimeBy(1_000)
        assertEquals(listOf("CUT"), bench.kinds(from = on))
        assertTrue("about 6 min to go", keeper.coolLeft()!! > 5 * 60_000L)

        // Over: nothing comes up by itself (the wants were refused, not kept); the next want ARMs.
        advanceTimeBy(until - currentTime + 1_000)
        assertNull(keeper.coolLeft())
        assertTrue(bench.arms(from = cooling).isEmpty())
        val again = currentTime
        keeper.wanted(RailKeeper.PLAY, true)
        advanceTimeBy(RAIL_UP_SETTLE_MS)
        assertEquals(RailPhase.Up, keeper.phase.value)
        assertEquals(1, bench.arms(from = again).size)
        bench.assertEveryArmChecked()
    }

    @Test
    fun `within the On hours a fault ends their want, the cool-down holds, and the next piece's clean rail-up brings it back - the rail stays up after it (v1_46 M81)`() = runTest {
        val bench = Bench(this)
        val watch = bench.Watch().apply { struck = false }
        val keeper = bench.keeper(watch, cool = MemoryCool())
        keeper.wanted(RailKeeper.HOURS, true)
        advanceTimeBy(10_000)
        assertEquals(RailPhase.Up, keeper.phase.value)
        bench.extraWatts = 144.0   // a board left on at idle: a fault CUT, every want ended, the On hours' too
        advanceTimeBy(3_000)
        assertEquals(RailPhase.Off, keeper.phase.value)
        bench.extraWatts = 0.0
        keeper.dismissMessage()
        advanceTimeBy(RailKeeper.COOL_MS + 60_000L)
        assertNull(keeper.coolLeft())
        assertEquals("nothing comes up by itself after the cool-down", RailPhase.Off, keeper.phase.value)

        // The next piece (in the app, only once the safety check the fault made due has passed): a clean rail-up.
        keeper.wanted(RailKeeper.PLAY, true)
        advanceTimeBy(RAIL_UP_SETTLE_MS)
        assertEquals(RailPhase.Up, keeper.phase.value)
        assertTrue(bench.logs.any { "they keep the 24 V on between pieces again" in it })
        advanceTimeBy(20_000)
        val ended = currentTime
        keeper.wanted(RailKeeper.PLAY, false)
        advanceTimeBy(60_000)
        assertEquals("the On hours hold it again", RailPhase.Up, keeper.phase.value)
        assertFalse("no CUT after the piece", bench.kinds(from = ended).contains("CUT"))

        // At their end the want goes as ever: the normal stop and CUT.
        val night = currentTime
        keeper.wanted(RailKeeper.HOURS, false)
        advanceTimeBy(4_000)
        assertEquals(listOf("STOP", "CUT"), bench.kinds(from = night).filter { it != "CHECK" && it != "ARM" && !it.startsWith("ASK") })
        assertEquals(RailPhase.Off, keeper.phase.value)
        bench.assertEveryArmChecked()
    }

    @Test
    fun `outside the On hours a piece's rail-up never brings their want back (v1_46 M81)`() = runTest {
        val bench = Bench(this)
        val watch = bench.Watch().apply { struck = false }
        val keeper = bench.keeper(watch)
        keeper.wanted(RailKeeper.HOURS, true)
        advanceTimeBy(RAIL_UP_SETTLE_MS)
        keeper.wanted(RailKeeper.HOURS, false)   // 22:00
        advanceTimeBy(4_000)
        assertEquals(RailPhase.Off, keeper.phase.value)
        keeper.wanted(RailKeeper.PLAY, true)
        advanceTimeBy(RAIL_UP_SETTLE_MS + 20_000)
        val ended = currentTime
        keeper.wanted(RailKeeper.PLAY, false)
        advanceTimeBy(4_000)
        assertTrue("the normal CUT", bench.kinds(from = ended).contains("CUT"))
        assertEquals(RailPhase.Off, keeper.phase.value)
        assertFalse(bench.logs.any { "they keep the 24 V on between pieces again" in it })
    }

    @Test
    fun `a coil on cut by the safety check cools down too, a new keeper reading the store still cools, and Skip the cool-down ends it, logged (v1_40 M78)`() = runTest {
        val store = MemoryCool()
        val first = Bench(this)
        val watch = first.Watch()
        val keeper = first.keeper(watch, cool = store)
        upFor(first, keeper)
        keeper.cutNow()   // the safety check found a coil on
        runCurrent()
        assertNotNull(store.until)
        assertEquals(0, watch.due)   // the check's own lock, not the power watch's

        // The app started again (or the tablet): still cooling, from the store.
        val bench = Bench(this)
        val again = bench.keeper(bench.Watch(), cool = store)
        assertEquals(store.until, again.coolUntil.value)
        again.wanted(RailKeeper.PLAY, true)
        advanceTimeBy(60_000)
        assertTrue("no ARM", bench.arms().isEmpty())

        // Skip the cool-down (Piano › Power plug, confirmed): cleared, kept cleared, logged; a want ARMs at once.
        again.skipCooling()
        runCurrent()
        assertNull(again.coolUntil.value)
        assertNull(store.until)
        assertTrue(bench.logs.any { "cool-down after the fault skipped at the tablet; the safety check still runs" in it })
        again.wanted(RailKeeper.PLAY, true)
        advanceTimeBy(RAIL_UP_SETTLE_MS)
        assertEquals(RailPhase.Up, again.phase.value)
    }

    @Test
    fun `a non-fault CUT never cools down - the On hours ending, Turn the piano off, the grace ending, the piano not starting (v1_40 M78)`() = runTest {
        val bench = Bench(this)
        val store = MemoryCool()
        val keeper = bench.keeper(bench.Watch(), graceMs = { RailKeeper.GRACE_MS }, cool = store)
        keeper.wanted(RailKeeper.HOURS, true)
        advanceTimeBy(10_000)
        keeper.wanted(RailKeeper.HOURS, false)
        advanceTimeBy(10_000)
        keeper.manual(true)
        advanceTimeBy(10_000)
        assertEquals(RailPhase.Up, keeper.phase.value)
        keeper.manual(false)
        advanceTimeBy(10_000)
        keeper.wanted(RailKeeper.PLAY, true)
        advanceTimeBy(10_000)
        keeper.wanted(RailKeeper.PLAY, false)
        advanceTimeBy(RailKeeper.GRACE_MS + 20_000)
        assertEquals("CUT three times", 3, bench.log.count { it.kind == "CUT" })
        bench.connected = false   // the piano off, and it never starts
        keeper.wanted(RailKeeper.PLAY, true)
        advanceTimeBy(40_000)
        assertEquals(RailMessage.PianoDidntStart, keeper.message.value)
        assertNull(keeper.coolUntil.value)
        assertNull(store.until)
    }

    @Test
    fun `the quick check's power look - fine with !i2cfails and two fresh adverts, a rise CUTs as a fault (v1_40 M78)`() = runTest {
        val bench = Bench(this)
        val watch = bench.Watch().apply { struck = false }
        val store = MemoryCool()
        val keeper = bench.keeper(watch, cool = store)
        keeper.wanted("safety", true)
        advanceTimeBy(10_000)
        assertEquals(RailPhase.Up, keeper.phase.value)
        var look: RailMessage? = RailMessage.Off
        backgroundScope.launch { look = keeper.quickLook() }
        advanceTimeBy(RailKeeper.QUICK_LOOK_MS + 1_000)
        assertNull("fine", look)
        assertTrue(bench.logs.any { "power look: !i2cfails 0 (0 this rail-up), 6.4 W, 6.4 W (idle 6.4 W); fine" in it })

        watch.fails = "2"
        backgroundScope.launch { look = keeper.quickLook() }
        advanceTimeBy(RailKeeper.QUICK_LOOK_MS + 1_000)
        assertEquals(RailMessage.BoardLost(0, 2), look)
        assertEquals(RailPhase.Off, keeper.phase.value)
        assertEquals(1, watch.due)
        assertNotNull("a fault: the cool-down", store.until)
    }

    // ---- v1.53: the tablet about to stop ---------------------------------------------------------------------------

    @Test
    fun `Android shutting down mid-piece - stopped and CUT within a tenth of a second, and nothing switches it on again (v1_53)`() = runTest {
        val bench = Bench(this)
        val store = MemoryCool()
        val watch = bench.Watch()
        val keeper = bench.keeper(watch, cool = store)
        upFor(bench, keeper)
        advanceTimeBy(4_000)
        val at = currentTime
        var off: Boolean? = null
        backgroundScope.launch { off = keeper.tabletStopping() }
        advanceTimeBy(100)
        assertEquals("the plug took it", true, off)
        assertEquals("STOP PLAYING", bench.kinds(from = at).first())
        assertTrue("CUT before Android goes on", bench.log.any { it.kind == "CUT" && it.at - at <= 100 })
        assertFalse(bench.output)
        assertEquals(RailMessage.PlugRefused(PlugUnsafe.TABLET_STOPPING), keeper.message.value)

        keeper.wanted(RailKeeper.PLAY, false)
        keeper.wanted(RailKeeper.PLAY, true)
        keeper.manual(true)
        keeper.startGuest(60)
        keeper.tabletBattery(80, charging = true)   // the battery has no say in a shutdown
        advanceTimeBy(5 * 60_000L)
        assertTrue("nothing ARMs", bench.arms(from = at).isEmpty())
        assertTrue("the piano isn't let go for a guest", bench.guestCalls.isEmpty())
        assertEquals(RailPhase.Off, keeper.phase.value)
        assertEquals("no fault: no safety check", 0, watch.due)
        assertNull("nor a cool-down", store.until)
    }

    @Test
    fun `Android shutting down while the piano is waking or unanswering - CUT at once all the same, and tried again when the plug doesn't take it (v1_53)`() = runTest {
        val waking = Bench(this).apply { connected = false }   // its link never comes: the wake waits up to 30 s
        val keeper = waking.keeper()
        keeper.wanted(RailKeeper.PLAY, true)
        advanceTimeBy(2_000)
        assertEquals(RailPhase.Waking, keeper.phase.value)
        assertTrue(waking.output)
        waking.cutWorks = false
        val at = currentTime
        var off: Boolean? = null
        backgroundScope.launch { off = keeper.tabletStopping() }
        advanceTimeBy(200)
        waking.cutWorks = true
        advanceTimeBy(600)
        assertEquals("the second try took", true, off)
        assertTrue(waking.log.any { it.kind == "CUT FAILED" && it.at >= at })
        assertFalse(waking.output)
        advanceTimeBy(60_000)
        assertFalse(waking.output)
        assertTrue(waking.arms(from = at).isEmpty())
    }

    @Test
    fun `the battery nearly empty and not charging - the piece stops, CUT, everything refused, and charging brings the On hours back (v1_53)`() = runTest {
        val bench = Bench(this)
        val store = MemoryCool()
        val watch = bench.Watch()
        val keeper = bench.keeper(watch, cool = store)
        keeper.wanted(RailKeeper.HOURS, true)
        advanceTimeBy(RAIL_UP_SETTLE_MS)
        keeper.wanted(RailKeeper.PLAY, true)
        advanceTimeBy(5_000)
        keeper.tabletBattery(11, charging = false)
        advanceTimeBy(5_000)
        assertEquals("11%: not yet", RailPhase.Up, keeper.phase.value)

        val at = currentTime
        keeper.tabletBattery(10, charging = false)
        assertEquals("refused from that moment", PlugUnsafe.TABLET_LOW, keeper.plugUnsafe())
        advanceTimeBy(100)
        assertTrue(bench.log.any { it.kind == "CUT" && it.at - at <= 100 })
        assertTrue(bench.log.any { it.kind == "STOP PLAYING" && it.at >= at })
        advanceTimeBy(10_000)
        assertEquals(RailPhase.Off, keeper.phase.value)
        assertEquals(RailMessage.PlugRefused(PlugUnsafe.TABLET_LOW), keeper.message.value)
        assertEquals("no fault: no safety check", 0, watch.due)
        assertNull("nor a cool-down", store.until)

        keeper.wanted(RailKeeper.PLAY, false)
        keeper.wanted(RailKeeper.PLAY, true)   // a Play is refused, and isn't kept for later
        keeper.wanted(RailKeeper.PLAY, false)
        keeper.tabletBattery(12, charging = false)   // a reading that wavers
        advanceTimeBy(10 * 60_000L)
        assertTrue("nothing ARMs meanwhile", bench.arms(from = at).isEmpty())

        val charging = currentTime
        keeper.tabletBattery(10, charging = true)
        advanceTimeBy(RAIL_UP_SETTLE_MS)
        assertNull(keeper.plugUnsafe())
        assertEquals("the On hours hold the 24 V again", RailPhase.Up, keeper.phase.value)
        assertTrue(bench.arms(from = charging).isNotEmpty())
        assertNull("the words go", keeper.message.value)
        bench.assertEveryArmChecked()
    }

    @Test
    fun `the battery low - On hours that begin meanwhile wait for it, ones that end or a fault ended stay off (v1_53)`() = runTest {
        val begins = Bench(this)
        val one = begins.keeper()
        one.tabletBattery(6, charging = false)
        one.wanted(RailKeeper.HOURS, true)
        advanceTimeBy(60_000)
        assertTrue("7:00 with a flat tablet: off", begins.arms().isEmpty())
        one.tabletBattery(6, charging = true)
        advanceTimeBy(RAIL_UP_SETTLE_MS)
        assertEquals(RailPhase.Up, one.phase.value)
        one.tabletBattery(6, charging = false)
        one.wanted(RailKeeper.HOURS, false)
        advanceTimeBy(20_000)
        val at = currentTime
        one.tabletBattery(6, charging = true)
        advanceTimeBy(60_000)
        assertTrue("22:00 passed meanwhile: off", begins.arms(from = at).isEmpty())

        val faulty = Bench(this)
        val watch = faulty.Watch().apply { struck = false }
        val two = faulty.keeper(watch, cool = MemoryCool())
        two.wanted(RailKeeper.HOURS, true)
        advanceTimeBy(10_000)
        faulty.extraWatts = 144.0
        advanceTimeBy(3_000)
        faulty.extraWatts = 0.0
        assertNotNull("a board left on: the cool-down", two.coolLeft())
        two.tabletBattery(6, charging = false)
        advanceTimeBy(RailKeeper.COOL_MS + 60_000)
        val charged = currentTime
        two.tabletBattery(6, charging = true)
        advanceTimeBy(60_000)
        assertTrue("a charger never undoes a fault: the next piece does, after its check", faulty.arms(from = charged).isEmpty())
    }

    @Test
    fun `the battery low during a firmware update - its power stays until the outcome, then CUT, and with the rail off nothing is stopped (v1_53)`() = runTest {
        val bench = Bench(this)
        val keeper = bench.keeper()
        keeper.updateRunning(true)
        advanceTimeBy(5_000)
        assertTrue(bench.output)
        keeper.tabletBattery(9, charging = false)
        advanceTimeBy(20_000)
        assertTrue("the update keeps its power", bench.output)
        keeper.updateRunning(false)
        advanceTimeBy(5_000)
        assertFalse(bench.output)
        assertEquals(PlugUnsafe.TABLET_LOW, keeper.plugUnsafe())

        val idle = Bench(this)
        val other = idle.keeper()
        other.tabletBattery(9, charging = false)
        advanceTimeBy(5_000)
        assertFalse("another instrument may be playing", idle.log.any { it.kind == "STOP PLAYING" })
        assertTrue("CUT all the same", idle.log.any { it.kind == "CUT" })
        assertNull("no words until something wants the piano", other.message.value)
    }

    @Test
    fun `Android's power menu over the app with nothing playing - CUT at once, off while it is open, and back when it closes (v1_53)`() = runTest {
        val bench = Bench(this)
        val store = MemoryCool()
        val watch = bench.Watch()
        val keeper = bench.keeper(watch, cool = store)
        val front = MutableStateFlow(false)
        keeper.wanted(RailKeeper.HOURS, true)
        advanceTimeBy(RAIL_UP_SETTLE_MS)
        val at = currentTime
        keeper.covered(front)
        assertEquals("refused from that moment", PlugUnsafe.TABLET_COVERED, keeper.plugUnsafe())
        advanceTimeBy(100)
        assertTrue(bench.log.any { it.kind == "CUT" && it.at - at <= 100 })
        keeper.tabletBattery(80, charging = true)   // a battery that is well doesn't undo it
        advanceTimeBy(60_000)
        assertTrue("off while the menu is open", bench.arms(from = at).isEmpty())
        assertFalse("a paused piece keeps its place", bench.log.any { it.kind == "STOP PLAYING" && it.at >= at })
        assertNull("nothing to say", keeper.message.value)
        front.value = true
        advanceTimeBy(RailKeeper.FRONT_MS - 100)
        assertTrue(bench.arms(from = at).isEmpty())
        advanceTimeBy(100 + RAIL_UP_SETTLE_MS)
        assertNull(keeper.plugUnsafe())
        assertEquals("the On hours hold the 24 V again", RailPhase.Up, keeper.phase.value)
        assertEquals("no fault: no safety check", 0, watch.due)
        assertNull("nor a cool-down", store.until)

        keeper.wanted(RailKeeper.PLAY, true)
        advanceTimeBy(5_000)
        val playing = currentTime
        front.value = false
        keeper.covered(front)
        advanceTimeBy(30_000)
        assertEquals("a piece plays on under the notifications", RailPhase.Up, keeper.phase.value)
        assertFalse(bench.log.any { (it.kind == "STOP PLAYING" || it.kind == "CUT") && it.at >= playing })
        bench.assertEveryArmChecked()
    }

    @Test
    fun `the power menu then a shutdown or a flat battery keeps the 24 V off, Turn the piano on comes back with its end, and an update isn't cut (v1_53)`() = runTest {
        val front = MutableStateFlow(true)
        val stops = Bench(this)
        val one = stops.keeper()
        one.wanted(RailKeeper.HOURS, true)
        advanceTimeBy(RAIL_UP_SETTLE_MS)
        val at = currentTime
        one.covered(front)
        advanceTimeBy(1_000)
        assertFalse("off before Android says anything", stops.output)
        one.tabletStopping()
        one.covered(front)
        advanceTimeBy(10 * 60_000L)
        assertTrue("shut down: never back", stops.arms(from = at).isEmpty())
        assertEquals(PlugUnsafe.TABLET_STOPPING, one.plugUnsafe())

        val flat = Bench(this)
        val two = flat.keeper()
        two.wanted(RailKeeper.HOURS, true)
        advanceTimeBy(RAIL_UP_SETTLE_MS)
        val menu = currentTime
        two.covered(front)
        advanceTimeBy(1_000)
        two.tabletBattery(9, charging = false)
        advanceTimeBy(10 * 60_000L)
        assertTrue(flat.arms(from = menu).isEmpty())
        assertEquals(PlugUnsafe.TABLET_LOW, two.plugUnsafe())
        two.tabletBattery(9, charging = true)
        advanceTimeBy(RAIL_UP_SETTLE_MS)
        assertEquals("the On hours weren't forgotten", RailPhase.Up, two.phase.value)

        val away = Bench(this)
        val three = away.keeper()
        three.manual(true)
        advanceTimeBy(RAIL_UP_SETTLE_MS)
        val until = three.manualUntil.value
        assertNotNull(until)
        val behind = currentTime
        three.covered(MutableStateFlow(false))
        advanceTimeBy(RailKeeper.COVERED_MOST_MS - 1_000)
        assertTrue(away.arms(from = behind).isEmpty())
        advanceTimeBy(1_000 + RAIL_UP_SETTLE_MS)
        assertEquals("two minutes at most", RailPhase.Up, three.phase.value)
        assertEquals("its 30 minutes as they were", until, three.manualUntil.value)

        val updating = Bench(this)
        val four = updating.keeper()
        four.updateRunning(true)
        advanceTimeBy(5_000)
        four.covered(front)
        advanceTimeBy(5_000)
        assertTrue("the update keeps its power", updating.output)
        assertNull(four.plugUnsafe())
    }

    @Test
    fun `the battery's edges - 10 percent not charging, 3 percent charging, over at 15 and 5 (v1_53)`() {
        assertFalse(TabletBattery.low(11, charging = false, before = false))
        assertTrue(TabletBattery.low(10, charging = false, before = false))
        assertTrue(TabletBattery.low(14, charging = false, before = true))
        assertFalse(TabletBattery.low(15, charging = false, before = true))
        assertFalse(TabletBattery.low(4, charging = true, before = false))
        assertTrue("a charger too weak to keep up", TabletBattery.low(3, charging = true, before = false))
        assertTrue(TabletBattery.low(4, charging = true, before = true))
        assertFalse(TabletBattery.low(5, charging = true, before = true))
        assertTrue("unread: as it was", TabletBattery.low(null, charging = false, before = true))
        assertFalse(TabletBattery.low(null, charging = false, before = false))
        assertTrue(BatteryReading(charging = true, plug = "usb").onCharger)
        assertFalse("still says charging, with nothing plugged in", BatteryReading(charging = true, plug = "none").onCharger)
        assertFalse(BatteryReading(charging = null, plug = "ac").onCharger)
    }

    private fun batch(vararg bytes: Int): MidiBatch = MidiBatch().apply { for (i in bytes.indices step 3) add(bytes[i], bytes[i + 1], bytes[i + 2]) }

    private companion object {
        const val RPC_MS = 80L
        const val CHECK_MS = 60L
        const val CHECK_TIMEOUT_MS = 2_000L
        const val BOARDS_UP_MS = 900L
        const val RECONNECT_MS = 2_000L
        const val IDLE_WATTS = 6.4
        const val JUST_BEFORE_MS = 3_000L
        const val RAIL_UP_SETTLE_MS = 3_000L
    }
}
