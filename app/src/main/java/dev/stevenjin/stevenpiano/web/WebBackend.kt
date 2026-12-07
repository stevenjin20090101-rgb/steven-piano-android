// ============================================================================
//  Steven Piano - Android player for the self-playing acoustic piano
//  Copyright (c) 2026 Steven Jin <stevenjin20090101@gmail.com>
//  Original author & creator: Steven Jin.
//  Licensed under the MIT License (see LICENSE). This copyright and attribution
//  notice MUST be preserved in all copies or substantial portions of the work.
//  Authorship provenance (Ed25519 fingerprint): eab16a502f679465  - see PROVENANCE.md
// ============================================================================

package dev.stevenjin.stevenpiano.web

import dev.stevenjin.stevenpiano.studio.ComposeOrder
import dev.stevenjin.stevenpiano.studio.SeedChoice
import dev.stevenjin.stevenpiano.data.LibraryScope
import dev.stevenjin.stevenpiano.data.imports.ImportProgress
import dev.stevenjin.stevenpiano.instruments.InstrumentKind
import dev.stevenjin.stevenpiano.instruments.KeyboardState
import dev.stevenjin.stevenpiano.piano.LockPhase
import dev.stevenjin.stevenpiano.piano.PianoAction
import dev.stevenjin.stevenpiano.piano.PianoLock
import dev.stevenjin.stevenpiano.player.DynamicRange
import dev.stevenjin.stevenpiano.player.ExpressionLevel
import dev.stevenjin.stevenpiano.player.PlaybackStatus
import dev.stevenjin.stevenpiano.player.QueueSnapshot
import dev.stevenjin.stevenpiano.player.RepeatMode
import dev.stevenjin.stevenpiano.power.RailFact
import dev.stevenjin.stevenpiano.safety.Mark
import dev.stevenjin.stevenpiano.safety.SafetyLock
import dev.stevenjin.stevenpiano.safety.SafetyOutcome
import dev.stevenjin.stevenpiano.safety.SafetyState
import dev.stevenjin.stevenpiano.settings.NoteDisplay
import dev.stevenjin.stevenpiano.ui.InstrumentCopy
import dev.stevenjin.stevenpiano.ui.LockCopy
import dev.stevenjin.stevenpiano.ui.SafetyCopy
import java.io.File
import java.util.Locale

/**
 * Everything the web panel reads and does, and nothing else (DESIGN.md › v1.5.1 — M18): the
 * player's state and commands, the library's lists and art, the channels, the piano's settings,
 * the app's playback preferences, the guests' catalogue and queue, the PIN's hash, imports,
 * (v1.7 — M23) Studio, and (v1.20 — M54) the quiet times; the schedules' timed plays (v1.6.2 — M19)
 * were removed in 1.20.
 * The server ([WebServer]) sees the app only through this; the app's own ([AppWebBackend]) runs
 * every player command on the main thread, where `Player` lives, and the tests' fake records what
 * it is asked. Every call is made from one of the server's request threads.
 */
interface WebBackend {
    /** What `/api/state` and the socket's state messages carry, but for the guests' requests (the server adds them). */
    suspend fun state(): WebState

    /**
     * Pieces in the library: those whose title or composer contains [query] when it is not blank, else the [category];
     * [limit] from [offset]; within the genre's [scope] (v1.14 — M37: the panel's switch; All is every piece).
     */
    suspend fun library(query: String?, category: LibraryCategory, offset: Int, limit: Int, scope: LibraryScope = LibraryScope.All): WebPage

    /** The playlists in the app's order; under a genre's [scope], those that show under it (most of their pieces of it, a tie both, Recordings and Made in Studio always). */
    suspend fun playlists(scope: LibraryScope = LibraryScope.All): List<WebPlaylist>

    /** Playlist [id] and its pieces in its order; null when there is none. */
    suspend fun playlist(id: Long): WebPlaylistDetail?

    /** The composers or artists; under a genre's [scope], those with a piece of it, counted within it. */
    suspend fun composers(scope: LibraryScope = LibraryScope.All): List<WebComposer>

    /** Composer [key] and their pieces (within [scope]); null when the library has none by them there. */
    suspend fun composer(key: String, scope: LibraryScope = LibraryScope.All): WebComposerDetail?

    /** Composer [key]'s portrait at [size]; null when there is none. */
    suspend fun composerArt(key: String, size: WebArtSize): WebImage?

    /**
     * Piece [id]'s art at [size] (v1.17 — M45): [WebArtKind.COVER] its own cover alone, [WebArtKind.ROLL] its own roll card
     * alone (a mask the page tints, at its one size). Null when there is none.
     */
    suspend fun pieceArt(id: Long, kind: WebArtKind, size: WebArtSize): WebImage?

    /** Plays piece [pieceId], then [queue] around it (just the piece when null). False when the library has no such piece. */
    suspend fun play(pieceId: Long, queue: List<Long>?): Boolean

    /** Plays [ids] from the top, in their order; the ones the library does not hold are left out. False when none is left. */
    suspend fun playAll(ids: List<Long>): Boolean

    /** Plays playlist [id] from the top, in its order. False when it does not exist or is empty. */
    suspend fun playPlaylist(id: Long): Boolean

    suspend fun transport(action: Transport)

    /** Seeks to [ms] from the piece's start (held within the piece). */
    suspend fun seek(ms: Long)

    /** The live tempo, already checked to be in range. */
    suspend fun setTempo(pct: Int)

    suspend fun setRepeat(mode: RepeatMode)

    /** Changes Up next. False when the queue has no such entry (a stale page). */
    suspend fun queue(command: QueueCommand): Boolean

    suspend fun channels(): List<WebChannel>

    suspend fun playChannel(key: String): ChannelStart

    /** Stops the channel playing (and the player with it); nothing when none plays. */
    suspend fun stopChannel()

    /** Channel [key]'s volume, 0-100 %, saved and heard at once if it plays. False for an unknown channel. */
    suspend fun setChannelVolume(key: String, pct: Int): Boolean

    /** The piano's settings as it last reported them, and its status report. */
    suspend fun piano(): WebPiano

    /** Setting [name] to [wire] (its wire form), both already checked against the table and its range. */
    suspend fun setPiano(name: String, wire: String)

    /** A feel preset, already checked to be one of the table's. */
    suspend fun pianoPreset(command: String)

    /** All keys off, Save now or Read status. */
    suspend fun pianoAction(action: PianoAction)

    /** The app's preferences the panel may change, each checked or clamped as the app's own setters do. */
    suspend fun applySettings(change: SettingsChange)

    /** Where uploads wait while they are read (`cacheDir/web`), and nothing else. */
    val uploadDir: File

    /** Starts importing one MIDI file sent by the panel; returns at once (the progress is in [state]). */
    suspend fun importMidi(name: String, bytes: ByteArray)

    /** Starts importing a zip the panel sent, saved as [file] (deleted once read); returns at once. */
    suspend fun importZip(name: String, file: File)

    /**
     * What guests may ask for: the built-in lists' pieces (Popular, Recognisable, Epic on piano), each piece once, as
     * Classical lists; and (v1.14 — M37) the list Modern, every Modern piece by title up to [WebLimits.GUEST_MODERN],
     * kept until the library changes. Titles and composers only: no art is looked up for it.
     */
    suspend fun catalogue(): List<CatalogueList>

    /** Piece [pieceId] as guests are offered it (in a built-in list, or the Modern list); null when it is not on offer. */
    suspend fun offered(pieceId: Long): WebPiece?

    /** Whether guests may ask, and whether their requests wait for approval. */
    suspend fun guestSettings(): GuestSettings

    /** Adds piece [pieceId] at the end of Up next for a guest; returns the queue entries added (their uids). */
    suspend fun queueRequested(pieceId: Long): List<Long>

    /** The panel's PIN as it is kept (salted and hashed); null while none is set. */
    suspend fun pinHash(): PinHash?

    /** Studio (v1.7 — M23): whether it runs here, its models and its jobs (the state carries them too). */
    suspend fun studio(): WebStudio

    /**
     * Transcribes the recording the panel sent, saved as [file] in [uploadDir] (deleted once read, or at
     * once when Studio can't take it); [name] is its file name. Returns at once: the job is in [state].
     */
    suspend fun transcribeUpload(name: String, file: File): StudioUpload

    /** Stops Studio's job [id]; false when there is none left to stop. */
    suspend fun cancelStudioJob(id: Long): Boolean

    /**
     * Composing (v1.7 — M24): the seed piece [pieceId] (the default one, the piece played last, when null)
     * with its key and tempo, for the panel's form; null when there is no such piece.
     */
    suspend fun composeSeed(pieceId: Long?): SeedChoice?

    /** Composes a piece from [order] (its seed a piece of the library): queued, refused when Studio can't run here, or no such piece. */
    suspend fun compose(order: ComposeOrder): StudioCompose

    /**
     * The panel's views (v1.13 — M32, [NowViews]): the notes of the piece playing as revision [rev] shows them (the
     * current one when null), in [dev.stevenjin.stevenpiano.score.ScoreDisplayList]'s notes format.
     */
    suspend fun nowNotes(rev: Int?): NowAnswer

    /** The score's index for a browser panel [width] × [height] CSS px, of revision [rev]: laid out within the bounds [NowViews] keeps. */
    suspend fun nowScore(rev: Int?, width: Int, height: Int): NowAnswer

    /** Page [page] of the score's layout [layoutId], once laid out; never starts a layout. */
    suspend fun nowScorePage(layoutId: Int, page: Int): NowAnswer

    /**
     * The System page (v1.18 — M46): the tablet and the app now, the piano's facts, what the app is doing, the panel's and
     * the relay's counts, the album covers' counts.
     */
    suspend fun system(): WebSystem

    /** The System page's day: a sample a minute, oldest first ([dev.stevenjin.stevenpiano.diag.SystemHistory]). */
    suspend fun systemHistory(): List<dev.stevenjin.stevenpiano.diag.SystemSample>

    /** Asks the piano for its live facts now, at most once in 10 s whichever panel asks ([RefreshFloor]); true when it asked. */
    suspend fun refreshPiano(): Boolean

    /** One of the System page's tools: look again for covers, or drop the piano's link and connect again (busy during a firmware update). */
    suspend fun systemTool(tool: SystemTool): SystemToolResult

    /** Share diagnostics' zip, as bytes; null when it couldn't be made. */
    suspend fun diagnostics(): ByteArray?

    /**
     * The Settings page's Playback and Panel (v1.18 — M47b): the app's own playback settings and Album colours behind the
     * player, with what the connected piano says of them (its Full power, its repeat period).
     */
    suspend fun settings(): WebSettings

    /**
     * The cover picker (v1.18 — M48, `data.art.CoverPicker`): Apple's catalogue searched by hand for [text] (as typed;
     * the picker trims it and holds it to 2–80 characters), one search in 4 s whichever panel asks.
     */
    suspend fun coverSearch(text: String): dev.stevenjin.stevenpiano.data.art.CoverSearch

    /** Piece [pieceId]'s cover becomes result [index] of search [searchId], chosen by hand. */
    suspend fun coverChoose(pieceId: Long, searchId: String, index: Int): dev.stevenjin.stevenpiano.data.art.CoverChange

    /** Piece [pieceId]'s own cover goes, and no lookup brings one back. */
    suspend fun coverRemove(pieceId: Long): dev.stevenjin.stevenpiano.data.art.CoverChange

    // ---- Quiet times (v1.20 — M54) -----------------------------------------------------------------------------------

    /** The quiet now: the state's, and what weighs every route that would play. */
    suspend fun quietNow(): dev.stevenjin.stevenpiano.quiet.QuietNow

    // ---- The safety check (v1.26 — M61) -------------------------------------------------------------------------------

    /**
     * Why Play is refused now (409 `safety` on every route that would start a piece): Play locked by the safety check
     * ("Safety check failed: 6 of 7 power boards answered"), or a check due while the app is not in front on the tablet; null when Play may go.
     */
    suspend fun safetyRefusal(): String?

    /**
     * v1.39 — M76: why a start from afar is refused now (409 `off-hours`): outside the On hours with the piano resting on
     * its plug ("The piano is off until 7:00"; only a person at the tablet wakes it then); null when it may go.
     */
    suspend fun offHoursRefusal(): String? = null

    /** M90: the camera and the people it knows, for the People page and Settings › Camera; null where there is none. */
    fun faces(): FacesPanel? = null

    /** v1.39 — M76: the System page's Turn the piano on ([on]) or off; the refusal's words when refused (on, outside the On hours). */
    suspend fun setPianoOn(on: Boolean): String? = null

    /** Piano › Quiet times as the panel shows it: the sections, and the quiet now. */
    suspend fun quiet(): WebQuiet

    /** Every section, already checked ([dev.stevenjin.stevenpiano.quiet.QuietTimes.validate]): they replace the ones kept. */
    suspend fun saveQuiet(sections: List<dev.stevenjin.stevenpiano.quiet.QuietSection>)

    /** Play anyway: true when a block is on (the quiet lifts until it ends), false when none is. */
    suspend fun overrideQuiet(): Boolean

    // ---- Listening and the key test (v1.23 — M55) -------------------------------------------------------------------

    /**
     * The panel's Listen, for the session [token]: the room through the tablet's microphone, live, to that session's
     * sockets alone, for five minutes at most; refused with its reason (listening off on the tablet, the app not in the
     * foreground, another session listening, the microphone unable to start).
     */
    suspend fun listenStart(token: String): dev.stevenjin.stevenpiano.audio.ListenAnswer =
        dev.stevenjin.stevenpiano.audio.ListenAnswer.Refused(dev.stevenjin.stevenpiano.audio.ListenAnswer.OFF, dev.stevenjin.stevenpiano.ui.ListenCopy.OFF)

    /** The panel's Stop: live listening ends (a key test hears on). */
    suspend fun listenStop() = Unit

    /** Test every key, asked by the session [token], which hears it live; refused with its reason. */
    suspend fun keyTestStart(token: String): dev.stevenjin.stevenpiano.audio.ListenAnswer =
        dev.stevenjin.stevenpiano.audio.ListenAnswer.Refused(dev.stevenjin.stevenpiano.audio.ListenAnswer.OFF, dev.stevenjin.stevenpiano.ui.ListenCopy.OFF)

    /** The key test's Stop: it ends at once with the player's stop sequence. */
    suspend fun keyTestStop() = Unit
}

/** A model on the panel's Studio page: its size, whether it is installed, its line ("Installed · 125 MB · CC BY 4.0", or its download's), its download's progress. */
data class WebModel(val name: String, val title: String, val sizeBytes: Long, val installed: Boolean, val line: String, val progress: Float? = null)

/**
 * One of Studio's jobs as the tablet's page lists it: "download", "transcribe" or "compose", "queued"… "cancelled", its
 * line, its progress, the piece it made; since v1.12 (M30) its [step] and [steps], the tokens written, the music
 * written of what was asked ([musicMs], [targetMs]), the time left ([etaMs]), the notes written and its [turn] in
 * Studio's history. The notes themselves never travel in the state.
 */
data class WebStudioJob(
    val id: Long,
    val kind: String,
    val name: String,
    val state: String,
    val line: String,
    val progress: Float?,
    val title: String?,
    val step: String = "waiting",
    val steps: List<String> = emptyList(),
    val tokens: Int = 0,
    val musicMs: Long = 0,
    val targetMs: Long = 0,
    val etaMs: Long? = null,
    val notes: Int = 0,
    val turn: Long? = null,
)

/** Studio on the panel: [available] (else [reason]), the models, the jobs newest first. */
data class WebStudio(val available: Boolean = false, val reason: String? = null, val models: List<WebModel> = emptyList(), val jobs: List<WebStudioJob> = emptyList())

/** How a composition the panel asked for went: queued as job [jobId], refused for [reason] (Studio can't run here), or its piece isn't in the library. */
sealed interface StudioCompose {
    data class Queued(val jobId: Long) : StudioCompose

    data class Refused(val reason: String) : StudioCompose

    data object NoSuchPiece : StudioCompose
}

/** How a recording the panel sent went: queued as job [jobId], or refused for [reason] (Studio can't run here). */
sealed interface StudioUpload {
    data class Queued(val jobId: Long) : StudioUpload

    data class Refused(val reason: String) : StudioUpload
}

/** The Library's lists besides search: all pieces by title, the favourites, the last hundred played or added. */
enum class LibraryCategory(val key: String) {
    ALL("all"),
    FAVORITES("favorites"),
    RECENT("recent"),
    ;

    companion object {
        fun of(key: String?): LibraryCategory? = entries.firstOrNull { it.key == key }
    }
}

/**
 * A piece as the panel shows it: [composer] in full (Now playing's eyebrow), [composerShort] as rows
 * show it ("Chopin · 4:31"). [portrait]: its composer has a portrait (the panel shows it), else its
 * art is its own roll card, which the panel tints as the app does. [artVersion] (v1.17 — M45): when
 * the picture it shows was kept, its cover's or else its composer's portrait's; the panel's addresses
 * carry it, so a picture is cached for good and asked for afresh when it changes.
 */
data class WebPiece(
    val id: Long,
    val title: String,
    val composer: String,
    val composerKey: String,
    val durationMs: Long,
    val composerShort: String = composer,
    val favorite: Boolean = false,
    val portrait: Boolean = false,
    /** Its own cover (v1.12 — M30: a Studio piece's). */
    val cover: Boolean = false,
    val artVersion: Long = 0,
    /** "classical" or "modern" (v1.14 — M37, `Genres.name`); null for a piece made on the tablet, or one not read from the library. */
    val genre: String? = null,
)

/** One page of a list: [total] pieces in all, these from [offset]. */
data class WebPage(val total: Int, val offset: Int, val pieces: List<WebPiece>)

data class WebPlaylist(val id: Long, val name: String, val pieceCount: Int, val durationMs: Long, val builtIn: Boolean)

data class WebPlaylistDetail(val playlist: WebPlaylist, val pieces: List<WebPiece>)

/** A composer or artist; [artVersion] (v1.17 — M45): when their portrait was kept, 0 with none. */
data class WebComposer(val key: String, val name: String, val pieceCount: Int, val portrait: Boolean, val artVersion: Long = 0)

data class WebComposerDetail(val composer: WebComposer, val pieces: List<WebPiece>)

/** An image and its type, as the art routes send it. */
class WebImage(val bytes: ByteArray, val contentType: String)

/** A picture for a 40 px row (at most 128 px), a tile (at most 512 px), or Now playing's cover (v1.18 — M47, at most 1024 px). */
enum class WebArtSize(val key: String) {
    ROW("row"),
    TILE("tile"),
    FULL("full"),
    ;

    companion object {
        fun of(key: String?): WebArtSize? = entries.firstOrNull { it.key == key }
    }
}

/** Which of a piece's pictures the panel asks for (v1.17 — M45): its own cover, or its roll card. */
enum class WebArtKind(val key: String) {
    COVER("cover"),
    ROLL("roll"),
    ;

    companion object {
        fun of(key: String?): WebArtKind? = entries.firstOrNull { it.key == key }
    }
}

/** The transport's buttons. */
enum class Transport(val key: String) {
    TOGGLE("toggle"),
    PAUSE("pause"),
    RESUME("resume"),
    NEXT("next"),
    PREVIOUS("previous"),
    STOP("stop"),
    ;

    companion object {
        fun of(key: String?): Transport? = entries.firstOrNull { it.key == key }
    }
}

/** A change to Up next, as the app's own Up next sheet and row menus make them. */
sealed interface QueueCommand {
    data class PlayNext(val ids: List<Long>) : QueueCommand

    data class Add(val ids: List<Long>) : QueueCommand

    data class Remove(val uid: Long) : QueueCommand

    /** Entry [uid] to place [toIndex] among the pieces up next. */
    data class Move(val uid: Long, val toIndex: Int) : QueueCommand

    data object Clear : QueueCommand

    /** Plays entry [uid] now. */
    data class Skip(val uid: Long) : QueueCommand
}

/** How a channel's start went: it plays, its pool is under three pieces ("Add more pieces"), or there is no such channel. */
enum class ChannelStart { STARTED, TOO_SMALL, UNKNOWN }

/** A composer on a channel's card: the key finds the portrait (kept at [artVersion], v1.17 — M45), the name the monogram. */
data class WebCardComposer(val key: String, val name: String, val portrait: Boolean, val artVersion: Long = 0)

/**
 * A channel's card: its pool's size, whether it can play (three pieces or more), whether it plays, its volume, and the
 * genre it is listed under ([genre], v1.14 — M37: "classical", "modern", or null for Everything, which is both).
 */
data class WebChannel(
    val key: String,
    val name: String,
    val size: Int,
    val playable: Boolean,
    val playing: Boolean,
    val volume: Int,
    val composers: List<WebCardComposer>,
    val genre: String? = null,
)

/** The channel playing, its name and volume. */
data class WebChannelPlaying(val key: String, val name: String, val volume: Int)

/**
 * The tablet's piano sound (v1.8 — M25): its [mode] ("off", "whenNotConnected", "always"), its [volume]
 * (the panel may change it), whether it sounds now ([active]) and whether the SoundFont is on the tablet.
 */
data class WebTablet(val mode: String = "whenNotConnected", val volume: Int = 60, val active: Boolean = false, val installed: Boolean = false)

/** An entry of the queue with its piece; [requested] when a guest asked for it. */
data class WebQueueItem(val uid: Long, val piece: WebPiece, val requested: Boolean = false)

/**
 * The player as the panel shows it: [positionMs] as sampled for this message (below zero during the
 * pause before a piece, as the app's own clock runs); [items] the current piece and up to
 * [WebLimits.QUEUE_ITEMS] pieces after it, with their titles.
 */
data class WebPlayer(
    val status: PlaybackStatus = PlaybackStatus.Stopped,
    val loading: Boolean = false,
    val piece: WebPiece? = null,
    val positionMs: Long = 0,
    /** When [positionMs] was sampled, on the tablet's monotonic clock in ms (v1.13 — M32): the panel's clock runs from it. */
    val at: Long = 0,
    val tempoPct: Int = 100,
    val transpose: Int = 0,
    val velocityPct: Int = 100,
    val preRollMs: Int = 0,
    val channel: WebChannelPlaying? = null,
    val tablet: WebTablet = WebTablet(),
    val queue: QueueSnapshot = QueueSnapshot(),
    val items: List<WebQueueItem> = emptyList(),
    val problem: String? = null,
    /** What the panel's views show of the piece playing (v1.13 — M32); null with nothing loaded. */
    val views: WebViews? = null,
)

/**
 * The panel's views of the piece playing (v1.13 — M32): their revision [rev] (it moves on whenever what they show
 * changes, and the routes refuse an old one), how many [notes], whether the [hands], the [fingers] and the [chords]
 * come with them, and whether a [score] can be laid out (within [NowViews]' caps).
 */
data class WebViews(val rev: Int, val notes: Int, val hands: Boolean, val fingers: Boolean, val chords: Boolean, val score: Boolean)

/**
 * The tablet's display settings the panel's View control shows and changes (v1.13 — M32): [noteDisplay]
 * ("paperRoll", "falling", or "score", a phone-sized tablet's choice), the roll's style ("paperRoll" or "falling"),
 * Fingering, Chord names and Hand colours.
 */
data class WebDisplay(
    val noteDisplay: String = "paperRoll",
    val rollStyle: String = "paperRoll",
    val fingering: Boolean = true,
    val chordNames: Boolean = true,
    val handColours: Boolean = false,
)

/**
 * The piano link: its state's name ("connected", "scanning"…) and the piano's name while connected; and (v1.27 — M63, the
 * state's link alone) whether notes reach the piano now ([sending]), as the tablet's rail dot says it, for the panel's dots.
 */
data class WebLink(val state: String, val name: String? = null, val sending: Boolean = false)

/**
 * What the piano reported: "unknown", "unsupported" or "ready", its values and facts, and its last refusal; and (v1.27 —
 * M63) its Bluetooth [lock] as this tablet stands with it ([WebLock], none until the piano has been read).
 */
data class WebPianoState(
    val state: String,
    val values: Map<String, String> = emptyMap(),
    val facts: Map<String, String> = emptyMap(),
    val lastError: String? = null,
    val errorAbout: String? = null,
    val lock: WebLock = WebLock(),
)

/**
 * The piano's Bluetooth lock on the panel (v1.27 — M63; the tablet's v1.25 — M58, `firmware/docs/BLE_LOCK.md`), read
 * only: where this tablet stands ([state]: "none", "reading", "proving", "trusted", "lockedOut" or "notAccepted"), the
 * piano's own word ([piano]: "open", "claimed" or "pairing"; null before it said, or without the lock), guest play's whole
 * seconds left, whether this tablet keeps a key for it ([keyStored]), whether its settings may be written now
 * ([writable]), and why not in the tablet's words ([message], [LockCopy.readOnly]). Never the key, the nonce or the
 * piano's address.
 */
data class WebLock(
    val state: String = "none",
    val piano: String? = null,
    val guestSecondsLeft: Long = 0,
    val keyStored: Boolean = false,
    val writable: Boolean = true,
    val message: String? = null,
) {
    companion object {
        /** [lock] as the panel reads it, guest play's time left counted to [nowMs] (elapsed ms, the lock's own clock). */
        fun of(lock: PianoLock, nowMs: Long): WebLock = WebLock(
            state = when (lock.phase) {
                LockPhase.None -> "none"
                LockPhase.Reading -> "reading"
                LockPhase.Proving -> "proving"
                LockPhase.Trusted -> "trusted"
                LockPhase.LockedOut -> "lockedOut"
                LockPhase.NotAccepted -> "notAccepted"
            },
            piano = lock.piano?.wire,
            guestSecondsLeft = lock.guestLeft(nowMs),
            keyStored = lock.keyStored,
            writable = lock.writable,
            message = LockCopy.readOnly(lock),
        )
    }
}

/** `/api/piano`: the state, and the Read status report (null before one; "" when the piano didn't answer). */
data class WebPiano(val state: WebPianoState, val statusText: String?, val statusReading: Boolean)

/**
 * Where the panel and the request page are reached: `http://100.101.2.3:8737`, and the guests'
 * `…/request`; and (v1.10 — M26) the panel's public link through Steven Piano Cloud,
 * `https://<relay>/p/<id>/`, while remote access over the internet is on. M79: the piano's [name] in the console
 * while the tablet is enrolled ("Steven Jin's Piano · Fessenden School"), the panel's title; null: "Steven Piano".
 */
data class WebAddresses(val panel: String?, val guest: String?, val cloud: String? = null, val name: String? = null)

/** Guests: whether they may ask, and whether a request waits for approval. */
data class GuestSettings(val open: Boolean, val approveFirst: Boolean)

/** One of the lists guests choose from, with the pieces it holds now, and its [genre] (v1.14 — M37: "classical" or "modern"). */
data class CatalogueList(val key: String, val name: String, val pieces: List<WebPiece>, val genre: String? = null)

/**
 * Everything `/api/state` carries but the requests waiting. [monochrome]: Artwork in black and
 * white is on, so the panel draws portraits without colour, as the app does. [albumBackdrop]: Album
 * colours behind the player is on (v1.15 — M41), so the panel's Now playing has them too. [quiet]: the quiet
 * times now (v1.20 — M54). What no page read went in v1.27 — M63: the artwork's progress, folding, the queue's uids,
 * a model's licence, and the schedule kept for the pages of 1.19.
 */
data class WebState(
    val player: WebPlayer = WebPlayer(),
    val link: WebLink = WebLink("disconnected"),
    val piano: WebPianoState = WebPianoState("unknown"),
    val import: ImportProgress = ImportProgress.Idle,
    val web: WebAddresses = WebAddresses(null, null),
    val guests: GuestSettings = GuestSettings(open = false, approveFirst = true),
    val monochrome: Boolean = false,
    val albumBackdrop: Boolean = true,
    val studio: WebStudio = WebStudio(),
    /** What plays and what is played from (v1.11 — M29), read-only. */
    val instruments: WebInstruments = WebInstruments(),
    /** The display settings the panel's View control mirrors (v1.13 — M32). */
    val display: WebDisplay = WebDisplay(),
    /** The quiet times now (v1.20 — M54): `{now, until, overridden, next}`. */
    val quiet: dev.stevenjin.stevenpiano.quiet.QuietNow = dev.stevenjin.stevenpiano.quiet.QuietNow(),
    /** The tablet's microphone (v1.23 — M55): `{on, until, allowed}`. */
    val listen: dev.stevenjin.stevenpiano.audio.ListenState = dev.stevenjin.stevenpiano.audio.ListenState(),
    /** The key test (v1.23 — M55): `{running, key, done, total, results, stopped}`. */
    val keytest: dev.stevenjin.stevenpiano.audio.KeyTestState = dev.stevenjin.stevenpiano.audio.KeyTestState(),
    /** The safety check (v1.26 — M61): `{running, step, of, locked, failedKeys, coil, stopped, text, missedKeys}`. */
    val safety: WebSafety = WebSafety(),
    /** The 24 V power plug (v1.26 — M62): `{paired, on, rail, waking, message, attention}`. */
    val power: WebPower = WebPower(),
)

/**
 * The 24 V power plug in the state (v1.26 — M62; DESIGN.md › v1.26 — M60), the little Now playing needs: a plug [paired],
 * its switch [on] (together: the plug switches the rail), where the rail stands ([rail]: "off", "waking", "on", "kept",
 * "stopping", [RailFact.word]), [waking] while it comes up (Now playing's "Waking the piano…"), and the tablet's words now
 * ([message], [dev.stevenjin.stevenpiano.ui.PowerCopy]) with whether they need [attention]. The plug's readings change
 * every few seconds, so they stay on `/api/system`'s `power` ([RailFact]) and the state isn't sent again for them.
 */
data class WebPower(
    val paired: Boolean = false,
    val on: Boolean = false,
    val rail: String = "off",
    val waking: Boolean = false,
    val message: String? = null,
    val attention: Boolean = false,
    /** v1.39 — M76: Now playing's watts now (whole, while a piece plays) and this piece's peak; null for none. */
    val now: Double? = null,
    val peak: Double? = null,
) {
    companion object {
        fun of(fact: RailFact): WebPower =
            WebPower(fact.paired, fact.on, fact.rail, fact.waking, fact.message, fact.attention, fact.pieceNow, fact.piecePeak)
    }
}

/**
 * The safety check (v1.26 — M61) as the panel's capsule reads it: a check [running], at [step] of the [of] steps it means
 * to take; Play [locked] ([coil]: a key was still on; else power boards missing, v1.33 — M71; [failedKeys], kept for
 * older panels, is empty since keys not heard never lock); a check that [stopped] before its end, for the moment the
 * tablet's card says why (v1.27 — M64); a check that passed with keys not heard ([missedKeys], MIDI, v1.33 — M71: a
 * warning), for the moment the tablet's card shows it; and the tablet's own words for it ([text]: "Safety check · Testing
 * each key (37 of 84)", "Safety check failed: 6 of 7 power boards answered", "Safety check passed · 3 keys weren't heard:
 * C2, F♯4, A6", "Safety check stopped · The piano didn't report its keys. Reconnect it."), null while there is nothing
 * to show. The panel can't start a check: the
 * microphone needs the tablet in front.
 */
data class WebSafety(
    val running: Boolean = false,
    val step: Int = 0,
    val of: Int = 0,
    val locked: Boolean = false,
    val failedKeys: List<Int> = emptyList(),
    val coil: Boolean = false,
    val stopped: Boolean = false,
    val text: String? = null,
    val missedKeys: List<Int> = emptyList(),
) {
    companion object {
        fun of(state: SafetyState): WebSafety {
            val lock = state.lock
            val steps = if (state.running) state.check?.steps().orEmpty() else emptyList()
            val now = steps.indexOfFirst { it.mark == Mark.RUNNING }
            val stopped = (state.ended as? SafetyOutcome.Unfinished)?.takeIf { !state.running && lock == null }
            val missed = (state.ended as? SafetyOutcome.Passed)?.takeIf { !state.running && lock == null }?.missed.orEmpty()
            val text = when {
                state.running -> steps.getOrNull(now)?.let { "${SafetyCopy.TITLE} · ${SafetyCopy.line(it)}" } ?: SafetyCopy.TITLE
                lock != null -> SafetyCopy.locked(lock)
                stopped != null -> listOfNotNull(SafetyCopy.STOPPED, SafetyCopy.stopped(stopped)).joinToString(" · ")
                missed.isNotEmpty() -> SafetyCopy.passed(missed)
                else -> null
            }
            return WebSafety(
                running = state.running,
                step = now + 1,
                of = steps.size,
                locked = lock != null,
                failedKeys = emptyList(),
                coil = lock == SafetyLock.CoilOn,
                stopped = stopped != null,
                text = text,
                missedKeys = missed,
            )
        }
    }
}

/**
 * What plays and what is played from (v1.11 — M29), read-only on the panel: the [instrument], the [keyboard]
 * (null with none chosen), whether the keyboard plays the instrument now ([live]) and whether a take runs
 * ([recording]). Live, recording and the choice of a device are the tablet's alone: nothing the panel or
 * the cloud sends changes them.
 */
data class WebInstruments(
    val instrument: WebInstrument = WebInstrument(),
    val keyboard: WebKeyboard? = null,
    val live: Boolean = false,
    val recording: Boolean = false,
) {
    companion object {
        /**
         * As the panel reads it: the instrument [kind] (named [midiName] when a MIDI piano), its [link] state's name
         * ([WebLink.state]), the [keyboard], and whether Live is open and a take runs.
         */
        fun of(kind: InstrumentKind, midiName: String?, link: String, keyboard: KeyboardState, live: Boolean, recording: Boolean): WebInstruments =
            WebInstruments(
                instrument = WebInstrument(
                    kind = if (kind == InstrumentKind.MidiPiano) "midi" else "steven",
                    name = InstrumentCopy.instrumentValue(kind, midiName),
                    state = link,
                ),
                keyboard = keyboard.chosen?.let { WebKeyboard(it.name, it.transport.name.lowercase(Locale.ROOT), keyboardState(keyboard.phase)) },
                live = live,
                recording = recording,
            )

        /** A keyboard's state on the wire. */
        fun keyboardState(phase: KeyboardState.Phase): String = when (phase) {
            KeyboardState.Phase.Connected -> "connected"
            KeyboardState.Phase.Connecting -> "connecting"
            KeyboardState.Phase.NeedsPairing -> "pairing"
            KeyboardState.Phase.Unavailable -> "unavailable"
            KeyboardState.Phase.None, KeyboardState.Phase.NotConnected -> "disconnected"
        }
    }
}

/** The instrument: [kind] "steven" (Steven Piano) or "midi" (another MIDI piano), its [name], and its link's [state] as [WebLink] names it. */
data class WebInstrument(val kind: String = "steven", val name: String = "Steven Piano", val state: String = "disconnected")

/** The keyboard chosen: its [name], "usb", "bluetooth" or "virtual", and "connected", "connecting", "disconnected", "pairing" or "unavailable". */
data class WebKeyboard(val name: String, val transport: String, val state: String)

/**
 * The preferences the panel may change (`PUT /api/settings`); null leaves one as it is. The
 * playback preferences are clamped as the app's own setters clamp them; [webHostName] "" forgets
 * the name. The PIN and the Web control switch are the tablet's alone.
 */
data class SettingsChange(
    val preRollMs: Int? = null,
    val defaultTempoPct: Int? = null,
    val transpose: Int? = null,
    val velocityPct: Int? = null,
    val foldOutOfRange: Boolean? = null,
    val skipDrumChannel: Boolean? = null,
    /** How a piece is played (v1.16 — M44): Dynamic range, Quietest note, Expression, Re-strike time (0: Auto). */
    val dynamicRange: DynamicRange? = null,
    val velocityFloor: Int? = null,
    val expression: ExpressionLevel? = null,
    val restrikeMs: Int? = null,
    val webGuests: Boolean? = null,
    val webApproveFirst: Boolean? = null,
    val webHostName: String? = null,
    /** The tablet's piano sound's volume, 0–100 % (v1.8 — M25); its mode is the tablet's alone. */
    val tabletVolume: Int? = null,
    /** The View control's four (v1.13 — M32): the roll's style (paper roll or falling notes only), Fingering, Chord names, Hand colours. */
    val noteDisplay: NoteDisplay? = null,
    val fingering: Boolean? = null,
    val chordNames: Boolean? = null,
    val handColours: Boolean? = null,
    /** Album colours behind the player (v1.18 — M47b: the Settings page's Panel), the tablet's own switch. */
    val albumBackdrop: Boolean? = null,
) {
    val isEmpty: Boolean get() = this == SettingsChange()
}

/** How much the panel is given or may ask for at once. */
object WebLimits {
    /** Up next's rows in a state message: the current piece and this many after it. */
    const val QUEUE_ITEMS = 100

    /** Pieces in one page of a list. */
    const val PAGE_MAX = 200

    /** Piece ids in one request (a list played, a queue given, pieces added). */
    const val IDS_MAX = 5_000

    /** The guests' Modern list (v1.14 — M37): at most this many pieces, the first by title. */
    const val GUEST_MODERN = 2_000

    /** A views panel's width or height as a request may give it, in CSS px (v1.13 — M32; [NowViews] then holds it to its own bounds). */
    val VIEW_SIZE = 1..8_192
}

/**
 * `GET /api/system` (v1.18 — M46): [at] (epoch ms), the tablet's and the app's [reading], the [piano], what is [running]
 * ([dev.stevenjin.stevenpiano.diag.RunningNow]), the panel's [web] counts and the album [covers]' counts; and (v1.26 — M62)
 * the 24 V [power] plug ([RailFact]: `paired` false with none). Every unknown is null on the wire.
 */
data class WebSystem(
    val at: Long,
    val reading: dev.stevenjin.stevenpiano.diag.SystemReading = dev.stevenjin.stevenpiano.diag.SystemReading(),
    val piano: WebSystemPiano = WebSystemPiano(),
    val running: List<dev.stevenjin.stevenpiano.diag.RunningNow.Activity> = emptyList(),
    val web: WebSystemWeb = WebSystemWeb(),
    val covers: WebCovers = WebCovers(),
    val power: RailFact = RailFact(),
)

/**
 * The piano's side: its [link] ([WebLink]'s state and name) and the link's [mtu], what the app knows of its settings
 * ([state], [WebPianoState.state]'s word), its [facts] as they stand (every one, known to the app or not; null until it
 * has answered) and when one last came in ([factsAt], epoch ms); and (v1.23 — M55) whether it holds a key on
 * ([keyHeld], `diag.HeldKey`).
 */
data class WebSystemPiano(
    val link: WebLink = WebLink("disconnected"),
    val mtu: Int? = null,
    val state: String = "unknown",
    val facts: Map<String, String>? = null,
    val factsAt: Long? = null,
    val keyHeld: Boolean = false,
)

/** The web panel: the devices signed in ([sessions]), the panels open ([sockets]: the listeners' and the relay's), guests on, the relay. */
data class WebSystemWeb(val sessions: Int? = null, val sockets: Int? = null, val guests: Boolean = false, val relay: WebRelay = WebRelay())

/** The internet link: [state] (`connected`, `reconnecting`, `off`, `stopped`: [dev.stevenjin.stevenpiano.diag.RunningNow.relayWord]) and its requests [answered] and [refused] since it connected. */
data class WebRelay(val state: String = "off", val answered: Int? = null, val refused: Int? = null)

/**
 * The album covers: the pieces that may have one [found], [missing] (looked up, not there), [failed] (retried a day later),
 * [waiting] (never looked up), and when Apple's hour-long stop ends ([blockedUntil], epoch ms; null when none is on).
 */
data class WebCovers(val found: Int? = null, val missing: Int? = null, val failed: Int? = null, val waiting: Int? = null, val blockedUntil: Long? = null)

/** The System page's tools (`POST /api/system/tool`, `{name}`). */
enum class SystemTool(val key: String) {
    /** Look again for every cover never looked up, not found or failed (the worker's forced lookup). */
    COVERS("covers"),

    /** Drop the piano's link and connect again (never while a firmware update runs). */
    RECONNECT("reconnect"),

    /**
     * Install the app's update from a distance (v1.23): check, download, verify and install the release on offer, then
     * start again on it. Without a tap where Android allows one (the device owner; Android 12 and later when this app
     * installed the version it replaces); otherwise Android asks on the tablet's screen. Never while a firmware update runs.
     */
    UPDATE("update"),
    ;

    companion object {
        fun of(key: String?): SystemTool? = entries.firstOrNull { it.key == key }
    }
}

/** How a tool went: done, or refused while a firmware update runs. */
enum class SystemToolResult { DONE, BUSY }

/**
 * At most one go every [gapMs] on [clock] (v1.18 — M46: the piano's live facts, once in 10 s whichever panel asks;
 * firmware/docs/BLE_DIAG.md). Thread-safe.
 */
class RefreshFloor(private val gapMs: Long = REFRESH_FLOOR_MS, private val clock: () -> Long) {
    private var last: Long? = null

    /** True, and counted, when the last go was [gapMs] or more ago (or there was none); false otherwise. */
    @Synchronized
    fun take(): Boolean {
        val now = clock()
        val before = last
        if (before != null && now - before in 0 until gapMs) return false
        last = now
        return true
    }

    companion object {
        const val REFRESH_FLOOR_MS = 10_000L
    }
}

// ---- The Settings page (v1.18 — M47b) ---------------------------------------------------------------

/**
 * `GET /api/settings`: the app's own [settings], of which the panel reads the Playback page's ten and Album colours behind
 * the player, and what the connected piano says of them: its Full power ([fullPower]; null while no piano is ready or it
 * gives none) and its own repeat period ([repeatMs], what Re-strike time's Auto takes; null when it reports none).
 */
data class WebSettings(
    val settings: dev.stevenjin.stevenpiano.settings.PianoSettings = dev.stevenjin.stevenpiano.settings.PianoSettings(),
    val fullPower: Boolean? = null,
    val repeatMs: Int? = null,
)

// ---- Quiet times (v1.20 — M54) ------------------------------------------------------------------------------------------

/** `GET /api/quiet`: the sections as they are kept, and the quiet now. */
data class WebQuiet(
    val sections: List<dev.stevenjin.stevenpiano.quiet.QuietSection> = emptyList(),
    val now: dev.stevenjin.stevenpiano.quiet.QuietNow = dev.stevenjin.stevenpiano.quiet.QuietNow(),
)
