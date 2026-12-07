// ============================================================================
//  Steven Piano - Android player for the self-playing acoustic piano
//  Copyright (c) 2026 Steven Jin <stevenjin20090101@gmail.com>
//  Original author & creator: Steven Jin.
//  Licensed under the MIT License (see LICENSE). This copyright and attribution
//  notice MUST be preserved in all copies or substantial portions of the work.
//  Authorship provenance (Ed25519 fingerprint): eab16a502f679465  - see PROVENANCE.md
// ============================================================================

package dev.stevenjin.stevenpiano.faces

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Bundle
import android.os.Handler
import android.view.Surface
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The camera recorded (M90): H.264 by the tablet's own encoder (MediaCodec, from a surface the camera draws into) and
 * MP4 by MediaMuxer, one file per minute of the clock, `<epoch minute>.mp4`, video only: no audio track, ever. At each
 * minute the encoder is asked for a key frame, and the file changes on it. [finished] hears each minute's file once it
 * is whole (on the recorder's thread, [handler]).
 */
class MinuteRecorder(
    private val dir: File,
    private val width: Int,
    private val height: Int,
    private val handler: Handler,
    private val rotation: () -> Int,
    private val finished: (minute: Long, file: File) -> Unit,
    private val problem: (String) -> Unit,
) {
    private val codec: MediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    val surface: Surface
    private var format: MediaFormat? = null
    private var muxer: MediaMuxer? = null
    private var track = -1
    private var minute = 0L
    private var part: File? = null
    private var base = 0L
    private var wrote = false
    private var turnWanted = false
    private var ended: CountDownLatch? = null
    @Volatile
    private var running = false

    init {
        val f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
            setInteger(MediaFormat.KEY_FRAME_RATE, FaceCamera.FPS)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, KEY_EVERY_S)
        }
        codec.setCallback(object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit

            override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) = output(index, info)

            override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                problem("The recorder stopped.")
            }

            override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
                this@MinuteRecorder.format = format
            }
        }, handler)
        codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        surface = codec.createInputSurface()
    }

    fun start() {
        dir.mkdirs()
        codec.start()
        running = true
        scheduleTurn()
    }

    private val turn = Runnable {
        if (!running) return@Runnable
        turnWanted = true
        try {
            codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
        } catch (e: IllegalStateException) {
            // Stopping: the last file closes at the end of the stream.
        }
        scheduleTurn()
    }

    private fun scheduleTurn() {
        val now = System.currentTimeMillis()
        handler.postDelayed(turn, MINUTE_MS - now % MINUTE_MS + 20)
    }

    private fun output(index: Int, info: MediaCodec.BufferInfo) {
        try {
            val buffer = codec.getOutputBuffer(index)
            val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
            val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
            if (!config && info.size > 0 && buffer != null) {
                if (key && (muxer == null || turnWanted)) {
                    close()
                    open(info.presentationTimeUs)
                }
                val m = muxer
                if (m != null) {
                    buffer.position(info.offset)
                    buffer.limit(info.offset + info.size)
                    val out = MediaCodec.BufferInfo().apply { set(0, info.size, (info.presentationTimeUs - base).coerceAtLeast(0), info.flags) }
                    m.writeSampleData(track, buffer, out)
                    wrote = true
                }
            }
            codec.releaseOutputBuffer(index, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                close()
                ended?.countDown()
            }
        } catch (e: Exception) {
            problem("The recorder stopped.")
        }
    }

    private fun open(ptsUs: Long) {
        val f = format ?: return
        turnWanted = false
        minute = System.currentTimeMillis() / MINUTE_MS
        val file = File(dir, "$minute.mp4.part")
        val m = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        m.setOrientationHint(rotation())
        track = m.addTrack(f)
        m.start()
        muxer = m
        part = file
        base = ptsUs
        wrote = false
    }

    private fun close() {
        val m = muxer ?: return
        muxer = null
        val file = part
        part = null
        try {
            m.stop()
        } catch (e: Exception) {
            file?.delete()
        } finally {
            m.release()
        }
        if (file != null && file.isFile && wrote) {
            val whole = File(dir, "$minute.mp4")
            if (file.renameTo(whole)) finished(minute, whole) else file.delete()
        } else {
            file?.delete()
        }
    }

    /** Ends the stream and closes the last file (waiting at most 2 s for it), then frees the encoder. Call off the recorder's thread. */
    fun stop() {
        if (!running) return
        running = false
        handler.removeCallbacks(turn)
        val latch = CountDownLatch(1)
        ended = latch
        try {
            codec.signalEndOfInputStream()
            latch.await(2, TimeUnit.SECONDS)
        } catch (e: Exception) {
            // Already stopped.
        }
        val closed = CountDownLatch(1)
        handler.post {
            close()
            try {
                codec.stop()
            } catch (e: Exception) {
                // Already stopped.
            }
            codec.release()
            surface.release()
            closed.countDown()
        }
        closed.await(2, TimeUnit.SECONDS)
    }

    companion object {
        /**
         * About 4.5 MB a minute at 640 x 480 and 15 frames a second; Android 13 and later may raise it to its own quality
         * floor (0.92 Mb/s on the emulator, about 7 MB a minute), still well inside the relay's 16 MB body.
         */
        const val BIT_RATE = 600_000
        const val KEY_EVERY_S = 2
        const val MINUTE_MS = 60_000L
    }
}
