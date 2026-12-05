// ============================================================================
//  Steven Piano - Android player for the self-playing acoustic piano
//  Copyright (c) 2026 Steven Jin <stevenjin20090101@gmail.com>
//  Original author & creator: Steven Jin.
//  Licensed under the MIT License (see LICENSE). This copyright and attribution
//  notice MUST be preserved in all copies or substantial portions of the work.
//  Authorship provenance (Ed25519 fingerprint): eab16a502f679465  - see PROVENANCE.md
// ============================================================================

package dev.stevenjin.stevenpiano.piano

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * The settings table against the firmware's contract, `firmware/docs/BLE_SETTINGS.md`, read at
 * test time from beside this project: every name the app sends is in its `dump` list, with the
 * same range. Skipped, saying so, when the firmware folder is not there.
 */
class PianoSettingsTableTest {
    /** The `dump` list: name (facts with their "!") to what the spec says it holds ("0..255", "0|1", …). */
    private val spec: Map<String, String> by lazy {
        val file = specFile()
        assumeTrue("firmware/docs/BLE_SETTINGS.md is not beside android/, so the table can't be checked against it", file != null)
        val text = file!!.readText()
        val list = text.substringAfter("Exact list and order:").substringAfter("```").substringBefore("```")
        list.lines()
            .mapNotNull { Regex("""^(!?[a-z_]+)=(\S+)""").find(it.trim()) }
            .associate { it.groupValues[1] to it.groupValues[2] }
    }

    private fun specFile(): File? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            val candidate = File(dir, "firmware/docs/BLE_SETTINGS.md")
            if (candidate.isFile) return candidate
            dir = dir.parentFile
        }
        return null
    }

    @Test
    fun `every setting in the table is in the spec's dump list, but soft release's, which 2_1_4 removed`() {
        assertTrue("the dump list parsed", spec.size > 40)
        val missing = PianoSettings.all.filterNot { it.whenListed }.map { it.name }.filter { it !in spec }
        assertEquals("not in BLE_SETTINGS.md's dump list", emptyList<String>(), missing)
        // M87: and 2.1.7's four, which only it lists (the spec beside this project may not have them yet); M89: 2.1.8's three.
        assertEquals(
            "shown only while a piano lists them",
            listOf("velsmooth", "strikecomp", "holdpwm", "holdafter", "strikewin", "topfull", "i2cguard", "softrelease", "releasepwm", "releasems"),
            PianoSettings.all.filter { it.whenListed }.map { it.name },
        )
    }

    @Test
    fun `every range in the table is the spec's range`() {
        for (setting in PianoSettings.all.filterNot { it.whenListed && it.name !in spec }) {
            val said = spec.getValue(setting.name)
            val whole = Regex("""^(-?\d+)\.\.(-?\d+)$""").find(said)?.groupValues?.drop(1)?.map(String::toInt)
            val decimal = Regex("""^(\d+\.\d+)\.\.(\d+\.\d+)$""").find(said)?.groupValues?.drop(1)?.map(String::toFloat)
            val offOr = Regex("""^0\|(\d+)\.\.(\d+)$""").find(said)?.groupValues?.drop(1)?.map(String::toInt)
            val name = setting.name
            when (val kind = setting.kind) {
                SettingKind.Switch -> assertEquals(name, "0|1", said)
                is SettingKind.Choice -> assertEquals(name, listOf(0, kind.options.size - 1), whole)
                is SettingKind.Stepper -> if (kind.lowestOn != null) {
                    assertEquals(name, listOf(kind.lowestOn, kind.max), offOr)
                    assertEquals(name, 0, kind.min)
                } else {
                    assertEquals(name, listOf(kind.min, kind.max), whole)
                }
                is SettingKind.Slider -> if (setting.readOnly) {
                    assertTrue("$name: read-only, and the spec gives no range", said.startsWith("<"))
                } else {
                    val range = decimal ?: whole?.map(Int::toFloat)
                    assertEquals(name, listOf(kind.min, kind.max), range)
                }
            }
        }
    }

    @Test
    fun `the one tunable the table leaves out is the piano screen's key display`() {
        // M80: the strip's colour (firmware 2.1.2) has its own rows, outside the table, so the panel never offers it; M81's
        // strip at rest (2.1.3) too, the tablet's own choice.
        val tunables = spec.keys.filterNot { it.startsWith("!") }
        // M85 (2.1.6): `boardaddr`, the boards' addresses, has its own tick rows under the power boards, not a table row.
        // M87 (2.1.7): `strikebypass`, live only, is the tablet's own to hold (live play, the key test), as `ledrest` is.
        assertEquals(
            listOf("keyviz"),
            tunables - PianoSettings.all.map { it.name }.toSet() - LedColour.names - LedRest.KEY - BoardAddress.KEY - StrikeTiming.BYPASS,
        )
    }

    @Test
    fun `soft release's rows show only while the piano lists them (firmware 2_1_4 removed them)`() {
        val soft = setOf("softrelease", "releasepwm", "releasems")
        val rows = PianoSettings.rows(PianoSection.Release)
        val old = PianoState.Ready(mapOf("softrelease" to "1", "releasepwm" to "1100", "releasems" to "22", "gap" to "30"), emptyMap())
        val new = PianoState.Ready(mapOf("gap" to "30"), emptyMap())
        assertTrue("2.1.3 and before: shown, so soft release can be turned off", rows.all { PianoSettings.listed(it, old) })
        assertTrue("2.1.4: hidden", rows.none { PianoSettings.listed(it, new) })
        // M83: neither piano says !stepsproto=1, so the steps' section is hidden, 2.1.7's rows in it too (M87), and 2.1.8's
        // with the board guard's counters (M89).
        val steps = setOf(LoudnessSteps.STEPS, PianoSettings.STEPS_ANCHOR) + PIANIST + HYBRID + COUNTERS
        assertEquals(steps, PianoSettings.unlisted(old))
        assertEquals(soft + steps, PianoSettings.unlisted(new))
        assertTrue("every other row shows as ever", PianoSettings.all.filterNot { it.name in soft || it.section == PianoSection.Steps }.all { s ->
            PianoSettings.listed(PianoRow.Control(s), new)
        })
    }

    @Test
    fun `the loudness steps' section shows only on a piano that says stepsproto=1 (firmware 2_1_5, M83)`() {
        val rows = PianoSettings.rows(PianoSection.Steps)
        val control = { name: String -> PianoRow.Control(PianoSettings.named(name)!!) }
        assertEquals(listOf(PianoRow.Steps, control("velsteps")) + PIANIST.map(control) + HYBRID.map(control), rows)
        assertEquals("Sound and touch, after LOUDNESS", PianoPage.Feel, PianoSection.Steps.page)
        val before = PianoState.Ready(mapOf("fullpower" to "1"), mapOf("ledrestproto" to "1"))
        val after = PianoState.Ready(mapOf("fullpower" to "1", "velsteps" to "5"), mapOf("stepsproto" to "1", "stepkeys" to "82"))
        assertTrue("2.1.4: none of it", rows.none { PianoSettings.listed(it, before) })
        assertEquals("2.1.5: the steps, and none of 2.1.7's", listOf(PianoRow.Steps, control("velsteps")), rows.filter { PianoSettings.listed(it, after) })
        assertTrue(PianoSettings.unlisted(after).none { it == "velsteps" || it == PianoSettings.STEPS_ANCHOR })
        val velsteps = PianoSettings.named("velsteps")!!
        assertEquals("Smooth", velsteps.display("0"))
        assertEquals("5", velsteps.display("5"))
        val kind = velsteps.kind as SettingKind.Stepper
        assertEquals("from Smooth straight to 2", 2, kind.next(0, up = true))
        assertEquals(0, kind.next(2, up = false))
        assertEquals(8, kind.next(8, up = true))
    }

    @Test
    fun `names are unique and the table runs page by page, section by section`() {
        assertEquals(PianoSettings.all.size, PianoSettings.all.map { it.name }.toSet().size)
        val order = PianoSettings.all.map { it.section.ordinal }
        assertEquals(order.sorted(), order)
        // Firmware and status holds the facts and Read status only since v1.13: the key-force readings went to Sound and touch.
        assertEquals(PianoPage.entries - PianoPage.Firmware, PianoSettings.all.map { it.page }.distinct())
    }

    @Test
    fun `values read the way the piano means them`() {
        fun shown(name: String, wire: String?) = PianoSettings.named(name)!!.display(wire)
        assertEquals("the firmware's own (40 x 100) / 255", "15", shown("ledbright", "40"))
        assertEquals("100", shown("ledbright", "255"))
        assertEquals("Off", shown("restrike", "0"))
        assertEquals("120", shown("restrike", "120"))
        assertEquals("Never", shown("dimsecs", "0"))
        assertEquals("−12", shown("ledoffset", "-12"))
        assertEquals("1.60", shown("velcurve", "1.60"))
        assertEquals("×1.00", shown("keyforce_white", "1.00"))
        assertEquals("Reactive", shown("ledmode", "3"))
        assertEquals("On", shown("leds", "1"))
        assertEquals("—", shown("leds", null))
        assertEquals("15 percent", PianoSettings.named("ledbright")!!.spoken("40"))
        assertEquals("60 milliseconds", PianoSettings.named("minstrike")!!.spoken("60"))
        assertEquals("1.00 times", PianoSettings.named("keyforce_black")!!.spoken("1.00"))
        assertEquals("0:02", PianoSettings.uptime(123))
        assertEquals("1:02", PianoSettings.uptime(3_723))
    }

    @Test
    fun `restrike steps between off and 40, then in tens`() {
        val restrike = PianoSettings.named("restrike")!!.kind as SettingKind.Stepper
        assertEquals(40, restrike.next(0, up = true))
        assertEquals(50, restrike.next(40, up = true))
        assertEquals(0, restrike.next(40, up = false))
        assertEquals("a value off the grid steps down to the lowest on", 40, restrike.next(45, up = false))
        assertEquals(1000, restrike.next(1000, up = true))
        val freq = PianoSettings.named("freq")!!.kind as SettingKind.Stepper
        assertEquals(1526, freq.next(1520, up = true))
        assertEquals(24, freq.next(30, up = false))
    }

    @Test
    fun `sliders snap to their step and stay in range`() {
        val curve = PianoSettings.named("velcurve")!!.kind as SettingKind.Slider
        assertEquals("1.70", PianoSettings.wire(curve.snap(1.68f)))
        assertEquals("0.40", PianoSettings.wire(curve.snap(0f)))
        assertEquals("3.00", PianoSettings.wire(curve.snap(9f)))
        assertEquals("booleans travel as 0 or 1", "1", PianoSettings.wire(true))
    }

    @Test
    fun `2_1_7's rows show only while the piano lists them, Hold after only while Lighter hold is on (M87)`() {
        val rows = PianoSettings.rows(PianoSection.Steps)
        val values = mapOf(
            "fullpower" to "0", "velsteps" to "5", "velsmooth" to "0", "strikecomp" to "1", "holdpwm" to "0", "holdafter" to "80",
            "strikebypass" to "0",
        )
        val facts = mapOf("stepsproto" to "1", "stepkeys" to "82", "compproto" to "1", "strikelag" to "62", "delaykeys" to "80")
        val off = PianoState.Ready(values, facts)
        val shown = rows.filter { PianoSettings.listed(it, off) }.mapNotNull { (it as? PianoRow.Control)?.setting?.name }
        assertEquals("Lighter hold off: no Hold after", listOf("velsteps", "velsmooth", "strikecomp", "holdpwm"), shown)
        assertEquals(setOf("holdafter"), PianoSettings.unlisted(off) intersect PIANIST.toSet())
        val on = off.copy(values = values + ("holdpwm" to "1200"))
        assertTrue("Lighter hold on: Hold after under it", rows.filterNot { (it as? PianoRow.Control)?.setting?.name in HYBRID }.all { PianoSettings.listed(it, on) })
        assertTrue(PianoSettings.unlisted(on).none { it in PIANIST })
        // Their kinds, ranges and words.
        val hold = PianoSettings.named("holdpwm")!!
        assertEquals("Off", hold.display("0"))
        assertEquals("from Off straight to 200", 200, (hold.kind as SettingKind.Stepper).next(0, up = true))
        assertEquals(0, (hold.kind as SettingKind.Stepper).next(200, up = false))
        assertEquals("120 milliseconds", PianoSettings.named("holdafter")!!.spoken("120"))
        assertTrue("never a row: the bypass is the tablet's own", PianoSettings.named(StrikeTiming.BYPASS) == null)
    }

    @Test
    fun `Fine tuning's summary leaves out a section with nothing shown`() {
        val old = PianoState.Ready(mapOf("softrelease" to "1", "releasepwm" to "1100", "releasems" to "22"), emptyMap())
        val new = PianoState.Ready(mapOf("gap" to "30"), emptyMap())
        assertEquals("2.1.3 and before", "Touch · Timing · Release · Drive", PianoSettings.foldSummary(PianoFold.FineTuning, old))
        assertEquals("2.1.4: soft release's Release hidden", "Touch · Timing · Drive", PianoSettings.foldSummary(PianoFold.FineTuning, new))
        assertEquals("Layout · Motion", PianoSettings.foldSummary(PianoFold.StripSetup, new))
    }

    @Test
    fun `writing what moves the lag reads it again (M87)`() {
        for (name in listOf("strikecomp", "velsteps", "fullpower", "strikebypass")) {
            assertTrue(name, "!strikelag" in PianoSettings.alsoRead[name].orEmpty())
        }
        assertEquals("volume still reads Full power first", "fullpower", PianoSettings.alsoRead["volume"]!!.first())
    }

    @Test
    fun `2_1_8's rows and the board guard's counters show only on a piano that lists them (M89)`() {
        val steps = PianoSettings.rows(PianoSection.Steps)
        val status = PianoSettings.rows(PianoSection.Status)
        val values = mapOf("fullpower" to "1", "velsteps" to "5", "velsmooth" to "0", "strikecomp" to "0", "holdpwm" to "0", "holdafter" to "80")
        val facts = mapOf("stepsproto" to "1", "compproto" to "1", "i2cfails" to "0")
        val old = PianoState.Ready(values, facts)
        val new = PianoState.Ready(
            values + mapOf("strikewin" to "0", "topfull" to "0", "i2cguard" to "0"),
            facts + mapOf("hybridproto" to "1", "i2cfix" to "0", "strayfix" to "0", "chipfix" to "0"),
        )
        fun names(rows: List<PianoRow>, ready: PianoState.Ready) = rows.filter { PianoSettings.listed(it, ready) }.mapNotNull {
            (it as? PianoRow.Control)?.setting?.name ?: (it as? PianoRow.Reading)?.fact?.name
        }
        assertEquals("2.1.7: none of 2.1.8's", listOf("velsteps", "velsmooth", "strikecomp", "holdpwm"), names(steps, old))
        assertEquals(listOf("boards", "i2cfails", "pedalboard", "uptime"), names(status, old))
        assertTrue((HYBRID + COUNTERS).all { it in PianoSettings.unlisted(old) })
        assertEquals("2.1.8: after Lighter hold, in order", listOf("velsteps", "velsmooth", "strikecomp", "holdpwm") + HYBRID, names(steps, new))
        assertEquals("the counters after I²C errors", listOf("boards", "i2cfails") + COUNTERS + listOf("pedalboard", "uptime"), names(status, new))
        assertTrue(PianoSettings.unlisted(new).none { it in HYBRID || it in COUNTERS })
        // A piano that lists the counters without the marker shows none of them (the marker is the contract).
        assertTrue(names(status, new.copy(facts = new.facts - "hybridproto")).none { it in COUNTERS })
        // Their kinds and words: the strike window Off or 40..300 ms in tens, the two switches.
        val window = PianoSettings.named("strikewin")!!
        val kind = window.kind as SettingKind.Stepper
        assertEquals("Off", window.display("0"))
        assertEquals("from Off straight to 40", 40, kind.next(0, up = true))
        assertEquals("100 ms is reached in tens", 100, kind.next(90, up = true))
        assertEquals(0, kind.next(40, up = false))
        assertEquals(300, kind.next(300, up = true))
        assertEquals("100 milliseconds", window.spoken("100"))
        assertEquals(SettingKind.Switch, PianoSettings.named("topfull")!!.kind)
        assertEquals(SettingKind.Switch, PianoSettings.named("i2cguard")!!.kind)
        assertTrue("the guard's note says what to do", PianoSettings.named("i2cguard")!!.note!!.contains("Boards re-initialised stays at 0"))
        assertTrue("read again with the status", PianoSettings.liveFacts.containsAll(COUNTERS))
    }

    private companion object {
        /** M87, firmware 2.1.7: the four rows after the steps' count, in order. */
        val PIANIST = listOf("velsmooth", "strikecomp", "holdpwm", "holdafter")

        /** M89, firmware 2.1.8: the three rows after them, and the board guard's counters on Firmware and status. */
        val HYBRID = listOf("strikewin", "topfull", "i2cguard")
        val COUNTERS = listOf("i2cfix", "strayfix", "chipfix")
    }
}
