package dev.spendcodex.ui.journal

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import dagger.hilt.android.AndroidEntryPoint
import dev.spendcodex.MainActivity
import dev.spendcodex.R
import dev.spendcodex.Texts
import dev.spendcodex.data.log.AppLog
import dev.spendcodex.ui.Usage
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Keeps the process running for the same request the journal observes. No notes, images or keys in intents. */
@AndroidEntryPoint
class ReadingService : Service() {
    @Inject lateinit var input: JournalInput
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var monitor: Job? = null
    private val notifications get() = getSystemService(NotificationManager::class.java)!!

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        monitor?.cancel()
        val initial = input.state.value
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, Texts.AI_CHANNEL, NotificationManager.IMPORTANCE_LOW))
        var message = initial.progress
        try {
            startForeground(PROGRESS, notification(message, ongoing = true))
        } catch (e: RuntimeException) {
            AppLog.w("ReadingService", "Foreground execution unavailable", e)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        monitor = scope.launch {
            val end = input.state.first { state ->
                if (state.busy && state.progress != message) {
                    message = state.progress
                    show(PROGRESS, message, ongoing = true)
                }
                !state.busy
            }
            if (stopSelfResult(startId)) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                if (!Usage.isForeground) {
                    val result = when {
                        end.ai is AiUi.Failed -> Texts.AI_FAILED_NOTICE
                        end.ai is AiUi.Result -> Texts.AI_RESULT
                        initial.batchId == input.lastSavedBatch -> Texts.AI_SAVED
                        else -> null // cancelled or replaced
                    }
                    if (result != null) show(RESULT, result, ongoing = false)
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun show(id: Int, message: String, ongoing: Boolean) {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        notifications.notify(id, notification(message, ongoing))
    }

    private fun notification(message: String, ongoing: Boolean): Notification {
        val open = Intent(this, MainActivity::class.java).setAction(OPEN_JOURNAL)
        val tap = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(message)
            .setContentIntent(tap)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setOnlyAlertOnce(true)
            .setAutoCancel(!ongoing)
            .setOngoing(ongoing)
            .apply {
                if (ongoing) {
                    setProgress(0, 0, true)
                    if (Build.VERSION.SDK_INT >= 31) setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                }
            }.build()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val OPEN_JOURNAL = "dev.spendcodex.OPEN_JOURNAL"
        private const val CHANNEL = "recognition"
        private const val PROGRESS = 101
        private const val RESULT = 102

        fun start(context: Context) {
            try {
                context.startForegroundService(Intent(context, ReadingService::class.java))
            } catch (e: RuntimeException) {
                // Android can deny a start as the app goes into the background. Continue the in-process request.
                AppLog.w("ReadingService", "Could not start foreground service", e)
            }
        }

        fun clearResult(context: Context) {
            context.getSystemService(NotificationManager::class.java)?.cancel(RESULT)
        }
    }
}
