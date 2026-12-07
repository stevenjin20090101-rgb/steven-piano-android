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
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.os.SystemClock
import android.util.Log
import dev.stevenjin.stevenpiano.Emulator
import dev.stevenjin.stevenpiano.update.UpdateSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Everything the faces process does (M90), behind [FacesService]: the camera, the looks, the live view, the recorder, the
 * people database, and the binder the main process talks through ([FacesWire]). Each of its threads runs at background
 * priority: the camera's (which only copies the latest frame out and hands it on), the looks' (one at a time, every
 * [LOOK_EVERY_MS]; a frame that comes while a look runs is dropped, never queued), the live view's and the recorder's.
 * Nothing here is shared with the player or the watches, which live in the main process.
 */
class FacesHost(private val context: Context, private val cameraOff: () -> Unit = {}) {
    private val lookThread = HandlerThread("faces-look", Process.THREAD_PRIORITY_BACKGROUND).apply { start() }
    private val cameraThread = HandlerThread("faces-camera", Process.THREAD_PRIORITY_BACKGROUND).apply { start() }
    private val recordThread = HandlerThread("faces-record", Process.THREAD_PRIORITY_BACKGROUND).apply { start() }
    private val liveThread = HandlerThread("faces-live", Process.THREAD_PRIORITY_BACKGROUND).apply { start() }
    private val look = Handler(lookThread.looper)
    private val cameraHandler = Handler(cameraThread.looper)
    private val recordHandler = Handler(recordThread.looper)
    private val live = Handler(liveThread.looper)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val store: FacesStore by lazy { FacesStore(context) }
    private val engine: FaceEngine by lazy { FaceEngine(store, ::greeted, ::activity) }

    private var onnx: OnnxFaces? = null
    private var camera: FaceCamera? = null
    private var choice: CameraChoice? = null
    private var recorder: MinuteRecorder? = null

    @Volatile
    private var wanted = false

    @Volatile
    private var listener: IBinder? = null

    @Volatile
    private var state = OFF
    @Volatile
    private var problem: String? = null
    @Volatile
    private var progress = -1

    // The latest-frame slots: one frame each for the looks and the live view, filled only while the last is done with.
    private var lookFrame: Frame? = null
    private var liveFrame: Frame? = null
    @Volatile
    private var lookBusy = false
    @Volatile
    private var liveBusy = false
    private var lastLookAt = 0L
    private var lastLiveAt = 0L
    @Volatile
    private var rotation = 0
    @Volatile
    private var liveUntil = 0L

    private val liveLock = Object()
    private var liveJpeg: ByteArray? = null
    private var liveSeq = 0L
    private var liveAt = 0L
    private var liveRgb = IntArray(0)
    private var liveLuma = ByteArray(0)

    // What each minute held (1: motion, 2: a face), and the minutes recorded but not yet kept or dropped.
    private val minutes = ConcurrentHashMap<Long, Int>()
    private val pending = ArrayList<Long>()

    // Figures for the report: looks, their time and their thread's CPU time, and the process's CPU.
    private var looks = 0
    private var lookMsSum = 0L
    private var lookCpuSum = 0L
    private var statsSince = SystemClock.elapsedRealtime()
    private var cpuSince = Process.getElapsedCpuTime()
    @Volatile
    private var figures = Bundle()

    val binder: IBinder = object : OwnBinder(FacesWire.DESCRIPTOR) {
        override fun transact(code: Int, data: Parcel, reply: Parcel?): Boolean {
            when (code) {
                FacesWire.CALL -> {
                    val (method, args) = read(data)
                    val out = try {
                        call(method, args)
                    } catch (e: Exception) {
                        Log.w(TAG, "A call failed: $method ${e.javaClass.simpleName}")
                        Bundle()
                    }
                    reply?.writeNoException()
                    reply?.writeBundle(out)
                }
                FacesWire.TELL -> {
                    val (method, args) = read(data)
                    tell(method, args)
                }
                FacesWire.LISTEN -> {
                    val l = data.readStrongBinder()
                    listen(l)
                    reply?.writeNoException()
                }
                else -> return false
            }
            return true
        }
    }

    // ---- The main process's calls -----------------------------------------------------------------

    private fun call(method: String, args: Bundle): Bundle = when (method) {
        FacesWire.HELLO -> Bundle().apply { putInt(FacesWire.PID, Process.myPid()) }
        FacesWire.FRAME -> frame(args.getLong(FacesWire.SEQ), args.getLong(FacesWire.AT).coerceIn(0, MAX_FRAME_WAIT_MS))
        FacesWire.PEOPLE -> json(store.peopleJson())
        FacesWire.VISITORS -> json(store.visitorsJson(args.getInt(FacesWire.DAYS, 14).coerceIn(1, 90), System.currentTimeMillis(), ZoneId.systemDefault()))
        FacesWire.PLAYED -> json(store.playedJson())
        FacesWire.PERSON -> onLook {
            val id = args.getLong(FacesWire.ID)
            var ok = store.person(id) != null
            if (ok && args.getBoolean(FacesWire.HAS_NAME)) ok = store.rename(id, args.getString(FacesWire.NAME))
            if (ok && args.containsKey(FacesWire.GREET_TICK)) ok = store.setGreet(id, args.getBoolean(FacesWire.GREET_TICK))
            engine.changed()
            ok
        }
        FacesWire.MERGE -> onLook {
            val from = args.getLong(FacesWire.ID)
            val into = args.getLong(FacesWire.OTHER)
            store.merge(from, into, automatic = false, now = System.currentTimeMillis()).also { if (it) engine.merged(from, into) }
        }
        FacesWire.NOT_SAME -> onLook {
            val a = args.getLong(FacesWire.ID)
            val b = args.getLong(FacesWire.OTHER)
            if (a == b || store.person(a) == null || store.person(b) == null) return@onLook false
            val pair = PersonPair.of(a, b)
            store.keptApart(pair, "no", System.currentTimeMillis())
            engine.keptApart(pair)
            true
        }
        FacesWire.DELETE -> onLook {
            val id = args.getLong(FacesWire.ID)
            store.delete(id).also { if (it) engine.deleted(id) }
        }
        FacesWire.DELETE_EVERYONE -> onLook {
            store.deleteEveryone()
            engine.deletedEveryone()
            true
        }
        else -> Bundle()
    }

    private fun json(text: String) = Bundle().apply { putString(FacesWire.JSON, text) }

    /** Runs [work] on the look thread (where the recogniser lives) and answers ok, waiting at most [CHANGE_WAIT_MS]. */
    private fun onLook(work: () -> Boolean): Bundle {
        val latch = CountDownLatch(1)
        var ok = false
        look.post {
            try {
                ok = work()
            } catch (e: Exception) {
                Log.w(TAG, "A change failed: ${e.javaClass.simpleName}")
            } finally {
                latch.countDown()
            }
        }
        val done = latch.await(CHANGE_WAIT_MS, TimeUnit.MILLISECONDS)
        return Bundle().apply { putBoolean(FacesWire.OK, done && ok) }
    }

    private fun tell(method: String, args: Bundle) {
        when (method) {
            FacesWire.CONFIG -> {
                engine.greetOn = args.getBoolean(FacesWire.GREETING)
                if (!args.getBoolean(FacesWire.CAMERA)) {
                    stopCamera()
                    cameraOff()
                }
            }
            FacesWire.PLAY_START -> look.post {
                if (state == ON) engine.playStarted(args.getLong(FacesWire.PIECE), args.getString(FacesWire.TITLE).orEmpty(), PlayOrigin.of(args.getString(FacesWire.ORIGIN)))
            }
            FacesWire.PLAY_END -> look.post { engine.playEnded() }
        }
    }

    private fun listen(l: IBinder?) {
        listener = l
        try {
            // The main process gone (a crash, or Android ended it): the camera stops until it comes back and asks again.
            l?.linkToDeath({ if (listener === l) look.post { stopCamera() } }, 0)
        } catch (e: Exception) {
            look.post { stopCamera() }
        }
        report()
    }

    // ---- The camera ------------------------------------------------------------------------------

    /** The camera on: the models first (fetched once), then ONNX Runtime, the camera, the recorder. */
    fun startCamera() = look.post {
        if (wanted) return@post
        wanted = true
        problem = null
        if (!OnnxFaces.available()) return@post fail(UNAVAILABLE, "Face recognition isn't available on this tablet.")
        val models = FaceModels(FacesFiles.models(context), Emulator.modelsSource() ?: UpdateSource.models)
        if (models.ready()) {
            open(models)
            return@post
        }
        setState(MODELS, 0)
        scope.launch {
            try {
                models.fetch { p -> if (p != progress) setState(MODELS, p) }
                look.post { if (wanted) open(models) }
            } catch (e: FaceModelFailure) {
                look.post { fail(PROBLEM, e.message ?: "The camera's models couldn't be fetched.") }
            } catch (e: Exception) {
                look.post { fail(PROBLEM, "The camera's models couldn't be fetched.") }
            }
        }
    }

    private fun open(models: FaceModels) {
        if (!wanted) return
        try {
            if (onnx == null) onnx = OnnxFaces(models.detector, models.recognizer)
        } catch (e: Throwable) {
            return fail(PROBLEM, "The camera's models couldn't be loaded.")
        }
        val cam = FaceCamera(context, cameraHandler, ::frames) { why -> look.post { cameraFailed(why) } }
        val chosen = cam.choose() ?: return fail(PROBLEM, "This tablet has no front camera the app can use.")
        rotation = cam.rotation(chosen)
        recorder = try {
            MinuteRecorder(FacesFiles.recordings(context), chosen.size.width, chosen.size.height, recordHandler, { rotation }, ::minuteDone) { why ->
                Log.w(TAG, why)
            }.also { it.start() }
        } catch (e: Exception) {
            Log.w(TAG, "No recorder: ${e.javaClass.simpleName}")
            null
        }
        sweepRecordings()
        camera = cam
        choice = chosen
        cam.open(chosen, recorder?.surface)
        lookFrame = null
        liveFrame = null
        statsSince = SystemClock.elapsedRealtime()
        cpuSince = Process.getElapsedCpuTime()
        looks = 0
        lookMsSum = 0
        lookCpuSum = 0
        setState(ON)
        look.postDelayed(tick, TICK_MS)
    }

    private val tick: Runnable = object : Runnable {
        override fun run() {
            if (state != ON) return
            camera?.let { c -> choice?.let { rotation = c.rotation(it) } }
            figures()
            report()
            look.postDelayed(this, TICK_MS)
        }
    }

    private fun cameraFailed(why: String) {
        if (!wanted) return
        closeCamera()
        fail(PROBLEM, why)
        // Try again in a while: another app may have had the camera for a moment.
        look.postDelayed({ if (wanted && state == PROBLEM) retry() }, RETRY_MS)
    }

    private fun retry() {
        wanted = false
        startCamera()
    }

    /** The camera off: closed, the recorder's last minute finished, nothing analysed or recorded from now on. */
    fun stopCamera() = look.post {
        wanted = false
        closeCamera()
        if (state != UNAVAILABLE) setState(OFF)
    }

    private fun closeCamera() {
        look.removeCallbacks(tick)
        camera?.close()
        camera = null
        recorder?.stop()
        recorder = null
        engine.playEnded()
        engine.stopped()
        onnx?.close()
        onnx = null
        synchronized(liveLock) {
            liveJpeg = null
            liveLock.notifyAll()
        }
        decidePending(finalMinute = true)
    }

    private fun fail(newState: String, why: String) {
        problem = why
        setState(newState)
    }

    // ---- Frames ----------------------------------------------------------------------------------

    /** On the camera thread: the latest frame copied out for a look and for the live view, when each is free; the rest dropped. */
    private fun frames(reader: ImageReader) {
        val image = try {
            reader.acquireLatestImage()
        } catch (e: Exception) {
            null
        } ?: return
        try {
            val now = System.currentTimeMillis()
            if (!lookBusy && now - lastLookAt >= LOOK_EVERY_MS) {
                val f = lookFrame?.takeIf { it.width == image.width && it.height == image.height } ?: Frame(image.width, image.height).also { lookFrame = it }
                f.copy(image, now)
                lastLookAt = now
                lookBusy = true
                look.post { runLook(f) }
            }
            if (now < liveUntil && !liveBusy && now - lastLiveAt >= LIVE_EVERY_MS) {
                val f = liveFrame?.takeIf { it.width == image.width && it.height == image.height } ?: Frame(image.width, image.height).also { liveFrame = it }
                f.copy(image, now)
                lastLiveAt = now
                liveBusy = true
                live.post { runLive(f) }
            }
        } finally {
            image.close()
        }
    }

    private fun runLook(frame: Frame) {
        try {
            val faces = onnx ?: return
            val t0 = SystemClock.elapsedRealtime()
            val c0 = SystemClock.currentThreadTimeMillis()
            engine.look(frame, rotation, faces)
            looks++
            lookMsSum += SystemClock.elapsedRealtime() - t0
            lookCpuSum += SystemClock.currentThreadTimeMillis() - c0
        } catch (e: Exception) {
            Log.w(TAG, "A look failed: ${e.javaClass.simpleName}")
        } finally {
            lookBusy = false
        }
    }

    private fun runLive(frame: Frame) {
        try {
            val pixels = frame.width * frame.height
            if (liveRgb.size != pixels) {
                liveRgb = IntArray(pixels)
                liveLuma = ByteArray(pixels)
            }
            val (w, h) = frame.toRgb(rotation, liveRgb, liveLuma)
            val jpeg = Pictures.live(liveRgb, w, h, engine.latest)
            synchronized(liveLock) {
                liveJpeg = jpeg
                liveSeq++
                liveAt = frame.at
                liveLock.notifyAll()
            }
        } catch (e: Exception) {
            Log.w(TAG, "A live frame failed: ${e.javaClass.simpleName}")
        } finally {
            liveBusy = false
        }
    }

    /** The live view's next frame after [since], waiting at most [waitMs]; asking keeps the live view going for a few seconds. */
    private fun frame(since: Long, waitMs: Long): Bundle {
        liveUntil = System.currentTimeMillis() + LIVE_KEEP_MS
        val deadline = SystemClock.elapsedRealtime() + waitMs
        synchronized(liveLock) {
            while ((liveJpeg == null || liveSeq <= since) && state == ON) {
                val left = deadline - SystemClock.elapsedRealtime()
                if (left <= 0) break
                liveLock.wait(left)
            }
            val jpeg = liveJpeg ?: return Bundle()
            if (liveSeq <= since && waitMs > 0) return Bundle()
            return Bundle().apply {
                putByteArray(FacesWire.JPEG, jpeg)
                putLong(FacesWire.SEQ, liveSeq)
                putLong(FacesWire.AT, liveAt)
            }
        }
    }

    // ---- Recording --------------------------------------------------------------------------------

    /** From a look: the minute had motion or a face; its thumbnail is the first such look's. */
    private fun activity(minute: Long, faces: Boolean, thumb: () -> ByteArray) {
        val before = minutes[minute] ?: 0
        minutes[minute] = before or (if (faces) 2 else 1)
        if (before == 0 && recorder != null) {
            try {
                FacesFiles.writeAtomically(FacesFiles.thumb(context, minute), thumb())
            } catch (e: Exception) {
                // A thumbnail is a nicety.
            }
        }
    }

    /** On the recorder's thread: a minute's file is whole; the one before it is kept or dropped now that its next is known. */
    private fun minuteDone(minute: Long, file: File) {
        look.post {
            pending += minute
            decidePending(finalMinute = !wanted)
            sweepRecordings()
        }
    }

    /** Keeps or drops each pending minute whose next minute is known (all of them when the camera stops). */
    private fun decidePending(finalMinute: Boolean) {
        val latest = pending.maxOrNull() ?: return
        val decide = if (finalMinute) pending.toList() else pending.filter { it < latest }
        for (m in decide) {
            val keep = RecordingRetention.keep(minutes.containsKey(m - 1), minutes.containsKey(m), minutes.containsKey(m + 1))
            if (keep) {
                val video = FacesFiles.video(context, m)
                val index = JSONObject().put("minute", m).put("bytes", video.length())
                    .put("motion", (minutes[m] ?: 0) and 1 != 0).put("faces", (minutes[m] ?: 0) and 2 != 0)
                FacesFiles.writeAtomically(FacesFiles.index(context, m), index.toString().toByteArray())
            } else {
                dropMinute(m)
            }
            pending.remove(m)
        }
        val oldest = (pending.minOrNull() ?: latest) - 2
        minutes.keys.removeAll { it < oldest }
    }

    private fun dropMinute(m: Long) {
        FacesFiles.video(context, m).delete()
        FacesFiles.thumb(context, m).delete()
        FacesFiles.index(context, m).delete()
    }

    /** Seven days at most, within the smaller of 20 GB and a quarter of the free space, the oldest first; and no torn files. */
    private fun sweepRecordings() {
        val dir = FacesFiles.recordings(context)
        val files = dir.listFiles().orEmpty()
        val now = System.currentTimeMillis()
        files.filter { it.name.endsWith(".part") && now - it.lastModified() > STALE_PART_MS }.forEach { it.delete() }
        val recorded = files.mapNotNull { f ->
            val m = f.name.removeSuffix(".mp4").takeIf { f.name.endsWith(".mp4") }?.toLongOrNull() ?: return@mapNotNull null
            RecordedMinute(m, f.length() + FacesFiles.thumb(context, m).length() + FacesFiles.index(context, m).length())
        }
        for (m in RecordingRetention.toDelete(recorded, now, dir.usableSpace)) dropMinute(m.minute)
        // Thumbnails of minutes never recorded (the camera stopped first) go too.
        files.filter { it.name.endsWith(".jpg") }.forEach { f ->
            val m = f.name.removeSuffix(".jpg").toLongOrNull() ?: return@forEach
            if (!FacesFiles.video(context, m).exists() && m !in minutes.keys && m !in pending) f.delete()
        }
    }

    // ---- Telling the main process ------------------------------------------------------------------

    private fun greeted(g: Greeting) {
        val l = listener ?: return
        try {
            FacesWire.event(
                l,
                FacesWire.GREET,
                Bundle().apply {
                    putLong(FacesWire.ID, g.personId)
                    putString(FacesWire.NAME, g.name)
                    putLongArray(FacesWire.PIECES, g.pieces)
                },
            )
        } catch (e: Exception) {
            // The main process is gone; it asks again when it's back.
        }
    }

    private fun setState(newState: String, newProgress: Int = -1) {
        state = newState
        progress = newProgress
        report()
    }

    private fun figures() {
        val now = SystemClock.elapsedRealtime()
        val wall = now - statsSince
        if (wall <= 0) return
        val cpu = Process.getElapsedCpuTime()
        val b = Bundle().apply {
            putLong(FacesWire.LOOK_MS, if (looks == 0) 0 else lookMsSum / looks)
            putLong(FacesWire.LOOK_CPU_MS, if (looks == 0) 0 else lookCpuSum / looks)
            putInt(FacesWire.CPU_PCT, ((cpu - cpuSince) * 100 / wall).toInt())
        }
        if (wall >= FIGURES_MS) {
            Log.i(TAG, "Faces: $looks looks in ${wall / 1000} s, ${b.getLong(FacesWire.LOOK_MS)} ms each (CPU ${b.getLong(FacesWire.LOOK_CPU_MS)} ms), process CPU ${b.getInt(FacesWire.CPU_PCT)}% of one core")
            statsSince = now
            cpuSince = cpu
            looks = 0
            lookMsSum = 0
            lookCpuSum = 0
            figures = b
        }
    }

    private fun report() {
        val l = listener ?: return
        val b = Bundle(figures).apply {
            putString(FacesWire.STATE, state)
            putString(FacesWire.PROBLEM, problem)
            putInt(FacesWire.PROGRESS, progress)
            putBoolean(FacesWire.RECORDING, recorder != null && state == ON)
        }
        try {
            FacesWire.event(l, FacesWire.STATUS, b)
        } catch (e: Exception) {
            // The main process is gone.
        }
    }

    fun shutdown() {
        stopCamera()
        val done = CountDownLatch(1)
        look.post { done.countDown() }
        done.await(SHUTDOWN_WAIT_MS, TimeUnit.MILLISECONDS)
        scope.cancel()
        lookThread.quitSafely()
        cameraThread.quitSafely()
        recordThread.quitSafely()
        liveThread.quitSafely()
    }

    companion object {
        private const val TAG = "Faces"
        const val OFF = "off"
        const val MODELS = "models"
        const val ON = "on"
        const val PROBLEM = "problem"
        const val UNAVAILABLE = "unavailable"

        /** Palm's pace: a look every half second. */
        const val LOOK_EVERY_MS = 500L

        /** The live view's pace at most: ten frames a second. */
        const val LIVE_EVERY_MS = 100L
        const val LIVE_KEEP_MS = 3_000L
        const val MAX_FRAME_WAIT_MS = 1_000L
        const val CHANGE_WAIT_MS = 5_000L
        const val TICK_MS = 10_000L
        const val FIGURES_MS = 60_000L
        const val RETRY_MS = 30_000L
        const val STALE_PART_MS = 5 * 60_000L
        const val SHUTDOWN_WAIT_MS = 5_000L
    }
}
