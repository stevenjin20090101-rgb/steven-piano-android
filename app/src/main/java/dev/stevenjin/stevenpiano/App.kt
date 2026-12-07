// ============================================================================
//  Steven Piano - Android player for the self-playing acoustic piano
//  Copyright (c) 2026 Steven Jin <stevenjin20090101@gmail.com>
//  Original author & creator: Steven Jin.
//  Licensed under the MIT License (see LICENSE). This copyright and attribution
//  notice MUST be preserved in all copies or substantial portions of the work.
//  Authorship provenance (Ed25519 fingerprint): eab16a502f679465  - see PROVENANCE.md
// ============================================================================

package dev.stevenjin.stevenpiano

import android.app.Application
import android.content.Context
import android.os.Process
import android.os.StrictMode
import android.util.Log
import dev.stevenjin.stevenpiano.faces.FacesProcess
import dev.stevenjin.stevenpiano.faces.FacesService
import dev.stevenjin.stevenpiano.diag.Diagnostics
import dev.stevenjin.stevenpiano.service.ArtworkService
import dev.stevenjin.stevenpiano.service.FirmwareService
import dev.stevenjin.stevenpiano.service.ImportService
import dev.stevenjin.stevenpiano.service.PlaybackNotification
import dev.stevenjin.stevenpiano.service.PowerService
import dev.stevenjin.stevenpiano.service.StudioService
import dev.stevenjin.stevenpiano.service.UpdateService
import dev.stevenjin.stevenpiano.service.WebService
import kotlin.system.exitProcess

/**
 * Builds the [AppGraph] once per process, and the notification channels. First of all it puts
 * [CrashSilencer] in front of Android's crash handler, so a crash anywhere sends the piano the
 * stop sequence before the process ends, and then writes the app's own crash report (the Piano
 * tab's Share diagnostics sends it, and the next launch offers to).
 */
class App : Application() {
    lateinit var graph: AppGraph
        private set

    override fun onCreate() {
        super.onCreate()
        // M90: the camera's own process (`:faces`) builds none of the app: no graph, no piano, no watches, no web server.
        // A crash there ends that process alone, quietly; the main process starts it again.
        if (FacesProcess.isFaces(this)) {
            Thread.setDefaultUncaughtExceptionHandler { _, e ->
                Log.e("Faces", "The faces process stopped: ${e.javaClass.simpleName}")
                Process.killProcess(Process.myPid())
                exitProcess(FACES_CRASHED)
            }
            return
        }
        val crashReports = Diagnostics.crashReports(this)
        CrashSilencer.install(
            link = { if (::graph.isInitialized) graph.pianoLinkIfMade() else null },
            report = crashReports::write,
        )
        if (BuildConfig.DEBUG) watchStrictly()
        PlaybackNotification.createChannel(this)
        ImportService.createChannel(this)
        ArtworkService.createChannel(this)
        UpdateService.createChannel(this)
        WebService.createChannel(this)
        FirmwareService.createChannel(this)
        StudioService.createChannel(this)
        PowerService.createChannel(this)   // v1.39 — M77
        FacesService.createChannel(this)   // M90
        graph = AppGraph(this).also { it.start() }
    }
}

/** Debug builds log disk and network work on the main thread, leaked closeables and the like (StrictMode), without stopping. */
private fun watchStrictly() {
    StrictMode.setThreadPolicy(StrictMode.ThreadPolicy.Builder().detectAll().penaltyLog().build())
    StrictMode.setVmPolicy(StrictMode.VmPolicy.Builder().detectAll().penaltyLog().build())
}

private const val FACES_CRASHED = 10

/** The process's [AppGraph], from any Context. */
val Context.graph: AppGraph get() = (applicationContext as App).graph
