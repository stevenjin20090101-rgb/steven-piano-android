// ============================================================================
//  Steven Piano - Android player for the self-playing acoustic piano
//  Copyright (c) 2026 Steven Jin <stevenjin20090101@gmail.com>
//  Original author & creator: Steven Jin.
//  Licensed under the MIT License (see LICENSE). This copyright and attribution
//  notice MUST be preserved in all copies or substantial portions of the work.
//  Authorship provenance (Ed25519 fingerprint): eab16a502f679465  - see PROVENANCE.md
// ============================================================================

package dev.stevenjin.stevenpiano

import android.Manifest
import android.app.Application
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import dev.stevenjin.stevenpiano.admin.PianoDeviceAdmin
import dev.stevenjin.stevenpiano.faces.BinderFacesLink
import dev.stevenjin.stevenpiano.faces.FacesClient
import dev.stevenjin.stevenpiano.faces.FacesFiles
import dev.stevenjin.stevenpiano.faces.FacesHost
import dev.stevenjin.stevenpiano.faces.FacesService
import dev.stevenjin.stevenpiano.faces.FacesStatus
import dev.stevenjin.stevenpiano.faces.FacesWire
import dev.stevenjin.stevenpiano.faces.Greeting
import dev.stevenjin.stevenpiano.faces.PlayOrigin
import dev.stevenjin.stevenpiano.faces.RecordingRetention
import dev.stevenjin.stevenpiano.player.PlaybackStatus
import dev.stevenjin.stevenpiano.web.FaceFile
import dev.stevenjin.stevenpiano.web.FacesPanel
import dev.stevenjin.stevenpiano.web.LiveFrame
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The camera's part of [AppGraph] (M90): the Camera and Greeting switches followed, the faces process bound and told
 * what it needs (the switches, and each piece played with where it was started), its status and greetings heard, and the
 * web panel's People page answered ([panel]). The faces process runs apart ([FacesService], `:faces`); everything here
 * waits on it for a bounded time at most ([FacesClient]) and never on the main thread.
 */
class FacesWiring internal constructor(private val graph: AppGraph, private val app: Application) {
    private val scope = graph.appScope
    private val state = MutableStateFlow(FacesStatus())
    private val greeted = MutableSharedFlow<Greeting>(extraBufferCapacity = 1)
    private val watching = AtomicBoolean(false)

    /** What the camera is doing, for the Camera card, the "Camera on" mark and the panel. */
    val status: StateFlow<FacesStatus> = state.asStateFlow()

    /** A greeting for someone ticked Greet, matched at the bench (only while Greeting is on). */
    val greetings: SharedFlow<Greeting> = greeted.asSharedFlow()

    private val link = BinderFacesLink(app, ::heard, ::greetingHeard, ::connected) { Log.i(TAG, it) }
    val client = FacesClient(link)

    @Volatile
    private var lastTouch = 0L

    @Volatile
    private var lastRemote = 0L
    private var lastOrigin: PlayOrigin? = null
    private var lastEnd = 0L
    private var playing: Long? = null
    private var restarts = ArrayList<Long>()

    /** The tablet was touched (MainActivity): a piece starting now was started on the tablet. */
    fun touched() {
        lastTouch = SystemClock.elapsedRealtime()
    }

    /** A piece was started from the panel or the console (AppWebBackend). */
    fun startedFromAfar() {
        lastRemote = SystemClock.elapsedRealtime()
    }

    fun start() {
        scope.launch {
            graph.settings.map { it.cameraOn to it.greetOn }.distinctUntilChanged().collect { (camera, greet) -> follow(camera, greet) }
        }
        scope.launch {
            graph.player.state.map { s -> Triple(s.piece?.pieceId, s.piece?.title, s.status) }.distinctUntilChanged().collect { (id, title, status) ->
                played(id, title.orEmpty(), status)
            }
        }
        scope.launch {
            while (true) {
                delay(TICK_MS)
                tick()
            }
        }
    }

    /** The app came to the front, where a foreground service may start: the camera, if it's on and not running. */
    fun startCameraIfOn(context: Context) {
        val s = graph.settings.value
        if (s.cameraOn && cameraAllowed() && !state.value.on) FacesService.start(context.applicationContext)
    }

    private fun follow(camera: Boolean, greet: Boolean) {
        if (camera) {
            link.bind()
            if (cameraAllowed()) {
                if (!FacesService.start(app)) report("Open the app on the tablet to start the camera.")
            } else {
                report(NOT_ALLOWED)
            }
        } else {
            FacesService.stop(app)
            state.value = FacesStatus()
        }
        link.tell(FacesWire.CONFIG, config(camera, greet))
    }

    private fun config(camera: Boolean, greet: Boolean) = Bundle().apply {
        putBoolean(FacesWire.CAMERA, camera)
        putBoolean(FacesWire.GREETING, greet)
    }

    private fun report(problem: String) {
        state.value = state.value.copy(state = FacesHost.PROBLEM, problem = problem)
    }

    /** Bound (again): the switches told, and the camera started again after the faces process died, a few times an hour at most. */
    private fun connected() {
        scope.launch {
            val s = graph.settings.value
            link.tell(FacesWire.CONFIG, config(s.cameraOn, s.greetOn))
            if (s.cameraOn && !state.value.on && cameraAllowed()) {
                val now = SystemClock.elapsedRealtime()
                restarts.removeAll { now - it > RESTART_WINDOW_MS }
                if (restarts.size < MAX_RESTARTS) {
                    restarts += now
                    FacesService.start(app)
                } else {
                    report("The camera stopped working. Switch it off and on again.")
                }
            }
        }
    }

    private fun heard(b: Bundle) {
        val next = FacesStatus(
            state = b.getString(FacesWire.STATE) ?: FacesHost.OFF,
            problem = b.getString(FacesWire.PROBLEM),
            progress = b.getInt(FacesWire.PROGRESS, -1),
            recording = b.getBoolean(FacesWire.RECORDING),
            lookMs = b.getLong(FacesWire.LOOK_MS),
            lookCpuMs = b.getLong(FacesWire.LOOK_CPU_MS),
            cpuPct = b.getInt(FacesWire.CPU_PCT),
        )
        // Switched off meanwhile: whatever the faces process last said, the camera is off here.
        state.value = if (graph.settings.value.cameraOn) next else FacesStatus()
    }

    private fun greetingHeard(b: Bundle) {
        if (!graph.settings.value.greetOn) return
        val name = b.getString(FacesWire.NAME) ?: return
        greeted.tryEmit(Greeting(b.getLong(FacesWire.ID), name, b.getLongArray(FacesWire.PIECES) ?: LongArray(0)))
    }

    /** Pieces start and end: the faces process keeps each with where it was started (the tablet, from afar, or neither). */
    private fun played(id: Long?, title: String, status: PlaybackStatus) {
        val now = SystemClock.elapsedRealtime()
        val sounding = id != null && status != PlaybackStatus.Stopped
        if (playing != null && (!sounding || id != playing)) {
            link.tell(FacesWire.PLAY_END, Bundle())
            playing = null
            lastEnd = now
        }
        if (sounding && playing == null && status == PlaybackStatus.Playing && graph.settings.value.cameraOn) {
            val origin = when {
                lastRemote > lastTouch && now - lastRemote <= ORIGIN_WINDOW_MS -> PlayOrigin.REMOTE
                lastTouch > 0 && lastTouch >= lastRemote && now - lastTouch <= ORIGIN_WINDOW_MS -> PlayOrigin.TABLET
                else -> lastOrigin?.takeIf { now - lastEnd <= ADVANCE_MS } ?: PlayOrigin.OTHER
            }
            lastOrigin = origin
            playing = id
            link.tell(
                FacesWire.PLAY_START,
                Bundle().apply {
                    putLong(FacesWire.PIECE, id!!)
                    putString(FacesWire.TITLE, title)
                    putString(FacesWire.ORIGIN, origin.wire)
                },
            )
        }
    }

    private suspend fun tick() {
        val s = graph.settings.value
        if (s.cameraOn) {
            // The watchdog: a faces process that stops answering is ended (FacesClient), and Android starts it again.
            withContext(Dispatchers.IO) { client.call(FacesWire.HELLO, timeoutMs = WATCH_TIMEOUT_MS) }
        } else if (SystemClock.elapsedRealtime() - client.lastUse > IDLE_MS && !watching.get()) {
            link.unbind()
        }
    }

    // ---- The camera's permission ----------------------------------------------------------------------

    fun cameraAllowed(): Boolean = ContextCompat.checkSelfPermission(app, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    /** As the tablet's device owner, the app grants itself the camera; false when it isn't one, or Android refused. */
    fun grantCameraAsOwner(): Boolean {
        if (cameraAllowed()) return true
        val policy = app.getSystemService(DevicePolicyManager::class.java) ?: return false
        return try {
            if (!policy.isDeviceOwnerApp(app.packageName)) return false
            policy.setPermissionGrantState(
                ComponentName(app, PianoDeviceAdmin::class.java),
                app.packageName,
                Manifest.permission.CAMERA,
                DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED,
            ) && cameraAllowed()
        } catch (e: RuntimeException) {
            Log.w(TAG, "The camera couldn't be granted as the device owner: ${e.javaClass.simpleName}")
            false
        }
    }

    /** The Camera switch, from the tablet (after its permission) or the panel; a refusal in words, or null. */
    suspend fun setCamera(on: Boolean): String? {
        if (on && !cameraAllowed() && !grantCameraAsOwner()) return NOT_ALLOWED
        graph.settingsRepository.setCameraOn(on)
        return null
    }

    suspend fun setGreet(on: Boolean) = graph.settingsRepository.setGreetOn(on)

    // ---- The web panel ---------------------------------------------------------------------------------

    val panel: FacesPanel = object : FacesPanel {
        override fun status(): JSONObject {
            val s = graph.settings.value
            val st = state.value
            return JSONObject()
                .put("camera", s.cameraOn)
                .put("greet", s.greetOn)
                .put("allowed", cameraAllowed())
                .put("state", st.state)
                .put("problem", st.problem ?: JSONObject.NULL)
                .put("progress", st.progress)
                .put("recording", st.recording)
                .put("lookMs", st.lookMs)
                .put("cpuPct", st.cpuPct)
        }

        override suspend fun setCamera(on: Boolean): String? = this@FacesWiring.setCamera(on)

        override suspend fun setGreet(on: Boolean) = this@FacesWiring.setGreet(on)

        override fun running(): Boolean = graph.settings.value.cameraOn && state.value.on

        override fun frame(since: Long, waitMs: Long): LiveFrame? {
            val b = client.call(
                FacesWire.FRAME,
                Bundle().apply {
                    putLong(FacesWire.SEQ, since)
                    putLong(FacesWire.AT, waitMs)
                },
                timeoutMs = waitMs + FRAME_MARGIN_MS,
            ) ?: return null
            val jpeg = b.getByteArray(FacesWire.JPEG) ?: return null
            return LiveFrame(jpeg, b.getLong(FacesWire.SEQ), b.getLong(FacesWire.AT))
        }

        override fun tryWatch(): Boolean = watching.compareAndSet(false, true)

        override fun doneWatching() = watching.set(false)

        override fun people(): JSONObject? = json(client.call(FacesWire.PEOPLE))

        override fun person(id: Long, rename: Boolean, name: String?, greet: Boolean?): Boolean? = ok(
            FacesWire.PERSON,
            Bundle().apply {
                putLong(FacesWire.ID, id)
                putBoolean(FacesWire.HAS_NAME, rename)
                putString(FacesWire.NAME, name)
                greet?.let { putBoolean(FacesWire.GREET_TICK, it) }
            },
        )

        override fun merge(from: Long, into: Long): Boolean? = ok(FacesWire.MERGE, pair(from, into))

        override fun notSame(a: Long, b: Long): Boolean? = ok(FacesWire.NOT_SAME, pair(a, b))

        override fun delete(id: Long): Boolean? = ok(FacesWire.DELETE, Bundle().apply { putLong(FacesWire.ID, id) })

        override fun deleteEveryone(): Boolean? = ok(FacesWire.DELETE_EVERYONE, Bundle(), CHANGE_TIMEOUT_MS)

        override fun visitors(days: Int): JSONObject? = json(client.call(FacesWire.VISITORS, Bundle().apply { putInt(FacesWire.DAYS, days) }))

        override fun played(): JSONObject? = json(client.call(FacesWire.PLAYED))

        override fun recordings(day: LocalDate?): JSONObject = recordingsJson(day)

        override fun file(kind: FaceFile, id: Long): File? {
            val f = when (kind) {
                FaceFile.FACE -> FacesFiles.crop(app, id)
                FaceFile.SNAPSHOT -> FacesFiles.snapshot(app, id)
                FaceFile.THUMB -> FacesFiles.thumb(app, id)
                FaceFile.VIDEO -> FacesFiles.video(app, id)
            }
            return f.takeIf { it.isFile }
        }
    }

    private fun pair(a: Long, b: Long) = Bundle().apply {
        putLong(FacesWire.ID, a)
        putLong(FacesWire.OTHER, b)
    }

    private fun ok(method: String, args: Bundle, timeoutMs: Long = CHANGE_TIMEOUT_MS): Boolean? =
        client.call(method, args, timeoutMs)?.takeIf { it.containsKey(FacesWire.OK) }?.getBoolean(FacesWire.OK)

    private fun json(b: Bundle?): JSONObject? = b?.getString(FacesWire.JSON)?.let { JSONObject(it) }

    /** The recordings of [day] (today when null), read from their files here: the faces process needn't run for them. */
    private fun recordingsJson(day: LocalDate?): JSONObject {
        val zone = ZoneId.systemDefault()
        val dir = FacesFiles.recordings(app)
        val minutes = dir.listFiles().orEmpty().mapNotNull { f -> f.name.removeSuffix(".mp4").takeIf { f.name.endsWith(".mp4") }?.toLongOrNull()?.let { it to f.length() } }
        fun dateOf(minute: Long) = Instant.ofEpochMilli(minute * MINUTE_MS).atZone(zone).toLocalDate()
        val byDay = minutes.groupBy { dateOf(it.first) }
        val shown = day ?: byDay.keys.maxOrNull() ?: LocalDate.now(zone)
        val days = JSONArray()
        for ((date, list) in byDay.entries.sortedByDescending { it.key }) {
            days.put(JSONObject().put("date", date.toString()).put("minutes", list.size).put("bytes", list.sumOf { it.second }))
        }
        val list = JSONArray()
        for ((minute, bytes) in byDay[shown].orEmpty().sortedBy { it.first }) {
            val index = FacesFiles.index(app, minute).takeIf { it.isFile }?.let { runCatching { JSONObject(it.readText()) }.getOrNull() }
            list.put(
                JSONObject().put("minute", minute).put("start", minute * MINUTE_MS).put("bytes", bytes)
                    .put("motion", index?.optBoolean("motion") ?: false).put("faces", index?.optBoolean("faces") ?: false)
                    .put("thumb", FacesFiles.thumb(app, minute).isFile),
            )
        }
        val total = minutes.sumOf { it.second }
        return JSONObject().put("day", shown.toString()).put("days", days).put("minutes", list).put("bytes", total)
            .put("cap", RecordingRetention.cap(dir.takeIf { it.exists() }?.usableSpace ?: app.filesDir.usableSpace))
            .put("keepDays", RecordingRetention.KEEP_DAYS)
    }

    companion object {
        private const val TAG = "Faces"
        const val NOT_ALLOWED = "The tablet hasn't allowed the camera. Turn the camera on at the tablet: Piano › System."
        private const val TICK_MS = 15_000L
        private const val WATCH_TIMEOUT_MS = 3_000L
        private const val IDLE_MS = 60_000L
        private const val ORIGIN_WINDOW_MS = 30_000L
        private const val ADVANCE_MS = 15_000L
        private const val RESTART_WINDOW_MS = 60 * 60_000L
        private const val MAX_RESTARTS = 5
        private const val FRAME_MARGIN_MS = 1_500L
        private const val CHANGE_TIMEOUT_MS = 6_000L
        private const val MINUTE_MS = 60_000L
    }
}
