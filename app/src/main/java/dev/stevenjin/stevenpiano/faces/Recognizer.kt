// ============================================================================
//  Steven Piano - Android player for the self-playing acoustic piano
//  Copyright (c) 2026 Steven Jin <stevenjin20090101@gmail.com>
//  Original author & creator: Steven Jin.
//  Licensed under the MIT License (see LICENSE). This copyright and attribution
//  notice MUST be preserved in all copies or substantial portions of the work.
//  Authorship provenance (Ed25519 fingerprint): eab16a502f679465  - see PROVENANCE.md
// ============================================================================

package dev.stevenjin.stevenpiano.faces

import kotlin.math.abs
import kotlin.math.hypot

/** One face of a look, ready to match: its box, its feature (unit length) and how sharp it is ([Sharpness]). */
class Seen(val box: FaceBox, val feature: FloatArray, val sharpness: Double)

/**
 * What a look made of one face: whose it is ([personId], null while no one), its own likeness to that person's closest
 * picture ([score]; the best anyone's when no one), whether the person was learned on this look ([created]) and whether the
 * face is kept as one of the person's pictures ([keep], always with [created]).
 */
class Match(val seen: Seen, val personId: Long?, val score: Float, val created: Boolean, val keep: Boolean) {
    /** A look of the person's own at Palm's naming line. */
    val strong: Boolean get() = personId != null && score >= Recognizer.NAME
}

/** A person the recogniser knows: named by the owner or not yet, and the pictures (features) kept of them. */
class Known(val named: Boolean, val pictures: MutableList<FloatArray>, var lastKeptAt: Long = 0L) {
    fun closest(feature: FloatArray): Float = FaceMath.closest(feature, pictures)
}

/**
 * Who is in front of the camera (M90): Palm's rules, with Palm's numbers, which were tuned on real faces.
 *
 * - A face is someone's when its closest stored picture of them is at least [NAME] (0.50).
 * - A face where a followed person was stays theirs at [HOLD] (0.30) with no break (seen within [UNBROKEN_MS] and
 *   [UNBROKEN_LOOKS], and only if they had a look of their own at [NAME] within [STRONG_WITHIN_MS]), at [HOLD_AFTER_BREAK]
 *   (0.40) after one; it goes to someone else only with a [LEAD] (0.10) over them. One face claims one track, and one
 *   person, per look.
 * - Someone new is learned ([newId], "Unknown #N") after [NEW_LOOKS] (3) looks running in the same place whose mean
 *   matches no one, each look's face at least [NEW_MIN_WIDTH] px wide, scored [NEW_MIN_SCORE] by the detector and
 *   [NEW_MIN_SHARPNESS] sharp. Faces under [IGNORE_BELOW] px are not looked at.
 * - A person keeps at most [KEEP_MAX] pictures, one more at most every [KEEP_EVERY_MS], only when it is less than
 *   [KEEP_ALIKE] like those kept, and only when the face is surely theirs: [KEEP_CLOSEST] to their closest, [LEAD] ahead
 *   of anyone else, [KEEP_MEAN] to their mean. That stops a person drifting into someone else through a chain of pictures.
 */
class Recognizer(private val newId: () -> Long) {
    /** Everyone known, by id; the engine loads it from the people database and keeps it in step. */
    val people = HashMap<Long, Known>()

    private class Track(var box: FaceBox, var lastSeen: Long, var lastLook: Long, var personId: Long?, var lastStrongAt: Long) {
        val run = ArrayList<FloatArray>()
    }

    private val tracks = ArrayList<Track>()
    private var looks = 0L

    /** A person gone (deleted, or merged away): their tracks forget them. */
    fun forget(personId: Long) {
        people.remove(personId)
        for (t in tracks) if (t.personId == personId) t.personId = null
    }

    /** [from] merged into [into]: their pictures and tracks are [into]'s now. */
    fun merged(from: Long, into: Long) {
        val gone = people.remove(from)
        val kept = people[into]
        if (gone != null && kept != null) kept.pictures += gone.pictures
        for (t in tracks) if (t.personId == from) t.personId = into
    }

    /** Every track dropped (the camera stopped, or the people were all deleted). */
    fun reset() {
        tracks.clear()
    }

    /** One look at [faces] at [now] (ms). */
    fun look(faces: List<Seen>, now: Long): List<Match> {
        looks++
        tracks.removeAll { now - it.lastSeen > TRACK_KEEP_MS }
        val claimedTracks = HashSet<Track>()
        val claimedPeople = HashSet<Long>()
        val matches = ArrayList<Match>()
        for (face in faces.filter { it.box.w >= IGNORE_BELOW }.sortedByDescending { it.box.w * it.box.h }) {
            val scores = HashMap<Long, Float>(people.size)
            for ((id, known) in people) scores[id] = known.closest(face.feature)
            fun bestFree(except: Long? = null): Pair<Long, Float>? =
                scores.entries.filter { it.key != except && it.key !in claimedPeople }.maxByOrNull { it.value }?.let { it.key to it.value }

            val track = tracks.filter { it !in claimedTracks && samePlace(it.box, face.box) }
                .minByOrNull { hypot(it.box.centreX - face.box.centreX, it.box.centreY - face.box.centreY) }
            val followed = track?.personId?.takeIf { it in people && it !in claimedPeople }
            var person: Long? = null
            if (track != null && followed != null) {
                val own = scores.getValue(followed)
                val unbroken = now - track.lastSeen <= UNBROKEN_MS && looks - track.lastLook <= UNBROKEN_LOOKS
                val hold = if (unbroken && now - track.lastStrongAt <= STRONG_WITHIN_MS) HOLD else HOLD_AFTER_BREAK
                val other = bestFree(except = followed)
                person = when {
                    other != null && other.second >= NAME && other.second >= own + LEAD -> other.first
                    own >= hold -> followed
                    else -> null
                }
            } else {
                bestFree()?.let { if (it.second >= NAME) person = it.first }
            }

            val t = track ?: Track(face.box, now, looks, null, 0L).also { tracks += it }
            val running = track != null && looks - t.lastLook == 1L
            if (person != t.personId || !running) t.run.clear()
            t.box = face.box
            t.lastSeen = now
            t.lastLook = looks
            t.personId = person
            claimedTracks += t

            var created = false
            var keep = false
            if (person == null) {
                if (good(face)) t.run += face.feature else t.run.clear()
                if (t.run.size >= NEW_LOOKS) {
                    val mean = FaceMath.mean(t.run)
                    t.run.clear()
                    val known = people.entries.filter { it.key !in claimedPeople }.map { it.key to it.value.closest(mean) }
                        .maxByOrNull { it.second }?.takeIf { it.second >= NAME }?.first
                    if (known != null) {
                        person = known
                    } else {
                        val id = newId()
                        people[id] = Known(named = false, pictures = mutableListOf(face.feature), lastKeptAt = now)
                        scores[id] = 1f
                        person = id
                        created = true
                        keep = true
                    }
                    t.personId = person
                }
            } else {
                keep = keeps(people.getValue(person), person, face, scores, now)
            }
            val score = person?.let { scores.getValue(it) } ?: (scores.values.maxOrNull() ?: 0f)
            if (person != null) {
                claimedPeople += person
                if (score >= NAME) t.lastStrongAt = now
            }
            if (keep && !created) people.getValue(person!!).apply {
                pictures += face.feature
                lastKeptAt = now
            }
            matches += Match(face, person, score, created, keep)
        }
        return matches
    }

    /** Whether [face], [person]'s, is kept as one more picture of them (the class's rules). */
    private fun keeps(known: Known, person: Long, face: Seen, scores: Map<Long, Float>, now: Long): Boolean {
        if (!good(face) || known.pictures.size >= KEEP_MAX || now - known.lastKeptAt < KEEP_EVERY_MS) return false
        val own = scores.getValue(person)
        val others = scores.filterKeys { it != person }.values.maxOrNull() ?: -1f
        return own >= KEEP_CLOSEST && own < KEEP_ALIKE && own - others >= LEAD &&
            FaceMath.cosine(face.feature, FaceMath.mean(known.pictures)) >= KEEP_MEAN
    }

    private fun good(face: Seen): Boolean =
        face.box.w >= NEW_MIN_WIDTH && face.box.score >= NEW_MIN_SCORE && face.sharpness >= NEW_MIN_SHARPNESS

    companion object {
        const val NAME = 0.50f
        const val HOLD = 0.30f
        const val HOLD_AFTER_BREAK = 0.40f
        const val LEAD = 0.10f
        const val UNBROKEN_MS = 2_000L
        const val UNBROKEN_LOOKS = 3L
        const val STRONG_WITHIN_MS = 10_000L
        const val NEW_LOOKS = 3
        const val NEW_MIN_WIDTH = 56f
        const val NEW_MIN_SCORE = 0.90f
        const val NEW_MIN_SHARPNESS = 35.0
        const val IGNORE_BELOW = 36f
        const val KEEP_MAX = 12
        const val KEEP_EVERY_MS = 20_000L
        const val KEEP_ALIKE = 0.80f
        const val KEEP_CLOSEST = 0.55f
        const val KEEP_MEAN = 0.40f

        /** A track no face has come back to for this long is dropped. */
        const val TRACK_KEEP_MS = 10_000L

        /**
         * The same place: centres within half the larger face's width, and sizes within 1.5 times each other. Palm's
         * exact test wasn't reported; this one follows a face that moves at a walk between two looks half a second apart.
         */
        fun samePlace(a: FaceBox, b: FaceBox): Boolean {
            val larger = maxOf(a.w, b.w)
            val ratio = if (a.w <= 0f || b.w <= 0f) 0f else maxOf(a.w, b.w) / minOf(a.w, b.w)
            return hypot(a.centreX - b.centreX, a.centreY - b.centreY) <= larger * 0.5f && ratio <= 1.5f && abs(a.w - b.w) < larger
        }
    }
}
