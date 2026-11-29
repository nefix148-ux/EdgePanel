package com.example.edgepanel

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private lateinit var batteryBox: LinearLayout

    // true, пока пользователь выдаёт разрешение «Поверх других окон»: после возврата включаем панель сами.
    private var pendingStart = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val pad = dp(24)
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.gravity = Gravity.CENTER
        root.setPadding(pad, pad, pad, pad)

        val hint = TextView(this)
        hint.text = getString(R.string.hint)
        hint.textSize = 18f
        root.addView(hint)

        val on = Button(this)
        on.text = getString(R.string.btn_on)
        on.setOnClickListener { start() }
        root.addView(on)

        val off = Button(this)
        off.text = getString(R.string.btn_off)
        off.setOnClickListener { stop() }
        root.addView(off)

        // Запуск в окне платформа поддерживает только во freeform-режиме: без него приложения откроются на весь экран.
        root.addView(note(R.string.hint_freeform))
        val dev = Button(this)
        dev.text = getString(R.string.btn_dev_settings)
        dev.setOnClickListener { openSettings(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS, R.string.err_dev_settings) }
        root.addView(dev)

        // Экономия батареи может выгрузить панель из памяти: пока она не отключена, предлагаем отключить.
        batteryBox = LinearLayout(this)
        batteryBox.orientation = LinearLayout.VERTICAL
        batteryBox.addView(note(R.string.hint_battery))
        val battery = Button(this)
        battery.text = getString(R.string.btn_battery)
        battery.setOnClickListener { requestBatteryExemption() }
        batteryBox.addView(battery)
        root.addView(batteryBox)

        // Экран может не поместиться (ландшафт, крупный шрифт), поэтому прокрутка.
        val scroll = ScrollView(this)
        scroll.isFillViewport = true
        scroll.addView(root)
        setContentView(scroll)
    }

    override fun onResume() {
        super.onResume()
        batteryBox.visibility = if (isIgnoringBatteryOptimizations()) View.GONE else View.VISIBLE
        // Вернулись с экрана разрешений: если разрешение выдали, включаем панель без второго нажатия.
        if (pendingStart) {
            pendingStart = false
            if (Settings.canDrawOverlays(this)) start()
        }
    }

    private fun start() {
        if (!Settings.canDrawOverlays(this)) {
            pendingStart = true
            Toast.makeText(this, R.string.hint_grant_overlay, Toast.LENGTH_LONG).show()
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
            return
        }
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        rememberEnabled(true)
        startForegroundService(Intent(this, EdgeService::class.java))
    }

    private fun stop() {
        rememberEnabled(false)
        stopService(Intent(this, EdgeService::class.java))
    }

    /** Запоминаем выбор пользователя, чтобы BootReceiver знал, нужно ли поднимать панель после перезагрузки. */
    private fun rememberEnabled(value: Boolean) {
        getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(Prefs.ENABLED, value)
            .apply()
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    /** Системный диалог «Не ограничивать работу в фоне»; если его нет на этой прошивке, открываем общий список. */
    @SuppressLint("BatteryLife")
    private fun requestBatteryExemption() {
        try {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
            )
        } catch (e: Exception) {
            openSettings(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS, R.string.err_battery_settings)
        }
    }

    /** Открывает экран настроек; если такого экрана на прошивке нет, говорит об этом, а не падает. */
    private fun openSettings(action: String, errorRes: Int) {
        try {
            startActivity(Intent(action))
        } catch (e: Exception) {
            Toast.makeText(this, errorRes, Toast.LENGTH_LONG).show()
        }
    }

    private fun note(resId: Int): TextView {
        val tv = TextView(this)
        tv.setText(resId)
        tv.textSize = 14f
        tv.setPadding(0, dp(16), 0, dp(4))
        return tv
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
