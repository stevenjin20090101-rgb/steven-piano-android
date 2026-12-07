// ============================================================================
//  Steven Piano - Android player for the self-playing acoustic piano
//  Copyright (c) 2026 Steven Jin <stevenjin20090101@gmail.com>
//  Original author & creator: Steven Jin.
//  Licensed under the MIT License (see LICENSE). This copyright and attribution
//  notice MUST be preserved in all copies or substantial portions of the work.
//  Authorship provenance (Ed25519 fingerprint): eab16a502f679465  - see PROVENANCE.md
// ============================================================================

package dev.stevenjin.stevenpiano.faces

import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * A face the detector found, in the frame's pixels: its box, the detector's score, and five points (right eye, left eye,
 * nose tip, right and left corners of the mouth) as x, y pairs.
 */
class FaceBox(val x: Float, val y: Float, val w: Float, val h: Float, val score: Float, val landmarks: FloatArray) {
    val centreX: Float get() = x + w / 2
    val centreY: Float get() = y + h / 2
}

/**
 * OpenCV Zoo's YuNet (`face_detection_yunet_2023mar.onnx`, MIT) as OpenCV's own `FaceDetectorYN` reads it (M90), ported
 * from `modules/objdetect/src/face_detect.cpp`: an input of 640 x 640, BGR, 0-255, the frame padded at the right and the
 * bottom; three strides (8, 16, 32), each with a class score, an object score, a box and five points per cell; a face's
 * score is the square root of the two scores (each clamped to 0-1); then non-maximum suppression.
 */
object YuNet {
    const val SIZE = 640
    val STRIDES = intArrayOf(8, 16, 32)

    /** Palm's detector settings. */
    const val SCORE = 0.80f
    const val NMS = 0.30f
    private const val TOP_K = 5000

    /** One stride's four outputs, flat, as the model gives them. */
    class Stride(val cls: FloatArray, val obj: FloatArray, val bbox: FloatArray, val kps: FloatArray)

    /** The faces in one run's outputs, [strides] in [STRIDES] order, for an input [width] x [height] (640 x 640). */
    fun decode(strides: List<Stride>, width: Int = SIZE, height: Int = SIZE, score: Float = SCORE, nms: Float = NMS): List<FaceBox> {
        val found = ArrayList<FaceBox>()
        for ((n, stride) in STRIDES.withIndex()) {
            val out = strides[n]
            val cols = width / stride
            val rows = height / stride
            for (r in 0 until rows) {
                for (c in 0 until cols) {
                    val idx = r * cols + c
                    val clsScore = min(max(out.cls[idx], 0f), 1f)
                    val objScore = min(max(out.obj[idx], 0f), 1f)
                    if (clsScore * objScore < score * score) continue
                    val s = sqrt(clsScore * objScore)
                    val cx = (c + out.bbox[idx * 4]) * stride
                    val cy = (r + out.bbox[idx * 4 + 1]) * stride
                    val w = exp(out.bbox[idx * 4 + 2]) * stride
                    val h = exp(out.bbox[idx * 4 + 3]) * stride
                    val points = FloatArray(10)
                    for (p in 0 until 5) {
                        points[2 * p] = (out.kps[idx * 10 + 2 * p] + c) * stride
                        points[2 * p + 1] = (out.kps[idx * 10 + 2 * p + 1] + r) * stride
                    }
                    found += FaceBox(cx - w / 2, cy - h / 2, w, h, s, points)
                }
            }
        }
        return suppress(found, nms)
    }

    /** Non-maximum suppression: the best first, and none overlapping a kept one by more than [iou]. */
    fun suppress(faces: List<FaceBox>, iou: Float = NMS): List<FaceBox> {
        val sorted = faces.sortedByDescending { it.score }.take(TOP_K)
        val kept = ArrayList<FaceBox>()
        for (face in sorted) if (kept.none { overlap(it, face) > iou }) kept += face
        return kept
    }

    /** Intersection over union of two boxes. */
    fun overlap(a: FaceBox, b: FaceBox): Float {
        val ix = max(0f, min(a.x + a.w, b.x + b.w) - max(a.x, b.x))
        val iy = max(0f, min(a.y + a.h, b.y + b.h) - max(a.y, b.y))
        val inter = ix * iy
        val union = a.w * a.h + b.w * b.h - inter
        return if (union <= 0f) 0f else inter / union
    }
}
