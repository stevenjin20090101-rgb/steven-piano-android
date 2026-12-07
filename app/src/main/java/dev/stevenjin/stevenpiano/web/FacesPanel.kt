// ============================================================================
//  Steven Piano - Android player for the self-playing acoustic piano
//  Copyright (c) 2026 Steven Jin <stevenjin20090101@gmail.com>
//  Original author & creator: Steven Jin.
//  Licensed under the MIT License (see LICENSE). This copyright and attribution
//  notice MUST be preserved in all copies or substantial portions of the work.
//  Authorship provenance (Ed25519 fingerprint): eab16a502f679465  - see PROVENANCE.md
// ============================================================================

package dev.stevenjin.stevenpiano.web

import org.json.JSONObject
import java.io.File
import java.time.LocalDate

/** A live view's frame: the JPEG with its boxes and names drawn in, its number and when it was taken. */
class LiveFrame(val jpeg: ByteArray, val seq: Long, val at: Long)

/** The faces' files the panel may read, by number only. */
enum class FaceFile { FACE, SNAPSHOT, THUMB, VIDEO }

/**
 * The camera and the people it knows, as the web panel's People page and Settings › Camera reach them (M90). Every
 * answer is for a signed-in session only (the routes are READ or WRITE); nothing here is ever offered to a guest. A
 * null answer means the faces process didn't answer in time.
 */
interface FacesPanel {
    /** The switches, what the camera is doing, and whether a live view runs here. */
    fun status(): JSONObject

    /** The Camera switch; a refusal in words, or null. */
    suspend fun setCamera(on: Boolean): String?

    suspend fun setGreet(on: Boolean)

    /** Whether the camera runs (looks, live view, recording). */
    fun running(): Boolean

    /** The live view's next frame after [since], waiting at most [waitMs]. */
    fun frame(since: Long, waitMs: Long): LiveFrame?

    /** One live stream at a time: true when this one may start (then [doneWatching] when it ends). */
    fun tryWatch(): Boolean

    fun doneWatching()

    fun people(): JSONObject?

    /** A person renamed ([rename], [name] null for none) and/or ticked; false when there's no such person. */
    fun person(id: Long, rename: Boolean, name: String?, greet: Boolean?): Boolean?

    fun merge(from: Long, into: Long): Boolean?

    fun notSame(a: Long, b: Long): Boolean?

    fun delete(id: Long): Boolean?

    fun deleteEveryone(): Boolean?

    fun visitors(days: Int): JSONObject?

    fun played(): JSONObject?

    /** The recorded minutes of [day] (today when null), and the days that have any. */
    fun recordings(day: LocalDate?): JSONObject

    /** The file [kind] numbered [id], or null when there is none. */
    fun file(kind: FaceFile, id: Long): File?
}
