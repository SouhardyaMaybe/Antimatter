package me.shadow.antimatter.terminal

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.IBinder
import me.shadow.antimatter.MainActivity
import me.shadow.antimatter.R

/**
 * Keeps the app process alive while PTY sessions exist so terminal sessions
 * keep running when the activity is in the background. The notification has
 * an Exit action that closes all sessions, stops the service, and removes the
 * notification.
 */
class TerminalService : Service() {
    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_EXIT) {
            TerminalRepository.closeAll(applicationContext)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        val sessionCount = intent?.getIntExtra(EXTRA_SESSION_COUNT, 0) ?: 0
        startForeground(NOTIFICATION_ID, buildNotification(sessionCount))
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Terminal sessions",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Keeps Antimatter terminal sessions running in the background"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(sessionCount: Int): Notification {
        val openApp = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            openApp,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val exitIntent = Intent(this, TerminalService::class.java).setAction(ACTION_EXIT)
        val exitPendingIntent = PendingIntent.getService(
            this,
            1,
            exitIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val exitAction = Notification.Action.Builder(
            Icon.createWithResource(this, R.drawable.ic_terminal_notification),
            "Exit",
            exitPendingIntent,
        ).build()
        val plural = if (sessionCount == 1) "session" else "sessions"
        val text = if (sessionCount > 0) {
            "$sessionCount terminal $plural running in the background"
        } else {
            "Terminal sessions stay alive in the background"
        }
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_terminal_notification)
            .setContentTitle("Antimatter terminal")
            .setContentText(text)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .addAction(exitAction)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "terminal_sessions"
        const val NOTIFICATION_ID = 1001
        const val EXTRA_SESSION_COUNT = "session_count"
        const val ACTION_EXIT = "me.shadow.antimatter.terminal.action.EXIT"

        fun update(context: Context, sessionCount: Int) {
            val appContext = context.applicationContext
            val intent = Intent(appContext, TerminalService::class.java)
                .putExtra(EXTRA_SESSION_COUNT, sessionCount)
            appContext.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val appContext = context.applicationContext
            appContext.getSystemService(NotificationManager::class.java)
                .cancel(NOTIFICATION_ID)
            appContext.stopService(Intent(appContext, TerminalService::class.java))
        }
    }
}
