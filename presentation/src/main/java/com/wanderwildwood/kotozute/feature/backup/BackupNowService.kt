package com.wanderwildwood.kotozute.feature.backup

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.wanderwildwood.kotozute.R
import com.wanderwildwood.kotozute.common.util.extensions.getLabel
import com.wanderwildwood.kotozute.interactor.PerformBackup
import com.wanderwildwood.kotozute.manager.NotificationManager
import com.wanderwildwood.kotozute.repository.BackupRepository
import dagger.android.AndroidInjection
import io.reactivex.android.schedulers.AndroidSchedulers
import io.reactivex.disposables.Disposable
import timber.log.Timber
import java.util.concurrent.TimeUnit
import javax.inject.Inject

/**
 * "Backup now", in the foreground so that leaving the app does not freeze it part way, as
 * [RestoreBackupService] is for a restore.
 *
 * Only the backup itself: unlike the scheduled one it does not ask how often backups are made,
 * and it removes no older ones. The screen reads its progress from the repository, as before.
 */
class BackupNowService : Service() {

    @Inject lateinit var performBackup: PerformBackup
    @Inject lateinit var backupRepo: BackupRepository
    @Inject lateinit var notificationManager: NotificationManager

    private val notification by lazy {
        notificationManager.getNotificationForBackup()
            .setContentTitle(getString(R.string.backup_backing_up))
            .setSmallIcon(R.drawable.ic_file_upload_black_24dp)
    }

    // All three are touched on the main thread only.
    private var running = false
    private var lastStartId = 0
    private var progress: Disposable? = null

    override fun onCreate() = AndroidInjection.inject(this)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        // On every start: Android ends an app that asks for this and does not follow it up.
        startForeground(NOTIFICATION_ID, notification.build())

        // A second press while one is running adds nothing, and must not end the first early.
        if (!running) {
            running = true
            showProgress()
            performBackup.execute(Unit, onError = { finish() }) { finish() }
        }

        return START_NOT_STICKY
    }

    private fun showProgress() {
        progress = backupRepo.getBackupProgress()
            .sample(200, TimeUnit.MILLISECONDS)
            .filter { it.running }
            // Where finish() also runs, so nothing is posted again once it is over.
            .observeOn(AndroidSchedulers.mainThread())
            .subscribe({ current ->
                val counted = current as? BackupRepository.Progress.Running
                notification
                    .setProgress(counted?.max ?: 0, counted?.count ?: 0, current.indeterminate)
                    .setContentText(current.getLabel(this))
                NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, notification.build())
            }, Timber::w)
    }

    private fun finish() {
        running = false
        progress?.dispose()
        stopForeground(true)
        stopSelf(lastStartId)
    }

    override fun onDestroy() {
        progress?.dispose()
        super.onDestroy()
    }

    companion object {
        private const val NOTIFICATION_ID = -2

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, BackupNowService::class.java))
        }
    }
}
