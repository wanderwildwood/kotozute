package com.wanderwildwood.kotozute.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.wanderwildwood.kotozute.data.R
import timber.log.Timber

/**
 * In the foreground while a Signal message is on its way out, so that leaving the app does not
 * stop it. It does no work of its own: the send runs where it was started, and
 * [com.wanderwildwood.kotozute.signalstore.SendCover] says when this starts and stops.
 */
class SignalSendService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            startForeground(NOTIFICATION_ID, buildNotification())
        } catch (e: RuntimeException) {
            // Android can refuse the foreground to an app that is already away. The send goes
            // on without it.
            Timber.w(e, "signal send: not allowed in the foreground now")
            stopSelf()
        }
        // Never brought back by the system: a send that was cut off is the outbox's to finish.
        return START_NOT_STICKY
    }

    // Most sends are over in a second or two. Android 12 and later wait about ten seconds before
    // showing a service's notification, so those show nothing.
    private fun buildNotification(): Notification {
        createChannel()
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.signal_sending_title))
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setShowWhen(false)
            .build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            CHANNEL_ID, getString(R.string.signal_sending_channel), NotificationManager.IMPORTANCE_LOW
        ).apply { setShowBadge(false) }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    companion object {
        private const val CHANNEL_ID = "signal_sending"
        private const val NOTIFICATION_ID = 5191

        /**
         * A plain start, not startForegroundService: that one crashes the app if the service is
         * stopped before it reaches the foreground, and a short message can be over by then.
         * Send is pressed with the app in front, where a plain start is allowed.
         */
        fun start(context: Context) {
            try {
                context.startService(Intent(context, SignalSendService::class.java))
            } catch (e: IllegalStateException) {
                Timber.i("signal send: begun with the app away, so not covered")
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, SignalSendService::class.java))
        }
    }
}
