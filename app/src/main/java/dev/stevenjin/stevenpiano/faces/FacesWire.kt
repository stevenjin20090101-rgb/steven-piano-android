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
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import java.io.File

/**
 * How the app's main process and the faces process talk (M90): one bound service, not exported, so only this app (its own
 * uid, checked again on every call) reaches it, through a plain [Binder] and three transactions:
 *
 * - [CALL]: a method's name and a [Bundle] in, a [Bundle] back. The main process makes every call on its own small pool
 *   with a deadline ([FacesClient]); a hung faces process never holds up a thread of the player's, the watches' or the
 *   web server's past it.
 * - [TELL]: a method's name and a [Bundle], one-way (the caller never waits): the switches, and pieces starting and ending.
 * - [LISTEN]: the main process's own binder, to which the faces process tells its status and a greeting, one-way too.
 *
 * Nothing else crosses: pictures, crops and recordings are files the main process reads from [FacesFiles], by number.
 */
object FacesWire {
    const val DESCRIPTOR = "dev.stevenjin.stevenpiano.faces.FacesWire"
    const val CALL = IBinder.FIRST_CALL_TRANSACTION
    const val TELL = IBinder.FIRST_CALL_TRANSACTION + 1
    const val LISTEN = IBinder.FIRST_CALL_TRANSACTION + 2

    /** The listener's one transaction, one-way: a method's name and a [Bundle]. */
    const val EVENT = IBinder.FIRST_CALL_TRANSACTION

    // CALL methods.
    const val HELLO = "hello"
    const val FRAME = "frame"
    const val PEOPLE = "people"
    const val PERSON = "person"
    const val MERGE = "merge"
    const val NOT_SAME = "not-same"
    const val DELETE = "delete"
    const val DELETE_EVERYONE = "delete-everyone"
    const val VISITORS = "visitors"
    const val PLAYED = "played"

    // TELL methods.
    const val CONFIG = "config"
    const val PLAY_START = "play-start"
    const val PLAY_END = "play-end"

    // EVENT methods.
    const val STATUS = "status"
    const val GREET = "greet"

    // Keys.
    const val PID = "pid"
    const val OK = "ok"
    const val JSON = "json"
    const val JPEG = "jpeg"
    const val SEQ = "seq"
    const val AT = "at"
    const val ID = "id"
    const val OTHER = "other"
    const val NAME = "name"
    const val HAS_NAME = "hasName"
    const val GREET_TICK = "greet"
    const val CAMERA = "camera"
    const val GREETING = "greeting"
    const val DAYS = "days"
    const val PIECE = "piece"
    const val TITLE = "title"
    const val ORIGIN = "origin"
    const val PIECES = "pieces"
    const val STATE = "state"
    const val PROBLEM = "problem"
    const val PEOPLE_COUNT = "people"
    const val PROGRESS = "progress"
    const val LOOK_MS = "lookMs"
    const val LOOK_CPU_MS = "lookCpuMs"
    const val CPU_PCT = "cpuPct"
    const val RECORDING = "recording"

    fun call(binder: IBinder, method: String, args: Bundle = Bundle()): Bundle {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(DESCRIPTOR)
            data.writeString(method)
            data.writeBundle(args)
            binder.transact(CALL, data, reply, 0)
            reply.readException()
            return reply.readBundle(FacesWire::class.java.classLoader) ?: Bundle()
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    fun tell(binder: IBinder, method: String, args: Bundle = Bundle(), code: Int = TELL, descriptor: String = DESCRIPTOR) {
        val data = Parcel.obtain()
        try {
            data.writeInterfaceToken(descriptor)
            data.writeString(method)
            data.writeBundle(args)
            binder.transact(code, data, null, IBinder.FLAG_ONEWAY)
        } finally {
            data.recycle()
        }
    }

    fun listen(binder: IBinder, listener: IBinder) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(DESCRIPTOR)
            data.writeStrongBinder(listener)
            binder.transact(LISTEN, data, reply, 0)
            reply.readException()
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    /** An event to the main process's listener (one-way). */
    fun event(listener: IBinder, method: String, args: Bundle) = tell(listener, method, args, EVENT, LISTENER)

    const val LISTENER = "dev.stevenjin.stevenpiano.faces.FacesListener"
}

/** A binder that answers only this app's own uid; [read] gives each transaction's method and arguments. */
abstract class OwnBinder(private val descriptor: String) : Binder() {
    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == INTERFACE_TRANSACTION) return super.onTransact(code, data, reply, flags)
        if (Binder.getCallingUid() != Process.myUid()) return false
        data.enforceInterface(descriptor)
        return transact(code, data, reply)
    }

    protected abstract fun transact(code: Int, data: Parcel, reply: Parcel?): Boolean

    protected fun read(data: Parcel): Pair<String, Bundle> {
        val method = data.readString().orEmpty()
        val args = data.readBundle(OwnBinder::class.java.classLoader) ?: Bundle()
        return method to args
    }
}

/**
 * Where the faces' files live (M90), app-private under `files/faces/` (never shared storage; the app allows no backup and
 * its extraction rules exclude everything): the models, the people's crops and snapshots, and the recordings. Files are
 * named by number only, so a name from a request can never reach a path.
 */
object FacesFiles {
    fun root(context: Context): File = File(context.filesDir, "faces")

    fun models(context: Context): File = File(root(context), "models")

    fun crops(context: Context): File = File(root(context), "people/crops")

    fun snaps(context: Context): File = File(root(context), "people/snaps")

    fun people(context: Context): File = File(root(context), "people")

    fun recordings(context: Context): File = File(root(context), "recordings")

    fun crop(context: Context, faceId: Long): File = File(crops(context), "$faceId.jpg")

    fun snapshot(context: Context, detectionId: Long): File = File(snaps(context), "$detectionId.jpg")

    fun video(context: Context, minute: Long): File = File(recordings(context), "$minute.mp4")

    fun thumb(context: Context, minute: Long): File = File(recordings(context), "$minute.jpg")

    fun index(context: Context, minute: Long): File = File(recordings(context), "$minute.json")

    /** Writes [bytes] to [file] whole or not at all (a temporary file, then a rename). */
    fun writeAtomically(file: File, bytes: ByteArray) {
        file.parentFile?.mkdirs()
        val part = File(file.parentFile, file.name + ".part")
        part.writeBytes(bytes)
        if (!part.renameTo(file)) {
            part.delete()
        }
    }
}

/** Which process this is (M90): the faces process (`:faces`) builds none of the app's graph. */
object FacesProcess {
    const val SUFFIX = ":faces"

    fun isFaces(context: Context): Boolean = name(context).endsWith(SUFFIX)

    fun name(context: Context): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) return android.app.Application.getProcessName()
        return try {
            File("/proc/self/cmdline").readBytes().takeWhile { it != 0.toByte() }.toByteArray().toString(Charsets.UTF_8)
        } catch (e: Exception) {
            context.packageName
        }
    }
}
