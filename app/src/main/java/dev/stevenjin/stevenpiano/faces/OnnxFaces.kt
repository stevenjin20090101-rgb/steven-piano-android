// ============================================================================
//  Steven Piano - Android player for the self-playing acoustic piano
//  Copyright (c) 2026 Steven Jin <stevenjin20090101@gmail.com>
//  Original author & creator: Steven Jin.
//  Licensed under the MIT License (see LICENSE). This copyright and attribution
//  notice MUST be preserved in all copies or substantial portions of the work.
//  Authorship provenance (Ed25519 fingerprint): eab16a502f679465  - see PROVENANCE.md
// ============================================================================

package dev.stevenjin.stevenpiano.faces

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * YuNet and SFace on the app's ONNX Runtime (1.28, never bumped) in the faces process (M90): the CPU alone, ONE intra-op
 * thread (so each run is the calling thread's own work, at the look thread's background priority), sequential, every
 * graph optimisation. Called on the look thread alone. The inputs go in through direct buffers kept from look to look,
 * filled in one bulk copy: handed a plain FloatBuffer, ONNX Runtime copies it a float at a time, which was most of a
 * look's time on the emulator.
 */
class OnnxFaces(detector: File, recognizer: File) : Closeable {
    private val env = OrtEnvironment.getEnvironment()
    private val options = OrtSession.SessionOptions().apply {
        setIntraOpNumThreads(1)
        setInterOpNumThreads(1)
        setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
    }
    private val yunet: OrtSession = env.createSession(detector.path, options)
    private val sface: OrtSession = try {
        env.createSession(recognizer.path, options)
    } catch (e: Exception) {
        yunet.close()
        throw e
    }
    private val input = FloatArray(3 * YuNet.SIZE * YuNet.SIZE)
    private val inputBuffer = direct(input.size)
    private val cropBuffer = direct(3 * FaceAlign.SIZE * FaceAlign.SIZE)

    /**
     * The faces in [rgb] (packed 0xRRGGBB, [width] x [height], at most 640 x 640): the frame goes in as BGR planes, padded
     * with black at the right and the bottom, as OpenCV's detector pads it.
     */
    fun detect(rgb: IntArray, width: Int, height: Int): List<FaceBox> {
        require(width <= YuNet.SIZE && height <= YuNet.SIZE) { "The frame is larger than the detector's input" }
        val plane = YuNet.SIZE * YuNet.SIZE
        input.fill(0f)
        for (y in 0 until height) {
            val row = y * YuNet.SIZE
            for (x in 0 until width) {
                val p = rgb[y * width + x]
                input[row + x] = (p and 0xFF).toFloat()
                input[plane + row + x] = ((p shr 8) and 0xFF).toFloat()
                input[2 * plane + row + x] = ((p shr 16) and 0xFF).toFloat()
            }
        }
        val shape = longArrayOf(1, 3, YuNet.SIZE.toLong(), YuNet.SIZE.toLong())
        OnnxTensor.createTensor(env, filled(inputBuffer, input), shape).use { tensor ->
            yunet.run(mapOf(YUNET_INPUT to tensor)).use { result ->
                fun read(name: String): FloatArray {
                    val buffer = (result.get(name).get() as OnnxTensor).floatBuffer
                    return FloatArray(buffer.remaining()).also { buffer.get(it) }
                }
                val strides = YuNet.STRIDES.map { s -> YuNet.Stride(read("cls_$s"), read("obj_$s"), read("bbox_$s"), read("kps_$s")) }
                return YuNet.decode(strides).filter { it.x + it.w > 0 && it.y + it.h > 0 && it.x < width && it.y < height }
            }
        }
    }

    /** SFace's feature for an aligned crop ([FaceAlign.crop]), at unit length. */
    fun feature(crop: FloatArray): FloatArray {
        val shape = longArrayOf(1, 3, FaceAlign.SIZE.toLong(), FaceAlign.SIZE.toLong())
        OnnxTensor.createTensor(env, filled(cropBuffer, crop), shape).use { tensor ->
            sface.run(mapOf(SFACE_INPUT to tensor)).use { result ->
                val buffer = (result.get(0) as OnnxTensor).floatBuffer
                val out = FloatArray(buffer.remaining()).also { buffer.get(it) }
                check(out.size == FaceMath.FEATURE) { "SFace gave ${out.size} values" }
                return FaceMath.normalised(out)
            }
        }
    }

    override fun close() {
        yunet.close()
        sface.close()
        options.close()
    }

    companion object {
        private const val YUNET_INPUT = "input"
        private const val SFACE_INPUT = "data"

        private fun direct(floats: Int): FloatBuffer = ByteBuffer.allocateDirect(floats * Float.SIZE_BYTES).order(ByteOrder.nativeOrder()).asFloatBuffer()

        /** [buffer] holding [values] (one bulk copy), from the start. */
        private fun filled(buffer: FloatBuffer, values: FloatArray): FloatBuffer {
            require(values.size == buffer.capacity()) { "The input is ${values.size} values, not ${buffer.capacity()}" }
            buffer.clear()
            buffer.put(values)
            buffer.rewind()
            return buffer
        }

        /** Whether ONNX Runtime loads in this process (it ships for arm64-v8a alone). */
        fun available(): Boolean = try {
            OrtEnvironment.getEnvironment()
            true
        } catch (e: Throwable) {
            false
        }
    }
}
