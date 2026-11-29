package com.example.edgepanel

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.util.Log

/** Поднимает панель после перезагрузки телефона и после обновления приложения, если она была включена. */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return

        val enabled = context
            .getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
            .getBoolean(Prefs.ENABLED, false)
        if (!enabled || !Settings.canDrawOverlays(context)) return

        try {
            context.startForegroundService(Intent(context, EdgeService::class.java))
        } catch (e: Exception) {
            // Система может запретить запуск из фона: не падаем, пишем в лог и оставляем
            // уведомление «нажми, чтобы запустить» (тап пользователя запуск разрешает).
            Log.w(TAG, "start after boot failed", e)
            Notifications.showRestartPrompt(context)
        }
    }

    companion object {
        private const val TAG = "BootReceiver"
    }
}
