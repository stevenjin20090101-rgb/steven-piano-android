// ============================================================================
//  Steven Piano - Android player for the self-playing acoustic piano
//  Copyright (c) 2026 Steven Jin <stevenjin20090101@gmail.com>
//  Original author & creator: Steven Jin.
//  Licensed under the MIT License (see LICENSE). This copyright and attribution
//  notice MUST be preserved in all copies or substantial portions of the work.
//  Authorship provenance (Ed25519 fingerprint): eab16a502f679465  - see PROVENANCE.md
// ============================================================================

package dev.stevenjin.stevenpiano.faces

import dev.stevenjin.stevenpiano.update.DownloadFailure
import dev.stevenjin.stevenpiano.update.DownloadProblem
import dev.stevenjin.stevenpiano.update.HttpUpdateServer
import dev.stevenjin.stevenpiano.update.UpdateSource
import dev.stevenjin.stevenpiano.update.VerifiedDownloader
import java.io.File
import java.net.URI

/** One of the camera's two models: its file's name, its pinned size and SHA-256. */
data class FaceModel(val file: String, val sizeBytes: Long, val sha256: String)

/**
 * The camera's models (M90), not in the APK: downloaded the first time the camera is switched on, from this repository's
 * release `models` on GitHub (Studio's own release, [UpdateSource.models]; on the emulator in debug builds, the server
 * `debug.stevenpiano.modelsurl` names), each to its pinned size and SHA-256 ([VerifiedDownloader]), into `files/faces/models/`
 * (not Studio's `files/models/`, whose store removes files it doesn't know). A file already there is checked again
 * before use; one that doesn't match is removed and fetched again.
 *
 * - YuNet, OpenCV Zoo's `face_detection_yunet_2023mar.onnx` (MIT), as `faces-yunet-v1.onnx`.
 * - SFace, OpenCV Zoo's `face_recognition_sface_2021dec.onnx` (Apache-2.0), as `faces-sface-v1.onnx`.
 */
class FaceModels(private val dir: File, private val source: UpdateSource) {
    val detector: File get() = File(dir, YUNET.file)
    val recognizer: File get() = File(dir, SFACE.file)

    /** Whether both are here and match their pins (each read once: about 39 MB). */
    fun ready(): Boolean = listOf(YUNET, SFACE).all { verified(it) }

    private fun verified(model: FaceModel): Boolean {
        val file = File(dir, model.file)
        if (!file.isFile) return false
        if (file.length() == model.sizeBytes && VerifiedDownloader.sha256Of(file) == model.sha256) return true
        file.delete()
        return false
    }

    /** Fetches what's missing; [progress] hears the percentage of both together. A failure says why in words. */
    suspend fun fetch(progress: (Int) -> Unit) {
        dir.mkdirs()
        val total = YUNET.sizeBytes + SFACE.sizeBytes
        var before = 0L
        val downloader = VerifiedDownloader(HttpUpdateServer(source, fileAccept = HttpUpdateServer.BINARY_ACCEPT))
        for (model in listOf(YUNET, SFACE)) {
            if (!verified(model)) {
                val url = urlOf(model)
                if (!source.allowsModel(url)) throw FaceModelFailure(NOT_ALLOWED)
                val target = VerifiedDownloader.Target(url, dir, model.file, model.sizeBytes, model.sha256, UpdateSource.MAX_MODEL_BYTES, FREE_MARGIN)
                try {
                    val base = before
                    downloader.download(target) { done, _ -> progress(((base + done) * 100 / total).toInt()) }
                } catch (e: DownloadFailure) {
                    throw FaceModelFailure(
                        when (e.problem) {
                            DownloadProblem.Mismatch -> "The camera's models didn't match their download; try again."
                            DownloadProblem.Stopped -> "The camera's models stopped downloading; try again."
                            DownloadProblem.Unreachable -> "Couldn't reach the download server for the camera's models."
                            DownloadProblem.NoRoom -> "There isn't enough free space for the camera's models."
                        },
                    )
                }
            }
            before += model.sizeBytes
            progress((before * 100 / total).toInt())
        }
    }

    /** The model's address: beside the models' list (`…/models.json` → `…/<file>`), so on GitHub the release `models`. */
    private fun urlOf(model: FaceModel): String =
        if (source === UpdateSource.models) "https://${UpdateSource.DOWNLOAD_HOST}${UpdateSource.MODELS_DOWNLOAD_PREFIX}${model.file}"
        else URI(source.manifestUrl).resolve(model.file).toString()

    companion object {
        val YUNET = FaceModel("faces-yunet-v1.onnx", 232_589, "8f2383e4dd3cfbb4553ea8718107fc0423210dc964f9f4280604804ed2552fa4")
        val SFACE = FaceModel("faces-sface-v1.onnx", 38_696_353, "0ba9fbfa01b5270c96627c4ef784da859931e02f04419c829e83484087c34e79")

        /** Free space kept beside the models. */
        const val FREE_MARGIN = 128L * 1024 * 1024
        private const val NOT_ALLOWED = "The camera's models aren't offered from this address."
    }
}

class FaceModelFailure(message: String) : Exception(message)
