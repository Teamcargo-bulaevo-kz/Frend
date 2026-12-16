package com.example.assistant

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.BatteryManager
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextClock
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Домашний экран Frend: часы, строка «спроси или найди», приложения, которые обычно нужны в это время
 * (учится на твоих запусках), продолжить книгу, музыка, привычка «сейчас», ближайшее запланированное, все приложения.
 * Становится домашним только по кнопке «Сделать домашним» (до этого открывается из меню как обычный экран).
 */
class HomeActivity : AppCompatActivity() {

    companion object {
        private const val PREFS = "home"
        private const val ALIAS = "com.example.assistant.HomeAlias"

        private fun logFile(c: Context) = File(c.filesDir, "home_launches.json")

        @Synchronized fun log(c: Context): List<Home.Launch> = try { logFile(c).takeIf { it.exists() }?.readText()?.let { Home.fromJson(it) } ?: emptyList() } catch (_: Exception) { emptyList() }

        @Synchronized fun record(c: Context, key: String) {
            try { logFile(c).writeText(Home.toJson(log(c) + Home.Launch(key, System.currentTimeMillis()))) } catch (_: Exception) {}
        }

        fun isDefault(c: Context): Boolean = try {
            c.packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), PackageManager.MATCH_DEFAULT_ONLY)
                ?.activityInfo?.packageName == c.packageName
        } catch (_: Exception) { false }

        fun aliasEnabled(c: Context): Boolean =
            c.packageManager.getComponentEnabledSetting(ComponentName(c, ALIAS)) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
    }

    private data class AppItem(val label: String, val component: ComponentName) { val key: String get() = component.flattenToShortString() }

    private val ui = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val icons = LruCache<String, Drawable>(200)
    private var apps: List<AppItem> = emptyList()
    private var searchJob: Job? = null

    private lateinit var scroll: ScrollView
    private lateinit var search: EditText
    private lateinit var resultsBox: LinearLayout
    private lateinit var homeBox: LinearLayout
    private lateinit var infoLine: TextView
    private lateinit var drawer: LinearLayout
    private lateinit var drawerSearch: EditText
    private lateinit var drawerGrid: RecyclerView
    private val drawerAdapter = GridAdapter()

    private val white = Color.WHITE
    private val dim = Color.argb(200, 255, 255, 255)

    override fun attachBaseContext(newBase: Context) { super.attachBaseContext(AppSettings.wrap(newBase)) }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private val prefs get() = getSharedPreferences(PREFS, MODE_PRIVATE)
    private fun pinned(): List<String> = prefs.getString("pinned", "")!!.split('\n').filter { it.isNotBlank() }
    private fun hidden(): Set<String> = prefs.getString("hidden", "")!!.split('\n').filter { it.isNotBlank() }.toSet()
    private val asHome get() = intent?.hasCategory(Intent.CATEGORY_HOME) == true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        val root = FrameLayout(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Color.argb(120, 0, 0, 0), Color.argb(60, 0, 0, 0), Color.argb(150, 0, 0, 0)))
            fitsSystemWindows = true
        }
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(column, FrameLayout.LayoutParams(-1, -1))

        scroll = ScrollView(this).apply { isFillViewport = true; isVerticalScrollBarEnabled = false }
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(24), dp(18), dp(12)) }
        scroll.addView(content)
        column.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        content.addView(TextClock(this).apply {
            format24Hour = "HH:mm"; format12Hour = "HH:mm"; textSize = 64f; setTextColor(white)
            typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
            setOnClickListener { try { startActivity(Intent(android.provider.AlarmClock.ACTION_SHOW_ALARMS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {} }
        })
        infoLine = TextView(this).apply { textSize = 15f; setTextColor(dim); setPadding(dp(2), 0, 0, dp(16)) }
        content.addView(infoLine)

        // Строка «спроси или найди»
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = pill(Color.argb(70, 255, 255, 255)); setPadding(dp(16), 0, dp(4), 0)
        }
        search = EditText(this).apply {
            hint = "Спроси или найди…"; setHintTextColor(dim); setTextColor(white); textSize = 16f
            background = null; setSingleLine(); imeOptions = EditorInfo.IME_ACTION_GO
            addTextChangedListener(watcher { q -> onQuery(q) })
            setOnEditorActionListener { _, _, _ -> submit(); true }
        }
        bar.addView(search, LinearLayout.LayoutParams(0, dp(52), 1f))
        bar.addView(iconButton("🎤", "Сказать") { voice() })
        content.addView(bar)

        resultsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE; setPadding(0, dp(8), 0, 0) }
        content.addView(resultsBox)
        homeBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(8), 0, 0) }
        content.addView(homeBox)

        // Док: телефон, сообщения, Frend, камера, все приложения
        val dock = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; setPadding(dp(10), dp(6), dp(10), dp(10)) }
        column.addView(dock)
        dockSlot(dock, defaultApp(Intent(Intent.ACTION_DIAL)), "📞")
        dockSlot(dock, defaultApp(Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:"))), "💬")
        dock.addView(TextView(this).apply {
            text = "F"; textSize = 24f; setTextColor(white); gravity = Gravity.CENTER; setTypeface(typeface, Typeface.BOLD)
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(androidx.core.content.ContextCompat.getColor(this@HomeActivity, R.color.chat_accent)) }
            contentDescription = "Frend: чат"
            setOnClickListener { openChat() }
            setOnLongClickListener { voice(); true }
        }, LinearLayout.LayoutParams(dp(58), dp(58)).apply { marginStart = dp(10); marginEnd = dp(10) })
        dockSlot(dock, defaultApp(Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE)), "📷")
        dock.addView(iconButton("⋯", "Все приложения") { openDrawer() }, LinearLayout.LayoutParams(dp(56), dp(56)))

        // Все приложения
        drawer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; visibility = View.GONE
            setBackgroundColor(Color.argb(235, 18, 18, 20)); setPadding(dp(12), dp(12), dp(12), 0)
            isClickable = true
        }
        val drawerTop = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        drawerSearch = EditText(this).apply {
            hint = "Найти приложение"; setHintTextColor(dim); setTextColor(white); textSize = 16f; setSingleLine()
            background = pill(Color.argb(60, 255, 255, 255)); setPadding(dp(16), 0, dp(16), 0)
            addTextChangedListener(watcher { q -> filterDrawer(q) })
            setOnEditorActionListener { _, _, _ -> drawerAdapter.items.firstOrNull()?.let { launch(it) }; true }
        }
        drawerTop.addView(drawerSearch, LinearLayout.LayoutParams(0, dp(48), 1f))
        drawerTop.addView(iconButton("✕", "Закрыть") { closeDrawer() })
        drawer.addView(drawerTop)
        drawerGrid = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(this@HomeActivity, 4); adapter = drawerAdapter
            clipToPadding = false; setPadding(0, dp(8), 0, dp(24))
        }
        drawer.addView(drawerGrid, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(drawer, FrameLayout.LayoutParams(-1, -1))

        setContentView(root)
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    drawer.visibility == View.VISIBLE -> closeDrawer()
                    search.text.isNotEmpty() -> search.setText("")
                    !asHome -> finish()
                }
            }
        })
        loadApps()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // Нажали «Домой», уже находясь здесь: вернуть экран в исходный вид
        if (intent.hasCategory(Intent.CATEGORY_HOME)) {
            closeDrawer(); search.setText(""); scroll.smoothScrollTo(0, 0)
        }
    }

    override fun onResume() {
        super.onResume()
        refreshHome()
    }

    override fun onDestroy() { ui.cancel(); super.onDestroy() }

    // ---------------------------------------------------------------- данные

    private fun loadApps() {
        ui.launch {
            apps = withContext(Dispatchers.IO) {
                try {
                    packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
                        .filter { it.activityInfo.name != HomeActivity::class.java.name }
                        .map { AppItem(it.loadLabel(packageManager).toString(), ComponentName(it.activityInfo.packageName, it.activityInfo.name)) }
                        .distinctBy { it.key }.sortedBy { it.label.lowercase() }
                } catch (_: Exception) { emptyList() }
            }
            refreshHome()
            filterDrawer(drawerSearch.text.toString())
        }
    }

    private fun icon(item: AppItem, view: ImageView) {
        icons.get(item.key)?.let { view.setImageDrawable(it); return }
        view.setImageDrawable(null)
        view.tag = item.key
        ui.launch {
            val d = withContext(Dispatchers.IO) { try { packageManager.getActivityIcon(item.component) } catch (_: Exception) { null } } ?: return@launch
            icons.put(item.key, d)
            if (view.tag == item.key) view.setImageDrawable(d)
        }
    }

    private fun launch(item: AppItem) {
        try {
            startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setComponent(item.component)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
            val key = item.key
            ui.launch(Dispatchers.IO) { record(applicationContext, key) }
        } catch (_: Exception) { toast("Не открылось: ${item.label}") }
    }

    private fun defaultApp(intent: Intent): AppItem? = try {
        val pkg = packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
        pkg?.takeIf { it != "android" }?.let { p -> packageManager.getLaunchIntentForPackage(p)?.component?.let { AppItem(p, it) } }
    } catch (_: Exception) { null }

    // ---------------------------------------------------------------- главный вид

    private fun refreshHome() {
        val now = System.currentTimeMillis()
        val battery = try { (getSystemService(BATTERY_SERVICE) as BatteryManager).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) } catch (_: Exception) { -1 }
        val date = android.text.format.DateFormat.format("EEEE, d MMMM", now).toString()
        infoLine.text = listOfNotNull(Home.greeting(now), date, battery.takeIf { it in 0..100 }?.let { "🔋 $it%" }).joinToString(" · ")
        if (search.text.isNotEmpty()) return
        ui.launch {
            val log = withContext(Dispatchers.IO) { log(applicationContext) }
            val habit = withContext(Dispatchers.IO) { habitNow(now) }
            val book = withContext(Dispatchers.IO) { BookLibrary.last(applicationContext)?.takeIf { it.openedAt > 0 } }
            val job = withContext(Dispatchers.IO) { try { ScheduledCommands.jobs(applicationContext).filter { it.at > now }.minByOrNull { it.at } } catch (_: Exception) { null } }
            buildHome(log, habit, book, job, now)
        }
    }

    private fun habitNow(now: Long): Experience.Habit? = try {
        val cal = java.util.Calendar.getInstance().apply { timeInMillis = now }
        val minute = cal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + cal.get(java.util.Calendar.MINUTE)
        val weekend = cal.get(java.util.Calendar.DAY_OF_WEEK).let { it == java.util.Calendar.SATURDAY || it == java.util.Calendar.SUNDAY }
        Experience.savedHabits(applicationContext).filter { !(it.weekdaysOnly && weekend) }
            .filter { kotlin.math.abs(it.minuteOfDay - minute).let { d -> minOf(d, 1440 - d) } <= 45 }
            .maxByOrNull { it.confidence }
    } catch (_: Exception) { null }

    private fun buildHome(log: List<Home.Launch>, habit: Experience.Habit?, book: BookLibrary.Entry?, job: ScheduledCommands.Job?, now: Long) {
        homeBox.removeAllViews()
        val byKey = apps.associateBy { it.key }
        val pins = pinned().mapNotNull { byKey[it] }
        val learned = Home.rank(log, now, 12, hidden() + pins.map { it.key }).mapNotNull { byKey[it.first] }
        val fill = Home.frequent(log, 12).mapNotNull { byKey[it] }
        val shown = (pins + learned + fill).distinctBy { it.key }.take(8)
        if (shown.isNotEmpty()) {
            homeBox.addView(caption(if (log.size >= 20) "Сейчас пригодится" else "Приложения"))
            val grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            shown.chunked(4).forEach { rowItems ->
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                rowItems.forEach { row.addView(appCell(it), LinearLayout.LayoutParams(0, -2, 1f)) }
                repeat(4 - rowItems.size) { row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f)) }
                grid.addView(row)
            }
            homeBox.addView(grid)
        } else if (apps.isNotEmpty()) {
            homeBox.addView(caption("Приложения"))
            homeBox.addView(TextView(this).apply {
                text = "Я запоминаю, что и когда ты открываешь отсюда, и буду подставлять нужное. Пока открой «⋯» внизу."
                setTextColor(dim); textSize = 13f; setPadding(dp(4), 0, dp(4), dp(8))
            })
        }

        if (habit != null) card("🔁", "Обычно в это время", "«${habit.prompt}» · нажми, чтобы я делал сам", "Сделать",
            onOpen = { habitMenu(habit) }) { run(habit.prompt) }
        val track = PlayerState.track
        if (track != null) card(if (PlayerState.playing) "🎵" else "⏸", track.title, track.artist, if (PlayerState.playing) "Пауза" else "Играть",
            onOpen = { startActivity(Intent(this, MusicActivity::class.java)) }) {
            try { MusicService.instance?.togglePlay() } catch (_: Exception) {}
            homeBox.postDelayed({ refreshHome() }, 400)
        } else card("🌊", "Моя волна", "Музыка по твоему вкусу", "Включить") { run("включи мою волну") }
        if (book != null) {
            val reading = BookReadService.active && BookReadService.bookId == book.id && BookReadService.reading
            card("📖", book.title, "глава ${book.chapter + 1} из ${book.chapters}" + if (reading) " · читаю вслух" else "", if (reading) "Пауза" else "Слушать",
                onOpen = { startActivity(Intent(this, ReaderActivity::class.java).putExtra(ReaderActivity.EXTRA_ID, book.id)) }) {
                if (reading) BookReadService.pause(this) else BookReadService.start(this, book.id)
                homeBox.postDelayed({ refreshHome() }, 600)
            }
        }
        if (job != null) card("⏰", ScheduledCommands.describeWhen(job.at, now), job.command, null,
            onOpen = { startActivity(Intent(this, HubActivity::class.java)) }) {}

        homeBox.addView(caption("Frend"))
        val chips = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val chipScroll = android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(chips) }
        listOf<Pair<String, () -> Unit>>(
            "💬 Чат" to { openChat() },
            "☰ Меню" to { startActivity(Intent(this, HubActivity::class.java)) },
            "⚡ ${Modes.powerShort(PowerMode.chosen(this))}" to { ModePicker.show(this) { refreshHome() } },
            "📚 Книги" to { startActivity(Intent(this, BooksActivity::class.java)) },
            "📷 Камера" to { startActivity(Intent(this, CameraActivity::class.java)) },
            "🎨 Рисовать" to { startActivity(DrawActivity.intent(this)) },
            "🎵 Музыка" to { startActivity(Intent(this, MusicActivity::class.java)) },
            "⚙️ Домашний экран" to { homeSettings() }
        ).forEach { (t, a) ->
            chips.addView(TextView(this).apply {
                text = t; textSize = 14f; setTextColor(white); background = pill(Color.argb(60, 255, 255, 255))
                setPadding(dp(14), dp(9), dp(14), dp(9)); setOnClickListener { a() }
            }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
        }
        homeBox.addView(chipScroll)
        if (!isDefault(this)) homeBox.addView(TextView(this).apply {
            text = "Сделать Frend домашним экраном ›"; textSize = 13f; setTextColor(dim); setPadding(dp(4), dp(16), dp(4), dp(4))
            setOnClickListener { homeSettings() }
        })
    }

    /** Привычку можно отдать мне: каждый день в то же время команда выполнится сама (через запланированные действия). */
    private fun habitMenu(h: Experience.Habit) {
        val time = Experience.hhmm(h.minuteOfDay)
        AlertDialog.Builder(this).setTitle("«${h.prompt}»")
            .setMessage("Ты делаешь это около $time уже ${h.days} дн." + (if (h.weekdaysOnly) " по будням" else "") +
                ". Могу выполнять сам каждый день в $time. Отменить можно в «Меню → Запланировано».")
            .setPositiveButton("Делать сам") { _, _ ->
                val cal = java.util.Calendar.getInstance().apply {
                    set(java.util.Calendar.HOUR_OF_DAY, h.minuteOfDay / 60); set(java.util.Calendar.MINUTE, h.minuteOfDay % 60); set(java.util.Calendar.SECOND, 0)
                    if (timeInMillis <= System.currentTimeMillis()) add(java.util.Calendar.DAY_OF_YEAR, 1)
                }
                toast(try { ScheduledCommands.add(this, h.prompt, cal.timeInMillis, true) } catch (e: Exception) { "Не получилось: ${e.message}" })
                refreshHome()
            }
            .setNeutralButton("Сделать сейчас") { _, _ -> run(h.prompt) }
            .setNegativeButton("Закрыть", null).show()
    }

    private fun appCell(item: AppItem): View {
        val cell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(dp(2), dp(8), dp(2), dp(8))
            setOnClickListener { launch(item) }
            setOnLongClickListener { appMenu(item); true }
        }
        val iv = ImageView(this)
        icon(item, iv)
        cell.addView(iv, LinearLayout.LayoutParams(dp(52), dp(52)))
        cell.addView(TextView(this).apply {
            text = item.label; textSize = 12f; setTextColor(white); maxLines = 1; gravity = Gravity.CENTER
            ellipsize = android.text.TextUtils.TruncateAt.END; setShadowLayer(4f, 0f, 1f, Color.BLACK); setPadding(0, dp(4), 0, 0)
        }, LinearLayout.LayoutParams(-1, -2))
        return cell
    }

    private fun card(icon: String, title: String, subtitle: String, action: String?, onOpen: (() -> Unit)? = null, onAction: () -> Unit) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = round(Color.argb(70, 255, 255, 255)); setPadding(dp(14), dp(10), dp(8), dp(10))
            setOnClickListener { (onOpen ?: onAction)() }
        }
        row.addView(TextView(this).apply { text = icon; textSize = 22f; setPadding(0, 0, dp(12), 0) })
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(this).apply { text = title; textSize = 15f; setTextColor(white); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
        if (subtitle.isNotBlank()) texts.addView(TextView(this).apply { text = subtitle; textSize = 12.5f; setTextColor(dim); maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END })
        row.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
        if (action != null) row.addView(TextView(this).apply {
            text = action; textSize = 13.5f; setTextColor(white); background = pill(Color.argb(80, 255, 255, 255))
            setPadding(dp(14), dp(7), dp(14), dp(7)); setOnClickListener { onAction() }
        })
        homeBox.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
    }

    private fun caption(t: String) = TextView(this).apply {
        text = t; textSize = 13f; setTextColor(dim); setTypeface(typeface, Typeface.BOLD); setPadding(dp(4), dp(16), 0, dp(4))
    }

    // ---------------------------------------------------------------- поиск

    private fun onQuery(q: String) {
        searchJob?.cancel()
        if (q.isBlank()) { resultsBox.visibility = View.GONE; homeBox.visibility = View.VISIBLE; refreshHome(); return }
        searchJob = ui.launch {
            val now = System.currentTimeMillis()
            val hits = withContext(Dispatchers.Default) {
                val usage = Home.rank(log(applicationContext), now, 200).toMap()
                val books = BookLibrary.list(applicationContext).map { it.id to it.label }
                Home.search(q, apps.map { Home.App(it.label, it.key) }, books, usage, { AppCatalog.aliases(it) })
            }
            showResults(hits)
        }
    }

    private fun showResults(hits: List<Home.Hit>) {
        homeBox.visibility = View.GONE
        resultsBox.visibility = View.VISIBLE
        resultsBox.removeAllViews()
        val byKey = apps.associateBy { it.key }
        hits.forEach { h ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                background = round(Color.argb(60, 255, 255, 255)); setPadding(dp(12), dp(8), dp(12), dp(8))
                setOnClickListener { openHit(h) }
            }
            val app = if (h.kind == Home.Kind.APP) byKey[h.key] else null
            if (app != null) {
                val iv = ImageView(this); icon(app, iv)
                row.addView(iv, LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(12) })
                row.setOnLongClickListener { appMenu(app); true }
            } else row.addView(TextView(this).apply {
                text = when (h.kind) { Home.Kind.BOOK -> "📖"; Home.Kind.SETTING -> "⚙️"; Home.Kind.CONTACT -> "👤"; else -> "💬" }
                textSize = 22f; gravity = Gravity.CENTER
            }, LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(12) })
            val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            texts.addView(TextView(this).apply { text = h.title; textSize = 15f; setTextColor(white); maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END })
            if (h.subtitle.isNotBlank()) texts.addView(TextView(this).apply { text = h.subtitle; textSize = 12f; setTextColor(dim) })
            row.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
            resultsBox.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        }
    }

    private fun openHit(h: Home.Hit) {
        when (h.kind) {
            Home.Kind.APP -> apps.firstOrNull { it.key == h.key }?.let { launch(it) }
            Home.Kind.BOOK -> startActivity(Intent(this, ReaderActivity::class.java).putExtra(ReaderActivity.EXTRA_ID, h.key))
            Home.Kind.SETTING -> try { startActivity(Intent(h.key).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                catch (_: Exception) { try { startActivity(Intent(Settings.ACTION_SETTINGS)) } catch (_: Exception) {} }
            Home.Kind.CONTACT -> {}
            Home.Kind.ASK -> run(h.key)
        }
        clearSearchSoon()
    }

    private fun submit() {
        val q = search.text.toString().trim()
        if (q.isEmpty()) return
        // Одно уверенно найденное приложение открываем, остальное — просьба к Frend
        val top = Home.search(q, apps.map { Home.App(it.label, it.key) }, emptyList(), emptyMap(), { AppCatalog.aliases(it) }).firstOrNull()
        if (top != null && top.kind == Home.Kind.APP && top.score >= 0.85 && TextMatch.normalize(q).split(' ').size == 1) {
            apps.firstOrNull { it.key == top.key }?.let { launch(it); clearSearchSoon(); return }
        }
        run(q)
        clearSearchSoon()
    }

    private fun clearSearchSoon() {
        hideKeyboard()
        search.postDelayed({ search.setText("") }, 500)
    }

    // ---------------------------------------------------------------- все приложения

    private fun openDrawer() {
        drawer.visibility = View.VISIBLE
        drawer.alpha = 0f; drawer.translationY = dp(40).toFloat()
        drawer.animate().alpha(1f).translationY(0f).setDuration(160).start()
        filterDrawer(drawerSearch.text.toString())
    }

    private fun closeDrawer() {
        if (drawer.visibility != View.VISIBLE) return
        hideKeyboard()
        drawerSearch.setText("")
        drawer.visibility = View.GONE
    }

    private fun filterDrawer(q: String) {
        val list = if (q.isBlank()) apps else apps.map { it to Home.match(it.label, q, AppCatalog.aliases(it.label)) }
            .filter { it.second > 0 }.sortedByDescending { it.second }.map { it.first }
        drawerAdapter.items = list
        drawerAdapter.notifyDataSetChanged()
    }

    private inner class GridAdapter : RecyclerView.Adapter<GridAdapter.Holder>() {
        var items: List<AppItem> = emptyList()
        inner class Holder(val box: LinearLayout, val icon: ImageView, val label: TextView) : RecyclerView.ViewHolder(box)

        override fun getItemCount() = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val box = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(dp(2), dp(10), dp(2), dp(10))
                layoutParams = RecyclerView.LayoutParams(-1, -2)
            }
            val iv = ImageView(parent.context)
            box.addView(iv, LinearLayout.LayoutParams(dp(50), dp(50)))
            val tv = TextView(parent.context).apply { textSize = 12f; setTextColor(white); maxLines = 1; gravity = Gravity.CENTER; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(0, dp(4), 0, 0) }
            box.addView(tv, LinearLayout.LayoutParams(-1, -2))
            return Holder(box, iv, tv)
        }

        override fun onBindViewHolder(h: Holder, position: Int) {
            val item = items[position]
            h.label.text = item.label
            icon(item, h.icon)
            h.box.setOnClickListener { launch(item); closeDrawer() }
            h.box.setOnLongClickListener { appMenu(item); true }
        }
    }

    private fun appMenu(item: AppItem) {
        val pins = pinned()
        val isPinned = item.key in pins
        val isHidden = item.key in hidden()
        val options = arrayOf(if (isPinned) "Открепить с главного" else "Закрепить на главном",
            if (isHidden) "Снова подсказывать" else "Не подсказывать", "О приложении")
        AlertDialog.Builder(this).setTitle(item.label).setItems(options) { _, w ->
            when (w) {
                0 -> prefs.edit().putString("pinned", (if (isPinned) pins - item.key else (listOf(item.key) + pins).take(8)).joinToString("\n")).apply()
                1 -> prefs.edit().putString("hidden", (if (isHidden) hidden() - item.key else hidden() + item.key).joinToString("\n")).apply()
                2 -> try { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${item.component.packageName}"))) } catch (_: Exception) {}
            }
            refreshHome()
        }.show()
    }

    // ---------------------------------------------------------------- Frend

    private fun openChat() = startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))

    private fun run(cmd: String) = startActivity(Intent(this, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP).putExtra(MainActivity.EXTRA_RUN, cmd))

    private fun voice() = try { startActivity(Intent(this, VoiceActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) { openChat() }

    /** Включить или выключить Frend как домашний экран. Выключение возвращает прежний (системный) рабочий стол. */
    private fun homeSettings() {
        val enabled = aliasEnabled(this)
        val default = isDefault(this)
        val msg = when {
            default -> "Frend сейчас домашний экран. Вернуть прежний рабочий стол можно здесь: я выключу домашний режим, и телефон снова покажет системный."
            enabled -> "Домашний режим включён, но домашним выбран другой экран. Откроются настройки: выберите Frend в «Рабочий стол» или «Главный экран»."
            else -> "Frend станет рабочим столом: кнопка «Домой» будет открывать этот экран. Все приложения на месте, ничего не удаляется. Вернуть прежний можно здесь же в любой момент."
        }
        val b = AlertDialog.Builder(this).setTitle("Домашний экран").setMessage(msg)
        if (default || enabled) b.setNeutralButton("Вернуть прежний") { _, _ ->
            packageManager.setComponentEnabledSetting(ComponentName(this, ALIAS), PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
            toast("Домашний режим выключен")
        }
        if (!default) b.setPositiveButton(if (enabled) "Открыть настройки" else "Сделать домашним") { _, _ ->
            packageManager.setComponentEnabledSetting(ComponentName(this, ALIAS), PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
            openHomeChooser()
        }
        b.setNegativeButton("Закрыть", null).show()
    }

    private fun openHomeChooser() {
        val tries = listOf(Intent(Settings.ACTION_HOME_SETTINGS), Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS),
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME))
        for (i in tries) {
            try { startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return } catch (_: Exception) {}
        }
        toast("Откройте Настройки → Приложения → Приложения по умолчанию → Рабочий стол")
    }

    // ---------------------------------------------------------------- мелочи

    private fun dockSlot(dock: LinearLayout, item: AppItem?, fallback: String) {
        if (item == null) { dock.addView(iconButton(fallback, fallback) {}, LinearLayout.LayoutParams(dp(56), dp(56))); return }
        val iv = ImageView(this).apply { setPadding(dp(6), dp(6), dp(6), dp(6)); contentDescription = item.label; setOnClickListener { launch(item) } }
        icon(item, iv)
        dock.addView(iv, LinearLayout.LayoutParams(dp(56), dp(56)))
    }

    private fun iconButton(text: String, desc: String, onClick: () -> Unit) = TextView(this).apply {
        this.text = text; textSize = 20f; setTextColor(white); gravity = Gravity.CENTER; contentDescription = desc
        minWidth = dp(48); minHeight = dp(48); setOnClickListener { onClick() }
    }

    private fun pill(color: Int) = GradientDrawable().apply { cornerRadius = dp(28).toFloat(); setColor(color) }
    private fun round(color: Int) = GradientDrawable().apply { cornerRadius = dp(18).toFloat(); setColor(color) }

    private fun watcher(on: (String) -> Unit) = object : TextWatcher {
        override fun afterTextChanged(s: Editable?) { on(s?.toString().orEmpty()) }
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
    }

    private fun hideKeyboard() {
        val v = currentFocus ?: return
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(v.windowToken, 0)
        v.clearFocus()
    }

    private fun toast(s: String) = android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show()
}
