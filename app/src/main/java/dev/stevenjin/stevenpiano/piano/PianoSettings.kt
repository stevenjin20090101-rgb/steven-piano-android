// ============================================================================
//  Steven Piano - Android player for the self-playing acoustic piano
//  Copyright (c) 2026 Steven Jin <stevenjin20090101@gmail.com>
//  Original author & creator: Steven Jin.
//  Licensed under the MIT License (see LICENSE). This copyright and attribution
//  notice MUST be preserved in all copies or substantial portions of the work.
//  Authorship provenance (Ed25519 fingerprint): eab16a502f679465  - see PROVENANCE.md
// ============================================================================

package dev.stevenjin.stevenpiano.piano

import androidx.compose.runtime.Immutable
import dev.stevenjin.stevenpiano.ui.SettingNotes
import dev.stevenjin.stevenpiano.ui.StepsCopy
import java.util.Locale
import kotlin.math.roundToInt

/**
 * The Piano tab's four piano pages (DESIGN.md › v1.5), in the hub's order: each opens from a row of
 * the hub's THE PIANO group and shows its sections of the table below. [title] is the page's name in
 * the app and the web panel (v1.13 — M31b: Feel became Sound and touch, Lighting Lights and screen; the
 * constants keep their names, which are the web panel's keys).
 */
enum class PianoPage(val title: String) {
    Feel("Sound and touch"),
    Lighting("Lights and screen"),
    Pedal("Pedal"),
    Firmware("Firmware and status"),
}

/**
 * A page's one disclosure (v1.13 — M31b, DESIGN.md › The Piano tab): a row that folds the sections
 * behind it away until it is opened. Sound and touch folds TOUCH · TIMING · RELEASE · DRIVE under
 * "Fine tuning"; Lights and screen folds LAYOUT · MOTION under "Strip set-up". Search opens one when
 * its hit is inside.
 */
enum class PianoFold(val page: PianoPage, val title: String) {
    FineTuning(PianoPage.Feel, "Fine tuning"),
    StripSetup(PianoPage.Lighting, "Strip set-up"),
}

/**
 * The sections of the piano pages, in page order and then in the order each page shows them, each
 * under its eyebrow ([title]; null for a section that needs none: a page's only one, or Sound and
 * touch's last, which holds Save to the piano now), folded behind its page's disclosure when [fold]
 * says so. Sound and touch: PRESETS · LOUDNESS · Fine tuning (TOUCH · TIMING · RELEASE · DRIVE) · Save
 * to the piano now; Lights and screen: STRIP · Strip set-up (LAYOUT · MOTION) · THE PIANO'S SCREEN;
 * Pedal: one section; Firmware and status: FIRMWARE · STATUS (with Read status).
 */
enum class PianoSection(val page: PianoPage, val title: String?, val fold: PianoFold? = null) {
    Presets(PianoPage.Feel, "Presets"),
    Loudness(PianoPage.Feel, "Loudness"),
    /** M83 (firmware 2.1.5): the steps' status, Find the loudness steps, and how many steps; only where the piano says `!stepsproto=1`. */
    Steps(PianoPage.Feel, "Loudness steps"),
    Touch(PianoPage.Feel, "Touch", PianoFold.FineTuning),
    Timing(PianoPage.Feel, "Timing", PianoFold.FineTuning),
    Release(PianoPage.Feel, "Release", PianoFold.FineTuning),
    Drive(PianoPage.Feel, "Drive", PianoFold.FineTuning),
    Save(PianoPage.Feel, null),
    Strip(PianoPage.Lighting, "Strip"),
    Layout(PianoPage.Lighting, "Layout", PianoFold.StripSetup),
    Motion(PianoPage.Lighting, "Motion", PianoFold.StripSetup),
    PianoScreen(PianoPage.Lighting, "The piano's screen"),
    Pedal(PianoPage.Pedal, null),
    Firmware(PianoPage.Firmware, "Firmware"),
    Status(PianoPage.Firmware, "Status"),
}

/** How a setting is adjusted. Ranges are the firmware's (`firmware/docs/BLE_SETTINGS.md` › 4). */
@Immutable
sealed interface SettingKind {
    /** On or off; "1" or "0" on the wire. */
    data object Switch : SettingKind

    /**
     * Whole numbers in [min]..[max], a [step] at a time. With [lowestOn], 0 means off and the other
     * values start at [lowestOn] (restrike: off, or 40..1000 ms).
     */
    data class Stepper(val min: Int, val max: Int, val step: Int = 1, val lowestOn: Int? = null) : SettingKind {
        /** The value one step up or down from [value], kept in range and off the gap below [lowestOn]. */
        fun next(value: Int, up: Boolean): Int {
            var next = (value + if (up) step else -step).coerceIn(min, max)
            val on = lowestOn ?: return next
            if (next in 1 until on) next = if (up || value > on) on else 0
            return next
        }
    }

    /** A value in [min]..[max] snapped to [step], shown with [decimals] places. */
    data class Slider(val min: Float, val max: Float, val step: Float = 1f, val decimals: Int = 0) : SettingKind {
        /** [value] snapped to the nearest step and kept in range. */
        fun snap(value: Float): Float = (min + ((value - min) / step).roundToInt() * step).coerceIn(min, max)
    }

    /** One of [options]; the wire value is the option's index. */
    data class Choice(val options: List<String>) : SettingKind
}

/**
 * One of the piano's settings. [name] is the firmware command that sets it and its name in
 * `dump`, so a change goes back as `name value`. It sits in one [section] of one [page] of the Piano
 * tab. [unit] is shown in the control's eyebrow.
 * [readOnly] settings are shown but never sent. [zero] is how 0 reads where it means something
 * ("Off", "Never"); [asPercentOf255] shows a 0..255 value as a percentage, as the firmware's own
 * reply does; [times] shows a multiplier as "×1.00". [note] is a line of help under the control.
 */
@Immutable
data class PianoSetting(
    val name: String,
    val label: String,
    val section: PianoSection,
    val kind: SettingKind,
    val unit: String = "",
    val readOnly: Boolean = false,
    val zero: String? = null,
    val asPercentOf255: Boolean = false,
    val times: Boolean = false,
    val note: String? = null,
    /**
     * Shown only while the piano lists it in its dump: soft release's three, which firmware 2.1.4 removed (Steven: its
     * cushion was crashing the keys; every key-up is a plain cut now). A piano still on older firmware lists them, so
     * there they stay, and soft release can be turned off. M87: and 2.1.7's four ([StrikeTiming]), which only it lists;
     * M89: and 2.1.8's three ([Hybrid]).
     */
    val whenListed: Boolean = false,
) {
    /** The page the setting is on: its section's. */
    val page: PianoPage get() = section.page

    /** How [wire] (the piano's value) reads on screen: "63", "1.60", "On", "Rainbow", "Off"; "—" when unknown. */
    fun display(wire: String?): String {
        if (wire == null) return NO_VALUE
        return when (kind) {
            SettingKind.Switch -> if (wire.trim() != "0") "On" else "Off"
            is SettingKind.Choice -> wire.toIntOrNull()?.let(kind.options::getOrNull) ?: wire
            is SettingKind.Stepper -> wire.toIntOrNull()?.let { if (it == 0 && zero != null) zero else signed(it) } ?: wire
            is SettingKind.Slider -> {
                val v = wire.toFloatOrNull() ?: return wire
                when {
                    asPercentOf255 -> "${(v.roundToInt() * 100) / 255}"   // the firmware's own (v * 100) / 255
                    times -> "×" + "%.2f".format(Locale.ROOT, v)
                    v == 0f && zero != null -> zero
                    kind.decimals > 0 -> "%.${kind.decimals}f".format(Locale.ROOT, v)
                    else -> signed(v.roundToInt())
                }
            }
        }
    }

    /** The value and its unit, spoken: "63 percent", "60 milliseconds", "1.00 times", "Off"; "not known" when unknown. */
    fun spoken(wire: String?): String {
        if (wire == null) return "not known"
        val shown = display(wire)
        if (times) return shown.removePrefix("×") + " times"
        if (unit.isEmpty() || shown == zero || kind is SettingKind.Switch || kind is SettingKind.Choice) return shown
        return "$shown ${SPOKEN_UNITS[unit] ?: unit}"
    }

    private companion object {
        const val NO_VALUE = "—"
        val SPOKEN_UNITS = mapOf("%" to "percent", "ms" to "milliseconds", "s" to "seconds", "Hz" to "hertz")

        /** Negative numbers with a true minus sign, as elsewhere in the app. */
        fun signed(n: Int): String = if (n < 0) "−${-n}" else n.toString()
    }
}

/** A feel preset: the firmware command that applies it (and saves it on the piano), and its chip. */
@Immutable
data class Preset(val command: String, val label: String)

/** A read-only fact from the dump's "!" lines, shown in [section]. */
@Immutable
data class Fact(val name: String, val label: String, val section: PianoSection)

/**
 * One row of a piano page, in the order [PianoSettings.rows] gives for its section: the settings
 * from the table, the facts, and the rows that are not settings.
 */
@Immutable
sealed interface PianoRow {
    /** A setting from [PianoSettings.all], in the control its kind takes. */
    data class Control(val setting: PianoSetting) : PianoRow

    /** A fact the piano reports, read only. */
    data class Reading(val fact: Fact) : PianoRow

    /** PRESETS: the four feel presets as chips. */
    data object Presets : PianoRow

    /** TOUCH, after the floors and the ceiling: one key struck at its floor or at the ceiling. */
    data object StrikeTest : PianoRow

    /** LAYOUT, after the strip's geometry: one key's LED lit, to line the strip up. */
    data object TestLed : PianoRow

    /** TOUCH, under the two key-force lines (v1.13: moved from STATUS): where key force is set. */
    data object KeyForceNote : PianoRow

    /** STATUS's last row: Read status, and the piano's report under it. */
    data object ReadStatus : PianoRow

    /** Sound and touch's last row: Save to the piano now (was ACTIONS' Save now). */
    data object SaveNow : PianoRow

    /**
     * LOUDNESS STEPS (M83, on a piano that says `!stepsproto=1`): the steps' status ("5 steps · 82 of 84 keys calibrated",
     * or "Not calibrated yet") and **Find the loudness steps**.
     */
    data object Steps : PianoRow

    /**
     * STRIP (M80, on a piano that says `!ledcolorproto=1`): where the strip's colour comes from, Album art, Custom or
     * Palette ([LedColourSource], the tablet's own choice), and with Album art what the loaded piece's cover gives.
     */
    data object ColourSource : PianoRow

    /** STRIP (M80): the custom colour, `ledcolor`: named swatches, and any colour by hue and saturation. */
    data object CustomColour : PianoRow

    /** STRIP (M80), in Reactive on the Solid palette: a dim glow of the colour along the strip, `ledambient`. */
    data object BackgroundGlow : PianoRow

    /**
     * STRIP (M81, in Reactive on a piano that says `!ledrestproto=1`): what the strip shows between pieces, Solid colour or
     * Notes only ([LedRestChoice], the tablet's own choice; `ledrest` follows it).
     */
    data object BetweenPieces : PianoRow

    /** MOTION (M80): how long the strip takes to fade to a new colour, `ledfade`. */
    data object ColourChange : PianoRow
}

/** What the Piano tab may ask the piano to do besides settings. [takesKey]: followed by a MIDI key. */
enum class PianoAction(val command: String, val takesKey: Boolean = false) {
    AllKeysOff("off"),
    Save("save"),
    LedTest("ledtest", takesKey = true),
    TestMin("testmin", takesKey = true),
    TestMax("testmax", takesKey = true),
    Status("status"),
}

/**
 * The static table of the piano's settings the app shows, in page and section order (BUILD_SPEC.md
 * › v1.5 — M15 › The table). Every name is a firmware command; the unit test checks each against
 * BLE_SETTINGS.md's `dump` list. Not shown: `keyviz` (the piano's own screen) and everything
 * refused over Bluetooth.
 */
object PianoSettings {
    private val LOUDNESS = PianoSection.Loudness
    private val TOUCH = PianoSection.Touch
    private val TIMING = PianoSection.Timing
    private val RELEASE = PianoSection.Release
    private val DRIVE = PianoSection.Drive
    private val STRIP = PianoSection.Strip
    private val LAYOUT = PianoSection.Layout
    private val MOTION = PianoSection.Motion
    private val SCREEN = PianoSection.PianoScreen
    private val PEDAL = PianoSection.Pedal
    private val STATUS = PianoSection.Status

    val all: List<PianoSetting> = listOf(
        // SOUND AND TOUCH (PRESETS, the chips, comes first and holds no setting)
        PianoSetting("fullpower", "Full power", LOUDNESS, SettingKind.Switch),
        PianoSetting("volume", "Piano volume", LOUDNESS, SettingKind.Slider(0f, 100f), unit = "%"),
        // M83, firmware 2.1.5: Smooth (0) or 2..8 fixed steps; its section shows only on a piano with the steps.
        PianoSetting(LoudnessSteps.STEPS, "Steps", PianoSection.Steps, SettingKind.Stepper(0, LoudnessSteps.MOST, lowestOn = LoudnessSteps.LEAST), zero = "Smooth"),
        // M87, firmware 2.1.7 (StrikeTiming): each only while the piano lists it; Hold after only while Lighter hold is on.
        PianoSetting(StrikeTiming.SMOOTH, "Smooth between steps", PianoSection.Steps, SettingKind.Switch, whenListed = true),
        PianoSetting(StrikeTiming.COMP, "Notes on time", PianoSection.Steps, SettingKind.Switch, whenListed = true),
        PianoSetting(
            StrikeTiming.HOLD_PWM, "Lighter hold", PianoSection.Steps,
            SettingKind.Stepper(0, StrikeTiming.HOLD_PWM_MOST, step = 100, lowestOn = StrikeTiming.HOLD_PWM_LEAST), zero = "Off", whenListed = true,
        ),
        PianoSetting(
            StrikeTiming.HOLD_AFTER, "Hold after", PianoSection.Steps,
            SettingKind.Stepper(StrikeTiming.HOLD_AFTER_LEAST, StrikeTiming.HOLD_AFTER_MOST, step = 10), unit = "ms", whenListed = true,
        ),
        // M89, firmware 2.1.8 (Hybrid): each only while the piano lists it, every one off until switched on.
        PianoSetting(
            Hybrid.STRIKE_WIN, "Full force after the strike", PianoSection.Steps,
            SettingKind.Stepper(0, Hybrid.STRIKE_WIN_MOST, step = 10, lowestOn = Hybrid.STRIKE_WIN_LEAST), unit = "ms", zero = "Off", whenListed = true,
        ),
        PianoSetting(Hybrid.TOP_FULL, "Loudest step at full power", PianoSection.Steps, SettingKind.Switch, whenListed = true),
        PianoSetting(Hybrid.GUARD, "Board guard", PianoSection.Steps, SettingKind.Switch, note = StepsCopy.BOARD_GUARD, whenListed = true),
        PianoSetting("velcurve", "Velocity curve", TOUCH, SettingKind.Slider(0.4f, 3.0f, step = 0.05f, decimals = 2)),
        PianoSetting("velmult", "Velocity multiplier", TOUCH, SettingKind.Slider(0.1f, 5.0f, step = 0.1f, decimals = 2)),
        PianoSetting("min", "White-key floor", TOUCH, SettingKind.Slider(0f, 4095f)),
        PianoSetting("minblack", "Black-key floor (0 = same as white)", TOUCH, SettingKind.Slider(0f, 4095f)),
        PianoSetting("max", "Ceiling", TOUCH, SettingKind.Slider(0f, 4095f)),
        // Per-key force is set at the piano's USB console only: read here, beside the touch it shapes (v1.13: from STATUS)
        PianoSetting("keyforce_white", "White-key force", TOUCH, SettingKind.Slider(0f, 4f, step = 0.01f, decimals = 2), readOnly = true, times = true),
        PianoSetting("keyforce_black", "Black-key force", TOUCH, SettingKind.Slider(0f, 4f, step = 0.01f, decimals = 2), readOnly = true, times = true),
        PianoSetting("humanvel", "Velocity scatter", TIMING, SettingKind.Stepper(0, 30)),
        PianoSetting("humantime", "Timing scatter", TIMING, SettingKind.Stepper(0, 40), unit = "ms"),
        PianoSetting("burstgap", "Burst window", TIMING, SettingKind.Stepper(0, 600, step = 10), unit = "ms"),
        PianoSetting("burstboost", "Burst boost", TIMING, SettingKind.Slider(0f, 100f), unit = "%"),
        PianoSetting("minstrike", "Shortest strike", TIMING, SettingKind.Stepper(0, 500, step = 5), unit = "ms"),
        PianoSetting("isostrike", "Lone-note strike", TIMING, SettingKind.Stepper(0, 500, step = 5), unit = "ms"),
        PianoSetting("isogap", "Silence before a lone note", TIMING, SettingKind.Stepper(0, 2000, step = 10), unit = "ms"),
        PianoSetting("gap", "Repeat gap", TIMING, SettingKind.Stepper(0, 300), unit = "ms"),
        PianoSetting("hold", "Longest hold", TIMING, SettingKind.Stepper(50, 4000, step = 50), unit = "ms"),
        PianoSetting("restrike", "Re-strike held notes", TIMING, SettingKind.Stepper(0, 1000, step = 10, lowestOn = 40), unit = "ms", zero = "Off"),
        PianoSetting("softrelease", "Soft release", RELEASE, SettingKind.Switch, whenListed = true),
        PianoSetting("releasepwm", "Release cushion", RELEASE, SettingKind.Slider(0f, 4095f), whenListed = true),
        PianoSetting("releasems", "Release time", RELEASE, SettingKind.Stepper(0, 200), unit = "ms", whenListed = true),
        PianoSetting("freq", "Drive frequency", DRIVE, SettingKind.Stepper(24, 1526, step = 10), unit = "Hz"),
        // LIGHTS AND SCREEN
        PianoSetting("leds", "Strip", STRIP, SettingKind.Switch),
        PianoSetting("ledmode", "Mode", STRIP, SettingKind.Choice(listOf("Off", "Static", "Rainbow", "Reactive"))),
        PianoSetting("ledbright", "Brightness", STRIP, SettingKind.Slider(0f, 255f), unit = "%", asPercentOf255 = true),
        PianoSetting(
            "reactcolor", "Reactive palette", STRIP,
            SettingKind.Choice(listOf("Rainbow", "Solid", "Velocity", "Fire", "Ocean", "Forest", "Lava", "Party")),
        ),
        PianoSetting(
            "ledcount", "Strip length", LAYOUT, SettingKind.Stepper(1, 300), unit = "LEDs",
            note = "A new length maps notes at once; the strip itself follows after the piano restarts.",
        ),
        PianoSetting("ledoffset", "Offset", LAYOUT, SettingKind.Stepper(-300, 300), unit = "LEDs"),
        PianoSetting("ledscale", "Scale", LAYOUT, SettingKind.Stepper(10, 400), unit = "%"),
        PianoSetting("ledtail", "Unlit at the end", LAYOUT, SettingKind.Stepper(0, 255), unit = "LEDs"),
        PianoSetting("ledreverse", "Strip runs high to low", LAYOUT, SettingKind.Switch),
        PianoSetting("ledglow", "Glow", LAYOUT, SettingKind.Stepper(0, 10), unit = "LEDs each side"),
        PianoSetting("velbright", "Brightness follows velocity", MOTION, SettingKind.Switch),
        PianoSetting("decay", "Fade speed", MOTION, SettingKind.Stepper(1, 40)),
        PianoSetting("rainspeed", "Rainbow speed", MOTION, SettingKind.Stepper(1, 40)),
        PianoSetting("dimsecs", "Piano screen dims after", SCREEN, SettingKind.Stepper(0, 3600, step = 30), unit = "s", zero = "Never"),
        PianoSetting("dimfloor", "Dimmed screen brightness", SCREEN, SettingKind.Slider(0f, 255f)),
        // PEDAL (pedaltest is refused over Bluetooth, so not here)
        PianoSetting("pedalon", "Sustain pedal", PEDAL, SettingKind.Switch),
        PianoSetting("pedalhalf", "Half-pedalling", PEDAL, SettingKind.Switch),
        PianoSetting("pedalup", "Up position", PEDAL, SettingKind.Stepper(80, 600)),
        PianoSetting("pedaldown", "Down position", PEDAL, SettingKind.Stepper(80, 600)),
    ).map { it.copy(note = it.note ?: SettingNotes.piano[it.name]) }   // the notes the designer reviews in one place (v1.13)

    private val byName: Map<String, PianoSetting> = all.associateBy { it.name }

    fun named(name: String): PianoSetting? = byName[name]

    fun inSection(section: PianoSection): List<PianoSetting> = all.filter { it.section == section }

    /** [page]'s sections, in the order the page shows them (folded ones included, in their place). */
    fun sections(page: PianoPage): List<PianoSection> = PianoSection.entries.filter { it.page == page }

    /** [fold]'s sections, in order. */
    fun folded(fold: PianoFold): List<PianoSection> = PianoSection.entries.filter { it.fold == fold }

    /**
     * What [fold]'s disclosure row says it holds, for [ready] (null: not read yet): its sections' eyebrows, those with at
     * least one row shown ([listed]), "Touch · Timing · Drive" where 2.1.4 and later hide soft release's Release.
     */
    fun foldSummary(fold: PianoFold, ready: PianoState.Ready?): String =
        folded(fold).filter { section -> rows(section).any { listed(it, ready) } }.mapNotNull { it.title }.joinToString(" · ")

    /** What [section] shows, in order: its facts, its settings, and the rows that are not settings where they belong. */
    fun rows(section: PianoSection): List<PianoRow> = rowsBySection.getValue(section)

    /**
     * Whether [row] shows for [ready] (null: not read yet): every row but a [PianoSetting.whenListed] one the piano's dump
     * doesn't list (firmware 2.1.4 removed soft release's three), and (M89) the board guard's counters only on a piano that
     * says `!hybridproto=1`.
     */
    fun listed(row: PianoRow, ready: PianoState.Ready?): Boolean {
        if (row == PianoRow.Steps) return LoudnessSteps.supported(ready?.facts)   // M83: only where the piano has the steps
        if (row is PianoRow.Reading && row.fact.name in Hybrid.COUNTERS) return Hybrid.supported(ready?.facts)
        val setting = (row as? PianoRow.Control)?.setting ?: return true
        if (setting.section == PianoSection.Steps && !LoudnessSteps.supported(ready?.facts)) return false
        if (setting.whenListed && ready?.values?.containsKey(setting.name) != true) return false
        return StrikeTiming.shows(setting.name, ready?.values)   // M87: Hold after only while Lighter hold is on
    }

    /**
     * The settings [state] doesn't show ([listed]: the [PianoSetting.whenListed] ones it doesn't list, M87's Hold after
     * while Lighter hold is off) and (M83) the loudness steps' rows on a piano without `!stepsproto=1`; (M89) the facts it
     * doesn't show, the board guard's counters before 2.1.8: hidden from the pages and from search, by their anchors.
     */
    fun unlisted(state: PianoState?): Set<String> {
        val ready = state as? PianoState.Ready
        val gone = all.filterNot { listed(PianoRow.Control(it), ready) }.map { it.name }.toSet() +
            facts.filterNot { listed(PianoRow.Reading(it), ready) }.map { it.name }
        return if (LoudnessSteps.supported(ready?.facts)) gone else gone + STEPS_ANCHOR
    }

    /** Where search lands for Find the loudness steps (M83). */
    const val STEPS_ANCHOR = "find-steps"

    /** The four feel presets, as the chip row of Feel's PRESETS. Each saves itself on the piano. */
    val presets: List<Preset> = listOf(
        Preset("soft", "Soft"),
        Preset("cinematic", "Cinematic"),
        Preset("expressive", "Expressive"),
        Preset("snappy", "Snappy"),
    )

    /**
     * The read-only facts, in the order shown: the piano's repeat period under TIMING (v1.16 — M44: what the player's
     * re-strike time takes on Auto), the version under FIRMWARE, the rest under STATUS.
     */
    val facts: List<Fact> = listOf(
        Fact("repeatms", "Repeat period", TIMING),
        Fact("fw", "Piano firmware", PianoSection.Firmware),
        Fact("boards", "Power boards", STATUS),
        Fact("i2cfails", "I²C errors", STATUS),
        // M89, firmware 2.1.8: the board guard's counters, since the piano started; only on a piano that says !hybridproto=1.
        Fact(Hybrid.WRITES_FIXED, "Writes corrected", STATUS),
        Fact(Hybrid.STRAYS_FIXED, "Stray outputs switched off", STATUS),
        Fact(Hybrid.BOARDS_FIXED, "Boards re-initialised", STATUS),
        Fact("pedalboard", "Pedal board", STATUS),
        Fact("uptime", "Uptime", STATUS),
    )

    private val rowsBySection: Map<PianoSection, List<PianoRow>> = PianoSection.entries.associateWith { section ->
        buildList {
            if (section == PianoSection.Presets) add(PianoRow.Presets)
            if (section == PianoSection.Steps) add(PianoRow.Steps)   // M83: the status and Find, above the steps' count
            facts.filter { it.section == section }.forEach { add(PianoRow.Reading(it)) }
            for (setting in inSection(section)) {
                // M80: the colour's own rows come before the palette, which only Palette shows.
                if (setting.name == LedColour.PALETTE) {
                    add(PianoRow.ColourSource)
                    add(PianoRow.CustomColour)
                }
                add(PianoRow.Control(setting))
            }
            when (section) {
                PianoSection.Strip -> {
                    add(PianoRow.BetweenPieces)   // M81
                    add(PianoRow.BackgroundGlow)
                }
                PianoSection.Motion -> add(PianoRow.ColourChange)
                PianoSection.Touch -> {
                    add(PianoRow.KeyForceNote)
                    add(PianoRow.StrikeTest)
                }
                PianoSection.Layout -> add(PianoRow.TestLed)
                PianoSection.Status -> add(PianoRow.ReadStatus)
                PianoSection.Save -> add(PianoRow.SaveNow)
                else -> Unit
            }
        }
    }

    /**
     * Facts that change while the piano runs: read again with the status (each only when the piano listed it in its dump),
     * and (M89) the board guard's counters.
     */
    val liveFacts: List<String> = listOf("boards", "i2cfails", "pedalboard", "uptime", BoardAddress.STRAYS) + Hybrid.COUNTERS

    /**
     * The facts the web panel's System page reads (v1.18 — M46; `firmware/docs/BLE_DIAG.md`), in the order its `diag`
     * lists them: read again with [liveFacts] when it asks ([PianoSettingsRepository.refreshFacts]), each only when the
     * piano listed it in its dump. 2.0.0 lists seven (`i2cfails`, `uptime`, `repeatms`, `ota`, `fw`, `boards`,
     * `pedalboard`); the rest are asked of later firmware (M89: 2.1.8's board guard counters, last).
     */
    val diagFacts: List<String> = listOf(
        "temp", "heap", "heapmin", "heapblock", "tasks", "stack", "looprate", "loopms", "rssi", "active", "trips", "crashes",
        "i2cfails", "uptime", "repeatms", "reset", "ota", "fw", "boards", "pedalboard",
    ) + Hybrid.COUNTERS

    /**
     * Writing one of these changes others on the piano, so those are read back too: volume below 100 turns full power
     * off; the shortest strike and the repeat gap make the repeat period (`!repeatms`, read back when the piano reports it).
     * M87 (2.1.7): Notes on time is in force only with Full power off and the steps on, and the bypass suspends it, so
     * each of those reads the lag in force again (`!strikelag`, when the piano reports it). Not volume: below 100 % it is
     * refused while Full power is kept on (1.22), so it never turns Full power off from here.
     */
    val alsoRead: Map<String, List<String>> = mapOf(
        "volume" to listOf("fullpower"),
        "gap" to listOf("!repeatms"),
        "minstrike" to listOf("!repeatms"),
        "fullpower" to listOf(STRIKE_LAG),
        LoudnessSteps.STEPS to listOf(STRIKE_LAG),
        StrikeTiming.COMP to listOf(STRIKE_LAG),
        StrikeTiming.BYPASS to listOf(STRIKE_LAG),
    )

    private const val STRIKE_LAG = "!" + StrikeTiming.LAG

    /** The keys the test actions take (the piano's 84), and where they start. */
    val testKeys: IntRange = 24..107
    const val TEST_KEY_DEFAULT = 60

    /** What the protocol fact must say for the app to use the console (BLE_SETTINGS.md › 9). */
    const val PROTOCOL = "1"

    /** How values travel: booleans as 0 or 1, decimals with two places. */
    fun wire(on: Boolean): String = if (on) "1" else "0"

    fun wire(value: Float): String = "%.2f".format(Locale.ROOT, value)

    fun wire(value: Int): String = value.toString()

    /** "0:02" for 123 s: the piano's uptime as hours and minutes. */
    fun uptime(seconds: Long): String = "%d:%02d".format(Locale.ROOT, seconds / 3600, seconds / 60 % 60)
}
