package com.example.assistant

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.text.InputType
import android.util.Base64
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.example.assistant.DrawModel.Item
import com.example.assistant.DrawModel.Pt
import com.example.assistant.DrawModel.Tool
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.hypot

/**
 * Холст — полноценная рисовалка: кисть, маркер, линия, стрелка, прямоугольник, овал, текст, ластик;
 * палитра и свой цвет, толщина и прозрачность с превью, отмена/повтор, масштаб и сдвиг двумя пальцами,
 * фоны (тёмный, белый, клетка, линейка, фото), свои рисунки (сохраняются сами), в Галерею и «Поделиться».
 * Помощник смотрит на рисунок: «Что это?», «Реши», «Подскажи», «Аккуратно» (перерисует схемой).
 */
class DrawActivity : AppCompatActivity() {

    private val ui = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var board: Board
    private var doc = DrawModel.Doc()
    private var docId: String? = null

    private var tool = Tool.PEN
    private var color = Color.WHITE
    private var size = 8          // ползунок толщины, 1–60
    private var opacity = 100     // %, 10–100
    private var fill = false

    private lateinit var answer: TextView
    private lateinit var answerBox: LinearLayout
    private lateinit var answerScroll: ScrollView
    private lateinit var undoBtn: TextView
    private lateinit var redoBtn: TextView
    private lateinit var swatch: View
    private lateinit var sizeLabel: TextView
    private lateinit var preview: PreviewDot
    private lateinit var fillBtn: TextView
    private lateinit var bars: List<View>
    private lateinit var exitFull: TextView
    private val toolViews = HashMap<Tool, TextView>()
    private var asking = false

    private val prefs by lazy { getSharedPreferences("assistant_prefs", MODE_PRIVATE) }
    private val dir by lazy { File(filesDir, "drawings").apply { mkdirs() } }

    private val pickPhoto = registerForActivityResult(ActivityResultContracts.GetContent()) { uri -> uri?.let { setPhoto(it) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportActionBar?.hide()
        // Продолжаем прошлый рисунок (он сохраняется сам)
        File(dir, CURRENT).takeIf { it.exists() }?.readText()?.let { DrawModel.fromJson(it) }?.let { doc = it }
        docId = prefs.getString("draw_doc_id", null)
        color = prefs.getInt("draw_color", if (DrawModel.lightBackground(doc.bg)) Color.BLACK else Color.WHITE)
        size = prefs.getInt("draw_size", 8)
        board = Board(this)
        setContentView(build())
        selectTool(Tool.PEN)
        refresh()
        // Новый рисунок или фото с камеры: прошлый не теряем, он уходит в «Мои рисунки»
        val photo = intent.getStringExtra(EXTRA_PHOTO)
        if (savedInstanceState == null && (intent.getBooleanExtra(EXTRA_NEW, false) || photo != null)) board.post {
            newDrawing()
            photo?.let { setPhotoFile(File(it)) }
        }
        // Готовый рисунок от Frend («нарисуй кота»): новый документ, прошлый уходит в «Мои рисунки»
        val ready = intent.getStringExtra(EXTRA_DOC)
        if (savedInstanceState == null && ready != null) board.post {
            val d = try { DrawModel.fromJson(File(ready).readText()) } catch (_: Exception) { null }
            if (d != null) {
                newDrawing()
                doc = d
                if (DrawModel.lightBackground(d.bg) && color == Color.WHITE) color = Color.BLACK
                board.view = DrawModel.fit(d.items, board.width.toFloat(), board.height.toFloat(), board.width * 0.06f)
                updateControls(); refresh()
            }
            try { File(ready).delete() } catch (_: Exception) {}
        }
    }

    override fun onPause() {
        super.onPause()
        autosave()
    }

    override fun onDestroy() { ui.cancel(); super.onDestroy() }

    // Цвета панелей — те же, что у чата и меню (светлая и тёмная тема); сам холст со своим фоном
    private val cText by lazy { ContextCompat.getColor(this, R.color.chat_text) }
    private val cDim by lazy { ContextCompat.getColor(this, R.color.chat_text_dim) }
    private val cCard by lazy { ContextCompat.getColor(this, R.color.chat_surface) }
    private val cBg by lazy { ContextCompat.getColor(this, R.color.chat_bg) }
    private val cSel by lazy { ContextCompat.getColor(this, R.color.chat_selected) }

    override fun attachBaseContext(newBase: Context) { super.attachBaseContext(AppSettings.wrap(newBase)) }

    private fun dp(v: Float) = (v * resources.displayMetrics.density)
    private fun dp(v: Int) = dp(v.toFloat()).toInt()

    // ---------------------------------------------------------------- экран

    private fun chip(text: String, big: Boolean = false, onClick: () -> Unit) = TextView(this).apply {
        this.text = text
        textSize = if (big) 18f else 14f
        setTextColor(cText)
        gravity = Gravity.CENTER
        minWidth = dp(40); minHeight = dp(40)
        setPadding(dp(10), dp(6), dp(10), dp(6))
        background = GradientDrawable().apply { cornerRadius = dp(12f); setColor(cCard) }
        setOnClickListener { onClick() }
    }

    private fun lp(marginEnd: Int = 6) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { this.marginEnd = dp(marginEnd) }

    private fun row(vararg views: View): HorizontalScrollView {
        val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(8), dp(4), dp(8), dp(4)) }
        views.forEach { r.addView(it, lp()) }
        return HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(r) }
    }

    private fun build(): View {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(cBg) }

        // Верх: закрыть, название, отмена/повтор, по размеру, фон, мои рисунки, ещё
        undoBtn = chip("↶", true) { if (doc.undo()) refresh() }
        redoBtn = chip("↷", true) { if (doc.redo()) refresh() }
        val title = TextView(this).apply { text = "Холст"; textSize = 18f; setTextColor(cText); setPadding(dp(8), 0, dp(8), 0) }
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(8), dp(28), dp(8), dp(4)) }
        top.addView(chip("✕") { finish() }, lp())
        top.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        listOf(undoBtn, redoBtn, chip("⤢") { board.fitAll() }, chip("🖼") { chooseBackground() }, chip("📂") { openDrawings() }, chip("⋮", true) { moreMenu() })
            .forEach { top.addView(it, lp(4)) }
        root.addView(top)

        // Холст + кнопка выхода из полноэкранного
        exitFull = chip("⛶ Панели") { setFullscreen(false) }.apply { visibility = View.GONE }
        val frame = FrameLayout(this)
        frame.addView(board, FrameLayout.LayoutParams(-1, -1))
        frame.addView(exitFull, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { setMargins(0, dp(28), dp(10), 0) })
        root.addView(frame, LinearLayout.LayoutParams(-1, 0, 1f))

        // Ответ помощника: сворачивается
        answer = TextView(this).apply { setTextColor(cText); textSize = 15f; setTextIsSelectable(true); setPadding(dp(12), dp(2), dp(12), dp(8)) }
        answerScroll = ScrollView(this).apply { addView(answer) }
        val answerHead = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(12), dp(6), dp(6), 0) }
        answerHead.addView(TextView(this).apply { text = "🤖 Помощник"; setTextColor(cDim); textSize = 13f }, LinearLayout.LayoutParams(0, -2, 1f))
        answerHead.addView(chip("Свернуть") { answerBox.visibility = View.GONE }, lp(0))
        answerBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; visibility = View.GONE
            background = GradientDrawable().apply { setColor(cCard); cornerRadii = floatArrayOf(dp(16f), dp(16f), dp(16f), dp(16f), 0f, 0f, 0f, 0f) }
            addView(answerHead); addView(answerScroll, LinearLayout.LayoutParams(-1, dp(140)))
        }
        root.addView(answerBox)

        // Инструменты
        val tools = Tool.values().map { t ->
            TextView(this).apply {
                text = "${t.icon}\n${t.title}"; textSize = 11.5f; gravity = Gravity.CENTER; setTextColor(cText)
                setPadding(dp(8), dp(6), dp(8), dp(6)); minWidth = dp(58)
                setOnClickListener { selectTool(t) }
            }.also { toolViews[t] = it }
        }
        val toolRow = row(*tools.toTypedArray())

        // Цвет, толщина, прозрачность, заливка
        swatch = View(this).apply { setOnClickListener { choosePalette() } }
        preview = PreviewDot(this)
        sizeLabel = TextView(this).apply { setTextColor(cDim); textSize = 12f }
        val sizeBar = SeekBar(this).apply { max = 59; progress = size - 1
            setOnSeekBarChangeListener(seek { v -> size = v + 1; prefs.edit().putInt("draw_size", size).apply(); updateControls() }) }
        val alphaBar = SeekBar(this).apply { max = 90; progress = opacity - 10
            setOnSeekBarChangeListener(seek { v -> opacity = v + 10; updateControls() }) }
        fillBtn = chip("Заливка") { fill = !fill; updateControls() }
        val settings = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(10), dp(2), dp(10), dp(2)) }
        settings.addView(swatch, LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(8) })
        settings.addView(preview, LinearLayout.LayoutParams(dp(40), dp(40)))
        settings.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(sizeLabel)
            addView(sizeBar, LinearLayout.LayoutParams(-1, dp(28)))
            addView(TextView(context).apply { text = "Прозрачность"; setTextColor(cDim); textSize = 12f })
            addView(alphaBar, LinearLayout.LayoutParams(-1, dp(28)))
        }, LinearLayout.LayoutParams(0, -2, 1f))
        settings.addView(fillBtn, lp(0))

        // Помощник
        val ai = row(
            chip("🤖 Что это?") { ask("🎨 Что я нарисовал?", PROMPT_WHAT) },
            chip("✍️ Реши") { ask("✍️ Распознай и реши", PROMPT_SOLVE) },
            chip("💡 Подскажи") { ask("💡 Как дорисовать?", PROMPT_HINT) },
            chip("📐 Аккуратно") { neat() }
        )
        val bottom = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 0, 0, dp(10)); addView(toolRow); addView(settings); addView(ai) }
        root.addView(bottom)
        bars = listOf(top, bottom)
        return root
    }

    private fun seek(on: (Int) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(s: SeekBar?, v: Int, fromUser: Boolean) { if (fromUser) on(v) }
        override fun onStartTrackingTouch(s: SeekBar?) {}
        override fun onStopTrackingTouch(s: SeekBar?) {}
    }

    private fun selectTool(t: Tool) {
        tool = t
        // У маркера своя прозрачность и толщина по умолчанию
        if (t == Tool.MARKER && opacity == 100) opacity = 45
        if (t != Tool.MARKER && opacity == 45) opacity = 100
        toolViews.forEach { (k, v) ->
            v.background = GradientDrawable().apply { cornerRadius = dp(12f); setColor(if (k == t) cSel else cCard) }
        }
        updateControls()
    }

    private fun updateControls() {
        swatch.background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(this@DrawActivity.color); setStroke(dp(2), Color.GRAY) }
        sizeLabel.text = if (tool == Tool.TEXT) "Размер текста: $size" else "Толщина: $size"
        preview.set(if (tool == Tool.ERASER) Color.GRAY else color, strokeWidth() * board.view.scale, if (tool == Tool.ERASER) 255 else alpha())
        fillBtn.visibility = if (tool == Tool.RECT || tool == Tool.ELLIPSE) View.VISIBLE else View.GONE
        fillBtn.background = GradientDrawable().apply { cornerRadius = dp(12f); setColor(if (fill) cSel else cCard) }
    }

    private fun refresh() {
        undoBtn.alpha = if (doc.canUndo) 1f else 0.35f
        redoBtn.alpha = if (doc.canRedo) 1f else 0.35f
        board.invalidate()
    }

    private fun setFullscreen(on: Boolean) {
        bars.forEach { it.visibility = if (on) View.GONE else View.VISIBLE }
        if (on) answerBox.visibility = View.GONE
        exitFull.visibility = if (on) View.VISIBLE else View.GONE
    }

    /** Толщина в единицах холста: на экране она такая, как на ползунке, при любом масштабе. */
    private fun strokeWidth(): Float = when (tool) {
        Tool.TEXT -> dp(10f + size * 1.6f) / board.view.scale
        Tool.MARKER -> dp(size * 2.2f) / board.view.scale
        Tool.ERASER -> dp(size * 2.5f) / board.view.scale
        else -> dp(size.toFloat()) / board.view.scale
    }

    private fun alpha() = (opacity * 255 / 100).coerceIn(25, 255)

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_SHORT).show()

    // ---------------------------------------------------------------- меню

    private fun moreMenu() {
        val items = arrayOf("💾 Сохранить в мои рисунки", "🖼 В Галерею (PNG)", "📤 Поделиться", "⛶ Во весь экран", "📄 Новый рисунок", "🗑 Очистить")
        AlertDialog.Builder(this).setItems(items) { _, w ->
            when (w) {
                0 -> { saveAs(); toast("Сохранил в «Мои рисунки» (📂)") }
                1 -> exportToGallery()?.let { toast("Сохранил в Галерею: Pictures/Assistant") }
                2 -> share()
                3 -> setFullscreen(true)
                4 -> newDrawing()
                5 -> if (!doc.isEmpty) AlertDialog.Builder(this).setTitle("Очистить холст?").setMessage("Можно вернуть кнопкой ↶.")
                    .setPositiveButton("Очистить") { _, _ -> doc.clear(); refresh() }.setNegativeButton("Отмена", null).show()
            }
        }.show()
    }

    private fun newDrawing() {
        if (!doc.isEmpty) saveAs()
        doc = DrawModel.Doc(bg = doc.bg.takeIf { !it.startsWith("photo:") } ?: "dark")
        docId = null
        board.view = DrawModel.View()
        refresh()
    }

    private fun chooseBackground() {
        val names = DrawModel.backgrounds.map { it.second } + listOf("Свой цвет…", "Фото из галереи…")
        AlertDialog.Builder(this).setTitle("Фон").setItems(names.toTypedArray()) { _, w ->
            when {
                w < DrawModel.backgrounds.size -> setBg(DrawModel.backgrounds[w].first)
                w == DrawModel.backgrounds.size -> pickColor(0xFF223344.toInt()) { c -> setBg(String.format("#%06X", c and 0xFFFFFF)) }
                else -> pickPhoto.launch("image/*")
            }
        }.show()
    }

    private fun setBg(bg: String) {
        val wasLight = DrawModel.lightBackground(doc.bg)
        doc.bg = bg
        // Белый карандаш на белом не виден — меняем на чёрный и обратно
        if (DrawModel.lightBackground(bg) != wasLight && (color == Color.WHITE || color == Color.BLACK)) color = if (DrawModel.lightBackground(bg)) Color.BLACK else Color.WHITE
        board.dropPhoto()
        updateControls(); refresh()
    }

    private fun setPhoto(uri: Uri) = setPhotoFrom { contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) } }

    // Снимок с камеры пересохраняется под размер холста, исходная копия больше не нужна
    private fun setPhotoFile(f: File) = setPhotoFrom {
        BitmapFactory.decodeFile(f.absolutePath).also { if (f.parentFile == dir && f.name.startsWith("bg_")) f.delete() }
    }

    private fun setPhotoFrom(decode: () -> Bitmap?) {
        ui.launch {
            val path = withContext(Dispatchers.IO) {
                try {
                    val bmp = decode() ?: return@withContext null
                    val k = 2048f / maxOf(bmp.width, bmp.height)
                    val small = if (k < 1f) Bitmap.createScaledBitmap(bmp, (bmp.width * k).toInt(), (bmp.height * k).toInt(), true) else bmp
                    val f = File(dir, "bg_${System.currentTimeMillis()}.jpg")
                    f.outputStream().use { small.compress(Bitmap.CompressFormat.JPEG, 88, it) }
                    // Размер фото в единицах холста: по ширине экрана при текущем масштабе
                    val w = board.width / board.view.scale
                    val h = w * small.height / small.width
                    "photo:${f.absolutePath}|$w|$h"
                } catch (_: Exception) { null }
            }
            if (path == null) toast("Не получилось открыть фото") else setBg(path)
        }
    }

    // ---------------------------------------------------------------- цвет

    private fun choosePalette() {
        val recent = prefs.getString("draw_recent", "").orEmpty().split(',').mapNotNull { it.toIntOrNull() }.take(8)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(8), dp(16), 0) }
        var dialog: AlertDialog? = null
        fun grid(colors: List<Int>) {
            colors.chunked(8).forEach { line ->
                val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                line.forEach { c ->
                    r.addView(View(this).apply {
                        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(c); setStroke(dp(if (c == this@DrawActivity.color) 3 else 1), if (c == this@DrawActivity.color) 0xFF7C7CFF.toInt() else Color.GRAY) }
                        setOnClickListener { useColor(c); dialog?.dismiss() }
                    }, LinearLayout.LayoutParams(dp(32), dp(32)).apply { setMargins(dp(3), dp(3), dp(3), dp(3)) })
                }
                box.addView(r)
            }
        }
        grid(DrawModel.palette)
        if (recent.isNotEmpty()) {
            box.addView(TextView(this).apply { text = "Недавние"; textSize = 12f; setPadding(0, dp(8), 0, dp(2)) })
            grid(recent)
        }
        dialog = AlertDialog.Builder(this).setTitle("Цвет").setView(box)
            .setNeutralButton("Свой…") { _, _ -> pickColor(color) { useColor(it) } }
            .setNegativeButton("Закрыть", null).show()
    }

    private fun useColor(c: Int) {
        color = c
        if (tool == Tool.ERASER) selectTool(Tool.PEN)
        val recent = (listOf(c) + prefs.getString("draw_recent", "").orEmpty().split(',').mapNotNull { it.toIntOrNull() }).distinct().take(8)
        prefs.edit().putString("draw_recent", recent.joinToString(",")).putInt("draw_color", c).apply()
        updateControls()
    }

    /** Свой цвет: оттенок, насыщенность, яркость. */
    private fun pickColor(start: Int, done: (Int) -> Unit) {
        val hsv = FloatArray(3); Color.colorToHSV(start, hsv)
        val sample = View(this)
        fun upd() { sample.background = GradientDrawable().apply { cornerRadius = dp(12f); setColor(DrawModel.hsv(hsv[0], hsv[1], hsv[2])) } }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0) }
        box.addView(sample, LinearLayout.LayoutParams(-1, dp(48)))
        listOf(Triple("Оттенок", 360, 0), Triple("Насыщенность", 100, 1), Triple("Яркость", 100, 2)).forEach { (name, max, i) ->
            box.addView(TextView(this).apply { text = name; textSize = 12f; setPadding(0, dp(8), 0, 0) })
            box.addView(SeekBar(this).apply {
                this.max = max; progress = if (i == 0) hsv[0].toInt() else (hsv[i] * 100).toInt()
                setOnSeekBarChangeListener(seek { v -> hsv[i] = if (i == 0) v.toFloat() else v / 100f; upd() })
            })
        }
        upd()
        AlertDialog.Builder(this).setTitle("Свой цвет").setView(box)
            .setPositiveButton("Выбрать") { _, _ -> done(DrawModel.hsv(hsv[0], hsv[1], hsv[2])) }
            .setNegativeButton("Отмена", null).show()
    }

    // ---------------------------------------------------------------- текст

    private fun askText(start: String, onDone: (String) -> Unit, onDelete: (() -> Unit)? = null) {
        val field = EditText(this).apply { setText(start); inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES; setSelection(text.length) }
        val b = AlertDialog.Builder(this).setTitle(if (start.isEmpty()) "Текст" else "Изменить текст")
            .setView(FrameLayout(this).apply { setPadding(dp(20), dp(8), dp(20), 0); addView(field) })
            .setPositiveButton("Готово") { _, _ -> field.text.toString().trim().takeIf { it.isNotEmpty() }?.let(onDone) }
            .setNegativeButton("Отмена", null)
        if (onDelete != null) b.setNeutralButton("Удалить") { _, _ -> onDelete() }
        b.show()
        field.requestFocus()
    }

    // ---------------------------------------------------------------- файлы

    private fun autosave() {
        try {
            File(dir, CURRENT).writeText(DrawModel.toJson(doc))
            prefs.edit().putString("draw_doc_id", docId).apply()
            docId?.let { id -> if (!doc.isEmpty) File(dir, "$id.json").writeText(DrawModel.toJson(doc)) }
        } catch (_: Exception) {}
    }

    private fun saveAs() {
        if (doc.isEmpty) return
        val id = docId ?: "Рисунок ${SimpleDateFormat("dd.MM HH-mm-ss", Locale.getDefault()).format(Date())}".also { docId = it }
        try {
            File(dir, "$id.json").writeText(DrawModel.toJson(doc))
            render(320, fitContent = true).let { b -> File(dir, "$id.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 90, it) } }
        } catch (_: Exception) {}
    }

    private fun openDrawings() {
        val files = dir.listFiles { f -> f.extension == "json" && f.name != CURRENT }?.sortedByDescending { it.lastModified() }.orEmpty()
        if (files.isEmpty()) { toast("Своих рисунков пока нет: «⋮ → Сохранить в мои рисунки»"); return }
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(8), dp(12), dp(8)) }
        var dialog: AlertDialog? = null
        files.forEach { f ->
            val id = f.nameWithoutExtension
            val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(6), 0, dp(6)) }
            r.addView(android.widget.ImageView(this).apply {
                File(dir, "$id.png").takeIf { it.exists() }?.let { setImageBitmap(BitmapFactory.decodeFile(it.absolutePath)) }
                scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                background = GradientDrawable().apply { cornerRadius = dp(8f); setColor(cCard) }
            }, LinearLayout.LayoutParams(dp(72), dp(54)).apply { marginEnd = dp(12) })
            r.addView(TextView(this).apply { text = id; textSize = 15f }, LinearLayout.LayoutParams(0, -2, 1f))
            r.setOnClickListener {
                autosave()
                DrawModel.fromJson(f.readText())?.let { doc = it; docId = id; board.dropPhoto(); board.post { board.fitAll() }; refresh() }
                dialog?.dismiss()
            }
            r.setOnLongClickListener {
                AlertDialog.Builder(this).setTitle("Удалить «$id»?").setPositiveButton("Удалить") { _, _ ->
                    f.delete(); File(dir, "$id.png").delete(); if (docId == id) docId = null; dialog?.dismiss(); openDrawings()
                }.setNegativeButton("Отмена", null).show(); true
            }
            list.addView(r)
        }
        dialog = AlertDialog.Builder(this).setTitle("Мои рисунки (долгое нажатие — удалить)")
            .setView(ScrollView(this).apply { addView(list) }).setNegativeButton("Закрыть", null).show()
    }

    /** Картинка рисунка: всё целиком (fitContent) или как на экране. maxSide — по большей стороне. */
    private fun render(maxSide: Int, fitContent: Boolean): Bitmap {
        val w = maxOf(1, board.width); val h = maxOf(1, board.height)
        val k = maxSide.toFloat() / maxOf(w, h)
        val bw = maxOf(1, (w * k).toInt()); val bh = maxOf(1, (h * k).toInt())
        val bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        val v = if (fitContent && !doc.isEmpty) DrawModel.fit(doc.items, bw.toFloat(), bh.toFloat(), bw * 0.05f)
            else board.view.let { DrawModel.View(it.scale * k, it.tx * k, it.ty * k) }
        board.paintAll(Canvas(bmp), v, bw.toFloat(), bh.toFloat(), null)
        return bmp
    }

    private fun exportToGallery(): Uri? {
        if (doc.isEmpty) { toast("Холст пустой"); return null }
        return try {
            val bmp = render(2400, fitContent = true)
            val name = "Рисунок ${SimpleDateFormat("yyyy-MM-dd HH-mm-ss", Locale.getDefault()).format(Date())}.png"
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name); put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                    put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Assistant")
                }
                val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: throw IllegalStateException("нет доступа")
                contentResolver.openOutputStream(uri)?.use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                uri
            } else {
                @Suppress("DEPRECATION")
                val d = File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_PICTURES), "Assistant").apply { mkdirs() }
                val f = File(d, name); f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                @Suppress("DEPRECATION")
                Uri.parse(MediaStore.Images.Media.insertImage(contentResolver, f.absolutePath, name, null) ?: Uri.fromFile(f).toString())
            }
        } catch (e: Exception) { toast(FriendlyError.local(e, "сохранить")); null }
    }

    private fun share() {
        val uri = exportToGallery() ?: return
        try {
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("image/png").putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Поделиться рисунком"))
        } catch (_: Exception) { toast("Некуда отправить") }
    }

    // ---------------------------------------------------------------- помощник

    private fun snapshotBase64(): String {
        val out = ByteArrayOutputStream(); render(1024, fitContent = false).compress(Bitmap.CompressFormat.JPEG, 85, out)
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    private fun ask(title: String, task: String, then: ((String) -> Unit)? = null) {
        if (asking) return
        if (doc.isEmpty) { toast("Сначала нарисуй что-нибудь"); return }
        if (BuildConfig.GROQ_API_KEY.isBlank()) { show("Чтобы смотреть на рисунок, нужен интернет и ключ модели."); return }
        val img = snapshotBase64()
        asking = true; show("Смотрю…")
        ui.launch {
            val text = try { withContext(Dispatchers.IO) { GroqClient(BuildConfig.GROQ_API_KEY, applicationContext).vision(img, task, maxTokens = 1400) } }
                catch (e: Exception) { FriendlyError.text(e) }
            asking = false
            withContext(Dispatchers.IO) { try { ChatHistory.append(applicationContext, "user", title); ChatHistory.append(applicationContext, "assistant", text) } catch (_: Exception) {} }
            ChatHistory.onChanged?.invoke()
            if (then != null) then(text) else {
                show(VisualSpec.plain(text))
                Speaker.speak(this@DrawActivity, VisualSpec.plain(text))
            }
        }
    }

    /** «Аккуратно»: модель перерисовывает набросок чистой схемой (фигуры, стрелки, подписи) — открывается крупно и в чате. */
    private fun neat() = ask("📐 Перерисуй аккуратно", PROMPT_NEAT) { text ->
        val block = Regex("```(?:visual|draw)?\\s*(\\{.*\\})\\s*```", RegexOption.DOT_MATCHES_ALL).find(text)?.groupValues?.get(1)
            ?: Regex("\\{.*\\}", RegexOption.DOT_MATCHES_ALL).find(text)?.value
        val visual = block?.let { VisualSpec.parse(it) }
        if (visual == null) { show("Не получилось перерисовать. " + VisualSpec.plain(text).take(300)); return@ask }
        show("Готово — схема открыта и сохранена в чате. Долгое нажатие на неё в чате — сохранить картинкой.")
        try { VisualDialog.show(this, visual) } catch (_: Exception) {}
    }

    private fun show(t: String) { answerBox.visibility = View.VISIBLE; answer.text = t; answerScroll.post { answerScroll.scrollTo(0, 0) } }

    // ---------------------------------------------------------------- холст

    /** Кружок-превью кисти: цвет, толщина и прозрачность как будут на холсте. */
    private class PreviewDot(context: Context) : View(context) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private var c = Color.WHITE; private var w = 8f; private var a = 255
        fun set(color: Int, width: Float, alpha: Int) { c = color; w = width; a = alpha; invalidate() }
        override fun onDraw(canvas: Canvas) {
            p.color = c; p.alpha = a
            canvas.drawCircle(width / 2f, height / 2f, (w / 2).coerceIn(1.5f, minOf(width, height) / 2f), p)
        }
    }

    private inner class Board(context: Context) : View(context) {
        var view = DrawModel.View()
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var photo: Bitmap? = null
        private var photoKey = ""

        // Текущий жест
        private var points = ArrayList<Pt>()
        private var preview: Item? = null
        private var dragText: Int? = null
        private var dragFrom: Pt? = null
        private var multi = false
        private var lastFocus: Pt? = null

        private val scaler = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                view = view.zoom(d.scaleFactor, d.focusX, d.focusY); updateControls(); invalidate(); return true
            }
        })

        fun dropPhoto() { photo = null; photoKey = "" }

        fun fitAll() {
            view = if (doc.isEmpty) DrawModel.View() else DrawModel.fit(doc.items, width.toFloat(), height.toFloat(), dp(24f))
            updateControls(); invalidate()
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            parent?.requestDisallowInterceptTouchEvent(true)
            scaler.onTouchEvent(e)
            // Два пальца — масштаб и сдвиг; начатый штрих отменяем
            if (e.pointerCount >= 2) {
                if (!multi) { multi = true; points.clear(); preview = null; dragText = null }
                val fx = (0 until e.pointerCount).map { e.getX(it) }.average().toFloat()
                val fy = (0 until e.pointerCount).map { e.getY(it) }.average().toFloat()
                lastFocus?.let { if (e.actionMasked == MotionEvent.ACTION_MOVE) view = view.pan(fx - it.x, fy - it.y) }
                lastFocus = Pt(fx, fy)
                invalidate(); return true
            }
            if (multi) {
                if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) { multi = false; lastFocus = null }
                return true
            }
            val p = view.toDoc(e.x, e.y)
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    points = arrayListOf(p)
                    if (tool == Tool.TEXT) { dragText = DrawModel.textAt(doc.items, p, dp(28f) / view.scale); dragFrom = p }
                }
                MotionEvent.ACTION_MOVE -> {
                    for (i in 0 until e.historySize) points += view.toDoc(e.getHistoricalX(i), e.getHistoricalY(i))
                    points += p
                    preview = current(p)
                }
                MotionEvent.ACTION_UP -> { finish(p); preview = null; points = ArrayList() }
                MotionEvent.ACTION_CANCEL -> { preview = null; points = ArrayList(); dragText = null }
            }
            invalidate(); return true
        }

        /** Что получится, если отпустить палец сейчас. */
        private fun current(p: Pt): Item? {
            val start = points.firstOrNull() ?: return null
            val c = if (tool == Tool.ERASER) Color.BLACK else color
            return when {
                tool == Tool.TEXT -> dragText?.let { i -> doc.items[i].let { it.copy(points = listOf(Pt(it.points[0].x + p.x - dragFrom!!.x, it.points[0].y + p.y - dragFrom!!.y))) } }
                tool.isShape -> {
                    val end = if (tool == Tool.LINE || tool == Tool.ARROW) DrawModel.snap(start, p) else p
                    Item(tool, c, strokeWidth(), alpha(), listOf(start, end), fill = fill)
                }
                else -> Item(tool, c, strokeWidth(), if (tool == Tool.ERASER) 255 else alpha(), points.toList())
            }
        }

        private fun finish(p: Pt) {
            val start = points.firstOrNull() ?: return
            val moved = hypot(p.x - start.x, p.y - start.y) * view.scale
            when {
                tool == Tool.TEXT -> {
                    val idx = dragText
                    if (idx != null && moved > dp(6f)) current(p)?.let { doc.replace(idx, it) }
                    else if (idx != null) doc.items[idx].let { old ->
                        askText(old.text, { t -> doc.replace(idx, old.copy(text = t)); refresh() }, { doc.remove(idx); refresh() })
                    } else askText("", { t -> doc.add(Item(Tool.TEXT, color, strokeWidth(), alpha(), listOf(p), text = t)); refresh() })
                    dragText = null
                }
                tool.isShape -> if (moved > dp(4f)) current(p)?.let { doc.add(it) }
                else -> {
                    val pts = if (points.size == 1) listOf(start, Pt(start.x + 0.1f, start.y + 0.1f)) else DrawModel.thin(points, dp(1.5f) / view.scale)
                    doc.add(Item(tool, if (tool == Tool.ERASER) Color.BLACK else color, strokeWidth(), if (tool == Tool.ERASER) 255 else alpha(), pts))
                }
            }
            refresh()
        }

        override fun onDraw(canvas: Canvas) = paintAll(canvas, view, width.toFloat(), height.toFloat(), preview)

        /** Фон и все элементы в холст размером w×h при виде v. */
        fun paintAll(c: Canvas, v: DrawModel.View, w: Float, h: Float, extra: Item?) {
            val bg = doc.bg
            val light = DrawModel.lightBackground(bg)
            c.drawColor(when {
                bg == "dark" || bg.startsWith("photo:") -> 0xFF101322.toInt()
                bg.startsWith("#") -> try { Color.parseColor(bg) } catch (_: Exception) { 0xFF101322.toInt() }
                else -> Color.WHITE
            })
            c.save()
            c.translate(v.tx, v.ty); c.scale(v.scale, v.scale)
            val tl = v.toDoc(0f, 0f); val br = v.toDoc(w, h)
            // Клетка и линейка
            if (bg == "grid" || bg == "lines") {
                val step = 40f
                bgPaint.strokeWidth = 1.2f / v.scale; bgPaint.color = 0xFFB9D3F0.toInt(); bgPaint.style = Paint.Style.STROKE
                var y = Math.floor((tl.y / step).toDouble()).toFloat() * step
                while (y < br.y) { c.drawLine(tl.x, y, br.x, y, bgPaint); y += step }
                if (bg == "grid") {
                    var x = Math.floor((tl.x / step).toDouble()).toFloat() * step
                    while (x < br.x) { c.drawLine(x, tl.y, x, br.y, bgPaint); x += step }
                } else { bgPaint.color = 0xFFF08080.toInt(); c.drawLine(60f, tl.y, 60f, br.y, bgPaint) }
            }
            // Фото
            if (bg.startsWith("photo:")) {
                val parts = bg.removePrefix("photo:").split('|')
                if (photoKey != parts[0]) { photo = try { BitmapFactory.decodeFile(parts[0]) } catch (_: Exception) { null }; photoKey = parts[0] }
                photo?.let { ph ->
                    val pw = parts.getOrNull(1)?.toFloatOrNull() ?: ph.width.toFloat()
                    val phh = parts.getOrNull(2)?.toFloatOrNull() ?: ph.height.toFloat()
                    c.drawBitmap(ph, null, RectF(0f, 0f, pw, phh), bgPaint.apply { style = Paint.Style.FILL; alpha = 255 })
                }
            }
            // Элементы — на отдельном слое, чтобы ластик стирал только нарисованное, а не фон
            val layer = c.saveLayer(tl.x, tl.y, br.x, br.y, null)
            (doc.items + listOfNotNull(extra)).forEach { drawItem(c, it, light) }
            c.restoreToCount(layer)
            c.restore()
        }

        private fun drawItem(c: Canvas, i: Item, light: Boolean) {
            paint.xfermode = null
            paint.style = Paint.Style.STROKE
            paint.color = i.color
            paint.alpha = i.alpha
            paint.strokeWidth = i.width
            paint.strokeCap = if (i.tool == Tool.MARKER) Paint.Cap.SQUARE else Paint.Cap.ROUND
            val pts = i.points
            if (pts.isEmpty()) return
            when (i.tool) {
                Tool.PEN, Tool.MARKER, Tool.ERASER -> {
                    if (i.tool == Tool.ERASER) paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
                    // Гладкая линия: кривые через середины соседних точек
                    val path = Path().apply {
                        moveTo(pts[0].x, pts[0].y)
                        if (pts.size < 3) pts.drop(1).forEach { lineTo(it.x, it.y) }
                        else {
                            for (k in 1 until pts.size - 1) quadTo(pts[k].x, pts[k].y, (pts[k].x + pts[k + 1].x) / 2, (pts[k].y + pts[k + 1].y) / 2)
                            lineTo(pts.last().x, pts.last().y)
                        }
                    }
                    c.drawPath(path, paint)
                    paint.xfermode = null
                }
                Tool.LINE -> c.drawLine(pts[0].x, pts[0].y, pts.last().x, pts.last().y, paint)
                Tool.ARROW -> {
                    val a = pts[0]; val b = pts.last()
                    c.drawLine(a.x, a.y, b.x, b.y, paint)
                    val (h1, h2) = DrawModel.arrowHead(a, b, maxOf(i.width * 3.2f, 14f))
                    c.drawLine(b.x, b.y, h1.x, h1.y, paint); c.drawLine(b.x, b.y, h2.x, h2.y, paint)
                }
                Tool.RECT, Tool.ELLIPSE -> {
                    val r = DrawModel.box(pts[0], pts.last()).let { RectF(it[0], it[1], it[2], it[3]) }
                    if (i.fill) { paint.style = Paint.Style.FILL; if (i.tool == Tool.RECT) c.drawRect(r, paint) else c.drawOval(r, paint); paint.style = Paint.Style.STROKE }
                    if (i.tool == Tool.RECT) c.drawRect(r, paint) else c.drawOval(r, paint)
                }
                Tool.TEXT -> {
                    paint.style = Paint.Style.FILL
                    paint.textSize = i.width
                    i.text.split('\n').forEachIndexed { k, line -> c.drawText(line, pts[0].x, pts[0].y + k * i.width * 1.2f, paint) }
                }
            }
        }
    }

    companion object {
        const val EXTRA_NEW = "new"
        private const val CURRENT = "_текущий.json"

        private const val PROMPT_WHAT = "Пользователь нарисовал пальцем на телефоне этот рисунок. Скажи по-русски, что нарисовано (если похоже на несколько вещей — назови вероятные), " +
            "и коротко, по-доброму прокомментируй. 2–4 предложения."
        private const val PROMPT_SOLVE = "Это написано или нарисовано от руки на телефоне. Распознай текст, пример, формулу или схему. Если это задача или пример — реши по шагам коротко и дай ответ; " +
            "если текст — перепиши его аккуратно и исправь ошибки; если схема — объясни её. По-русски."
        private const val PROMPT_HINT = "Это набросок пользователя. По-русски, по пунктам (3–5 коротких советов), подскажи, как дорисовать его понятнее и красивее: " +
            "что добавить, где пропорции, какие цвета. Без критики, по-доброму."
        private const val PROMPT_NEAT = "Это набросок от руки (схема, план, рисунок). Перерисуй его аккуратно в виде векторной схемы и ответь ТОЛЬКО блоком:\n" +
            "```visual\n{\"type\":\"draw\",\"title\":\"короткое название\",\"w\":360,\"h\":260,\"shapes\":[...]}\n```\n" +
            "Фигуры: {\"t\":\"rect\",\"x\":..,\"y\":..,\"w\":..,\"h\":..,\"fill\":\"цвет\"}, {\"t\":\"circle\",\"x\":..,\"y\":..,\"r\":..}, " +
            "{\"t\":\"line\",\"x1\":..,\"y1\":..,\"x2\":..,\"y2\":..}, {\"t\":\"arrow\",\"x1\":..,\"y1\":..,\"x2\":..,\"y2\":..}, {\"t\":\"text\",\"x\":..,\"y\":..,\"s\":\"подпись\"}, " +
            "{\"t\":\"poly\",\"pts\":[x,y,…]}. Сохрани расположение и подписи наброска, выровняй, сделай ровные линии и аккуратные подписи."

        const val EXTRA_PHOTO = "photo"
        /** Путь к JSON готового рисунка (временный файл, удаляется после открытия). */
        const val EXTRA_DOC = "doc"

        fun intent(context: Context) = Intent(context, DrawActivity::class.java)

        /** Рисовать поверх снимка (файл в памяти приложения). */
        fun photoIntent(context: Context, path: String) = Intent(context, DrawActivity::class.java).putExtra(EXTRA_PHOTO, path)
    }
}
