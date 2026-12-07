// ============================================================================
//  Steven Piano - Android player for the self-playing acoustic piano
//  Copyright (c) 2026 Steven Jin <stevenjin20090101@gmail.com>
//  Original author & creator: Steven Jin.
//  Licensed under the MIT License (see LICENSE). This copyright and attribution
//  notice MUST be preserved in all copies or substantial portions of the work.
//  Authorship provenance (Ed25519 fingerprint): eab16a502f679465  - see PROVENANCE.md
// ============================================================================

package dev.stevenjin.stevenpiano.faces

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.os.SystemClock
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/** What the faces process last said of itself (M90), and whether it answers. */
data class FacesStatus(
    val state: String = FacesHost.OFF,
    val problem: String? = null,
    val progress: Int = -1,
    val recording: Boolean = false,
    val lookMs: Long = 0,
    val lookCpuMs: Long = 0,
    val cpuPct: Int = 0,
) {
    val on: Boolean get() = state == FacesHost.ON
}

/** How the main process reaches the faces process; a fake stands in for it in the tests. */
interface FacesLink {
    fun bind(): Boolean

    fun unbind()

    /** [method] in the faces process, or null when it didn't answer within [timeoutMs]. */
    fun call(method: String, args: Bundle, timeoutMs: Long): Bundle?

    fun tell(method: String, args: Bundle)

    /** Ends the faces process (same uid), which Android then starts again for the binding. */
    fun kill()
}

/**
 * The main process's side of the faces process (M90). Every call runs on [CALL_THREADS] threads of its own, with a
 * deadline, and is answered null when it takes longer: no thread of the player's, the watches' or the web server's ever
 * waits on the faces process past that. When calls stop being answered ([HUNG_AFTER] missed in a row), the faces process
 * is ended and Android starts it again; when it dies, its calls fail at once and it is bound again.
 */
class FacesClient(private val link: FacesLink, private val clock: () -> Long = SystemClock::elapsedRealtime) {
    private val watch = HangWatch(HUNG_AFTER) { link.kill() }

    @Volatile
    var lastUse = 0L
        private set

    /** Asks [method] of the faces process; null when it's away, slow or dead. */
    fun call(method: String, args: Bundle = Bundle(), timeoutMs: Long = CALL_TIMEOUT_MS): Bundle? {
        lastUse = clock()
        return link.call(method, args, timeoutMs).also { watch.answered(it != null) }
    }

    fun tell(method: String, args: Bundle = Bundle()) = link.tell(method, args)

    companion object {
        const val CALL_THREADS = 3
        const val CALL_TIMEOUT_MS = 3_000L
        const val HUNG_AFTER = 3
    }
}

/** Calls missed in a row (M90): the [after]th ends the faces process ([end]); an answer starts the count again. */
class HangWatch(private val after: Int, private val end: () -> Unit) {
    private val missed = AtomicInteger(0)

    fun answered(ok: Boolean) {
        if (ok) {
            missed.set(0)
        } else if (missed.incrementAndGet() >= after) {
            missed.set(0)
            end()
        }
    }
}

/**
 * Work run on [threads] threads of its own (with [queued] more waiting), each piece waited for at most its deadline (M90):
 * whatever the work does (a binder call into a faces process that hangs, or one stopped in a debugger), the caller is
 * answered null by then, and past the threads and the queue at once. The threads are all started before anything queues
 * (core = [threads]), so one hung call never holds up the next.
 */
class BoundedCalls(threads: Int, queued: Int, name: String) {
    private val pool = ThreadPoolExecutor(
        threads, threads, 30, TimeUnit.SECONDS, ArrayBlockingQueue(queued),
        ThreadFactory { r -> Thread(r, name).apply { isDaemon = true } },
    ).apply { allowCoreThreadTimeOut(true) }

    /** [work]'s answer, or null when it failed, wasn't done within [timeoutMs] or had no room. */
    fun <T> within(timeoutMs: Long, work: () -> T): T? {
        if (timeoutMs <= 0) return null
        val future = try {
            pool.submit(Callable { work() })
        } catch (e: RejectedExecutionException) {
            return null
        }
        return try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            future.cancel(true)
            null
        } catch (e: ExecutionException) {
            null
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        }
    }

    /** [work] on one of the threads, nobody waiting for it; dropped when there's no room. */
    fun execute(work: () -> Unit) {
        try {
            pool.execute(work)
        } catch (e: RejectedExecutionException) {
            // Full of calls that hang: the watchdog ends the faces process, and this is done again when it connects.
        }
    }
}

/**
 * The faces process over Android's binder (M90): bound on demand ([bind]), each call made on a small pool of its own and
 * waited for at most its deadline. Events (status, greeting) come back one-way to [listener].
 */
class BinderFacesLink(
    private val context: Context,
    private val status: (Bundle) -> Unit,
    private val greeting: (Bundle) -> Unit,
    private val connected: () -> Unit,
    private val log: (String) -> Unit,
) : FacesLink {
    @Volatile
    private var binder: IBinder? = null

    @Volatile
    private var pid = 0

    @Volatile
    private var bound = false
    private val lock = Object()

    private val calls = BoundedCalls(FacesClient.CALL_THREADS, QUEUED, "faces-call")

    private val listener = object : OwnBinder(FacesWire.LISTENER) {
        override fun transact(code: Int, data: Parcel, reply: Parcel?): Boolean {
            if (code != FacesWire.EVENT) return false
            val (method, args) = read(data)
            when (method) {
                FacesWire.STATUS -> status(args)
                FacesWire.GREET -> greeting(args)
            }
            return true
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (service == null) return
            synchronized(lock) {
                binder = service
                lock.notifyAll()
            }
            calls.execute {
                try {
                    FacesWire.listen(service, listener)
                    pid = FacesWire.call(service, FacesWire.HELLO).getInt(FacesWire.PID)
                    connected()
                } catch (e: Exception) {
                    log("The faces process didn't answer its first call: ${e.javaClass.simpleName}")
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            // The faces process died (a crash, or ended for hanging): Android starts it again for this binding.
            log("The faces process went away")
            binder = null
            pid = 0
            status(Bundle().apply { putString(FacesWire.STATE, RESTARTING) })
        }

        override fun onBindingDied(name: ComponentName?) {
            binder = null
            pid = 0
            unbind()
            bind()
        }
    }

    override fun bind(): Boolean {
        if (bound) return true
        bound = try {
            context.bindService(Intent(context, FacesService::class.java), connection, Context.BIND_AUTO_CREATE)
        } catch (e: SecurityException) {
            false
        }
        return bound
    }

    override fun unbind() {
        if (!bound) return
        bound = false
        binder = null
        try {
            context.unbindService(connection)
        } catch (e: IllegalArgumentException) {
            // Not bound after all.
        }
    }

    private fun binderWithin(ms: Long): IBinder? {
        binder?.let { return it }
        bind()
        val until = SystemClock.elapsedRealtime() + ms
        synchronized(lock) {
            while (binder == null) {
                val left = until - SystemClock.elapsedRealtime()
                if (left <= 0) break
                lock.wait(left)
            }
            return binder
        }
    }

    override fun call(method: String, args: Bundle, timeoutMs: Long): Bundle? {
        val start = SystemClock.elapsedRealtime()
        val b = binderWithin(minOf(timeoutMs, BIND_WAIT_MS)) ?: return null
        val left = timeoutMs - (SystemClock.elapsedRealtime() - start)
        return calls.within(left) { FacesWire.call(b, method, args) }
    }

    override fun tell(method: String, args: Bundle) {
        val b = binder ?: return
        try {
            FacesWire.tell(b, method, args)
        } catch (e: Exception) {
            // Gone: what it should know is told again when it connects.
        }
    }

    override fun kill() {
        val p = pid
        if (p != 0 && p != Process.myPid()) {
            log("The faces process stopped answering: ending it")
            Process.killProcess(p)
        }
    }

    companion object {
        const val RESTARTING = "restarting"
        private const val QUEUED = 6
        private const val BIND_WAIT_MS = 2_000L
    }
}
