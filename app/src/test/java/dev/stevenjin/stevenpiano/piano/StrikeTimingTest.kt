// ============================================================================
//  Steven Piano - Android player for the self-playing acoustic piano
//  Copyright (c) 2026 Steven Jin <stevenjin20090101@gmail.com>
//  Original author & creator: Steven Jin.
//  Licensed under the MIT License (see LICENSE). This copyright and attribution
//  notice MUST be preserved in all copies or substantial portions of the work.
//  Authorship provenance (Ed25519 fingerprint): eab16a502f679465  - see PROVENANCE.md
// ============================================================================

package dev.stevenjin.stevenpiano.piano

import dev.stevenjin.stevenpiano.ble.EmulatedConsole
import dev.stevenjin.stevenpiano.ble.FakeConsole
import dev.stevenjin.stevenpiano.ble.FakePianoLink
import dev.stevenjin.stevenpiano.ui.StepsCopy
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** M87 (firmware 2.1.7): the lag in force, Notes on time's line, the lag read again, and the bypass held for live play and the key test. */
@OptIn(ExperimentalCoroutinesApi::class)
class StrikeTimingTest {
    @Test
    fun `the lag is the piano's word, capped at 150, and only on a piano with the fact`() {
        assertEquals(62L, StrikeTiming.lagMs(mapOf("compproto" to "1", "strikelag" to "62")))
        assertEquals(150L, StrikeTiming.lagMs(mapOf("compproto" to "1", "strikelag" to "400")))
        assertEquals(0L, StrikeTiming.lagMs(mapOf("compproto" to "1", "strikelag" to "-5")))
        assertEquals("2.1.6", 0L, StrikeTiming.lagMs(mapOf("strikelag" to "62")))
        assertEquals(0L, StrikeTiming.lagMs(null))
    }

    @Test
    fun `Notes on time's line says the lag in force, or why it does nothing yet`() {
        val facts = mapOf("compproto" to "1", "strikelag" to "0", "delaykeys" to "80")
        val ready = mapOf("strikecomp" to "1", "fullpower" to "0", "velsteps" to "5", "strikebypass" to "0")
        assertEquals("Notes sound 62 ms after they're sent", StepsCopy.notesOnTime(StrikeTiming.why(ready, facts + ("strikelag" to "62"))))
        assertEquals(StrikeTiming.Now.Off, StrikeTiming.why(ready + ("strikecomp" to "0"), facts))
        assertEquals(null, StepsCopy.notesOnTime(StrikeTiming.Now.Off))
        assertEquals(StrikeTiming.Now.FullPower, StrikeTiming.why(ready + ("fullpower" to "1"), facts))
        assertEquals(StrikeTiming.Now.NoSteps, StrikeTiming.why(ready + ("velsteps" to "0"), facts))
        assertEquals(StrikeTiming.Now.NotMeasured, StrikeTiming.why(ready, facts + ("delaykeys" to "0")))
        assertEquals(StrikeTiming.Now.Bypassed, StrikeTiming.why(ready + ("strikebypass" to "1"), facts))
    }

    // ---- With the emulated 2.1.7 piano --------------------------------------------------------------------------------

    private val link = FakePianoLink()
    private val piano = EmulatedConsole().apply {
        handle("steptable 60 1800 2400 3000 4095")
        handle("stepdelay 60 62 48 39 31")
        handle("velsteps 4")
        handle("fullpower 0")
        handle("strikecomp 1")
    }
    private val console = FakeConsole(piano::handle)
    private val live = MutableStateFlow(false)
    private val testing = MutableStateFlow(false)

    private fun TestScope.connected(): Pair<PianoSettingsRepository, StrikeBypassKeeper> {
        link.connectedWith(console)
        // Full power chosen off, as the loudness steps' calibration records it: the 1.22 guard leaves it off.
        val repo = PianoSettingsRepository(link, backgroundScope, log = {}, fullPowerChosenOff = { true })
        repo.start()
        val keeper = StrikeBypassKeeper(repo.state, live, testing, repo::bypass, backgroundScope, log = {})
        keeper.start()
        settle()
        return repo to keeper
    }

    private fun TestScope.settle() {
        advanceTimeBy(DEBOUNCE_AND_A_BIT)
        runCurrent()
    }

    private fun writes(): List<String> = console.sent.filterNot { it.startsWith("get ") || it == "dump" }.also { console.clearSent() }

    private fun lag(repo: PianoSettingsRepository): Long = StrikeTiming.lagMs((repo.state.value as PianoState.Ready).facts)

    @Test
    fun `writing Notes on time, the steps or Full power reads the lag again`() = runTest {
        val (repo, _) = connected()
        assertEquals(62L, lag(repo))
        repo.set("strikecomp", false)
        settle()
        assertTrue(console.sent.contains("get !strikelag"))
        assertEquals(0L, lag(repo))
        repo.set("strikecomp", true)
        settle()
        assertEquals(62L, lag(repo))
        repo.set("velsteps", 0)
        settle()
        assertEquals("the smooth curve: nothing to time", 0L, lag(repo))
    }

    @Test
    fun `live play and the key test hold the bypass, a temporary write, and the person's choice stands`() = runTest {
        val (repo, keeper) = connected()
        assertEquals("nothing needs it: nothing sent", emptyList<String>(), writes())
        live.value = true
        settle()
        assertEquals(listOf("strikebypass 1"), writes())
        assertEquals("the lag read again: none while bypassed", 0L, lag(repo))
        live.value = false
        settle()
        assertEquals(listOf("strikebypass 0"), writes())
        assertEquals(62L, lag(repo))
        // The key test (also the safety check's sweep): its strikes wait until the piano says no lag.
        testing.value = true
        val settled = async { keeper.settled() }
        settle()
        settle()
        assertTrue(settled.await())
        assertEquals(listOf("strikebypass 1"), writes())
        repo.leave()   // the Piano tab left: a save would go for a person's change, never for the bypass
        settle()
        assertEquals("never saved", emptyList<String>(), writes())
        testing.value = false
        settle()
        assertEquals(listOf("strikebypass 0"), writes())
        assertEquals("Notes on time as the person chose it", "1", piano.valueOf("strikecomp"))
    }

    @Test
    fun `a new connection gets the bypass again while live play is on, and nothing on an older piano`() = runTest {
        connected()
        live.value = true
        settle()
        assertEquals(listOf("strikebypass 1"), writes())
        link.drop()
        piano.linkDropped()   // the piano lets the bypass go with the link that set it
        runCurrent()
        link.connectedWith(console)
        settle()
        assertEquals("at the connection, live play still on", listOf("strikebypass 1"), writes())
        // A 2.1.6 piano: no fact, nothing sent, and the lag reads 0.
        val older = EmulatedConsole(pianist = false)
        console.reply = older::handle
        link.drop()
        runCurrent()
        link.connectedWith(console)
        settle()
        assertEquals(emptyList<String>(), writes())
        assertFalse(StrikeTiming.supported(mapOf("stepsproto" to "1")))
    }

    private companion object {
        const val DEBOUNCE_AND_A_BIT = 151L
    }
}
