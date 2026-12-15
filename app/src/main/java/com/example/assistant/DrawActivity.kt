package com.example.assistant

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.Base64
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

/**
 * Холст: рисуешь пальцем (цвета, толщина, ластик, отмена), а ассистент смотрит на рисунок:
 * «🤖 Что это?» — узнаёт, что нарисовано, и что-то полезное говорит; «✍️ Реши» — распознаёт написанное от руки
 * (текст, пример, формулу, схему) и решает или объясняет. Ответ — голосом и в чат. «💾» — в Галерею.
 */
class DrawActivity : AppCompatActivity() {

    private val ui = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var board: Board
    private lateinit var answer: TextView
    private lateinit var answerBox: ScrollView
    private var asking = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportActionBar?.hide()
        board = Board(this)
        setContentView(build())
    }

    override fun onDestroy() { ui.cancel(); super.onDestroy() }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun build(): View {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(VisualView.BG) }
        fun btn(t: String, on: () -> Unit) = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = t; isAllCaps = false; minWidth = 0; minimumWidth = 0; setPadding(dp(10), 0, dp(10), 0); setOnClickListener { on() }
        }
        val tools = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(6), dp(24), dp(6), dp(2)); gravity = Gravity.CENTER_VERTICAL }
        tools.addView(btn("✕") { finish() })
        val colors = listOf(Color.WHITE, 0xFFFF6B6B.toInt(), 0xFFFFD166.toInt(), 0xFF5BD18B.toInt(), 0xFF4D9DE0.toInt(), 0xFF7C6CFF.toInt(), 0xFFE76F9A.toInt())
        colors.forEach { col ->
            tools.addView(View(this).apply {
                background = android.graphics.drawable.GradientDrawable().apply { shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(col); setStroke(dp(2), Color.GRAY) }
                setOnClickListener { board.color = col; board.eraser = false; toast("Цвет выбран") }
            }, LinearLayout.LayoutParams(dp(30), dp(30)).apply { marginStart = dp(5) })
        }
        tools.addView(btn("✏️ Толщина") { board.thickness = when (board.thickness) { 4f -> 9f; 9f -> 18f; else -> 4f }; toast("Толщина ${board.thickness.toInt()}") })
        tools.addView(btn("🧽") { board.eraser = !board.eraser; toast(if (board.eraser) "Ластик" else "Карандаш") })
        tools.addView(btn("↶") { board.undo() })
        tools.addView(btn("🗑") { board.clear(); answerBox.visibility = View.GONE })
        tools.addView(btn("💾") { save() })
        root.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(tools) })
        root.addView(FrameLayout(this).apply { addView(board, FrameLayout.LayoutParams(-1, -1)) }, LinearLayout.LayoutParams(-1, 0, 1f))
        answer = TextView(this).apply { setTextColor(VisualView.TEXT); textSize = 15f; setTextIsSelectable(true); setPadding(dp(12), dp(6), dp(12), dp(6)) }
        answerBox = ScrollView(this).apply { addView(answer); visibility = View.GONE; setBackgroundColor(VisualView.CARD) }
        root.addView(answerBox, LinearLayout.LayoutParams(-1, dp(150)))
        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(6), dp(2), dp(6), dp(12)); gravity = Gravity.CENTER }
        actions.addView(btn("🤖 Что это?") { ask("🎨 Что я нарисовал?",
            "Пользователь нарисовал пальцем на телефоне этот рисунок. Скажи по-русски, что нарисовано (если похоже на несколько вещей — назови вероятные), " +
                "и коротко, по-доброму прокомментируй или подскажи, как дорисовать понятнее. 2–4 предложения.") })
        actions.addView(btn("✍️ Распознай и реши") { ask("✍️ Распознай и реши",
            "Это написано от руки на телефоне. Распознай текст, пример, формулу или схему. Если это задача или пример — реши по шагам коротко и дай ответ; " +
                "если текст — перепиши его аккуратно и исправь ошибки; если схема — объясни её. По-русски.") })
        root.addView(actions)
        return root
    }

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_SHORT).show()

    private fun ask(title: String, task: String) {
        if (asking) return
        if (board.isEmpty()) { toast("Сначала нарисуй что-нибудь"); return }
        if (BuildConfig.GROQ_API_KEY.isBlank()) { show("Чтобы узнавать рисунки, нужен интернет и ключ модели."); return }
        val bmp = board.snapshot(1024)
        val out = ByteArrayOutputStream(); bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
        val img = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        asking = true; show("Смотрю…")
        ui.launch {
            val text = try { withContext(Dispatchers.IO) { GroqClient(BuildConfig.GROQ_API_KEY, applicationContext).vision(img, task, maxTokens = 900) } }
                catch (e: Exception) { FriendlyError.text(e) }
            asking = false; show(text)
            Speaker.speak(this@DrawActivity, VisualSpec.plain(text))
            withContext(Dispatchers.IO) { try { ChatHistory.append(applicationContext, "user", title); ChatHistory.append(applicationContext, "assistant", text) } catch (_: Exception) {} }
            ChatHistory.onChanged?.invoke()
        }
    }

    private fun show(t: String) { answerBox.visibility = View.VISIBLE; answer.text = t; answerBox.post { answerBox.scrollTo(0, 0) } }

    private fun save() {
        if (board.isEmpty()) { toast("Холст пустой"); return }
        try {
            val bmp = board.snapshot(2048)
            val name = "Рисунок ${System.currentTimeMillis() % 100000}.png"
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name); put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                    put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Assistant")
                }
                val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: throw IllegalStateException()
                contentResolver.openOutputStream(uri)?.use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            } else {
                @Suppress("DEPRECATION")
                val dir = java.io.File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_PICTURES), "Assistant").apply { mkdirs() }
                java.io.File(dir, name).outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }
            toast("Сохранил в Галерею: Pictures/Assistant")
        } catch (e: Exception) { toast("Не получилось сохранить: ${e.message}") }
    }

    /** Холст: линии пальцем. */
    private class Board(context: Context) : View(context) {
        private class Stroke(val path: Path, val color: Int, val width: Float)
        private val strokes = ArrayList<Stroke>()
        private var current: Stroke? = null
        private val d = context.resources.displayMetrics.density
        var color = Color.WHITE
        var thickness = 9f
        var eraser = false
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }

        fun isEmpty() = strokes.isEmpty()
        fun undo() { if (strokes.isNotEmpty()) { strokes.removeAt(strokes.size - 1); invalidate() } }
        fun clear() { strokes.clear(); invalidate() }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    current = Stroke(Path().apply { moveTo(e.x, e.y) }, if (eraser) BG else color, (if (eraser) thickness * 3 else thickness) * d).also { strokes += it }
                }
                MotionEvent.ACTION_MOVE -> { for (i in 0 until e.historySize) current?.path?.lineTo(e.getHistoricalX(i), e.getHistoricalY(i)); current?.path?.lineTo(e.x, e.y) }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { current?.path?.lineTo(e.x + 0.1f, e.y + 0.1f); current = null }
            }
            invalidate(); return true
        }

        private fun paintAll(c: Canvas) {
            c.drawColor(BG)
            for (s in strokes) { paint.color = s.color; paint.strokeWidth = s.width; c.drawPath(s.path, paint) }
        }

        override fun onDraw(canvas: Canvas) = paintAll(canvas)

        /** Снимок, уменьшенный до maxSide по большей стороне. */
        fun snapshot(maxSide: Int): Bitmap {
            val full = Bitmap.createBitmap(maxOf(1, getWidth()), maxOf(1, getHeight()), Bitmap.Config.ARGB_8888)
            paintAll(Canvas(full))
            val k = maxSide.toFloat() / maxOf(full.width, full.height)
            return if (k < 1f) Bitmap.createScaledBitmap(full, (full.width * k).toInt(), (full.height * k).toInt(), true) else full
        }


        companion object { const val BG = 0xFF101322.toInt() }
    }

    companion object {
        fun intent(context: Context) = Intent(context, DrawActivity::class.java)
    }
}
