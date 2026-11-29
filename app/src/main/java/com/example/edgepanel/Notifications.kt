package com.example.edgepanel

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.util.Log

/** Уведомления: постоянное уведомление работающей панели и подсказка «Язычок остановился, нажми, чтобы запустить». */
object Notifications {

    private const val TAG = "Notifications"
    private const val CHANNEL_RUNNING = "edge"          // тот же id, что и в прежних версиях
    private const val CHANNEL_RESTART = "edge_restart"
    const val ID_RUNNING = 1
    private const val ID_RESTART = 2

    /** Постоянное уведомление работающей панели: тап открывает приложение, кнопка «Выключить» останавливает панель. */
    fun running(context: Context): Notification {
        channel(context, CHANNEL_RUNNING, R.string.app_name, NotificationManager.IMPORTANCE_MIN)

        val open = PendingIntent.getActivity(
            context, 0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            context, 1,
            Intent(context, EdgeService::class.java).setAction(EdgeService.ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stopAction = Notification.Action.Builder(
            Icon.createWithResource(context, R.drawable.ic_stat_edge),
            context.getString(R.string.btn_off),
            stop
        ).build()

        return Notification.Builder(context, CHANNEL_RUNNING)
            .setSmallIcon(R.drawable.ic_stat_edge)
            .setContentTitle(context.getString(R.string.notif_title))
            .setContentIntent(open)
            .addAction(stopAction)
            .build()
    }

    /**
     * Панель не смогла стать foreground. Тап по этому уведомлению запускает её заново: действие
     * пользователя системе подходит, в отличие от запуска из фона. Показывается, только если
     * панель была включена пользователем.
     */
    fun showRestartPrompt(context: Context) {
        try {
            val enabled = context.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
                .getBoolean(Prefs.ENABLED, false)
            if (!enabled) return

            val nm = channel(context, CHANNEL_RESTART, R.string.notif_restart_channel, NotificationManager.IMPORTANCE_LOW)
            val start = PendingIntent.getForegroundService(
                context, 2,
                Intent(context, EdgeService::class.java),
                PendingIntent.FLAG_IMMUTABLE
            )
            val notification = Notification.Builder(context, CHANNEL_RESTART)
                .setSmallIcon(R.drawable.ic_stat_edge)
                .setContentTitle(context.getString(R.string.notif_restart_title))
                .setContentText(context.getString(R.string.notif_restart_text))
                .setContentIntent(start)
                .setAutoCancel(true)
                .build()
            nm.notify(ID_RESTART, notification)
        } catch (e: Exception) {
            Log.w(TAG, "restart prompt failed", e)
        }
    }

    /** Убирает подсказку о перезапуске, когда панель всё-таки запустилась. */
    fun cancelRestartPrompt(context: Context) {
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(ID_RESTART)
        } catch (e: Exception) {
            Log.w(TAG, "cancel restart prompt failed", e)
        }
    }

    private fun channel(context: Context, id: String, nameRes: Int, importance: Int): NotificationManager {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(id, context.getString(nameRes), importance))
        return nm
    }
}
