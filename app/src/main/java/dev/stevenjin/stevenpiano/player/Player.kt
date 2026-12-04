// ============================================================================
//  Steven Piano - Android player for the self-playing acoustic piano
//  Copyright (c) 2026 Steven Jin <stevenjin20090101@gmail.com>
//  Original author & creator: Steven Jin.
//  Licensed under the MIT License (see LICENSE). This copyright and attribution
//  notice MUST be preserved in all copies or substantial portions of the work.
//  Authorship provenance (Ed25519 fingerprint): eab16a502f679465  - see PROVENANCE.md
// ============================================================================

package dev.stevenjin.stevenpiano.player

import dev.stevenjin.stevenpiano.audio.TeeSink
import dev.stevenjin.stevenpiano.ble.LinkState
import dev.stevenjin.stevenpiano.ble.PianoLink
import dev.stevenjin.stevenpiano.channels.ChannelDeck
import dev.stevenjin.stevenpiano.midi.InstrumentProfile
import dev.stevenjin.stevenpiano.midi.KeyEvents
import dev.stevenjin.stevenpiano.midi.MidiPiece
import dev.stevenjin.stevenpiano.midi.MidiSink
import dev.stevenjin.stevenpiano.midi.NoteList
import dev.stevenjin.stevenpiano.score.ChordTrack
import dev.stevenjin.stevenpiano.score.Chords
import dev.stevenjin.stevenpiano.score.Fingering
import dev.stevenjin.stevenpiano.score.Hands
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/** Where the player gets pieces: the library, or a fake in tests. */
interface PieceSource {
    /** Reads and parses a piece; throws with a plain-English message when it can't be played. */
    suspend fun load(pieceId: Long): PlayablePiece

    suspend fun markPlayed(pieceId: Long)
}

/** A piece read for playing; [composerKey] (`PieceEntity.composerKey`, "" when unknown) finds the composer's art. */
class PlayablePiece(val id: Long, val title: String, val composer: String, val midi: MidiPiece, val composerKey: String = "")

/**
 * Playback for the whole app: a process singleton in AppGraph. Call it on [scope]'s thread
 * (the main thread). The engine runs on the [Scheduler] thread and reports back through
 * [state], plus allocation-free [positionMicrosAt] and active-key bitsets for per-frame drawing.
 * When the link drops mid-piece the player pauses; when it comes back, Play resumes.
 * Pieces play from a [Queue]: Next, Previous and the end of a piece move through it, Up next
 * edits it, and its repeat mode lives with it; its order is always the one given (v1.26 — M61: shuffle is gone).
 * The Keys screen plays through here too ([liveNoteOn] and friends): its keys join the queue of
 * scheduler commands and go out through the engine's router, so they share the piece's
 * reference counts, re-strike guard and silence. A dropped link lets go of them.
 * Each piece's hands, suggested fingering and chord names are worked out on [compute] as it loads,
 * before it is shown and played; the fingering again when transpose or folding changes the keys played.
 * As it loads, what it sounds is shaped once ([Performance], v1.16 — M44: expression, dynamic range and the quietest
 * note, repeats that keep the rhythm; M84: the melody louder, the pedal held by the keys) with the settings, the piano's
 * facts, the default tempo and the Velocity of that moment ([setPerformance], [setPianoFacts]); a change while it plays
 * shapes the next piece. The router's re-strike time is the shorter of the
 * one the piece loaded was shaped with and the one the settings give now, so a longer one never thins a piece
 * shaped for a shorter one, and a shorter one counts at once.
 * A piece or a fingering replaced while it is worked out stops at the analyses' next checkpoint, and a
 * start that replaces one still running waits [SETTLE_MS] first, so a burst of Next taps or transpose
 * steps reads and works out only the first and the last (the v1.3 delta audit, L1).
 * Every piece that starts (a tap, the end of the one before, Repeat one) begins with the pause
 * before each piece ([setPreRoll]; DESIGN.md › v1.5 — M16): the position runs below zero and the
 * piano stays silent until it ends. Resuming never pauses first, and a seek ends the pause.
 * A channel (DESIGN.md › v1.5 — M17) is a queue [playAll] started with its key: [PlayerState.channel]
 * says so while Next, Previous, the end of a piece, Play next and Add to queue move through it (what
 * the person adds joins the channel), and the channel's own [addToQueue] tops it up. It ends
 * (null) when a piece is played from a list ([play]), a list is played without a channel, the person
 * skips to an entry the channel did not deal, or playback stops ([stop], [stopAndFlush],
 * [leaveChannel]: the notification's dismiss).
 * While the piano's firmware is updated (v1.6 — M21) the player is [lock]ed: nothing starts,
 * resumes, seeks or sounds from the Keys screen until [unlock], and the reason shows as the
 * [PlayerState.problem]; [stopQuietly] stops and waits for the stop sequence to be written first.
 * Nothing starts a piece by itself (v1.20 — M54): a person's Play, a tap or the web panel does, and it plays one piece
 * ([MAX_IN_A_ROW], v1.26 — M61): when it ends, what follows in Up next loads, waits at its start, and plays at the next
 * Play; a guest's request joins Up next and waits for Play ([queueWaiting]).
 * While a quiet time holds ([quiet]: a block is on and nobody chose Play anyway) the start paths ([play], [playAll],
 * [resume], [next], [previous], [skipToQueueEntry], the end of a piece) start nothing; what is added to an empty queue
 * waits, loaded, for Play. The Keys screen's keys and a keyboard's still sound: a person is at the piano.
 * The safety check (v1.26 — M61, [gate]) is asked by every start a person makes: it lets the start go, keeps it until a
 * check due has passed, or refuses it while Play is locked; what joins an empty queue meanwhile waits, loaded, for Play.
 * Each piece that sounded is told on [played] (to its end, or stopped or replaced after it began): the check counts them.
 */
class Player(
    private val link: PianoLink,
    private val source: PieceSource,
    private val scope: CoroutineScope,
    private val clock: NanoClock = NanoClock.System,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    prepareThread: () -> Unit = Scheduler.UrgentAudio,
    private val compute: CoroutineDispatcher = Dispatchers.Default,
    /** The link's trail (LinkLog), where each run's timing goes: "Timing: 1204 events, the latest 3 ms after its time, at 1:23.4". */
    private val trail: (String) -> Unit = {},
    /** The tablet's piano sound (v1.8 — M25): what the link is sent goes here too, after it, at the same moment. */
    tablet: MidiSink? = null,
    /** Whether a quiet time holds now (v1.20 — M54, `schedule.QuietGate`): no start path starts a piece meanwhile. Main thread. */
    private val quiet: () -> Boolean = { false },
    /** The safety check's say over a person's start (v1.26 — M61, `safety.SafetyRunner`); none by default. Main thread. */
    private val gate: StartGate = StartGate.Open,
    /**
     * What the router holds, after each step that changed it (v1.30 — M67: the power watch's `power.HeldKeys`): its keys
     * as [activeKeysLow] and [activeKeysHigh] give them, and the sustain pedal as last sent. Scheduler thread.
     */
    private val held: ((low: Long, high: Long, pedalDown: Boolean) -> Unit)? = null,
    /**
     * v1.38 — M75: whether a drop leaves a playing piece to the 24 V's hold (`power.RailHold`) instead of pausing it: the
     * power plug holds its notes now (the rail off or waking), and the piano's controller, on the plug too, goes off with
     * a CUT. The hold pauses it at its start and plays it once the piano is back. Never by default. Main thread.
     */
    private val railHolds: () -> Boolean = { false },
) : ChannelDeck {
    private val engine = PlaybackEngine(if (tablet == null) link else TeeSink(link, tablet))
    private val scheduler = Scheduler(engine, clock, ::publish, prepareThread)
    private val _state = MutableStateFlow(PlayerState())
    override val state: StateFlow<PlayerState> = _state.asStateFlow()

    @Volatile
    private var position = PositionClock.Zero
    private val _positionJumps = MutableStateFlow(0)

    /**
     * Moves on whenever the position's clock is replaced (play, pause, a seek, stop, the tempo, a load; v1.13 — M32):
     * the web panel's clock takes a fresh sample at once rather than wait for the next second.
     */
    val positionJumps: StateFlow<Int> = _positionJumps.asStateFlow()
    private val activeLow = AtomicLong()
    private val activeHigh = AtomicLong()
    private val _liveSustain = MutableStateFlow(false)

    /** Whether the Keys screen's sustain is down, as the engine last left it (a full silence lifts it). */
    val liveSustain: StateFlow<Boolean> = _liveSustain.asStateFlow()

    private val _played = MutableSharedFlow<Played>(extraBufferCapacity = PLAYED_BUFFER)

    /**
     * Each piece that sounded (v1.26 — M61), once, when it is over: it played to its end, or was stopped, emptied or
     * replaced by another after it began to play. A pause is not an end. The safety check counts them.
     */
    val played: SharedFlow<Played> = _played.asSharedFlow()

    private val _pieceSounding = MutableStateFlow(false)

    /**
     * M81: a piece sounds now, from the moment it begins to play (its pause before the first note too) until it is over as
     * [played] says: a pause keeps it sounding; stopped, ended, nothing loaded, or a piece waiting at its start that has not
     * played since (one piece per Play, Repeat one's piece again) do not. The LED strip's rest follows it.
     */
    val pieceSounding: StateFlow<Boolean> = _pieceSounding.asStateFlow()

    // Owned by the scope's thread.
    private var queue = Queue.Empty
    private var defaultTempoPct = 100
    private var preRollMs = 0L
    private var performance = PerformanceSettings()
    private var pianoFacts = PianoFacts()

    /** The re-strike time the piece loaded was shaped with, µs; [Long.MAX_VALUE] with none loaded. */
    private var pieceRestrikeMicros = Long.MAX_VALUE

    /** The instrument playing, as [setProfile] last set it: a MIDI piano's repeats stay as the file has them. */
    @Volatile
    private var profile: InstrumentProfile = InstrumentProfile.StevenPiano
    private var loadJob: Job? = null
    private var advanceJob: Job? = null
    private var fingerJob: Job? = null
    private var linkConnected = false
    private var linkEpoch: Long? = null

    /** The queue entries the playing channel dealt (its first pieces and its top-ups); empty without a channel. */
    private var channelUids: Set<Long> = emptySet()

    /**
     * Pieces played one after another since a person last started playback, the current one included (v1.19):
     * auto-advance stops after [MAX_IN_A_ROW] (one, v1.26 — M61); the next piece then waits, loaded, for Play.
     */
    @Volatile
    private var inARow = 0

    /**
     * The piece waiting at its start for Play (one piece per Play, v1.26 — M61: what follows the end of a piece, Repeat
     * one's piece again, a guest's request), not yet counted as played: Play ([resume]) counts it, so the Library's
     * Recent keeps every piece that played. Main thread.
     */
    private var markOnPlay: Long? = null

    /** Why nothing may play now ([lock]), or null. */
    @Volatile
    private var lockedFor: String? = null

    /** Whether the player is [lock]ed. */
    val locked: Boolean get() = lockedFor != null

    // Owned by the scheduler thread: what was last published.
    private var shownStatus = PlaybackStatus.Stopped
    private var shownTempo = 100
    private var shownEnded = false

    // Owned by the scheduler thread (v1.26 — M61): the piece the engine holds, and the one sounding since it began to play.
    private var loadedId: Long? = null
    private var sounding: Long? = null

    // Owned by the scheduler thread (M82): how long the piece sounding has played, its pauses left out, and since when it plays.
    private var soundedNanos = 0L
    private var playingSince: Long? = null

    // Owned by the scheduler thread (v1.30 — M67): the router's keys and pedal as [held] was last told them.
    private var heldLow = 0L
    private var heldHigh = 0L
    private var heldPedal = false

    init {
        scheduler.start()
        scope.launch { link.state.collect(::onLinkState) }
    }

    /** The song position at [nanos] (a `System.nanoTime()` value such as a frame time), within the piece. */
    fun positionMicrosAt(nanos: Long): Long = position.at(nanos)

    fun positionMicrosNow(): Long = position.at(clock.nanoTime())

    /** Keys the piano is playing, as bits `key - 24`: keys 24..87. */
    val activeKeysLow: Long get() = activeLow.get()

    /** Keys the piano is playing, as bits `key - 88`: keys 88..107. */
    val activeKeysHigh: Long get() = activeHigh.get()

    /** Plays [pieceId]; Next, Previous and the end of the piece then move through [queue], in its order. A channel ends. */
    fun play(pieceId: Long, queue: List<Long> = listOf(pieceId)) {
        if (locked || quiet()) return
        if (!gate.admit(pieceId) { play(pieceId, queue) }) return
        setQueue(Queue.startingAt(pieceId, queue, this.queue), channel = null)
        startCurrent()
    }

    /**
     * A playlist's or a composer's Play, from the top in their order; or with [channel], a channel's first pieces (dealt
     * in the order given): the channel plays until something else takes over.
     */
    override fun playAll(pieceIds: List<Long>, channel: String?) {
        if (pieceIds.isEmpty() || locked || quiet()) return
        if (!gate.admit(pieceIds.first()) { playAll(pieceIds, channel) }) return
        val all = Queue.all(pieceIds, queue)
        channelUids = if (channel == null) emptySet() else all.entries.mapTo(HashSet()) { it.uid }
        // The queue and its channel in one update: a watcher never sees the new queue without its channel.
        setQueue(all, channel)
        startCurrent()
    }

    /** Queues [pieceIds] right after the current piece (a channel plays on around them). With nothing in the queue yet they start playing: true then. */
    fun playNext(pieceIds: List<Long>): Boolean = enqueue(pieceIds) { it.playNext(pieceIds) }

    /**
     * Queues [pieceIds] at the end (a channel plays on after them). With nothing in the queue yet
     * they start playing: true then. [channel] marks them as that channel's own top-up while it plays.
     */
    override fun addToQueue(pieceIds: List<Long>, channel: String?): Boolean {
        val before = queue.nextUid
        val started = enqueue(pieceIds) { it.addToQueue(pieceIds) }
        if (!started && channel != null && channel == _state.value.channel) channelUids = channelUids + (before until queue.nextUid)
        return started
    }

    /**
     * A guest's request (v1.20 — M54), which never starts playback: [pieceIds] join the end of the queue, and with
     * nothing in it yet the first is loaded at its start, ready, and waits for someone's Play (as the piece after
     * [MAX_IN_A_ROW] does). While the player is locked they join the queue unloaded: Play loads the first ([resume]).
     */
    fun queueWaiting(pieceIds: List<Long>) {
        if (pieceIds.isEmpty()) return
        if (queue.current != null) {
            setQueue(queue.addToQueue(pieceIds))
            return
        }
        waitLoaded(pieceIds)
    }

    /** With nothing queued: [pieceIds] become the queue, the first loaded at its start without playing. */
    private fun waitLoaded(pieceIds: List<Long>) {
        setQueue(Queue.startingAt(pieceIds.first(), pieceIds, queue), channel = null)
        startCurrent(start = false)
    }

    /** The notification was dismissed while paused: the channel is over (the queue stays as it was). */
    fun leaveChannel() = setChannel(null)

    /** Takes an up-next entry out of the queue. */
    fun removeFromQueue(uid: Long) = setQueue(queue.remove(uid))

    /**
     * [pieceId] is leaving the library (Studio's Discard, v1.7 — M23): its entries leave the queue, and
     * when it is the piece loaded the piano is silenced and the player empties, as before anything was
     * played (the queue goes with it, its repeat mode kept).
     */
    fun forget(pieceId: Long) {
        val current = queue.current
        var kept = queue
        for (entry in queue.entries) if (entry.pieceId == pieceId && entry.uid != current?.uid) kept = kept.remove(entry.uid)
        if (current?.pieceId != pieceId) {
            setQueue(kept)
            return
        }
        advanceJob?.cancel()
        loadJob?.cancel()
        markOnPlay = null
        setQueue(Queue(repeat = kept.repeat, nextUid = kept.nextUid), channel = null)
        scheduler.submit {
            engine.eject()
            loadedId = null
        }
        loaded(Long.MAX_VALUE)
        _state.update { it.copy(piece = null, loading = false) }
    }

    /** Up next's drag: entry [uid] to place [toIndex] among the pieces up next. */
    fun moveInQueue(uid: Long, toIndex: Int) = setQueue(queue.move(uid, toIndex))

    /** Up next's Clear: the current piece plays on, nothing follows it. */
    fun clearUpNext() = setQueue(queue.clearUpNext())

    /** Plays queue entry [uid] now; the entries skipped stay behind it. An entry the playing channel did not deal ends the channel. */
    fun skipToQueueEntry(uid: Long) {
        if (locked || quiet()) return
        val skipped = queue.skipTo(uid)
        if (skipped === queue) return
        if (!gate.admit(skipped.current?.pieceId) { skipToQueueEntry(uid) }) return
        setQueue(skipped, channel = if (uid in channelUids) _state.value.channel else null)
        startCurrent()
    }

    fun setRepeat(mode: RepeatMode) = setQueue(queue.withRepeat(mode))

    fun togglePlayPause() {
        if (state.value.status == PlaybackStatus.Playing) pause() else resume()
    }

    fun resume() {
        if (locked || quiet() || queue.current == null) return   // nothing to play: nothing to ask the safety check either
        if (!gate.admit(queue.current?.pieceId) { resume() }) return
        // A current entry that never loaded (a request that came while the player was locked): Play loads and plays it.
        val shown = _state.value
        if (shown.piece == null && !shown.loading && shown.problem == null && queue.current != null) {
            startCurrent()
            return
        }
        if (inARow == 0) inARow = 1   // after the stop at MAX_IN_A_ROW, a person's Play starts a new run
        markOnPlay?.let { id ->
            markOnPlay = null
            scope.launch { withContext(io) { source.markPlayed(id) } }
        }
        command { engine.play(it) }
    }

    fun pause() = command { engine.pause(it) }

    override fun stop() {
        setChannel(null)
        dropLoad()
        markOnPlay = null
        command { engine.stop(it) }
    }

    fun seek(micros: Long) {
        if (locked) return
        command { engine.seek(micros, it) }
    }

    fun next() {
        if (!queue.hasNext || locked || quiet()) return
        if (!gate.admit(queue.next().current?.pieceId) { next() }) return
        setQueue(queue.next())
        startCurrent()
    }

    /** Restarts the piece when more than 3 s in (or first in the queue), else plays the one before. */
    fun previous() {
        if (locked || quiet()) return
        val restarts = queue.previousRestarts(positionMicrosNow())
        if (!gate.admit((if (restarts) queue else queue.previous()).current?.pieceId) { previous() }) return
        if (restarts) {
            seek(0L)
        } else {
            setQueue(queue.previous())
            startCurrent()
        }
    }

    /**
     * A key pressed on the Keys screen ([key] 24-107): sent at once, with the velocity percentage applied.
     * This and the other live calls ([liveNoteOff], [liveSustain], [silenceLive], [external], [silenceExternal])
     * are safe from any thread: they read the volatile lock and queue a command for the scheduler.
     */
    fun liveNoteOn(key: Int, velocity: Int) {
        if (locked) return
        scheduler.submit { engine.liveNoteOn(key, velocity, it) }
    }

    /** A key let go on the Keys screen. */
    fun liveNoteOff(key: Int) = scheduler.submit { engine.liveNoteOff(key) }

    /** The Keys screen's latching sustain: CC64 127 or 0. */
    fun liveSustain(down: Boolean) {
        if (down && locked) return
        scheduler.submit { engine.liveSustain(down) }
    }

    /** Lets go of every key the Keys screen holds, and its sustain; a playing piece keeps its keys. */
    fun silenceLive() = scheduler.submit { engine.silenceLive() }

    /**
     * A MIDI keyboard's keys (v1.11 — M29): one buffer's [events], copied, become one scheduler command and
     * one batch through the live lane. [arrivalNanos]: when the buffer arrived (`System.nanoTime`), for the
     * Live line in the link's trail. Refused while locked for a firmware update. Any thread.
     */
    fun external(events: KeyEvents, arrivalNanos: Long) {
        if (locked || events.isEmpty()) return
        val packed = events.toPacked()
        scheduler.submit { engine.external(packed, packed.size, arrivalNanos, it) }
    }

    /** All keys off (v1.11 — M29): the instrument's stop sequence at once; a piece playing goes on. Any thread. */
    fun allKeysOff() = scheduler.submit { engine.allKeysOff() }

    /** Lets go of every key the keyboard holds through the player, its pedal back where the piece wants it (v1.11 — M29). Any thread. */
    fun silenceExternal() = scheduler.submit { engine.silenceExternal() }

    /**
     * The instrument that plays (v1.11 — M29): Steven Piano or any MIDI piano ([InstrumentProfile]). The old one
     * is silenced first; a piece playing goes on. Any thread.
     */
    fun setProfile(profile: InstrumentProfile) {
        this.profile = profile
        scheduler.submit { engine.setProfile(profile, it) }
    }

    /**
     * How pieces are played (v1.16 — M44, Piano › Playback): the dynamic range, the quietest note, expression and the
     * re-strike time. The next piece is shaped with them; the router's re-strike time follows at once.
     */
    fun setPerformance(settings: PerformanceSettings) {
        performance = settings
        restrike()
    }

    /** What the piano reports of itself that playing needs (v1.16 — M44: its repeat period, `!repeatms`); none with no piano. */
    fun setPianoFacts(facts: PianoFacts) {
        pianoFacts = facts
        restrike()
    }

    /** The router's guard: the shorter of the piece's re-strike time and the settings' (see the class's notes). */
    private fun restrike() {
        val micros = minOf(Performance.restrikeMs(performance, pianoFacts) * MICROS_PER_MS, pieceRestrikeMicros)
        scheduler.submit { engine.router.restrikeMicros = micros }
    }

    /** The piece loaded is now one shaped with a re-strike time of [micros] ([Long.MAX_VALUE]: none is loaded). */
    private fun loaded(micros: Long) {
        pieceRestrikeMicros = micros
        restrike()
    }

    /** Live tempo, 25-200 %. */
    fun setTempo(pct: Int) = scheduler.submit { engine.setTempo(pct, it) }

    /** The tempo each new piece starts at. */
    fun setDefaultTempo(pct: Int) {
        defaultTempoPct = pct.coerceIn(PlaybackLimits.TempoPct)
    }

    /**
     * The silence before each piece starts, in milliseconds (0-5000; Piano › Playback). It is part of
     * the gap between two pieces, which is the longer of it and [AUTO_ADVANCE_DELAY_MS].
     */
    fun setPreRoll(ms: Int) {
        preRollMs = ms.coerceIn(PlaybackLimits.PreRollMs).toLong()
    }

    fun setTranspose(semitones: Int) = configure { copy(transpose = semitones.coerceIn(PlaybackLimits.Transpose)) }

    override fun setVelocity(pct: Int) = configure { copy(velocityPct = pct.coerceIn(PlaybackLimits.VelocityPct)) }

    fun setFold(fold: Boolean) = configure { copy(fold = fold) }

    fun setSkipDrums(skip: Boolean) = configure { copy(skipDrums = skip) }

    /** Stops, then waits until the stop sequence has been written. Blocks up to [timeoutMs]: for service teardown. A channel ends. */
    fun stopAndFlush(timeoutMs: Long): Boolean {
        setChannel(null)
        advanceJob?.cancel()
        dropLoad()
        markOnPlay = null
        return settle(timeoutMs) { engine.stop(it) }
    }

    /**
     * Nothing plays from now until [unlock] (a firmware update, v1.6 — M21): pieces, resume,
     * seek, Next and Previous, channels, the web panel and the Keys screen's keys are turned away,
     * and [reason] shows as the state's problem, where Now playing shows playback's problems. It
     * does not stop what plays: [stopQuietly] does.
     */
    fun lock(reason: String) {
        lockedFor = reason
        _state.update { it.copy(problem = reason) }
    }

    /** The lock is over; its problem line goes (a later problem stays). */
    fun unlock() {
        val reason = lockedFor ?: return
        lockedFor = null
        _state.update { if (it.problem == reason) it.copy(problem = null) else it }
    }

    /**
     * Stops (a channel ends, the Keys screen's keys let go), then waits off the main thread until
     * the stop sequence has been written to the piano, [timeoutMs] at most: before a firmware update.
     */
    suspend fun stopQuietly(timeoutMs: Long): Boolean {
        setChannel(null)
        advanceJob?.cancel()
        dropLoad()
        markOnPlay = null
        return withContext(io) { settle(timeoutMs) { engine.stop(it) } }
    }

    /**
     * A stop while a piece loads (v1.27 — M64): the load is dropped and the player empties as [forget] empties it, so the
     * next Play loads the queue's current afresh, never the engine's old piece, and nothing reads as loading for good (the
     * safety check's sweep waits for a load to end). A piece already loaded, waiting at its start or playing, stays.
     */
    private fun dropLoad() {
        val job = loadJob ?: return
        job.cancel()
        if (!_state.value.loading) return
        scheduler.submit {
            engine.eject()
            loadedId = null
        }
        loaded(Long.MAX_VALUE)
        _state.update { it.copy(loading = false, piece = null) }
    }

    /** Pauses, then waits (off the main thread) until the stop sequence has been written: before a user disconnect. */
    suspend fun pauseAndFlush(timeoutMs: Long): Boolean {
        advanceJob?.cancel()
        return withContext(io) { settle(timeoutMs) { engine.pause(it) } }
    }

    private fun settle(timeoutMs: Long, action: (Long) -> Unit): Boolean {
        val deadline = clock.nanoTime() + timeoutMs * NANOS_PER_MS
        if (!scheduler.submitAndWait(timeoutMs, action)) return false
        return link.flush(((deadline - clock.nanoTime()) / NANOS_PER_MS).coerceAtLeast(0L))
    }

    private fun command(action: (Long) -> Unit) {
        advanceJob?.cancel()
        scheduler.submit(action)
    }

    private fun configure(change: PlayerState.() -> PlayerState) {
        val s = _state.updateAndGet(change)
        scheduler.submit {
            engine.router.transpose = s.transpose
            engine.router.velocityPct = s.velocityPct
            engine.router.fold = s.fold
            engine.router.skipDrums = s.skipDrums
        }
        refinger()
    }

    /**
     * The fingering follows the keys played: when transpose or folding no longer match the ones the
     * piece's fingering was worked out for, it is worked out again on [compute] (meanwhile none shows).
     */
    private fun refinger() {
        val s = _state.value
        val piece = s.piece ?: return
        if (piece.fingersTranspose == s.transpose && piece.fingersFold == s.fold) return
        val hands = piece.handsOrNull ?: return
        val transpose = s.transpose
        val fold = s.fold
        val superseding = fingerJob?.isActive == true
        fingerJob?.cancel()
        fingerJob = scope.launch {
            if (superseding) delay(SETTLE_MS)   // the steps keep coming: work out only the last
            val fingers = withContext(compute) { fingersOf(piece.notes, hands, transpose, fold, checkpoint()) }
            _state.update { now ->
                val shown = now.piece
                if (shown == null || shown.notes !== piece.notes) now
                else now.copy(piece = shown.copy(fingers = fingers, fingersTranspose = transpose, fingersFold = fold))
            }
        }
    }

    private fun enqueue(pieceIds: List<Long>, change: (Queue) -> Queue): Boolean {
        if (pieceIds.isEmpty()) return false
        if (queue.current == null) {
            if (locked) return false
            // v1.20 — M54: they wait, the first loaded, for a Play after the quiet time; v1.26 — M61: or for the Play
            // the safety check lets go (one due, running or failed).
            if (quiet() || !gate.open) {
                waitLoaded(pieceIds)
                return false
            }
            play(pieceIds.first(), pieceIds)
            return true
        }
        setQueue(change(queue))
        return false
    }

    /** The channel playing, or none: seen at once. */
    private fun setChannel(channel: String?) {
        if (channel == null) channelUids = emptySet()
        _state.update { if (it.channel == channel) it else it.copy(channel = channel) }
    }

    /** The queue changed (and with [channel], the channel with it): the UI, the service and the media session see it at once. */
    private fun setQueue(changed: Queue, channel: String? = _state.value.channel) {
        queue = changed
        if (channel == null) channelUids = emptySet()
        val snapshot = changed.snapshot()
        _state.update { if (it.queue == snapshot && it.channel == channel) it else it.copy(queue = snapshot, channel = channel) }
    }

    private fun startCurrent(auto: Boolean = false, start: Boolean = true) {
        if (locked) return
        advanceJob?.cancel()
        val superseding = loadJob?.isActive == true
        loadJob?.cancel()
        val id = queue.current?.pieceId ?: return
        markOnPlay = null
        inARow = when {
            !start -> 0
            auto -> inARow + 1
            else -> 1
        }
        _state.update { it.copy(loading = true, problem = null, queue = queue.snapshot()) }
        loadJob = scope.launch {
            if (superseding) delay(SETTLE_MS)   // the taps keep coming: read and work out only the last
            val playable = try {
                withContext(io) { source.load(id) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                scheduler.submit {
                    engine.eject()
                    loadedId = null
                }
                loaded(Long.MAX_VALUE)
                _state.update { it.copy(loading = false, piece = null, problem = e.message ?: CANT_PLAY) }
                return@launch
            }
            val midi = playable.midi
            val tempo = defaultTempoPct
            val transpose = _state.value.transpose
            val fold = _state.value.fold
            val shaping = performance
            val facts = pianoFacts.copy(freeRepeats = profile.minOnsetGapMicros == 0L)
            val velocity = _state.value.velocityPct
            // The chords while the hands, then the fingering and what the piece sounds are worked out: a long
            // performance takes tens of milliseconds for each on a phone.
            val worked = withContext(compute) {
                coroutineScope {
                    val chords = async { chordsOf(midi, checkpoint()) }
                    val hands = handsOf(midi, checkpoint())
                    val fingers = fingersOf(midi.notes, hands, transpose, fold, checkpoint())
                    val played = performed(midi, hands, shaping, facts, tempo, velocity, checkpoint())
                    Worked(hands, fingers, chords.await(), played)
                }
            }
            val hands = worked.hands
            val fingers = worked.fingers
            val chords = worked.chords
            _state.update {
                it.copy(
                    loading = false,
                    piece = NowPlaying(
                        pieceId = playable.id,
                        title = playable.title,
                        composer = playable.composer,
                        composerKey = playable.composerKey,
                        durationMicros = midi.durationMicros,
                        notes = midi.notes,
                        tempoMap = midi.tempoMap,
                        barStartsMicros = midi.barStartsMicros,
                        keySignatures = midi.keySignatures,
                        timeSignatures = midi.timeSignatures,
                        hands = hands,
                        fingers = fingers,
                        fingersTranspose = transpose,
                        fingersFold = fold,
                        chords = chords,
                    ),
                )
            }
            refinger()   // transpose or folding changed while it loaded
            val preRoll = preRollMs * NANOS_PER_MS
            val played = worked.played
            loaded(if (facts.freeRepeats) Long.MAX_VALUE else Performance.restrikeMs(shaping, facts) * MICROS_PER_MS)
            scheduler.submit { now ->
                engine.load(played.piece, now, played.ceiling)   // M84: the notes held on let go in real time at the piano's limit
                engine.timing.kind = played.entry.words   // M88: the run's timing line says how the piece was made
                loadedId = id
                engine.setTempo(tempo, now)
                if (start) engine.play(now, preRoll)
            }
            if (start) withContext(io) { source.markPlayed(id) } else markOnPlay = id
        }
    }

    /**
     * The piece's hands; none if working them out fails (the score then splits the staves at middle C
     * and the waterfall fills every bar): a suggestion must never stop a piece from playing. Stops (by
     * [CancellationException]) at [checkpoint] once the piece is replaced.
     */
    private fun handsOf(midi: MidiPiece, checkpoint: () -> Unit): ByteArray = try {
        Hands.assign(midi.notes, midi.trackNames, midi.tempoMap, midi.timeSignatures, checkpoint)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ByteArray(0)
    } catch (e: OutOfMemoryError) {
        ByteArray(0)
    }

    /**
     * What [midi] sounds as [settings] and [facts] shape it ([Performance]; its notes, which the roll and the score draw,
     * stay the file's), starting at [tempoPct] through the router's [velocityPct], with the real-time limit of the notes
     * its pedal holds (M84); the file as it is if shaping fails: a way of playing must never stop a piece from playing.
     */
    private fun performed(
        midi: MidiPiece,
        hands: ByteArray,
        settings: PerformanceSettings,
        facts: PianoFacts,
        tempoPct: Int,
        velocityPct: Int,
        checkpoint: () -> Unit,
    ): Performed = try {
        Performance.perform(midi, hands.takeIf { it.size == midi.notes.size }, settings, facts, checkpoint, tempoPct, velocityPct)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Performed(midi)
    } catch (e: OutOfMemoryError) {
        Performed(midi)
    }

    /** What a piece's load works out off the main thread: the hands, the fingering, the chords, and what it sounds. */
    private class Worked(val hands: ByteArray, val fingers: ByteArray, val chords: ChordTrack, val played: Performed)

    /** The suggested fingering on the keys played at [transpose] and [fold]; none without hands or if it fails. */
    private fun fingersOf(notes: NoteList, hands: ByteArray, transpose: Int, fold: Boolean, checkpoint: () -> Unit): ByteArray {
        if (hands.size != notes.size || hands.isEmpty()) return ByteArray(0)
        return try {
            Fingering.assign(notes, hands, transpose, fold, checkpoint)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ByteArray(0)
        } catch (e: OutOfMemoryError) {
            ByteArray(0)
        }
    }

    /** The piece's chord names; none if finding them fails. */
    private fun chordsOf(midi: MidiPiece, checkpoint: () -> Unit): ChordTrack = try {
        Chords.detect(midi.notes, midi.tempoMap, midi.barStartsMicros, midi.timeSignatures, midi.keySignatures, checkpoint)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ChordTrack.Empty
    } catch (e: OutOfMemoryError) {
        ChordTrack.Empty
    }

    /** A checkpoint for the analyses running in this scope: it throws once the scope's job is cancelled. */
    private fun CoroutineScope.checkpoint(): () -> Unit {
        val context = coroutineContext
        return { context.ensureActive() }
    }

    /**
     * After a piece ends, whatever the queue says follows it (asked again then, as Up next or the
     * mode may have changed meanwhile): the next piece, or with Repeat one the same piece again
     * from the top, already loaded, without reading it again. One piece plays per Play (v1.26 — M61,
     * [MAX_IN_A_ROW]), so what follows loads and waits at its start for the next Play; the wait here
     * is what is left of 1.5 s after the pause before each piece, as when pieces followed by themselves.
     */
    private fun autoAdvance() {
        if (queue.afterEnd() == null) return
        advanceJob?.cancel()
        advanceJob = scope.launch {
            delay((AUTO_ADVANCE_DELAY_MS - preRollMs).coerceAtLeast(0L))
            val ended = queue.current ?: return@launch
            val after = queue.afterEnd() ?: return@launch
            val again = after.current?.uid == ended.uid
            if (inARow >= MAX_IN_A_ROW || quiet()) {
                // One piece per Play (v1.26 — M61; four in a row from v1.19), or a quiet time holds (v1.20 — M54): the
                // next piece waits, ready at its start, until a person plays it.
                inARow = 0
                if (again) {
                    markOnPlay = ended.pieceId
                    scheduler.submit { now -> engine.seek(0L, now) }
                } else {
                    setQueue(after)
                    startCurrent(auto = true, start = false)
                }
                return@launch
            }
            setQueue(after)
            if (again) restartCurrent(ended.pieceId) else startCurrent(auto = true)
        }
    }

    /** The piece that just ended plays again from its start, after the pause before each piece: the engine still has it. */
    private fun restartCurrent(pieceId: Long) {
        if (locked) return
        inARow += 1
        val preRoll = preRollMs * NANOS_PER_MS
        scheduler.submit { now ->
            engine.seek(0L, now)
            engine.play(now, preRoll)
        }
        scope.launch { withContext(io) { source.markPlayed(pieceId) } }
    }

    /**
     * A drop pauses a piece (the piano silences itself); coming back leaves Play to the person. A new
     * connection seen while still connected (a drop and a reconnection too quick to see), or the link
     * losing a packet, shows as a new epoch: playing, the piano is re-synced (silence, then the pedal).
     * Every new connection and new epoch begins with the stop sequence (v1.11 — M29), playing or not:
     * the piano may have kept a pedal from the old connection (the firmware stores the last CC64 and
     * presses it again after a disconnect), and nothing of it must outlive that connection.
     */
    private fun onLinkState(linkState: LinkState) {
        val connected = linkState is LinkState.Connected
        val epoch = (linkState as? LinkState.Connected)?.epoch
        if (connected != linkConnected) {
            if (!connected) silenceLive()   // the piano lets go on a drop; forget the Keys screen's keys too
            if (connected) {
                scheduler.submit { engine.connectedAnew(it) }
            } else if (state.value.status == PlaybackStatus.Playing && !railHolds()) {
                pause()   // the piano silences itself on a drop (with the power plug holding its notes, the hold pauses it)
            }
        } else if (connected && epoch != linkEpoch) {
            scheduler.submit { engine.connectedAnew(it) }
        }
        linkConnected = connected
        if (connected) linkEpoch = epoch
    }

    /** Scheduler thread, after every step: mirrors the engine into what the UI reads. */
    private fun publish() {
        sounded()
        val low = engine.router.activeLow
        val high = engine.router.activeHigh
        activeLow.set(low)
        activeHigh.set(high)
        _liveSustain.value = engine.router.liveSustainDown
        held?.let { tell ->
            val pedal = engine.router.sustainDown
            if (low != heldLow || high != heldHigh || pedal != heldPedal) {
                heldLow = low
                heldHigh = high
                heldPedal = pedal
                tell(low, high, pedal)
            }
        }
        val status = engine.status
        val running = status == PlaybackStatus.Playing
        val duration = engine.piece?.durationMicros ?: 0L
        val shown = position
        if (shown.anchorSongMicros != engine.anchorSongMicros || shown.anchorNanos != engine.anchorNanos ||
            shown.tempoPct != engine.tempoPct || shown.running != running || shown.durationMicros != duration ||
            shown.startMicros != engine.startMicros
        ) {
            position = PositionClock(engine.anchorSongMicros, engine.anchorNanos, engine.tempoPct, running, duration, engine.startMicros)
            _positionJumps.update { it + 1 }
        }
        if (status != shownStatus || engine.tempoPct != shownTempo) {
            shownStatus = status
            shownTempo = engine.tempoPct
            _state.update { it.copy(status = status, tempoPct = engine.tempoPct) }
        }
        if (engine.ended != shownEnded) {
            shownEnded = engine.ended
            if (shownEnded) scope.launch { autoAdvance() }
        }
        // Last, after what the UI reads: a run that just ended leaves its timing on the link's trail.
        engine.timing.take()?.let { run -> trail(timingLine(run)) }
        engine.liveTiming.take()?.let { run -> trail(liveLine(run)) }   // and a Live session, its keyboard's times (v1.11 — M29)
    }

    /**
     * Scheduler thread (v1.26 — M61): a piece sounds from when it begins to play until it ends, stops, leaves the engine
     * or gives way to another; then it is told once on [played], with how long it played (M82: the time between steps
     * while playing, so a pause is left out). A pause is not an end.
     */
    private fun sounded() {
        val now = clock.nanoTime()
        playingSince?.let { soundedNanos += now - it }
        playingSince = if (engine.status == PlaybackStatus.Playing) now else null
        val current = sounding
        val loaded = loadedId
        if (current != null && (engine.ended || engine.status == PlaybackStatus.Stopped || loaded != current)) {
            sounding = null
            _played.tryEmit(Played(current, ended = engine.ended && loaded == current, soundedMs = soundedNanos / NANOS_PER_MS))
        }
        if (sounding == null && engine.status == PlaybackStatus.Playing) {
            sounding = loaded
            soundedNanos = 0L
        }
        _pieceSounding.value = sounding != null || engine.status == PlaybackStatus.Playing   // M81
    }

    /**
     * The engine's timeline as last published, readable from any thread without allocating. While
     * playing, a frame reads between where this run began ([startMicros]: below zero during the pause
     * before a piece, down to minus the pause at the tempo) and the piece's end, so a frame timed a
     * moment before the anchor never shows a position the piece was not at; otherwise the held
     * position, never below zero.
     */
    private class PositionClock(
        val anchorSongMicros: Long,
        val anchorNanos: Long,
        val tempoPct: Int,
        val running: Boolean,
        val durationMicros: Long,
        val startMicros: Long,
    ) {
        fun at(nanos: Long): Long {
            if (!running) return anchorSongMicros.coerceIn(0L, durationMicros)
            val micros = anchorSongMicros + (nanos - anchorNanos) * tempoPct / 100_000L
            return maxOf(minOf(micros, durationMicros), minOf(startMicros, durationMicros))
        }

        companion object {
            val Zero = PositionClock(0L, 0L, 100, false, 0L, 0L)
        }
    }

    companion object {
        /**
         * A run's timing for the link's trail: how many events went out, the latest after its time, and
         * where in the piece that was ("at 1:23.4", so it can be set beside the log's other lines); M88: and how the
         * piece's notes are timed ("; on the grid", "; played"), when known. No title, no name.
         */
        fun timingLine(run: PlaybackTiming.Run): String {
            val tenths = run.latestAtMicros.coerceAtLeast(0) / 100_000
            val at = String.format(Locale.ROOT, "%d:%02d.%d", tenths / 600, tenths / 10 % 60, tenths % 10)
            return "Timing: ${run.events} events, the latest ${run.latestMicros / 1_000} ms after its time, at $at" + (run.kind?.let { "; $it" } ?: "")
        }

        /** A Live session's figures (v1.11 — M29): "Live: 412 notes, 2 ms median and 9 ms at most from the keyboard to the piano's queue". */
        fun liveLine(run: LiveTiming.Run): String =
            "Live: ${run.notes} note" + (if (run.notes == 1) "" else "s") +
                ", ${run.medianMs} ms median and ${run.worstMs} ms at most from the keyboard to the piano's queue"

        private const val AUTO_ADVANCE_DELAY_MS = 1_500L

        /**
         * At most this many pieces play one after another before the player waits for a person: one (v1.26 — M61,
         * Steven's choice: "the songs get annoying"; four from v1.19).
         */
        const val MAX_IN_A_ROW = 1
        private const val NANOS_PER_MS = 1_000_000L
        private const val MICROS_PER_MS = 1_000L
        private const val CANT_PLAY = "This piece can't be played."

        /** A start that replaces one still running waits this long first: a burst of taps settles on its last. */
        private const val SETTLE_MS = 150L

        /** The pieces that sounded, held for a slow listener (one comes a piece at a time). */
        private const val PLAYED_BUFFER = 16
    }
}
