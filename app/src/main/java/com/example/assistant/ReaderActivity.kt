package com.example.assistant

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Экран чтения: глава целиком, оглавление, поиск, размер шрифта и три темы (светлая, сепия, тёмная).
 * Пока книга читается вслух, текущий абзац подсвечивается и экран идёт за голосом.
 * Долгое нажатие на абзац: читать отсюда, копировать, спросить ассистента.
 */
class ReaderActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_ID = "book_id"
        private const val PREFS = "reader"
    }

    private data class Theme(val bg: Int, val text: Int, val dim: Int, val mark: Int)
    private val themes = listOf(
        Theme(Color.rgb(250, 250, 247), Color.rgb(30, 30, 30), Color.rgb(120, 120, 120), Color.rgb(255, 236, 170)),
        Theme(Color.rgb(244, 236, 216), Color.rgb(68, 52, 36), Color.rgb(140, 118, 94), Color.rgb(232, 210, 150)),
        Theme(Color.rgb(22, 22, 24), Color.rgb(212, 212, 208), Color.rgb(130, 130, 130), Color.rgb(70, 62, 30))
    )
    private val themeNames = listOf("Светлая", "Сепия", "Тёмная")

    private val ui = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var id = ""
    private var book: Books.Book? = null
    private var chapter = 0
    private var marked = -1
    private var fontSize = 18f
    private var themeIndex = 0

    private lateinit var root: LinearLayout
    private lateinit var titleView: TextView
    private lateinit var list: RecyclerView
    private lateinit var progressView: TextView
    private lateinit var playButton: MaterialButton
    private val buttons = ArrayList<MaterialButton>()
    private val adapter = ParagraphAdapter()

    override fun attachBaseContext(newBase: Context) { super.attachBaseContext(AppSettings.wrap(newBase)) }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private val look get() = themes[themeIndex.coerceIn(0, themes.lastIndex)]

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        fontSize = prefs.getFloat("font", 18f)
        themeIndex = prefs.getInt("theme", if ((resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES) 2 else 0)
        id = intent.getStringExtra(EXTRA_ID) ?: BookLibrary.last(this)?.id.orEmpty()

        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(6), dp(6), dp(6), dp(4)) }
        top.addView(barButton("‹", "Назад") { finish() })
        titleView = TextView(this).apply { textSize = 16f; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(dp(8), 0, dp(4), 0) }
        top.addView(titleView, LinearLayout.LayoutParams(0, -2, 1f))
        top.addView(barButton("☰", "Оглавление") { contents() })
        top.addView(barButton("🔍", "Поиск по книге") { search() })
        top.addView(barButton("Aa", "Шрифт и тема") { appearance() })
        playButton = barButton("▶", "Читать вслух") { togglePlay() }
        top.addView(playButton)
        root.addView(top)

        list = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@ReaderActivity)
            adapter = this@ReaderActivity.adapter
            clipToPadding = false
            setPadding(dp(18), dp(4), dp(18), dp(40))
        }
        root.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))

        val bottom = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(6), dp(4), dp(6), dp(6)) }
        bottom.addView(barButton("‹ Глава", "Предыдущая глава") { openChapter(chapter - 1, 0) })
        progressView = TextView(this).apply { textSize = 13f; gravity = Gravity.CENTER }
        bottom.addView(progressView, LinearLayout.LayoutParams(0, -2, 1f))
        bottom.addView(barButton("Глава ›", "Следующая глава") { openChapter(chapter + 1, 0) })
        root.addView(bottom)
        setContentView(root)
        applyTheme()

        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) { updateProgress() }
        })

        titleView.text = "Открываю…"
        ui.launch {
            val b = withContext(Dispatchers.IO) { BookLibrary.load(applicationContext, id) }
            val e = BookLibrary.entry(this@ReaderActivity, id)
            if (b == null || e == null) {
                android.widget.Toast.makeText(this@ReaderActivity, "Книга не найдена в библиотеке", android.widget.Toast.LENGTH_SHORT).show()
                finish(); return@launch
            }
            book = b
            titleView.text = b.title
            val p = if (BookReadService.active && BookReadService.bookId == id) BookReadService.pos ?: BookLibrary.pos(e) else BookLibrary.pos(e)
            val start = Books.clamp(b, p)
            openChapter(start.chapter, start.paragraph)
            onService()
        }
    }

    override fun onResume() {
        super.onResume()
        BookReadService.listener = { onService() }
        onService()
    }

    override fun onPause() {
        if (BookReadService.listener != null) BookReadService.listener = null
        savePos()
        super.onPause()
    }

    override fun onDestroy() { ui.cancel(); super.onDestroy() }

    // ---------------------------------------------------------------- вид

    private fun barButton(text: String, desc: String, onClick: () -> Unit) =
        MaterialButton(this, null, androidx.appcompat.R.attr.borderlessButtonStyle).apply {
            this.text = text; textSize = 16f; isAllCaps = false; minWidth = dp(44); minimumWidth = dp(44)
            setPadding(dp(8), 0, dp(8), 0); contentDescription = desc
            setOnClickListener { onClick() }
        }.also { buttons += it }

    private fun applyTheme() {
        val t = look
        root.setBackgroundColor(t.bg)
        titleView.setTextColor(t.text)
        progressView.setTextColor(t.dim)
        buttons.forEach { it.setTextColor(t.text) }
        window.statusBarColor = t.bg
        window.navigationBarColor = t.bg
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = if (themeIndex < 2) View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR else 0
        adapter.notifyDataSetChanged()
    }

    private fun paragraphs(): List<String> = book?.chapters?.getOrNull(chapter)?.paragraphs ?: emptyList()

    /** Позиция абзаца в списке: первая строка — заголовок главы. */
    private fun openChapter(c: Int, paragraph: Int) {
        val b = book ?: return
        if (c !in b.chapters.indices) { toastShort(if (c < 0) "Это первая глава" else "Это последняя глава"); return }
        chapter = c
        marked = if (BookReadService.reading && BookReadService.bookId == id && BookReadService.pos?.chapter == c) BookReadService.pos?.paragraph ?: -1 else -1
        adapter.notifyDataSetChanged()
        (list.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(if (paragraph <= 0) 0 else paragraph + 1, dp(24))
        list.post { updateProgress() }
    }

    private fun currentParagraph(): Int {
        val first = (list.layoutManager as LinearLayoutManager).findFirstVisibleItemPosition()
        return (first - 1).coerceIn(0, maxOf(0, paragraphs().size - 1))
    }

    private fun updateProgress() {
        val b = book ?: return
        val pct = Books.progress(b, Books.Pos(chapter, currentParagraph()))
        progressView.text = "Глава ${chapter + 1} из ${b.chapters.size} · $pct%"
    }

    private fun savePos() {
        val b = book ?: return
        if (BookReadService.active && BookReadService.bookId == id) return  // место ведёт чтение вслух
        if (b.chapters.isEmpty()) return
        BookLibrary.setPos(this, id, Books.Pos(chapter, currentParagraph()))
    }

    /** Чтение вслух сдвинулось: подсветить абзац и прокрутить к нему. */
    private fun onService() {
        val mine = BookReadService.active && BookReadService.bookId == id
        playButton.text = if (mine && BookReadService.reading) "⏸" else "▶"
        if (!mine || book == null) { if (marked >= 0) { marked = -1; adapter.notifyDataSetChanged() }; return }
        val p = BookReadService.pos ?: return
        if (p.chapter != chapter) { openChapter(p.chapter, p.paragraph); return }
        val old = marked
        marked = if (BookReadService.reading) p.paragraph else -1
        if (old >= 0) adapter.notifyItemChanged(old + 1)
        if (marked >= 0) {
            adapter.notifyItemChanged(marked + 1)
            val lm = list.layoutManager as LinearLayoutManager
            if (marked + 1 !in lm.findFirstVisibleItemPosition()..lm.findLastCompletelyVisibleItemPosition()) list.smoothScrollToPosition(marked + 1)
        }
        updateProgress()
    }

    private fun togglePlay() {
        val mine = BookReadService.active && BookReadService.bookId == id
        when {
            mine && BookReadService.reading -> BookReadService.pause(this)
            mine -> BookReadService.resume(this)
            else -> BookReadService.start(this, id, Books.Pos(chapter, currentParagraph()))
        }
    }

    // ---------------------------------------------------------------- меню

    private fun contents() {
        val b = book ?: return
        val titles = b.chapters.mapIndexed { i, c -> (if (i == chapter) "▸ " else "") + c.title.ifBlank { "Глава ${i + 1}" } }.toTypedArray()
        AlertDialog.Builder(this).setTitle("Оглавление").setItems(titles) { _, i -> openChapter(i, 0) }.setNegativeButton("Закрыть", null).show()
    }

    private fun search() {
        val b = book ?: return
        val f = EditText(this).apply { hint = "Слово или фраза"; setSingleLine() }
        val box = LinearLayout(this).apply { setPadding(dp(20), dp(8), dp(20), 0); addView(f, LinearLayout.LayoutParams(-1, -2)) }
        AlertDialog.Builder(this).setTitle("Поиск по книге").setView(box)
            .setPositiveButton("Найти") { _, _ ->
                val q = f.text.toString().trim()
                if (q.isEmpty()) return@setPositiveButton
                ui.launch {
                    val hits = withContext(Dispatchers.Default) { Books.search(b, q, 60) }
                    if (hits.isEmpty()) { toastShort("Не нашёл «$q»"); return@launch }
                    val items = hits.map { h -> "${b.chapters[h.pos.chapter].title.take(40)}\n${h.snippet}" }.toTypedArray()
                    AlertDialog.Builder(this@ReaderActivity).setTitle("Найдено: ${hits.size}${if (hits.size >= 60) "+" else ""}")
                        .setItems(items) { _, i -> openChapter(hits[i].pos.chapter, hits[i].pos.paragraph) }
                        .setNegativeButton("Закрыть", null).show()
                }
            }.setNegativeButton("Отмена", null).show()
    }

    private fun appearance() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(22), dp(10), dp(22), 0) }
        val sizeLabel = TextView(this).apply { text = "Размер шрифта: ${fontSize.toInt()}" }
        box.addView(sizeLabel)
        box.addView(SeekBar(this).apply {
            max = 18; progress = (fontSize - 12).toInt().coerceIn(0, 18)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, v: Int, fromUser: Boolean) {
                    fontSize = 12f + v; sizeLabel.text = "Размер шрифта: ${fontSize.toInt()}"; adapter.notifyDataSetChanged()
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) { getSharedPreferences(PREFS, MODE_PRIVATE).edit().putFloat("font", fontSize).apply() }
            })
        })
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(12), 0, 0) }
        themeNames.forEachIndexed { i, n ->
            row.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = n; isAllCaps = false; textSize = 13f
                setOnClickListener {
                    themeIndex = i; getSharedPreferences(PREFS, MODE_PRIVATE).edit().putInt("theme", i).apply(); applyTheme()
                }
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(4) })
        }
        box.addView(row)
        val timer = TextView(this).apply {
            text = if (BookReadService.sleepAt > 0) "Таймер чтения вслух: ещё ${((BookReadService.sleepAt - System.currentTimeMillis()) / 60_000 + 1).coerceAtLeast(1)} мин" else "Таймер чтения вслух: выключен"
            setPadding(0, dp(14), 0, dp(2))
        }
        box.addView(timer)
        val timers = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(0, 15, 30, 60).forEach { m ->
            timers.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = if (m == 0) "Выкл" else "$m мин"; isAllCaps = false; textSize = 13f
                setOnClickListener { BookReadService.setTimer(m); timer.text = if (m == 0) "Таймер чтения вслух: выключен" else "Таймер чтения вслух: $m мин" }
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(4) })
        }
        box.addView(timers)
        AlertDialog.Builder(this).setTitle("Вид и чтение вслух").setView(box).setPositiveButton("Готово", null).show()
    }

    private fun paragraphMenu(index: Int) {
        val text = paragraphs().getOrNull(index) ?: return
        val items = arrayOf("Читать вслух отсюда", "Копировать абзац", "Спросить ассистента об этом", "Поделиться")
        AlertDialog.Builder(this).setItems(items) { _, w ->
            when (w) {
                0 -> BookReadService.start(this, id, Books.Pos(chapter, index))
                1 -> {
                    (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Абзац", text))
                    toastShort("Скопировано")
                }
                2 -> {
                    savePos()
                    val quote = text.take(300).let { if (text.length > 300) "$it…" else it }
                    startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        .putExtra(MainActivity.EXTRA_PREFILL, "По книге «${book?.title.orEmpty()}», объясни отрывок: «$quote» "))
                }
                3 -> startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_TEXT, "$text\n\n${book?.title.orEmpty()}"), "Поделиться"))
            }
        }.show()
    }

    private fun toastShort(s: String) = android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show()

    // ---------------------------------------------------------------- список абзацев

    private inner class ParagraphAdapter : RecyclerView.Adapter<ParagraphAdapter.Holder>() {
        inner class Holder(val view: TextView) : RecyclerView.ViewHolder(view)

        override fun getItemCount() = if (book == null) 0 else paragraphs().size + 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val tv = TextView(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(-1, -2)
                setTextIsSelectable(false)
            }
            return Holder(tv)
        }

        override fun onBindViewHolder(h: Holder, position: Int) {
            val tv = h.view
            val t = look
            if (position == 0) {
                tv.text = book?.chapters?.getOrNull(chapter)?.title.orEmpty().ifBlank { "Глава ${chapter + 1}" }
                tv.textSize = fontSize + 4
                tv.setTypeface(Typeface.SERIF, Typeface.BOLD)
                tv.setTextColor(t.text)
                tv.setBackgroundColor(Color.TRANSPARENT)
                tv.setPadding(0, dp(18), 0, dp(14))
                tv.setLineSpacing(0f, 1.1f)
                tv.setOnLongClickListener(null)
                return
            }
            val i = position - 1
            tv.text = paragraphs().getOrNull(i).orEmpty()
            tv.textSize = fontSize
            tv.setTypeface(Typeface.SERIF, Typeface.NORMAL)
            tv.setTextColor(t.text)
            tv.setLineSpacing(0f, 1.35f)
            tv.setPadding(dp(4), dp(4), dp(4), dp(8))
            tv.setBackgroundColor(if (i == marked) t.mark else Color.TRANSPARENT)
            tv.setOnLongClickListener { paragraphMenu(i); true }
        }
    }
}
