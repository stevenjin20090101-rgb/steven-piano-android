// ============================================================================
//  Steven Piano - Android player for the self-playing acoustic piano
//  Copyright (c) 2026 Steven Jin <stevenjin20090101@gmail.com>
//  Original author & creator: Steven Jin.
//  Licensed under the MIT License (see LICENSE). This copyright and attribution
//  notice MUST be preserved in all copies or substantial portions of the work.
//  Authorship provenance (Ed25519 fingerprint): eab16a502f679465  - see PROVENANCE.md
// ============================================================================

package dev.stevenjin.stevenpiano.faces

import java.time.ZoneId

/** What a greeting carries to the tablet's screen: the person, their name (a ticked person's alone) and their pieces. */
class Greeting(val personId: Long, val name: String, val pieces: LongArray)

/**
 * One look at a frame (M90), on the faces process's look thread only: the faces found ([OnnxFaces]), matched by Palm's
 * rules ([Recognizer]), and what follows from them kept in [store]: new people, kept pictures, sightings with their best
 * snapshot, who is at the bench while a piece plays, faces seen together (never merged), automatic merges, and the
 * greeting ([Greeter]). Motion and faces mark the minute as worth keeping ([activity]).
 */
class FaceEngine(
    private val store: FacesStore,
    private val greet: (Greeting) -> Unit,
    private val activity: (minute: Long, faces: Boolean, thumb: () -> ByteArray) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val recognizer = Recognizer { store.newPerson(clock()) }
    private val greeter = Greeter()
    private val motion = Motion()
    private var names = HashMap<Long, String>()
    private var greetable = HashSet<Long>()
    private var keptApart = HashSet<PersonPair>()
    private var loaded = false

    /** The open sighting of each person: its row, when it was last extended, its best score, and when its snapshot was last taken. */
    private class Open(val id: Long, var end: Long, var bench: Boolean, var best: Float, var snapAt: Long)

    private val open = HashMap<Long, Open>()

    /** The piece playing while the camera is on: its row, where it was started, and who was seen at the bench how often. */
    private class Playing(val id: Long, val origin: PlayOrigin, val bench: HashMap<Long, Int> = HashMap())

    private var playing: Playing? = null
    private var lastMergeCheck = 0L

    @Volatile
    var greetOn = false

    @Volatile
    var latest: List<LiveBox> = emptyList()
        private set

    private var rgb = IntArray(0)
    private var luma = ByteArray(0)

    /** Reads everyone from the database (at the first look, and after the panel changed people). */
    fun reload() {
        recognizer.people.clear()
        recognizer.people.putAll(store.known())
        refreshNames()
        keptApart = HashSet(store.notSame())
        recognizer.reset()
        open.clear()
        loaded = true
    }

    private fun refreshNames() {
        val persons = store.persons()
        names = HashMap(persons.filter { it.name != null }.associate { it.id to it.name!! })
        greetable = HashSet(persons.filter { it.greet && it.name != null }.map { it.id })
        for (p in persons) recognizer.people[p.id]?.let { k -> if (k.named != (p.name != null)) recognizer.people[p.id] = Known(p.name != null, k.pictures, k.lastKeptAt) }
    }

    /** A person renamed or ticked on the panel. */
    fun changed() = refreshNames()

    /** The owner said two people are not the same. */
    fun keptApart(pair: PersonPair) {
        keptApart.add(pair)
    }

    fun merged(from: Long, into: Long) {
        recognizer.merged(from, into)
        open.remove(from)
        greeter.forget(from)
        refreshNames()
        keptApart = HashSet(store.notSame())
    }

    fun deleted(id: Long) {
        recognizer.forget(id)
        open.remove(id)
        greeter.forget(id)
        playing?.bench?.remove(id)
        refreshNames()
    }

    fun deletedEveryone() {
        reload()
        playing = null
    }

    fun stopped() {
        recognizer.reset()
        motion.reset()
        open.clear()
        latest = emptyList()
    }

    fun playStarted(pieceId: Long, title: String, origin: PlayOrigin) {
        playEnded()
        playing = Playing(store.startPlay(pieceId, title, origin, clock()), origin)
    }

    fun playEnded() {
        val p = playing ?: return
        playing = null
        store.endPlay(p.id, clock(), if (p.origin == PlayOrigin.TABLET) Visits.player(p.bench) else null)
    }

    /** One look at [frame], turned [rotation] degrees, through [onnx]. Returns the faces' boxes for the live view. */
    fun look(frame: Frame, rotation: Int, onnx: OnnxFaces) {
        if (!loaded) reload()
        val now = clock()
        val pixels = frame.width * frame.height
        if (rgb.size != pixels) {
            rgb = IntArray(pixels)
            luma = ByteArray(pixels)
        }
        val moved = motion.moved(frame.y, frame.width, frame.height, frame.width)
        val (w, h) = frame.toRgb(rotation, rgb, luma)
        val boxes = onnx.detect(rgb, w, h).filter { it.w >= Recognizer.IGNORE_BELOW }
        val seen = boxes.map { box ->
            val crop = FaceAlign.crop(rgb, w, h, FaceAlign.transform(box.landmarks))
            Seen(box, onnx.feature(crop), Sharpness.of(luma, w, h, w, box))
        }
        val matches = recognizer.look(seen, now)
        val day = FacesStore.dayOf(now, ZoneId.systemDefault())
        for (m in matches) {
            val person = m.personId ?: continue
            val bench = m.seen.box.w >= BENCH_MIN_WIDTH
            if (m.keep) store.keepFace(person, m.seen.feature, Pictures.crop(rgb, w, h, m.seen.box), now)
            store.seen(person, now)
            sighting(person, now, bench, m.seen.box.score, w, h)
            if (bench && m.strong) playing?.let { p -> p.bench[person] = (p.bench[person] ?: 0) + 1 }
            val name = names[person]
            if (greeter.look(person, bench && m.strong, person in greetable, greetOn, now, day) && name != null) {
                greet(Greeting(person, name, store.piecesFor(person)))
            }
        }
        // Two people in one frame are never the same person.
        val people = matches.mapNotNull { it.personId }.distinct()
        for (i in people.indices) for (j in i + 1 until people.size) {
            val pair = PersonPair.of(people[i], people[j])
            if (keptApart.add(pair)) store.keptApart(pair, FRAME, now)
        }
        if (matches.any { it.created } || now - lastMergeCheck > MERGE_CHECK_MS) {
            lastMergeCheck = now
            mergeDuplicates(now)
        }
        open.entries.removeAll { now - it.value.end > Visits.EXTEND_MS }
        latest = matches.map { m -> LiveBox(m.seen.box, m.personId?.let { names[it] ?: FacesStore.unknown(it) }, m.personId?.let { it in names } == true) }
        if (moved || matches.isNotEmpty()) {
            activity(now / MinuteRecorder.MINUTE_MS, matches.isNotEmpty()) { Pictures.scaled(rgb, w, h, THUMB_PX, 70) }
        }
    }

    /** Extends [person]'s open sighting or opens one; its snapshot (at most 480 px) is the best-scored look, renewed at most every 5 s. */
    private fun sighting(person: Long, now: Long, bench: Boolean, score: Float, w: Int, h: Int) {
        val o = open[person]
        if (o != null && now - o.end <= Visits.EXTEND_MS) {
            o.end = now
            o.bench = o.bench || bench
            val better = score > o.best
            if (better) o.best = score
            store.extendDetection(o.id, now, o.bench, o.best)
            if (better && now - o.snapAt >= SNAPSHOT_EVERY_MS) {
                o.snapAt = now
                store.snapshot(o.id, Pictures.scaled(rgb, w, h, SNAPSHOT_PX))
            }
            return
        }
        val id = store.openDetection(person, now, bench, score)
        open[person] = Open(id, now, bench, score, now)
        store.snapshot(id, Pictures.scaled(rgb, w, h, SNAPSHOT_PX))
    }

    /** Palm's automatic merges, one pair at a time, while any qualify. */
    private fun mergeDuplicates(now: Long) {
        repeat(MERGES_PER_CHECK) {
            val (from, into) = Duplicates.nextMerge(recognizer.people, keptApart) ?: return
            if (!store.merge(from, into, automatic = true, now = now)) return
            merged(from, into)
        }
    }

    companion object {
        /**
         * At the bench: a face at least this wide in a 640-px frame. The tablet sits on the music desk facing the bench, so
         * someone seated is about 60 cm away (a face well over 100 px); someone walking past, 2 m or more (under 50 px).
         */
        const val BENCH_MIN_WIDTH = 80f
        const val SNAPSHOT_PX = 480
        const val THUMB_PX = 160
        const val SNAPSHOT_EVERY_MS = 5_000L
        const val MERGE_CHECK_MS = 60_000L
        const val MERGES_PER_CHECK = 5
        const val FRAME = "frame"
    }
}
