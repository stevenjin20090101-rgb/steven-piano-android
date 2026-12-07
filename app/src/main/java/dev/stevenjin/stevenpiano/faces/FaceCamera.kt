// ============================================================================
//  Steven Piano - Android player for the self-playing acoustic piano
//  Copyright (c) 2026 Steven Jin <stevenjin20090101@gmail.com>
//  Original author & creator: Steven Jin.
//  Licensed under the MIT License (see LICENSE). This copyright and attribution
//  notice MUST be preserved in all copies or substantial portions of the work.
//  Authorship provenance (Ed25519 fingerprint): eab16a502f679465  - see PROVENANCE.md
// ============================================================================

package dev.stevenjin.stevenpiano.faces

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.display.DisplayManager
import android.media.ImageReader
import android.os.Handler
import android.util.Range
import android.util.Size
import android.view.Display
import android.view.Surface

/** The front camera's choice for this tablet: its id, the frame size, its frames per second and how its picture is turned. */
class CameraChoice(val id: String, val size: Size, val fps: Range<Int>?, val sensorOrientation: Int)

/**
 * The tablet's front camera (M90), Camera2, on the camera thread ([handler]): frames of [CameraChoice.size] (640 x 480
 * where the camera has it) into an [ImageReader] for the looks and the live view, and into the recorder's surface. No
 * sound is ever recorded: no microphone is opened anywhere here. [frames] hears each frame on the camera thread and must
 * hand it on fast; [problem] hears a failure in words.
 */
class FaceCamera(
    private val context: Context,
    private val handler: Handler,
    private val frames: (ImageReader) -> Unit,
    private val problem: (String) -> Unit,
) {
    private val manager = context.getSystemService(CameraManager::class.java)
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    @Volatile
    private var closed = false

    /** The front camera and its sizes, or null (with the reason told) when there is none. */
    fun choose(): CameraChoice? {
        val id = try {
            manager.cameraIdList.firstOrNull { manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT }
        } catch (e: Exception) {
            null
        } ?: return null
        val traits = manager.getCameraCharacteristics(id)
        val map = traits.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
        val sizes = map.getOutputSizes(ImageFormat.YUV_420_888)?.toList().orEmpty().filter { it.width <= YuNet.SIZE && it.height <= YuNet.SIZE }
        val size = sizes.firstOrNull { it.width == WIDTH && it.height == HEIGHT }
            ?: sizes.filter { it.width % 16 == 0 && it.height % 16 == 0 }.maxByOrNull { it.width * it.height }
            ?: return null
        val ranges = traits.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList().orEmpty()
        val fps = ranges.filter { it.upper == FPS }.maxByOrNull { it.lower } ?: ranges.filter { it.upper >= FPS }.minByOrNull { it.upper }
        return CameraChoice(id, size, fps, traits.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0)
    }

    /** Opens [choice] with [extra] (the recorder's surface) beside the reader. Needs the CAMERA permission. */
    @SuppressLint("MissingPermission")
    fun open(choice: CameraChoice, extra: Surface?) {
        if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            problem(NO_PERMISSION)
            return
        }
        closed = false
        val reader = ImageReader.newInstance(choice.size.width, choice.size.height, ImageFormat.YUV_420_888, 3)
        reader.setOnImageAvailableListener({ frames(it) }, handler)
        this.reader = reader
        try {
            manager.openCamera(choice.id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (closed) {
                        camera.close()
                        return
                    }
                    device = camera
                    configure(camera, choice, listOfNotNull(reader.surface, extra))
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (!closed) problem("Another app took the camera.")
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (!closed) problem("The camera stopped (error $error).")
                }
            }, handler)
        } catch (e: Exception) {
            problem("The camera couldn't open.")
        }
    }

    @Suppress("DEPRECATION")
    private fun configure(camera: CameraDevice, choice: CameraChoice, targets: List<Surface>) {
        try {
            camera.createCaptureSession(targets, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (closed) {
                        s.close()
                        return
                    }
                    session = s
                    try {
                        val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                            targets.forEach { addTarget(it) }
                            choice.fps?.let { set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
                        }
                        s.setRepeatingRequest(request.build(), null, handler)
                    } catch (e: Exception) {
                        problem("The camera couldn't start.")
                    }
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    problem("The camera couldn't start.")
                }
            }, handler)
        } catch (e: Exception) {
            problem("The camera couldn't start.")
        }
    }

    /** Closes everything; safe to call twice, and from any state. */
    fun close() {
        closed = true
        try {
            session?.close()
        } catch (e: Exception) {
            // Already closed.
        }
        session = null
        device?.close()
        device = null
        reader?.close()
        reader = null
    }

    /** How far to turn a frame clockwise so faces stand upright: the sensor's turn plus the screen's (a front camera). */
    fun rotation(choice: CameraChoice): Int {
        val display = context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
        val screen = when (display?.rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        return (choice.sensorOrientation + screen) % 360
    }

    companion object {
        const val WIDTH = 640
        const val HEIGHT = 480
        const val FPS = 15
        const val NO_PERMISSION = "The app may not use the camera. Allow it on the tablet."
    }
}
