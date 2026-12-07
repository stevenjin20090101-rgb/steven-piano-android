// ============================================================================
//  Steven Piano - Android player for the self-playing acoustic piano
//  Copyright (c) 2026 Steven Jin <stevenjin20090101@gmail.com>
//  Original author & creator: Steven Jin.
//  Licensed under the MIT License (see LICENSE). This copyright and attribution
//  notice MUST be preserved in all copies or substantial portions of the work.
//  Authorship provenance (Ed25519 fingerprint): eab16a502f679465  - see PROVENANCE.md
// ============================================================================

package dev.stevenjin.stevenpiano.web

import dev.stevenjin.stevenpiano.web.WebServer.Access
import dev.stevenjin.stevenpiano.web.WebServer.Call
import dev.stevenjin.stevenpiano.web.WebServer.Route
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.Method
import fi.iki.elonen.NanoHTTPD.Response
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.time.LocalDate
import java.util.Base64

/**
 * The People page's and Settings › Camera's routes (M90). Every one is READ or WRITE: a signed-in session only, on the
 * panel's own address or through the relay, never the guests' listener, the request page or its poster. Names, crops,
 * snapshots, the live view and recordings are answered to nothing else.
 *
 * - The live view streams (MJPEG, up to ten frames a second, one viewer at a time, five minutes at most) on the tablet's
 *   own address alone; through the relay it is a still at a time ([STILL]), which the page asks for every few seconds
 *   while it's visible, and for five minutes until "Keep watching": the relay's requests are counted against the
 *   Cloudflare account's free daily allowance, and the relay carries whole answers of at most 16 MB.
 * - A recorded minute is one MP4 of about 4.5-7 MB: byte ranges on the tablet's own address; through the relay (which
 *   passes no Range) the whole file in one answer.
 */
internal fun WebServer.facesRoutes(): List<Route> = listOf(
    Route(Method.GET, Regex("/api/faces"), Access.READ, "/api/faces") { faces { f -> json(f.status()) } },
    Route(Method.GET, Regex(LIVE), Access.READ, "/api/faces/live.mjpg", timed = false) { call -> live(call) },
    Route(Method.GET, Regex(STILL), Access.READ, "/api/faces/still") { still() },
    Route(Method.GET, Regex("/api/faces/people"), Access.READ, "/api/faces/people") { faces { f -> answered(f.people()) } },
    Route(Method.GET, Regex("/api/faces/visitors"), Access.READ, "/api/faces/visitors?days=14") { call ->
        faces { f ->
            val days = call.param("days")?.let { it.toIntOrNull()?.takeIf { n -> n in 1..MAX_DAYS } ?: throw ApiError(400, "field", "days must be from 1 to $MAX_DAYS.") } ?: DEFAULT_DAYS
            answered(f.visitors(days))
        }
    },
    Route(Method.GET, Regex("/api/faces/played"), Access.READ, "/api/faces/played") { faces { f -> answered(f.played()) } },
    Route(Method.GET, Regex("/api/faces/recordings"), Access.READ, "/api/faces/recordings?day=2026-12-06") { call ->
        faces { f ->
            val day = call.param("day")?.let { raw ->
                raw.takeIf { DATE.matches(it) }?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: throw ApiError(400, "field", "day must be a date, YYYY-MM-DD.")
            }
            json(f.recordings(day))
        }
    },
    Route(Method.GET, Regex("/api/art/faces/face/(\\d{1,18})"), Access.READ, "/api/art/faces/face/1") { call -> picture(FaceFile.FACE, call) },
    Route(Method.GET, Regex("/api/art/faces/snapshot/(\\d{1,18})"), Access.READ, "/api/art/faces/snapshot/1") { call -> picture(FaceFile.SNAPSHOT, call) },
    Route(Method.GET, Regex("/api/art/faces/thumb/(\\d{1,12})"), Access.READ, "/api/art/faces/thumb/29000000") { call -> picture(FaceFile.THUMB, call) },
    Route(Method.GET, Regex("/api/art/faces/minute/(\\d{1,12})\\.mp4"), Access.READ, "/api/art/faces/minute/29000000.mp4", timed = false) { call -> minute(call) },

    Route(Method.PUT, Regex("/api/faces/settings"), Access.WRITE, "/api/faces/settings") { call ->
        faces { f ->
            val body = call.body()
            WebApi.onlyKeys(body, setOf("camera", "greet"))
            val camera = flag(body, "camera")
            val greet = flag(body, "greet")
            camera?.let { on -> f.setCamera(on)?.let { return@faces refuse(409, "not-allowed", it) } }
            greet?.let { f.setGreet(it) }
            noContent()
        }
    },
    Route(Method.PUT, Regex("/api/faces/people/(\\d{1,18})"), Access.WRITE, "/api/faces/people/1") { call ->
        faces { f ->
            val body = call.body()
            WebApi.onlyKeys(body, setOf("name", "greet"))
            val rename = body.has("name")
            val name = if (rename) personName(body) else null
            val greet = flag(body, "greet")
            if (!rename && greet == null) throw ApiError(400, "field", "Give name or greet.")
            changed(f.person(call.groups[0].toLong(), rename, name, greet))
        }
    },
    Route(Method.POST, Regex("/api/faces/people/(\\d{1,18})/merge"), Access.WRITE, "/api/faces/people/1/merge") { call ->
        faces { f ->
            val body = call.body()
            WebApi.onlyKeys(body, setOf("into"))
            changed(f.merge(call.groups[0].toLong(), WebApi.id(body, "into")))
        }
    },
    Route(Method.POST, Regex("/api/faces/people/(\\d{1,18})/not-same"), Access.WRITE, "/api/faces/people/1/not-same") { call ->
        faces { f ->
            val body = call.body()
            WebApi.onlyKeys(body, setOf("other"))
            changed(f.notSame(call.groups[0].toLong(), WebApi.id(body, "other")))
        }
    },
    Route(Method.POST, Regex("/api/faces/people/(\\d{1,18})/delete"), Access.WRITE, "/api/faces/people/1/delete") { call ->
        faces { f -> changed(f.delete(call.groups[0].toLong())) }
    },
    // Delete everyone: the whole people database and every crop and snapshot, once the session has confirmed it's you.
    Route(Method.POST, Regex("/api/faces/delete-everyone"), Access.WRITE, "/api/faces/delete-everyone") { call ->
        faces { f -> needsConfirm(call) ?: changed(f.deleteEveryone()) }
    },
)

/** [answer] with the camera's panel; 404 first, before anything of the request is read, in an app without the camera. */
private suspend fun WebServer.faces(answer: suspend (FacesPanel) -> Response): Response {
    val f = backend.faces() ?: return notFound()
    return answer(f)
}

/** A read the faces process answered, or 503 when it didn't in time. */
private fun WebServer.answered(body: JSONObject?): Response = body?.let { json(it) } ?: busy()

/** A change: 204 done, 404 no such person, 503 the faces process didn't answer. */
private fun WebServer.changed(ok: Boolean?): Response = when (ok) {
    true -> noContent()
    false -> notFound()
    null -> busy()
}

private fun WebServer.busy(): Response = refuse(503, "camera-busy", "The camera's process didn't answer. Try again.")

private fun flag(body: JSONObject, key: String): Boolean? {
    if (!body.has(key)) return null
    return body.opt(key) as? Boolean ?: throw ApiError(400, "field", "$key must be true or false.")
}

/** A person's name as the owner typed it: at most 40 characters, no control characters; empty or null takes the name away. */
private fun personName(body: JSONObject): String? {
    if (body.isNull("name")) return null
    val raw = body.opt("name") as? String ?: throw ApiError(400, "field", "name must be text.")
    val name = raw.trim()
    if (name.codePointCount(0, name.length) > NAME_MAX) throw ApiError(400, "range", "A name can be $NAME_MAX characters at most.")
    if (name.any { Character.isISOControl(it) }) throw ApiError(400, "field", "A name can't hold control characters.")
    return name.ifEmpty { null }
}

/** The live view as MJPEG, on the tablet's own address alone, one viewer at a time, five minutes at most. */
private fun WebServer.live(call: Call): Response {
    val f = backend.faces() ?: return notFound()
    if (!f.running()) return refuse(409, "camera-off", "The camera is off.")
    if (call.edge.relayed) return refuse(409, "relayed", "Over the internet the live view shows a still every few seconds.")
    if (!f.tryWatch()) return refuse(409, "watching", "Someone else is watching the live view. Try again in a moment.")
    val stream = MjpegStream(f, System.currentTimeMillis() + LIVE_MAX_MS)
    return NanoHTTPD.newChunkedResponse(Response.Status.OK, "multipart/x-mixed-replace; boundary=$BOUNDARY", stream)
        .also { it.addHeader("Cache-Control", "no-store") }
}

/** One still of the live view, its boxes and names drawn in, as a data address: one request a still, which the relay counts. */
private suspend fun WebServer.still(): Response = faces { f ->
    if (!f.running()) return@faces refuse(409, "camera-off", "The camera is off.")
    val frame = f.frame(0, STILL_WAIT_MS) ?: return@faces busy()
    json(
        JSONObject()
            .put("image", "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(frame.jpeg))
            .put("seq", frame.seq)
            .put("at", frame.at),
    )
}

/** A face's crop, a sighting's snapshot or a minute's thumbnail: JPEG, by number; never kept by the browser (a face stays on the tablet). */
private fun WebServer.picture(kind: FaceFile, call: Call): Response {
    val f = backend.faces() ?: return notFound()
    val file = f.file(kind, call.groups[0].toLong()) ?: return notFound()
    val bytes = try {
        if (file.length() > MAX_PICTURE) return notFound()
        file.readBytes()
    } catch (e: java.io.IOException) {
        return notFound()   // deleted between the look and the read
    }
    return bytesResponse(Response.Status.OK, "image/jpeg", bytes).also { it.addHeader("Cache-Control", "private, no-store") }
}

/** A recorded minute: the whole MP4, or (on the tablet's own address, where browsers ask) the byte range asked for. */
private fun WebServer.minute(call: Call): Response {
    val f = backend.faces() ?: return notFound()
    val file = f.file(FaceFile.VIDEO, call.groups[0].toLong())?.takeIf { it.isFile } ?: return notFound()
    val total = file.length()
    val range = call.session.headers["range"]?.let { parseRange(it, total) }
    val response = when {
        range == null -> fileResponse(Response.Status.OK, file, 0, total)
        range.first > range.last -> refuse(416, "range", "That part of the recording doesn't exist.").also { it.addHeader("Content-Range", "bytes */$total") }
        else -> fileResponse(Response.Status.PARTIAL_CONTENT, file, range.first, range.last - range.first + 1)
            .also { it.addHeader("Content-Range", "bytes ${range.first}-${range.last}/$total") }
    }
    response.addHeader("Accept-Ranges", "bytes")
    return response
}

private fun fileResponse(status: Response.Status, file: File, offset: Long, length: Long): Response =
    NanoHTTPD.newFixedLengthResponse(status, "video/mp4", FilePart(file, offset, length), length)
        .also { it.addHeader("Cache-Control", "private, no-store") }

/** [length] bytes of [file] from [offset], closing the file when the answer is done with it. */
private class FilePart(file: File, offset: Long, private var left: Long) : InputStream() {
    private val input = FileInputStream(file).also { it.channel.position(offset) }

    override fun read(): Int {
        if (left <= 0) return -1
        val b = input.read()
        if (b >= 0) left--
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (left <= 0) return -1
        val n = input.read(b, off, minOf(len.toLong(), left).toInt())
        if (n > 0) left -= n
        return n
    }

    override fun close() = input.close()
}

/** `bytes=a-b`, `bytes=a-` or `bytes=-n` within [total]; null for anything else (the whole file is answered). */
internal fun parseRange(header: String, total: Long): LongRange? {
    val m = RANGE.matchEntire(header.trim()) ?: return null
    val (a, b) = m.destructured
    return when {
        a.isEmpty() && b.isEmpty() -> null
        a.isEmpty() -> {
            val n = b.toLongOrNull() ?: return null
            if (n <= 0) return null
            maxOf(0, total - n)..(total - 1)
        }
        else -> {
            val start = a.toLongOrNull() ?: return null
            val end = (if (b.isEmpty()) total - 1 else b.toLongOrNull() ?: return null).coerceAtMost(total - 1)
            if (start >= total) LongRange(1, 0) else start..end
        }
    }
}

/**
 * The live view's MJPEG body: each frame as one part, paced at ten a second at most, until [until], the camera stops
 * or the viewer leaves (NanoHTTPD closes the stream, which frees the one viewer's place).
 */
internal class MjpegStream(private val faces: FacesPanel, private val until: Long, private val clock: () -> Long = System::currentTimeMillis) : InputStream() {
    private var current = ByteArray(0)
    private var pos = 0
    private var seq = 0L
    private var lastAt = 0L
    private var closed = false

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (pos >= current.size && !next()) return -1
        val n = minOf(len, current.size - pos)
        System.arraycopy(current, pos, b, off, n)
        pos += n
        return n
    }

    private fun next(): Boolean {
        var misses = 0
        while (!closed && clock() < until) {
            val wait = lastAt + FRAME_EVERY_MS - clock()
            if (wait > 0) Thread.sleep(wait)
            val frame = faces.frame(seq, FRAME_WAIT_MS)
            if (frame == null) {
                if (++misses >= MAX_MISSES || !faces.running()) return false
                continue
            }
            val head = "--$BOUNDARY\r\nContent-Type: image/jpeg\r\nContent-Length: ${frame.jpeg.size}\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
            current = head + frame.jpeg + "\r\n".toByteArray(Charsets.ISO_8859_1)
            pos = 0
            seq = frame.seq
            lastAt = clock()
            return true
        }
        return false
    }

    override fun close() {
        if (closed) return
        closed = true
        faces.doneWatching()
    }

    companion object {
        const val FRAME_EVERY_MS = 100L
        const val FRAME_WAIT_MS = 1_000L
        const val MAX_MISSES = 5
    }
}

private const val LIVE = "/api/faces/live\\.mjpg"
private const val STILL = "/api/faces/still"
private const val BOUNDARY = "frame"
private const val LIVE_MAX_MS = 5 * 60_000L
private const val STILL_WAIT_MS = 1_000L
private const val NAME_MAX = 40
private const val MAX_DAYS = 90
private const val DEFAULT_DAYS = 14
private const val MAX_PICTURE = 2L * 1024 * 1024
private val DATE = Regex("\\d{4}-\\d{2}-\\d{2}")
private val RANGE = Regex("bytes=(\\d{0,15})-(\\d{0,15})")
