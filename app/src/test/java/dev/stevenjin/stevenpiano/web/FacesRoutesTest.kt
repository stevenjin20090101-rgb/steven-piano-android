// ============================================================================
//  Steven Piano - Android player for the self-playing acoustic piano
//  Copyright (c) 2026 Steven Jin <stevenjin20090101@gmail.com>
//  Original author & creator: Steven Jin.
//  Licensed under the MIT License (see LICENSE). This copyright and attribution
//  notice MUST be preserved in all copies or substantial portions of the work.
//  Authorship provenance (Ed25519 fingerprint): eab16a502f679465  - see PROVENANCE.md
// ============================================================================

package dev.stevenjin.stevenpiano.web

import dev.stevenjin.stevenpiano.web.relay.RelayedResponse
import dev.stevenjin.stevenpiano.web.relay.RelayedSession
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.time.LocalDate
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The camera's routes (M90), for real, on 127.0.0.1 and through the relay's way in, against a made-up camera (no face,
 * real or drawn, anywhere: the pictures are a few bytes): every People, camera and recording route refuses a request
 * without a session over the tablet's server and the relay, the guests' listener has none of them, the live stream
 * stays on the tablet's own address, and the changes are checked before they reach the camera.
 */
class FacesRoutesTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private var now = 1_000_000L
    private lateinit var backend: FakeWebBackend
    private lateinit var camera: FakeFacesPanel
    private val sessions = Sessions(clock = { now })
    private val guard = LoginGuard(clock = { now })
    private val requests = GuestRequests(clock = { now })
    private val assets = AssetSource { null }
    private val sockets = object : WebSockets {
        override fun hasRoom(): Boolean = false

        override fun open(handshake: NanoHTTPD.IHTTPSession): NanoWSD.WebSocket = error("No socket here")
    }
    private val servers = mutableListOf<WebServer>()
    private lateinit var relay: WebServer

    @Before
    fun setUp() {
        backend = FakeWebBackend(tmp.newFolder("uploads"))
        camera = FakeFacesPanel(tmp.newFolder("faces"))
        backend.faces = camera
        relay = WebServer(WebServer.Config(RELAY_CONFIG_HOST, 0, tempDir = tmp.newFolder()), backend, sessions, guard, requests, assets, sockets, { null })
    }

    @After
    fun tearDown() {
        servers.forEach { it.stop() }
    }

    private fun start(guestOnly: Boolean = false): Pair<WebServer, RawHttp> {
        val server = WebServer(WebServer.Config("127.0.0.1", 0, guestOnly, { emptyList() }, tmp.newFolder()), backend, sessions, guard, requests, assets, sockets, { null })
        server.startListening()
        servers += server
        return server to RawHttp(server.listeningPort)
    }

    private fun facesRoutes(server: WebServer) = server.routes.filter { "/faces" in it.sample }

    private fun lanSession(): String = sessions.open(Sessions.Transport.TAILNET)

    private fun relaySession(): String = sessions.open(Sessions.Transport.RELAY)

    private fun relayed(method: String, path: String, body: ByteArray? = null, headers: Map<String, String> = emptyMap()): RelayedResponse {
        val all = LinkedHashMap<String, String>()
        all["host"] = RELAY_HOST
        for ((name, value) in headers) all[name.lowercase()] = value
        if (body != null) all["content-length"] = body.size.toString()
        val session = RelayedSession(method, path.substringBefore('?'), path.substringAfter('?', ""), all, "203.0.113.9", ByteArrayInputStream(body ?: ByteArray(0)))
        return RelayedResponse.write(relay.serveRelayed(session, RELAY_HOST, PREFIX))
    }

    private fun relayPanel(token: String?): Map<String, String> = buildMap {
        put("content-type", "application/json")
        put("x-steven-piano", "1")
        if (token != null) put("cookie", "sp_session=$token")
        put("origin", "https://$RELAY_HOST")
    }

    @Test
    fun `every People, camera and recording route refuses a request without a session, over the tablet's server and the relay`() {
        val (server, http) = start()
        val routes = facesRoutes(server)
        assertEquals("the camera's eleven reads and six changes", 17, routes.size)
        assertTrue("a session's, every one", routes.all { it.access == WebServer.Access.READ || it.access == WebServer.Access.WRITE })
        val forged = "sp_session=${"A".repeat(43)}"
        val lanToken = lanSession()
        for (route in routes) {
            val method = route.method.name
            val path = route.sample
            val what = "$method $path"
            val (bare, fake) = if (method == "GET") {
                http.get(path) to http.get(path, mapOf("Cookie" to forged))
            } else {
                http.api(method, path, "{}") to http.api(method, path, "{}", extra = mapOf("Cookie" to forged))
            }
            assertEquals("$what without a session", 401, bare.status)
            assertEquals("$what with a forged session", 401, fake.status)
            assertFalse("$what: nothing of a person in the refusal", bare.text.contains("Unknown") || bare.header("content-type")?.startsWith("image/") == true)
            val body = if (method == "GET") null else "{}".toByteArray()
            assertEquals("$what through the relay without a session", 401, relayed(method, path, body, relayPanel(null)).status)
            assertEquals("$what through the relay with a forged one", 401, relayed(method, path, body, relayPanel("A".repeat(43))).status)
            assertEquals("$what through the relay with the tablet's own address's session", 401, relayed(method, path, body, relayPanel(lanToken)).status)
        }
        assertEquals("nothing reached the camera", emptyList<String>(), camera.calls.toList())
    }

    @Test
    fun `the guests' listener and its poster have none of the camera's routes, even with a session`() {
        val (_, http) = start(guestOnly = true)
        val token = lanSession()
        for (route in facesRoutes(relay)) {
            val method = route.method.name
            val answer = if (method == "GET") http.get(route.sample, mapOf("Cookie" to "sp_session=$token")) else http.api(method, route.sample, "{}", session = token)
            assertEquals("$method ${route.sample} on the guests' listener", 404, answer.status)
        }
        assertEquals(emptyList<String>(), camera.calls.toList())
    }

    @Test
    fun `without a camera in the app, every one of its routes is not here`() {
        backend.faces = null
        val (server, http) = start()
        val token = lanSession()
        for (route in facesRoutes(server)) {
            val method = route.method.name
            val answer = if (method == "GET") http.get(route.sample, mapOf("Cookie" to "sp_session=$token")) else http.api(method, route.sample, "{}", session = token)
            assertEquals("$method ${route.sample}", 404, answer.status)
        }
    }

    @Test
    fun `a session reads the camera, its pictures and its minutes, the minutes in byte ranges on the tablet's own address`() {
        val (_, http) = start()
        val cookie = mapOf("Cookie" to "sp_session=${lanSession()}")
        assertTrue(http.get("/api/faces", cookie).json().getBoolean("camera"))
        assertEquals(0, http.get("/api/faces/people", cookie).json().getInt("total"))
        assertEquals(400, http.get("/api/faces/visitors?days=0", cookie).status)
        assertEquals(400, http.get("/api/faces/visitors?days=91", cookie).status)
        assertEquals(200, http.get("/api/faces/visitors?days=7", cookie).status)
        assertTrue(camera.calls.contains("visitors 7"))
        assertEquals(400, http.get("/api/faces/recordings?day=2026-13-40", cookie).status)
        assertEquals("2026-12-06", http.get("/api/faces/recordings?day=2026-12-06", cookie).json().getString("day"))

        val face = http.get("/api/art/faces/face/1", cookie)
        assertEquals(200, face.status)
        assertEquals("image/jpeg", face.header("content-type"))
        assertEquals("a face is never kept by the browser", "private, no-store", face.header("cache-control"))
        assertArrayEquals(FakeFacesPanel.PICTURE, face.body)
        assertEquals(404, http.get("/api/art/faces/face/2", cookie).status)
        assertEquals(404, http.get("/api/art/faces/snapshot/7", cookie).status)

        val whole = http.get("/api/art/faces/minute/29000000.mp4", cookie)
        assertEquals(200, whole.status)
        assertEquals("video/mp4", whole.header("content-type"))
        assertEquals("bytes", whole.header("accept-ranges"))
        assertArrayEquals(FakeFacesPanel.MINUTE, whole.body)
        val part = http.get("/api/art/faces/minute/29000000.mp4", cookie + ("Range" to "bytes=10-19"))
        assertEquals(206, part.status)
        assertEquals("bytes 10-19/100", part.header("content-range"))
        assertArrayEquals(FakeFacesPanel.MINUTE.copyOfRange(10, 20), part.body)
        val tail = http.get("/api/art/faces/minute/29000000.mp4", cookie + ("Range" to "bytes=-5"))
        assertEquals("bytes 95-99/100", tail.header("content-range"))
        assertEquals(416, http.get("/api/art/faces/minute/29000000.mp4", cookie + ("Range" to "bytes=200-")).status)
        assertEquals(404, http.get("/api/art/faces/minute/29000001.mp4", cookie).status)
    }

    @Test
    fun `through the relay the live view is a still at a time, never the stream, and a minute comes whole`() {
        val token = relaySession()
        val cookie = mapOf("cookie" to "sp_session=$token")
        val stream = relayed("GET", "/api/faces/live.mjpg", headers = cookie)
        assertEquals(409, stream.status)
        assertEquals("relayed", JSONObject(String(stream.body)).getString("error"))
        val still = relayed("GET", "/api/faces/still", headers = cookie)
        assertEquals(200, still.status)
        val image = JSONObject(String(still.body)).getString("image")
        assertTrue(image.startsWith("data:image/jpeg;base64,"))
        val minute = relayed("GET", "/api/art/faces/minute/29000000.mp4", headers = cookie)
        assertEquals(200, minute.status)
        assertArrayEquals(FakeFacesPanel.MINUTE, minute.body)
        camera.running = false
        assertEquals("camera-off", JSONObject(String(relayed("GET", "/api/faces/still", headers = cookie).body)).getString("error"))
    }

    @Test
    fun `on the tablet's own address the live view streams to one viewer at a time, and frees its place when the viewer leaves`() {
        val (server, http) = start()
        val token = lanSession()
        Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", server.listeningPort), 5_000)
            socket.soTimeout = 10_000
            socket.getOutputStream().write(http.head("GET", "/api/faces/live.mjpg", null, mapOf("Cookie" to "sp_session=$token")))
            socket.getOutputStream().flush()
            val seen = ByteArrayOutputStream()
            val buffer = ByteArray(4096)
            val input = socket.getInputStream()
            while (Regex("--frame").findAll(seen.toString(Charsets.ISO_8859_1.name())).count() < 2) {
                val n = input.read(buffer)
                assertTrue("the stream goes on", n > 0)
                seen.write(buffer, 0, n)
            }
            val head = seen.toString(Charsets.ISO_8859_1.name())
            assertTrue(head, head.startsWith("HTTP/1.1 200"))
            assertTrue(head, head.contains("multipart/x-mixed-replace; boundary=frame", ignoreCase = true))
            assertTrue(head, head.contains("Content-Type: image/jpeg"))
            val second = http.get("/api/faces/live.mjpg", mapOf("Cookie" to "sp_session=$token"))
            assertEquals("one viewer at a time", 409, second.status)
            assertEquals("watching", second.json().getString("error"))
        }
        val until = System.currentTimeMillis() + 5_000
        while (camera.watching.get() && System.currentTimeMillis() < until) Thread.sleep(20)
        assertFalse("the viewer left: the place is free again", camera.watching.get())
        camera.running = false
        assertEquals("camera-off", http.get("/api/faces/live.mjpg", mapOf("Cookie" to "sp_session=$token")).json().getString("error"))
    }

    @Test
    fun `the changes are checked before they reach the camera, and Delete everyone asks to confirm it's you`() {
        val (_, http) = start()
        val token = lanSession()
        assertEquals(204, http.api("PUT", "/api/faces/settings", """{"camera":true}""", session = token).status)
        assertEquals(204, http.api("PUT", "/api/faces/settings", """{"greet":false}""", session = token).status)
        assertEquals(400, http.api("PUT", "/api/faces/settings", """{"camera":"yes"}""", session = token).status)
        assertEquals(400, http.api("PUT", "/api/faces/settings", """{"record":true}""", session = token).status)
        camera.refusal = "The tablet hasn't allowed the camera."
        assertEquals(409, http.api("PUT", "/api/faces/settings", """{"camera":true}""", session = token).status)
        assertEquals(listOf("camera true", "greet false", "camera true"), camera.calls.toList())
        camera.calls.clear()

        assertEquals(400, http.api("PUT", "/api/faces/people/1", """{"name":"${"a".repeat(41)}"}""", session = token).status)
        assertEquals(400, http.api("PUT", "/api/faces/people/1", """{"name":"Jane\u0007"}""", session = token).status)
        assertEquals(400, http.api("PUT", "/api/faces/people/1", """{}""", session = token).status)
        assertEquals(400, http.api("PUT", "/api/faces/people/1", """{"greet":"yes"}""", session = token).status)
        assertEquals(204, http.api("PUT", "/api/faces/people/1", """{"name":"  Jane  "}""", session = token).status)
        assertEquals(204, http.api("PUT", "/api/faces/people/1", """{"name":"","greet":true}""", session = token).status)
        assertEquals("no such person", 404, http.api("PUT", "/api/faces/people/2", """{"greet":true}""", session = token).status)
        assertEquals(400, http.api("POST", "/api/faces/people/1/merge", """{"into":0}""", session = token).status)
        assertEquals(204, http.api("POST", "/api/faces/people/1/merge", """{"into":3}""", session = token).status)
        assertEquals(204, http.api("POST", "/api/faces/people/1/not-same", """{"other":3}""", session = token).status)
        assertEquals(204, http.api("POST", "/api/faces/people/1/delete", "{}", session = token).status)
        assertEquals(
            listOf("person 1 rename=true name=Jane greet=null", "person 1 rename=true name=null greet=true", "person 2 rename=false name=null greet=true", "merge 1 3", "not-same 1 3", "delete 1"),
            camera.calls.toList(),
        )
        camera.calls.clear()
        camera.answers = false   // the faces process didn't answer in time
        assertEquals(503, http.api("POST", "/api/faces/people/1/delete", "{}", session = token).status)
        camera.answers = true
        camera.calls.clear()

        now += 6 * 60_000L   // signed in more than five minutes ago
        val asked = http.api("POST", "/api/faces/delete-everyone", "{}", session = token)
        assertEquals(403, asked.status)
        assertEquals("confirm", asked.json().getString("error"))
        assertTrue("nothing deleted", camera.calls.isEmpty())
        sessions.confirm(token)
        assertEquals(204, http.api("POST", "/api/faces/delete-everyone", "{}", session = token).status)
        assertEquals(listOf("delete everyone"), camera.calls.toList())
    }

    @Test
    fun `a byte range is read as browsers send it`() {
        assertEquals(0L..99L, parseRange("bytes=0-", 100))
        assertEquals(10L..19L, parseRange("bytes=10-19", 100))
        assertEquals(10L..99L, parseRange("bytes=10-500", 100))
        assertEquals(90L..99L, parseRange("bytes=-10", 100))
        assertEquals(0L..99L, parseRange("bytes=-500", 100))
        assertTrue(parseRange("bytes=100-", 100)!!.isEmpty())
        for (odd in listOf("bytes=-", "bytes=a-b", "items=0-1", "bytes=0-1,5-6", "bytes=-0")) assertEquals(odd, null, parseRange(odd, 100))
    }

    private companion object {
        const val RELAY_CONFIG_HOST = "relay"
        const val RELAY_HOST = "relay.test"
        const val PREFIX = "/p/abcdefgh2345"
    }
}

/** A made-up camera: what it was asked, a few bytes for each picture and a 100-byte minute. */
class FakeFacesPanel(private val dir: File) : FacesPanel {
    val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())
    val watching = AtomicBoolean(false)

    @Volatile
    var running = true

    @Volatile
    var answers = true
    var refusal: String? = null
    private var seq = 0L

    override fun status(): JSONObject = JSONObject().put("camera", running).put("greet", false).put("state", if (running) "on" else "off")

    override suspend fun setCamera(on: Boolean): String? {
        calls += "camera $on"
        return refusal
    }

    override suspend fun setGreet(on: Boolean) {
        calls += "greet $on"
    }

    override fun running(): Boolean = running

    @Synchronized
    override fun frame(since: Long, waitMs: Long): LiveFrame? = if (running) LiveFrame(PICTURE, ++seq, System.currentTimeMillis()) else null

    override fun tryWatch(): Boolean = watching.compareAndSet(false, true)

    override fun doneWatching() = watching.set(false)

    override fun people(): JSONObject? = JSONObject().put("people", JSONArray()).put("total", 0).put("suggestions", JSONArray())

    override fun person(id: Long, rename: Boolean, name: String?, greet: Boolean?): Boolean? {
        calls += "person $id rename=$rename name=$name greet=$greet"
        return id == 1L
    }

    override fun merge(from: Long, into: Long): Boolean? = answer("merge $from $into")

    override fun notSame(a: Long, b: Long): Boolean? = answer("not-same $a $b")

    override fun delete(id: Long): Boolean? = answer("delete $id")

    override fun deleteEveryone(): Boolean? = answer("delete everyone")

    private fun answer(call: String): Boolean? {
        if (!answers) return null
        calls += call
        return true
    }

    override fun visitors(days: Int): JSONObject? {
        calls += "visitors $days"
        return JSONObject().put("days", JSONArray()).put("recent", JSONArray())
    }

    override fun played(): JSONObject? = JSONObject().put("plays", JSONArray()).put("people", JSONArray())

    override fun recordings(day: LocalDate?): JSONObject = JSONObject().put("day", day?.toString() ?: "today")

    override fun file(kind: FaceFile, id: Long): File? {
        val (name, bytes) = when {
            kind == FaceFile.VIDEO && id == MINUTE_ID -> "minute.mp4" to MINUTE
            kind == FaceFile.THUMB && id == MINUTE_ID -> "thumb.jpg" to PICTURE
            (kind == FaceFile.FACE || kind == FaceFile.SNAPSHOT) && id == 1L -> "${kind.name}.jpg" to PICTURE
            else -> return null
        }
        return File(dir, name).apply { writeBytes(bytes) }
    }

    companion object {
        const val MINUTE_ID = 29_000_000L

        /** Not a picture of anything: the JPEG's markers around a few bytes. */
        val PICTURE = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3, 0xFF.toByte(), 0xD9.toByte())
        val MINUTE = ByteArray(100) { it.toByte() }
    }
}
