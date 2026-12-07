// ============================================================================
//  Steven Piano - Android player for the self-playing acoustic piano
//  Copyright (c) 2026 Steven Jin <stevenjin20090101@gmail.com>
//  Original author & creator: Steven Jin.
//  Licensed under the MIT License (see LICENSE). This copyright and attribution
//  notice MUST be preserved in all copies or substantial portions of the work.
//  Authorship provenance (Ed25519 fingerprint): eab16a502f679465  - see PROVENANCE.md
// ============================================================================

package dev.stevenjin.stevenpiano.faces

import android.content.Context
import dev.stevenjin.stevenpiano.faces.store.DetectionRow
import dev.stevenjin.stevenpiano.faces.store.FaceRow
import dev.stevenjin.stevenpiano.faces.store.MergeRow
import dev.stevenjin.stevenpiano.faces.store.NotSameRow
import dev.stevenjin.stevenpiano.faces.store.PeopleDatabase
import dev.stevenjin.stevenpiano.faces.store.PersonRow
import dev.stevenjin.stevenpiano.faces.store.PlayRow
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId

/**
 * The people database and the people's files, in the faces process (M90). Names and features are never logged; what the
 * panel reads is built here as JSON and answered only to the panel's signed-in session (the main process checks that).
 */
class FacesStore(private val context: Context) {
    @Volatile
    private var db: PeopleDatabase = PeopleDatabase.open(context)
    private val dao get() = db.people()

    /** A label for the panel: the owner's name, else "Unknown #id". */
    fun label(row: PersonRow): String = row.name ?: unknown(row.id)

    fun persons(): List<PersonRow> = dao.persons()

    /** Everyone with their kept pictures, as the recogniser holds them. */
    fun known(): Map<Long, Known> {
        val pictures = dao.faces().groupBy { it.personId }
        return dao.persons().associate { p ->
            val theirs = pictures[p.id].orEmpty()
            p.id to Known(p.name != null, theirs.mapNotNull { FaceMath.fromBytes(it.feature) }.toMutableList(), theirs.maxOfOrNull { it.at } ?: 0L)
        }
    }

    fun notSame(): Set<PersonPair> = dao.notSame().map { PersonPair(it.a, it.b) }.toSet()

    fun newPerson(now: Long): Long = dao.insertPerson(PersonRow(createdAt = now, lastSeenAt = now))

    fun seen(personId: Long, now: Long) = dao.seen(personId, now)

    /** One more picture of [personId], with its crop. */
    fun keepFace(personId: Long, feature: FloatArray, crop: ByteArray, now: Long): Long {
        val id = dao.insertFace(FaceRow(personId = personId, feature = FaceMath.toBytes(feature), at = now))
        FacesFiles.writeAtomically(FacesFiles.crop(context, id), crop)
        return id
    }

    fun openDetection(personId: Long, now: Long, bench: Boolean, score: Float): Long =
        dao.insertDetection(DetectionRow(personId = personId, start = now, end = now, bench = bench, bestScore = score))

    fun extendDetection(id: Long, end: Long, bench: Boolean, score: Float) = dao.extendDetection(id, end, bench, score)

    fun snapshot(detectionId: Long, jpeg: ByteArray) = FacesFiles.writeAtomically(FacesFiles.snapshot(context, detectionId), jpeg)

    fun startPlay(pieceId: Long, title: String, origin: PlayOrigin, now: Long): Long =
        dao.insertPlay(PlayRow(pieceId = pieceId, title = title.take(TITLE_MAX), start = now, origin = origin.wire))

    fun endPlay(id: Long, now: Long, personId: Long?) = dao.endPlay(id, now, personId?.takeIf { dao.person(it) != null })

    fun keptApart(pair: PersonPair, reason: String, now: Long) = dao.insertNotSame(NotSameRow(pair.a, pair.b, reason, now))

    fun rename(id: Long, name: String?): Boolean = dao.rename(id, name?.trim()?.take(NAME_MAX)?.ifEmpty { null }) > 0

    fun setGreet(id: Long, on: Boolean): Boolean = dao.setGreet(id, on) > 0

    fun person(id: Long): PersonRow? = dao.person(id)

    /**
     * [from] joins [into]: their pictures, sightings, plays and "not the same" answers move to [into], who takes [from]'s
     * name and Greet tick when it has none; then [from] goes. Kept as history.
     */
    fun merge(from: Long, into: Long, automatic: Boolean, now: Long): Boolean {
        if (from == into) return false
        var done = false
        db.runInTransaction {
            val gone = dao.person(from) ?: return@runInTransaction
            val kept = dao.person(into) ?: return@runInTransaction
            dao.moveFaces(from, into)
            dao.moveDetections(from, into)
            dao.movePlays(from, into)
            for (row in dao.notSameOf(from)) {
                val other = if (row.a == from) row.b else row.a
                if (other != into) dao.insertNotSame(NotSameRow(minOf(other, into), maxOf(other, into), row.reason, row.at))
            }
            if (kept.name == null && gone.name != null) {
                dao.rename(into, gone.name)
                dao.setGreet(into, gone.greet)
            }
            dao.seen(into, gone.lastSeenAt)
            dao.deletePerson(from)
            dao.insertMerge(MergeRow(fromId = from, intoId = into, automatic = automatic, at = now))
            done = true
        }
        return done
    }

    /** One person gone, with their pictures, crops, sightings, snapshots and plays. */
    fun delete(id: Long): Boolean {
        val faces = dao.faceIds(id)
        val detections = dao.detectionIds(id)
        if (dao.deletePerson(id) == 0) return false
        faces.forEach { FacesFiles.crop(context, it).delete() }
        detections.forEach { FacesFiles.snapshot(context, it).delete() }
        return true
    }

    /** Everyone gone: the database file removed whole, and every crop and snapshot. Recordings stay (they expire by themselves). */
    @Synchronized
    fun deleteEveryone() {
        db.close()
        context.deleteDatabase(PeopleDatabase.NAME)
        FacesFiles.people(context).deleteRecursively()
        db = PeopleDatabase.open(context)
    }

    fun close() = db.close()

    // ---- The panel's reads ---------------------------------------------------------------------

    /** The People page: everyone, the most recently seen first, with their pictures' numbers and the look-alikes to ask about. */
    fun peopleJson(): String {
        val pictures = dao.faces().groupBy { it.personId }
        val persons = dao.persons()
        val known = known()
        val suggestions = Duplicates.suggestions(known, notSame())
        val people = JSONArray()
        for (p in persons.take(PEOPLE_MAX)) {
            people.put(
                JSONObject()
                    .put("id", p.id)
                    .put("name", p.name ?: JSONObject.NULL)
                    .put("label", label(p))
                    .put("greet", p.greet)
                    .put("createdAt", p.createdAt)
                    .put("lastSeen", p.lastSeenAt)
                    .put("faces", JSONArray(pictures[p.id].orEmpty().sortedByDescending { it.at }.map { it.id })),
            )
        }
        val asks = JSONArray()
        for (s in suggestions) asks.put(JSONObject().put("a", s.a).put("b", s.b).put("likeness", s.likeness.toDouble()))
        return JSONObject().put("people", people).put("total", persons.size).put("suggestions", asks).toString()
    }

    /** Visitors: visits and people per day for [days] days, and the latest sightings with who played and who passed by. */
    fun visitorsJson(days: Int, now: Long, zone: ZoneId): String {
        val since = now - days * DAY_MS
        val labels = dao.persons().associate { it.id to label(it) }
        val detections = dao.detectionsSince(since)
        val sightings = detections.map { Sighting(it.id, it.personId, it.start, it.end, it.bench) }
        val plays = dao.playsSince(since).map(::record)
        val perDay = JSONArray()
        for ((date, counts) in Visits.perDay(Visits.of(sightings), zone)) perDay.put(JSONObject().put("date", date.toString()).put("visits", counts.first).put("people", counts.second))
        val recent = JSONArray()
        for (s in sightings.sortedByDescending { it.start }.take(RECENT_MAX)) {
            recent.put(
                JSONObject()
                    .put("id", s.id)
                    .put("personId", s.personId)
                    .put("label", labels[s.personId] ?: unknown(s.personId))
                    .put("start", s.start)
                    .put("end", s.end)
                    .put("role", Visits.role(s, plays).wire)
                    .put("snapshot", FacesFiles.snapshot(context, s.id).isFile),
            )
        }
        return JSONObject().put("days", perDay).put("recent", recent).put("zone", zone.id).toString()
    }

    /** Played by: the latest plays and who played them; per person, their pieces, the most played first. */
    fun playedJson(): String {
        val labels = dao.persons().associate { it.id to label(it) }
        val plays = dao.plays(PLAYS_MAX)
        val list = JSONArray()
        for (p in plays) {
            list.put(
                JSONObject().put("id", p.id).put("pieceId", p.pieceId).put("title", p.title).put("start", p.start)
                    .put("end", p.end ?: JSONObject.NULL).put("origin", p.origin)
                    .put("personId", p.personId ?: JSONObject.NULL).put("label", p.personId?.let { labels[it] } ?: JSONObject.NULL),
            )
        }
        val byPerson = JSONArray()
        for ((person, theirs) in plays.filter { it.personId != null }.groupBy { it.personId!! }) {
            val pieces = JSONArray()
            for ((pieceId, times) in theirs.groupBy { it.pieceId }.entries.sortedByDescending { it.value.size }) {
                pieces.put(JSONObject().put("pieceId", pieceId).put("title", times.first().title).put("count", times.size).put("last", times.maxOf { it.start }))
            }
            byPerson.put(JSONObject().put("personId", person).put("label", labels[person] ?: unknown(person)).put("pieces", pieces))
        }
        return JSONObject().put("plays", list).put("people", byPerson).toString()
    }

    /** The greeting's pieces for [personId]: their most recent, then their most played, at most [count], no repeats. */
    fun piecesFor(personId: Long, count: Int = 3): LongArray {
        val theirs = dao.plays(PLAYS_MAX).filter { it.personId == personId }
        val recent = theirs.sortedByDescending { it.start }.map { it.pieceId }.distinct().take(2)
        val most = theirs.groupBy { it.pieceId }.entries.sortedByDescending { it.value.size }.map { it.key }
        return (recent + most).distinct().take(count).toLongArray()
    }

    private fun record(p: PlayRow) = PlayRecord(p.id, p.pieceId, p.title, p.start, p.end, PlayOrigin.of(p.origin), p.personId)

    companion object {
        const val NAME_MAX = 40
        const val TITLE_MAX = 200
        private const val PEOPLE_MAX = 500
        private const val RECENT_MAX = 60
        private const val PLAYS_MAX = 500
        private const val DAY_MS = 24 * 60 * 60_000L

        fun unknown(id: Long): String = "Unknown #$id"

        /** A day's start in [zone], for the panel's "today". */
        fun dayOf(ms: Long, zone: ZoneId): Long = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate().toEpochDay()
    }
}
