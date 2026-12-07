// ============================================================================
//  Steven Piano - Android player for the self-playing acoustic piano
//  Copyright (c) 2026 Steven Jin <stevenjin20090101@gmail.com>
//  Original author & creator: Steven Jin.
//  Licensed under the MIT License (see LICENSE). This copyright and attribution
//  notice MUST be preserved in all copies or substantial portions of the work.
//  Authorship provenance (Ed25519 fingerprint): eab16a502f679465  - see PROVENANCE.md
// ============================================================================

package dev.stevenjin.stevenpiano.faces

import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dev.stevenjin.stevenpiano.R

/**
 * The camera's service (M90), in its own process, `:faces` (the manifest's `android:process`): a crash, a hang or a slow
 * model here ends or slows this process alone, never the player, the power watches, the safety check or the web server,
 * which live in the main process. Bound (not exported) for the main process's calls ([FacesWire]); started in the
 * foreground as `camera`, with a quiet "Camera on", while the Camera switch is on ([ACTION_START]); [ACTION_STOP] closes
 * the camera and leaves the foreground.
 */
class FacesService : Service() {
    private lateinit var host: FacesHost

    override fun onCreate() {
        super.onCreate()
        host = FacesHost(applicationContext) {
            // Switched off over the binder: out of the foreground; the service ends once the main process unbinds.
            Handler(Looper.getMainLooper()).post {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder = host.binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                try {
                    ServiceCompat.startForeground(this, ID, notification(), CAMERA)
                } catch (e: RuntimeException) {   // no camera permission yet, or refused from the background
                    Log.w(TAG, "The camera's service couldn't come to the foreground: ${e.javaClass.simpleName}")
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                host.startCamera()
            }
            else -> {
                host.stopCamera()
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        host.shutdown()
        super.onDestroy()
    }

    private fun notification(): Notification = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_stat_piano)
        .setContentTitle(TITLE)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setSilent(true)
        .setShowWhen(false)
        .setCategory(NotificationCompat.CATEGORY_SERVICE)
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .build()

    companion object {
        private const val TAG = "FacesService"
        const val CHANNEL_ID = "camera"
        private const val ID = 15
        const val TITLE = "Camera on"
        const val ACTION_START = "dev.stevenjin.stevenpiano.faces.START"
        const val ACTION_STOP = "dev.stevenjin.stevenpiano.faces.STOP"

        private val CAMERA = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0

        fun createChannel(context: Context) {
            val channel = NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
                .setName("Camera")
                .setDescription("Shows while the piano's camera is on.")
                .setShowBadge(false)
                .build()
            NotificationManagerCompat.from(context).createNotificationChannel(channel)
        }

        /** The camera on; false when Android refused to start the service (from the background). */
        fun start(context: Context): Boolean = try {
            ContextCompat.startForegroundService(context, Intent(context, FacesService::class.java).setAction(ACTION_START))
            true
        } catch (e: IllegalStateException) {
            Log.w(TAG, "Android refused to start the camera's service from the background")
            false
        }

        /** The camera off (the service stays only while the main process is bound to it). */
        fun stop(context: Context) {
            try {
                context.startService(Intent(context, FacesService::class.java).setAction(ACTION_STOP))
            } catch (e: IllegalStateException) {
                context.stopService(Intent(context, FacesService::class.java))
            }
        }
    }
}
