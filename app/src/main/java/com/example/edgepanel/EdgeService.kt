package com.example.edgepanel

import android.app.ActivityOptions
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ResolveInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.provider.Settings
import android.util.Log
import android.util.LruCache
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.text.Collator
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Фоновый сервис: рисует «язычок» на левом краю экрана, а по тапу или свайпу вправо
 * открывает панель с закреплёнными приложениями (оверлей поверх остальных окон).
 */
class EdgeService : Service() {

    private lateinit var wm: WindowManager
    private val ui = Handler(Looper.getMainLooper())
    private var handle: View? = null
    private var panel: View? = null
    private var panelCard: LinearLayout? = null

    // Один фоновый поток на список приложений и иконки. Приоритет низкий, чтобы не отнимать
    // процессор у прокрутки; простаивающий поток сам завершается через 5 секунд.
    private val worker = ThreadPoolExecutor(
        1, 1, 5L, TimeUnit.SECONDS, LinkedBlockingQueue<Runnable>(),
        ThreadFactory { task ->
            Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                task.run()
            }, "EdgeService-bg")
        }
    ).apply { allowCoreThreadTimeOut(true) }

    // Иконки приложений CELL_DP x CELL_DP. Живут в службе, а не в списке: переживают закрытие панели.
    // В кэш пишет только главный поток, так после обновления пакета в него не попадает старая иконка.
    private val icons: LruCache<String, Bitmap> = object : LruCache<String, Bitmap>(ICON_CACHE_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    // Список приложений для «+»: собирается один раз и сбрасывается при изменении пакетов.
    private var appsCache: List<AppEntry>? = null

    // Закрепы, которые больше не запускаются (приложение удалено или отключено): не рисуем их и
    // не проверяем при каждом открытии. Сбрасывается вместе с изменением пакетов.
    private val brokenPins = HashSet<String>()

    // Растёт при каждом изменении пакетов или масштаба экрана. Фоновая работа, начатая раньше,
    // не кладёт свой результат в кэш: он мог устареть.
    private var generation = 0
    private var iconDensity = 0

    // Подписи приложений для экранного диктора (TalkBack): берутся в фоне и запоминаются.
    private val labels = HashMap<String, String>()

    // Какой экран панели открыт: список «+» (true) или сетка закреплённых (false). Нужно для кнопки «Назад».
    private var listShown = false

    // Строка «Значок убран · ОТМЕНИТЬ» внизу панели и таймер, который её убирает.
    private var undoBar: View? = null
    private val hideUndoRunnable = Runnable { hideUndoBar() }

    // Установка, обновление, удаление и отключение приложений: сбрасываем список «+» и старые иконки.
    private var packageReceiverRegistered = false
    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            generation++
            appsCache = null
            val pkg = intent.data?.schemeSpecificPart
            if (pkg != null) {
                icons.remove(pkg)
                brokenPins.remove(pkg)
                labels.remove(pkg)
            } else {
                icons.evictAll()
                brokenPins.clear()
                labels.clear()
            }
        }
    }

    // ---------- жизненный цикл ----------

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        iconDensity = resources.configuration.densityDpi
        // После startForegroundService startForeground нужно вызвать сразу, иначе система убьёт сервис.
        // На Android 12+ система может отказать (например, при запуске из фона): тогда
        // останавливаемся и сообщаем об этом, а не падаем.
        if (!startAsForeground()) {
            toast(R.string.err_start)
            // Оставляем уведомление: тап по нему запускает панель заново (действие пользователя системе подходит).
            Notifications.showRestartPrompt(this)
            stopSelf()
            return
        }
        Notifications.cancelRestartPrompt(this)
        // Разрешение на оверлей могли отозвать: вместо падения на addView просто останавливаемся.
        if (!Settings.canDrawOverlays(this)) {
            toast(R.string.err_overlay_permission)
            stopSelf()
            return
        }
        if (!showHandle()) {
            toast(R.string.err_start)
            stopSelf()
            return
        }
        registerPackageReceiver()
        warmUp()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            // «Выключить» в уведомлении: запоминаем выбор, чтобы после перезагрузки панель не поднималась.
            prefs().edit().putBoolean(Prefs.ENABLED, false).apply()
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Сменился масштаб экрана: нарисованные раньше иконки имеют неверный размер в пикселях.
        if (newConfig.densityDpi != iconDensity) {
            iconDensity = newConfig.densityDpi
            generation++
            icons.evictAll()
        }
        // Мог смениться язык: подписи для экранного диктора перечитаем.
        labels.clear()
        // Поворот экрана: закрываем панель и пересчитываем положение язычка.
        closePanel()
        val h = handle ?: return
        val lp = h.layoutParams as? WindowManager.LayoutParams ?: return
        lp.y = handleY()
        try {
            wm.updateViewLayout(h, lp)
        } catch (e: Exception) {
            // окно уже снято
        }
    }

    override fun onDestroy() {
        closePanel()
        val h = handle
        handle = null
        if (h != null) removeOverlay(h)
        if (packageReceiverRegistered) {
            packageReceiverRegistered = false
            try {
                unregisterReceiver(packageReceiver)
            } catch (e: IllegalArgumentException) {
                // уже снят
            }
        }
        worker.shutdownNow()
        ui.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    /** Переводит службу в foreground. Возвращает false, если система отказала. */
    private fun startAsForeground(): Boolean {
        return try {
            startForeground(Notifications.ID_RUNNING, Notifications.running(this))
            true
        } catch (e: Exception) {
            Log.w(TAG, "startForeground failed", e)
            false
        }
    }

    private fun registerPackageReceiver() {
        val filter = IntentFilter()
        filter.addAction(Intent.ACTION_PACKAGE_ADDED)
        filter.addAction(Intent.ACTION_PACKAGE_REMOVED)
        filter.addAction(Intent.ACTION_PACKAGE_REPLACED)
        filter.addAction(Intent.ACTION_PACKAGE_CHANGED)
        filter.addDataScheme("package")
        registerReceiver(packageReceiver, filter)
        packageReceiverRegistered = true
    }

    // ---------- окна-оверлеи ----------

    private fun overlayParams(w: Int, h: Int, focusable: Boolean): WindowManager.LayoutParams {
        var flags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        if (!focusable) flags = flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        return WindowManager.LayoutParams(
            w, h,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT
        )
    }

    private fun addOverlay(view: View, lp: WindowManager.LayoutParams): Boolean {
        return try {
            wm.addView(view, lp)
            true
        } catch (e: Exception) {
            Log.w(TAG, "addView failed", e)
            false
        }
    }

    private fun removeOverlay(view: View) {
        try {
            wm.removeView(view)
        } catch (e: Exception) {
            // окно уже снято
        }
    }

    /** Язычок по центру на 42% высоты экрана. */
    private fun handleY(): Int =
        (resources.displayMetrics.heightPixels * 0.42).toInt() - dp(48)

    // ---------- язычок ----------

    private fun showHandle(): Boolean {
        val view = View(this)
        val r = dp(10).toFloat()
        val bg = GradientDrawable()
        bg.setColor(Color.argb(140, 120, 120, 120))
        // скругление только справа: язычок прижат к левому краю
        bg.setCornerRadii(floatArrayOf(0f, 0f, r, r, r, r, 0f, 0f))
        view.background = bg
        // Для экранного диктора: описание и обычное нажатие (касания пальцем идут через слушатель ниже).
        view.contentDescription = getString(R.string.handle_desc)
        view.setOnClickListener { showPanel() }

        val lp = overlayParams(dp(18), dp(96), false)
        lp.gravity = Gravity.START or Gravity.TOP
        lp.y = handleY()

        // Порог дрожания пальца и время, после которого касание считается долгим нажатием.
        val slop = ViewConfiguration.get(this).scaledTouchSlop.toFloat()
        val longPress = ViewConfiguration.getLongPressTimeout().toLong()
        var downX = 0f
        var downY = 0f
        var opened = false
        view.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX
                    downY = e.rawY
                    opened = false
                }
                MotionEvent.ACTION_MOVE -> {
                    // свайп вправо больше чем на 30dp
                    if (!opened && e.rawX - downX > dp(30).toFloat()) {
                        opened = true
                        showPanel()
                    }
                }
                MotionEvent.ACTION_UP -> {
                    // Короткий тап: палец почти не сдвинулся ни по горизонтали, ни по вертикали
                    // и не держался дольше долгого нажатия. Движение влево, движение вдоль
                    // язычка по вертикали и долгое удержание панель не открывают.
                    val still = abs(e.rawX - downX) < slop && abs(e.rawY - downY) < slop
                    val quick = e.eventTime - e.downTime < longPress
                    if (!opened && still && quick) {
                        showPanel()
                    }
                }
            }
            true
        }

        // Просим систему не перехватывать касания язычка жестом «Назад» (API 29+).
        if (Build.VERSION.SDK_INT >= 29) {
            view.addOnLayoutChangeListener { v, left, top, right, bottom, _, _, _, _ ->
                v.systemGestureExclusionRects = listOf(Rect(0, 0, right - left, bottom - top))
            }
        }

        if (!addOverlay(view, lp)) return false
        handle = view
        return true
    }

    // ---------- панель ----------

    private fun showPanel() {
        if (panel != null) return

        val root = PanelRoot(this) { onPanelBack() }
        root.setBackgroundColor(Color.argb(70, 0, 0, 0))
        root.setOnClickListener { closePanel() }

        val card = LinearLayout(this)
        card.orientation = LinearLayout.VERTICAL
        card.isClickable = true
        card.setPadding(dp(12), dp(12), dp(12), dp(12))
        val bg = GradientDrawable()
        bg.setColor(Color.argb(235, 30, 30, 30))
        bg.setCornerRadius(dp(20).toFloat())
        card.background = bg

        val lp = FrameLayout.LayoutParams(
            dp(270),
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.START or Gravity.CENTER_VERTICAL
        )
        lp.leftMargin = dp(8)
        root.addView(card, lp)

        // Панель фокусируемая, чтобы ловить кнопку «Назад» и закрываться по ней.
        val params = overlayParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
            true
        )
        if (!addOverlay(root, params)) {
            toast(R.string.err_panel)
            return
        }
        panel = root
        panelCard = card
        showPinned(card)
    }

    private fun closePanel() {
        val p = panel ?: return
        panel = null
        panelCard = null
        listShown = false
        hideUndoBar()
        removeOverlay(p)
    }

    /** «Назад»: из списка «+» возвращает к сетке закреплённых, из сетки закрывает панель. */
    private fun onPanelBack() {
        val card = panelCard
        if (listShown && card != null) showPinned(card) else closePanel()
    }

    /** Корень панели: перехватывает «Назад» и передаёт его панели (см. onPanelBack). */
    private class PanelRoot(context: Context, private val onBack: () -> Unit) : FrameLayout(context) {
        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                if (event.action == KeyEvent.ACTION_UP) onBack()
                return true
            }
            return super.dispatchKeyEvent(event)
        }
    }

    // ---------- закреплённые приложения ----------

    private fun showPinned(card: LinearLayout) {
        listShown = false
        card.removeAllViews()

        // Закрепы, чьё приложение уже не запускается, пропускаем: без иконки их не показать.
        val wanted = pins().filter { it !in brokenPins }

        // Обычный случай: все иконки уже в кэше, сетка строится сразу и без фоновой работы.
        val cached = LinkedHashMap<String, Bitmap>()
        for (pkg in wanted) {
            val bmp = icons.get(pkg)
            if (bmp != null) cached[pkg] = bmp
        }
        if (cached.size == wanted.size) {
            buildPinned(card, cached)
            return
        }

        // Иначе недостающие иконки рисуем в фоне, а сетку строим, когда всё готово.
        val gen = generation
        runInBackground {
            val ready = collectIcons(wanted)
            ui.post {
                cacheIcons(ready, gen)
                if (gen == generation) {
                    for (pkg in wanted) if (pkg !in ready) brokenPins.add(pkg)
                }
                // панель за это время могли закрыть или открыть заново: тогда сетка не нужна
                if (panelCard === card) buildPinned(card, ready)
            }
        }
    }

    private fun buildPinned(card: LinearLayout, ready: Map<String, Bitmap>) {
        card.removeAllViews()
        val grid = GridLayout(this)
        grid.columnCount = 3

        for ((pkg, bmp) in ready) {
            val c = cell(bmp) { launch(pkg) }
            describe(c, pkg)
            // Долгое нажатие убирает закреп; внизу панели на несколько секунд появляется «Отменить».
            c.setOnLongClickListener {
                val list = pins()
                val index = list.indexOf(pkg)
                savePins(Pins.remove(list, pkg))
                showPinned(card)
                showUndoBar(card, pkg, index)
                true
            }
            grid.addView(c)
        }
        grid.addView(cell(null) { showAll(card) })

        // Прокрутка: при многих закреплённых или в ландшафте сетка не вылезает за экран.
        val scroll = ScrollView(this)
        scroll.addView(grid)
        card.addView(scroll)
    }

    /** После удаления закрепа внизу панели на несколько секунд появляется строка «Значок убран · ОТМЕНИТЬ». */
    private fun showUndoBar(card: LinearLayout, pkg: String, index: Int) {
        val root = panel as? ViewGroup ?: return
        hideUndoBar()

        val bar = LinearLayout(this)
        bar.gravity = Gravity.CENTER_VERTICAL
        bar.isClickable = true // иначе касание по строке дошло бы до фона и закрыло панель
        bar.setPadding(dp(16), dp(4), dp(8), dp(4))
        val bg = GradientDrawable()
        bg.setColor(Color.argb(240, 50, 50, 50))
        bg.setCornerRadius(dp(24).toFloat())
        bar.background = bg

        val text = TextView(this)
        text.text = getString(R.string.pin_removed)
        text.textSize = 14f
        text.setTextColor(Color.WHITE)
        bar.addView(text)

        val undo = TextView(this)
        undo.text = getString(R.string.undo)
        undo.textSize = 14f
        undo.setTextColor(Color.rgb(255, 193, 7))
        undo.setPadding(dp(16), dp(12), dp(8), dp(12))
        undo.setOnClickListener {
            hideUndoBar()
            savePins(Pins.insert(pins(), index, pkg))
            showPinned(card)
        }
        bar.addView(undo)

        val lp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        )
        lp.bottomMargin = dp(72)
        root.addView(bar, lp)
        undoBar = bar
        ui.postDelayed(hideUndoRunnable, UNDO_MS)
    }

    private fun hideUndoBar() {
        ui.removeCallbacks(hideUndoRunnable)
        val bar = undoBar ?: return
        undoBar = null
        val parent = bar.parent as? ViewGroup
        parent?.removeView(bar)
    }

    /** Ячейка сетки: иконка приложения или кнопка «+». */
    private fun cell(icon: Bitmap?, onClick: () -> Unit): View {
        val v: View
        if (icon != null) {
            val iv = ImageView(this)
            iv.setImageBitmap(icon)
            v = iv
        } else {
            val tv = TextView(this)
            tv.text = "+"
            tv.textSize = 32f
            tv.setTextColor(Color.WHITE)
            tv.gravity = Gravity.CENTER
            tv.contentDescription = getString(R.string.add_app)
            val bg = GradientDrawable()
            bg.setShape(GradientDrawable.OVAL)
            bg.setColor(Color.argb(80, 255, 255, 255))
            tv.background = bg
            v = tv
        }
        val lp = GridLayout.LayoutParams()
        lp.width = dp(CELL_DP)
        lp.height = dp(CELL_DP)
        lp.setMargins(dp(10), dp(10), dp(10), dp(10))
        v.layoutParams = lp
        v.setOnClickListener { onClick() }
        return v
    }

    // ---------- список всех приложений ----------

    private class AppEntry(val pkg: String, val label: String)

    /** Все приложения с иконкой в лаунчере, без самого «Язычка» и без дублей, по алфавиту. */
    private fun loadApps(): List<AppEntry> {
        val pm = packageManager
        val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val found: List<ResolveInfo> = pm.queryIntentActivities(query, 0)
        val result = ArrayList<AppEntry>()
        val seen = HashSet<String>()
        for (info in found) {
            val pkg = info.activityInfo.packageName
            if (pkg == packageName || !seen.add(pkg)) continue
            // подпись загружаем один раз на приложение, а не на каждое сравнение при сортировке
            result.add(AppEntry(pkg, info.loadLabel(pm).toString()))
        }
        // Сортировка по правилам языка без учёта регистра: «ё» стоит рядом с «е», а не после «я».
        val collator = Collator.getInstance()
        collator.strength = Collator.SECONDARY
        result.sortWith(Comparator<AppEntry> { a, b -> collator.compare(a.label, b.label) })
        return result
    }

    private fun showAll(card: LinearLayout) {
        listShown = true
        hideUndoBar()
        card.removeAllViews()

        // Список уже собирали, и пакеты не менялись: показываем сразу.
        val known = appsCache
        if (known != null) {
            renderAll(card, known)
            return
        }

        val loading = TextView(this)
        loading.text = getString(R.string.loading)
        loading.textSize = 16f
        loading.setTextColor(Color.WHITE)
        loading.setPadding(dp(8), dp(8), dp(8), dp(8))
        card.addView(loading)

        // Список собираем в фоне, чтобы не подвешивать главный поток.
        val gen = generation
        runInBackground {
            val apps: List<AppEntry> = try {
                loadApps()
            } catch (e: Exception) {
                Log.w(TAG, "loadApps failed", e)
                emptyList()
            }
            // Иконки первых строк готовим заранее, чтобы список не появлялся с пустыми местами.
            val ready = collectIcons(apps.take(ICON_PREFETCH).map { it.pkg })
            ui.post {
                cacheIcons(ready, gen)
                // Пустой результат (сбой) не запоминаем, чтобы в следующий раз попробовать снова.
                if (gen == generation && apps.isNotEmpty()) appsCache = apps
                // если панель за это время закрыли или переключили, результат не нужен
                if (loading.isAttachedToWindow) renderAll(card, apps)
            }
        }
    }

    private fun renderAll(card: LinearLayout, apps: List<AppEntry>) {
        card.removeAllViews()

        // Заголовок со стрелкой: тап возвращает к сетке закреплённых (то же делает кнопка «Назад»).
        val header = TextView(this)
        header.text = "‹  " + getString(R.string.add_app)
        header.textSize = 16f
        header.setTextColor(Color.WHITE)
        header.gravity = Gravity.CENTER_VERTICAL
        header.setPadding(dp(8), 0, dp(8), 0)
        header.contentDescription = getString(R.string.back)
        header.setOnClickListener { showPinned(card) }
        card.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(HEADER_DP)))

        val list = ListView(this)
        list.setDivider(null)
        list.setDividerHeight(0)
        list.adapter = AppsAdapter(apps)
        list.setOnItemClickListener { _, _, position, _ ->
            savePins(Pins.add(pins(), apps[position].pkg))
            showPinned(card)
        }
        // не выше 400dp и не выше 70% экрана с учётом заголовка (в ландшафте иначе не влезет)
        val height = minOf(dp(400), (resources.displayMetrics.heightPixels * 0.7).toInt() - dp(HEADER_DP))
        card.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height))
    }

    private inner class AppsAdapter(private val apps: List<AppEntry>) : BaseAdapter() {
        override fun getCount(): Int = apps.size
        override fun getItem(position: Int): Any = apps[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val row = (convertView as? LinearLayout) ?: newRow()
            val app = apps[position]
            val label = row.getChildAt(1) as TextView
            label.text = app.label
            bindIcon(row.getChildAt(0) as ImageView, app.pkg)
            return row
        }
    }

    private fun newRow(): LinearLayout {
        val row = LinearLayout(this)
        row.gravity = Gravity.CENTER_VERTICAL
        row.setPadding(dp(8), dp(6), dp(8), dp(6))

        val icon = ImageView(this)
        icon.layoutParams = LinearLayout.LayoutParams(dp(ROW_ICON_DP), dp(ROW_ICON_DP))
        row.addView(icon)

        val label = TextView(this)
        label.textSize = 16f
        label.setTextColor(Color.WHITE)
        label.setPadding(dp(12), 0, 0, 0)
        row.addView(label)
        return row
    }

    // ---------- иконки и фоновая работа ----------

    /** Иконка той activity, которую запускает панель (как в лаунчере). Для удалённого или отключённого приложения null. */
    private fun appIcon(pkg: String): Drawable? {
        val pm = packageManager
        val launch = pm.getLaunchIntentForPackage(pkg) ?: return null
        return pm.getActivityIcon(launch)
    }

    /** Подпись для экранного диктора: из памяти сразу, иначе берётся в фоне. */
    private fun describe(view: View, pkg: String) {
        val known = labels[pkg]
        if (known != null) {
            view.contentDescription = known
            return
        }
        val gen = generation
        runInBackground {
            val label = appLabel(pkg) ?: return@runInBackground
            ui.post {
                if (gen == generation) labels[pkg] = label
                view.contentDescription = label
            }
        }
    }

    /** Подпись той же activity, что запускает панель (как в списке «+»). Вызывать не на главном потоке. */
    private fun appLabel(pkg: String): String? {
        val pm = packageManager
        val component = pm.getLaunchIntentForPackage(pkg)?.component ?: return null
        return pm.getActivityInfo(component, 0).loadLabel(pm).toString()
    }

    /** Рисует иконку в битмап CELL_DP x CELL_DP. Вызывать не на главном потоке. */
    private fun renderIcon(pkg: String): Bitmap? {
        return try {
            val drawable = appIcon(pkg) ?: return null
            val size = dp(CELL_DP)
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            drawable.setBounds(0, 0, size, size)
            drawable.draw(Canvas(bmp))
            bmp
        } catch (e: Exception) {
            Log.w(TAG, "icon failed: $pkg", e)
            null
        }
    }

    /**
     * Иконки для пакетов: из кэша или нарисованные заново. Вызывать не на главном потоке.
     * Пакеты, у которых иконки нет (приложение удалено), в результат не попадают.
     */
    private fun collectIcons(pkgs: List<String>): Map<String, Bitmap> {
        val result = LinkedHashMap<String, Bitmap>()
        for (pkg in pkgs) {
            val bmp = icons.get(pkg) ?: renderIcon(pkg)
            if (bmp != null) result[pkg] = bmp
        }
        return result
    }

    /** Кладёт иконки в кэш. Только на главном потоке и только если пакеты не менялись с момента [gen]. */
    private fun cacheIcons(fresh: Map<String, Bitmap>, gen: Int) {
        if (gen != generation) return
        for ((pkg, bmp) in fresh) icons.put(pkg, bmp)
    }

    /**
     * Ставит иконку в ImageView: из кэша сразу, иначе рисует в фоне.
     * Метка tag нужна, чтобы готовая иконка не попала в строку, которую уже переиспользовали.
     */
    private fun bindIcon(target: ImageView, pkg: String) {
        target.tag = pkg
        val ready = icons.get(pkg)
        if (ready != null) {
            target.setImageBitmap(ready)
            return
        }
        target.setImageDrawable(null)

        val gen = generation
        runInBackground {
            // строку уже переиспользовали под другое приложение: иконка не нужна
            if (target.tag != pkg) return@runInBackground
            val bmp = icons.get(pkg) ?: renderIcon(pkg) ?: return@runInBackground
            ui.post {
                cacheIcons(mapOf(pkg to bmp), gen)
                if (target.tag == pkg) target.setImageBitmap(bmp)
            }
        }
    }

    /** При старте службы готовит иконки закреплённых, чтобы первое открытие панели не ждало. */
    private fun warmUp() {
        val gen = generation
        runInBackground {
            val ready = collectIcons(pins())
            ui.post { cacheIcons(ready, gen) }
        }
    }

    /** Запускает работу в фоне. После остановки службы молча ничего не делает; сбой задачи только пишется в лог. */
    private fun runInBackground(task: () -> Unit) {
        try {
            worker.execute {
                try {
                    task()
                } catch (e: Exception) {
                    Log.w(TAG, "background task failed", e)
                }
            }
        } catch (e: RejectedExecutionException) {
            // служба останавливается
        }
    }

    // ---------- запуск приложения ----------

    private fun launch(pkg: String) {
        val intent = packageManager.getLaunchIntentForPackage(pkg)
        if (intent == null) {
            toast(R.string.err_launch)
            return
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        // Окно 85% x 50% экрана. setLaunchBounds работает только в режиме freeform-окон;
        // на устройствах без него приложение просто откроется на весь экран.
        val m = resources.displayMetrics
        val w = (m.widthPixels * 0.85).toInt()
        val h = (m.heightPixels * 0.5).toInt()
        val left = (m.widthPixels - w) / 2
        val top = (m.heightPixels * 0.1).toInt()
        val options = ActivityOptions.makeBasic()
            .setLaunchBounds(Rect(left, top, left + w, top + h))

        try {
            startActivity(intent, options.toBundle())
        } catch (e: Exception) {
            Log.w(TAG, "startActivity failed: $pkg", e)
            toast(R.string.err_launch)
            return
        }
        closePanel()
    }

    // ---------- хранение закреплённых ----------

    private fun prefs(): SharedPreferences =
        getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE)

    private fun pins(): List<String> = Pins.parse(prefs().getString(Prefs.PINS, ""))

    private fun savePins(list: List<String>) {
        prefs().edit().putString(Prefs.PINS, Pins.serialize(list)).apply()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    /** Короткое сообщение об ошибке, чтобы сбои не проходили молча. */
    private fun toast(resId: Int) {
        Toast.makeText(this, resId, Toast.LENGTH_SHORT).show()
    }

    companion object {
        const val ACTION_STOP = "com.example.edgepanel.action.STOP"  // кнопка «Выключить» в уведомлении
        private const val TAG = "EdgeService"
        private const val CELL_DP = 56                        // ячейка сетки и размер иконки в кэше
        private const val ROW_ICON_DP = 40                    // иконка в строке списка «+» (ужимается из кэша)
        private const val ICON_CACHE_BYTES = 6 * 1024 * 1024  // потолок кэша иконок
        private const val ICON_PREFETCH = 10                  // сколько иконок готовим до показа списка «+»
        private const val HEADER_DP = 44                      // высота заголовка списка «+»
        private const val UNDO_MS = 5000L                     // сколько висит строка «Отменить»
    }
}
