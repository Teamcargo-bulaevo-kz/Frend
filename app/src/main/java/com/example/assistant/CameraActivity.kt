package com.example.assistant

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Bundle
import android.os.SystemClock
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.android.gms.tasks.Tasks
import com.google.android.material.button.MaterialButton
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import com.google.mlkit.vision.objects.ObjectDetection
import com.google.mlkit.vision.objects.defaults.ObjectDetectorOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Живая камера с распознаванием: предметы обводятся рамками с подписями прямо на видео, внизу — что вокруг
 * (сцена, предметы). Распознавание идёт на телефоне (ML Kit), без интернета. Кнопки:
 *  «Что это?» — модель со зрением (Groq) объясняет, что в кадре, и отвечает голосом;
 *  «Прочитать» — читает текст в кадре (вывески, этикетки, документы) и переводит, если он не по-русски;
 *  «Спросить» — свой вопрос про то, что видно; «🗣» — озвучивать новые предметы, которые появляются в кадре.
 * Частота распознавания зависит от режима энергопотребления. Ответы попадают в чат и в историю камеры («🕘»).
 * Режим «Текст» выключает рамки (меньше нагрузка): наведи на текст и коснись экрана, чтобы прочитать.
 * Два пальца — приближение, касание в режиме «Предметы» — фокус в точку. «📸» — снимок в Галерею, можно дорисовать.
 */
class CameraActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_ASK = "ask"   // describe | read | вопрос
        fun intent(context: Context, ask: String? = null) = Intent(context, CameraActivity::class.java).apply { ask?.let { putExtra(EXTRA_ASK, it) } }
    }

    private val ui = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var preview: PreviewView
    private lateinit var overlay: Overlay
    private lateinit var scene: TextView
    private lateinit var answer: TextView
    private lateinit var answerBox: ScrollView
    private lateinit var narrateBtn: MaterialButton
    private lateinit var analysisExecutor: ExecutorService
    private var camera: Camera? = null
    private var front = false
    private var narrate = false
    @Volatile private var busy = false
    @Volatile private var lastAt = 0L
    @Volatile private var frame = 0
    private var asking = false
    @Volatile private var lastLabels: List<String> = emptyList()
    private val spokenAt = HashMap<String, Long>()
    private var textMode = false
    private lateinit var modeBtn: MaterialButton
    private lateinit var answerHead: TextView
    private val prefs by lazy { getSharedPreferences("assistant_prefs", MODE_PRIVATE) }

    private val detector by lazy {
        ObjectDetection.getClient(ObjectDetectorOptions.Builder().setDetectorMode(ObjectDetectorOptions.STREAM_MODE)
            .enableMultipleObjects().enableClassification().build())
    }
    private val labeler by lazy { ImageLabeling.getClient(ImageLabelerOptions.Builder().setConfidenceThreshold(0.6f).build()) }

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startCamera() else { Toast.makeText(this, "Без доступа к камере смотреть не могу", Toast.LENGTH_LONG).show(); finish() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportActionBar?.hide()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        analysisExecutor = Executors.newSingleThreadExecutor()
        front = savedInstanceState?.getBoolean("front") ?: false
        narrate = savedInstanceState?.getBoolean("narrate") ?: false
        textMode = savedInstanceState?.getBoolean("text") ?: (intent.getStringExtra(EXTRA_ASK) == "read")
        setContentView(build())
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera()
        else permission.launch(Manifest.permission.CAMERA)
        if (savedInstanceState == null) intent.getStringExtra(EXTRA_ASK)?.let { ask ->
            // Дать камере сфокусироваться, потом ответить
            preview.postDelayed({ when (ask) { "describe" -> describe(); "read" -> read(); else -> askAbout(ask) } }, 1800)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("front", front); outState.putBoolean("narrate", narrate); outState.putBoolean("text", textMode)
    }

    override fun onDestroy() {
        ui.cancel()
        try { detector.close(); labeler.close() } catch (_: Exception) {}
        analysisExecutor.shutdown()
        if (narrate) Speaker.stop()
        super.onDestroy()
    }

    override fun attachBaseContext(newBase: Context) { super.attachBaseContext(AppSettings.wrap(newBase)) }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun build(): View {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        preview = PreviewView(this).apply { scaleType = PreviewView.ScaleType.FILL_CENTER }
        overlay = Overlay(this)
        root.addView(preview, FrameLayout.LayoutParams(-1, -1))
        root.addView(overlay, FrameLayout.LayoutParams(-1, -1))

        fun chip(text: String, onClick: () -> Unit) = MaterialButton(this).apply {
            this.text = text; isAllCaps = false; textSize = 14f; minWidth = 0; minimumWidth = 0
            setPadding(dp(12), 0, dp(12), 0); setOnClickListener { onClick() }
        }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; setPadding(dp(8), dp(28), dp(8), dp(4)); gravity = Gravity.CENTER_VERTICAL
        }
        top.addView(chip("✕") { finish() }.apply { contentDescription = "Закрыть" })
        modeBtn = chip("") { setTextMode(!textMode) }
        top.addView(modeBtn)
        val topRight = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        narrateBtn = chip(if (narrate) "🗣 Озвучиваю" else "🗣") { toggleNarrate() }.apply { contentDescription = "Озвучивать новые предметы" }
        topRight.addView(narrateBtn)
        topRight.addView(chip("🔦") { camera?.let { c -> c.cameraControl.enableTorch(c.cameraInfo.torchState.value != 1) } }.apply { contentDescription = "Фонарик" })
        topRight.addView(chip("🔄") { front = !front; startCamera() }.apply { contentDescription = "Сменить камеру" })
        top.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(topRight) },
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(6) })
        root.addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        setupGestures()

        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(8), dp(12), dp(20))
            setBackgroundColor(Color.argb(170, 0, 0, 0))
        }
        scene = TextView(this).apply { setTextColor(Color.WHITE); textSize = 14f; text = "Смотрю…" }
        bottom.addView(scene)
        answerHead = TextView(this).apply {
            setTextColor(Color.rgb(150, 200, 255)); textSize = 13f; visibility = View.GONE
            text = "Ответ"; setPadding(0, dp(6), 0, dp(2))
        }
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(answerHead, LinearLayout.LayoutParams(0, -2, 1f))
        fun small(t: String, desc: String, a: () -> Unit) = TextView(this).apply {
            text = t; textSize = 16f; setTextColor(Color.WHITE); contentDescription = desc
            setPadding(dp(12), dp(4), dp(12), dp(4)); setOnClickListener { a() }
        }
        val headBtns = listOf(small("📋", "Копировать") { copyAnswer() }, small("🔇", "Замолчать") { Speaker.stop() },
            small("✕", "Скрыть ответ") { Speaker.stop(); answerBox.visibility = View.GONE; answerHead.visibility = View.GONE; headBtnsVisible(false) })
        headBtns.forEach { head.addView(it) }
        answerButtons = headBtns
        headBtnsVisible(false)
        bottom.addView(head)
        answer = TextView(this).apply { setTextColor(Color.rgb(230, 240, 255)); textSize = 15f; setTextIsSelectable(true) }
        answerBox = ScrollView(this).apply { addView(answer); visibility = View.GONE }
        bottom.addView(answerBox, LinearLayout.LayoutParams(-1, dp(140)).apply { topMargin = dp(2) })
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(chip("🔍 Что это?") { describe() })
        row.addView(chip("📖 Прочитать") { read() })
        row.addView(chip("❓ Спросить") { askDialog() })
        row.addView(chip("📸 Снимок") { snapshot() })
        row.addView(chip("🕘 История") { showHistory() })
        row.addView(chip("💬 В чат") { startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)) })
        bottom.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(row) }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        root.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        updateMode()
        return root
    }

    // ---------------------------------------------------------------- камера и распознавание

    private fun intervalMs(): Long = when (PowerMode.current(this)) { PowerMode.ECO -> 1000L; PowerMode.MAX -> 150L; else -> 400L }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                provider.unbindAll()
                val p = Preview.Builder().build().also { it.setSurfaceProvider(preview.surfaceProvider) }
                val analysis = ImageAnalysis.Builder()
                    .setTargetResolution(android.util.Size(640, 480))
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
                analysis.setAnalyzer(analysisExecutor) { proxy -> analyze(proxy) }
                val selector = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
                camera = provider.bindToLifecycle(this, selector, p, analysis)
            } catch (e: Exception) {
                scene.text = FriendlyError.local(e, "запустить камеру")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    @androidx.annotation.OptIn(ExperimentalGetImage::class)
    private fun analyze(proxy: ImageProxy) {
        val now = SystemClock.elapsedRealtime()
        val media = proxy.image
        if (textMode || busy || media == null || now - lastAt < intervalMs()) { proxy.close(); return }
        busy = true; lastAt = now; frame++
        val rot = proxy.imageInfo.rotationDegrees
        val w = if (rot % 180 == 0) proxy.width else proxy.height
        val h = if (rot % 180 == 0) proxy.height else proxy.width
        val input = InputImage.fromMediaImage(media, rot)
        val objects = detector.process(input)
        // Сцена (общие метки) — реже, она меняется медленнее
        val labels: com.google.android.gms.tasks.Task<List<com.google.mlkit.vision.label.ImageLabel>> =
            if (frame % 3 == 1) labeler.process(input) else Tasks.forResult(emptyList())
        Tasks.whenAllComplete(objects, labels).addOnCompleteListener(ContextCompat.getMainExecutor(this)) {
            try {
                val objs = if (objects.isSuccessful) objects.result.orEmpty() else emptyList()
                val boxes = objs.map { o ->
                    val best = o.labels.maxByOrNull { it.confidence }
                    val b = o.boundingBox
                    Box(VisionLabels.mapBox(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat(), w, h, overlay.width, overlay.height, front),
                        best?.let { "${VisionLabels.ru(it.text)} ${(it.confidence * 100).toInt()}%" } ?: "предмет")
                }
                overlay.set(if (textMode) emptyList() else boxes)
                if (labels.isSuccessful && frame % 3 == 1) {
                    val l = labels.result.orEmpty().map { it.text to it.confidence }
                    val objLabels = objs.flatMap { o -> o.labels.map { it.text to it.confidence } }
                    val all = (l + objLabels).sortedByDescending { it.second }
                    lastLabels = all.map { VisionLabels.ru(it.first) }.distinct()
                    scene.text = if (lastLabels.isEmpty()) "Ничего уверенно не вижу — поднеси ближе или нажми «Что это?»"
                        else "Вижу: " + lastLabels.take(8).joinToString(", ")
                    if (narrate && !asking) {
                        val t = System.currentTimeMillis()
                        val fresh = VisionLabels.toAnnounce(all, spokenAt, t)
                        if (fresh.isNotEmpty()) { fresh.forEach { spokenAt[it] = t }; Speaker.speak(this, fresh.joinToString(", ")) }
                    }
                }
            } catch (_: Exception) {
            } finally { proxy.close(); busy = false }
        }
    }

    private fun toggleNarrate() {
        narrate = !narrate
        narrateBtn.text = if (narrate) "🗣 Озвучиваю" else "🗣 Озвучивать"
        if (!narrate) Speaker.stop() else spokenAt.clear()
    }

    // ---------------------------------------------------------------- вопросы к модели со зрением

    private fun frameJpeg(): String? {
        val bmp: Bitmap = preview.bitmap ?: return null
        val scale = 1024f / maxOf(bmp.width, bmp.height)
        val small = if (scale < 1f) Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt(), (bmp.height * scale).toInt(), true) else bmp
        val out = ByteArrayOutputStream()
        small.compress(Bitmap.CompressFormat.JPEG, 82, out)
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    private fun describe() = ask("🔍 Что это?",
        "Ты голосовой ассистент, перед тобой кадр с камеры телефона пользователя. Скажи по-русски, что в кадре главное " +
            "(предмет, место, растение, животное, блюдо, устройство), и одно-два полезных уточнения: как называется точнее, для чего, " +
            "на что обратить внимание. 2–4 предложения, без воды.")

    private fun read() = ask("📖 Прочитай текст",
        "Перед тобой кадр с камеры телефона. Перепиши весь читаемый текст в кадре. Если текст не на русском — после него дай перевод на русский. " +
            "Если это документ, чек или этикетка — в конце одной строкой главное (сумма, срок годности, состав и т. п.). Если текста нет — так и скажи.")

    private fun askAbout(q: String) = ask("❓ $q",
        "Ты голосовой ассистент, перед тобой кадр с камеры телефона пользователя. Его вопрос: «$q». Вопрос мог быть сказан голосом — " +
            "понимай по смыслу. Ответь по-русски коротко (1–4 предложения), опираясь на то, что видно.")

    private fun askDialog() {
        val input = android.widget.EditText(this).apply { hint = "например: сколько здесь калорий? что за растение?" }
        AlertDialog.Builder(this).setTitle("Спросить про то, что видно").setView(input)
            .setPositiveButton("Спросить") { _, _ -> input.text.toString().trim().takeIf { it.isNotBlank() }?.let { askAbout(it) } }
            .setNegativeButton("Отмена", null).show()
    }

    private fun ask(title: String, task: String) {
        if (asking) return
        if (BuildConfig.GROQ_API_KEY.isBlank()) { show("Для ответа про кадр нужен интернет и ключ модели. Без интернета — подписи на видео."); return }
        val img = frameJpeg() ?: run { show("Кадр ещё не готов — подожди секунду."); return }
        asking = true
        show("Смотрю…")
        val hint = VisionLabels.hint(lastLabels)
        ui.launch {
            val text = try {
                withContext(Dispatchers.IO) { GroqClient(BuildConfig.GROQ_API_KEY, applicationContext).vision(img, hint + task, maxTokens = 700) }
            } catch (e: Exception) { FriendlyError.text(e) }
            asking = false
            show(text)
            prefs.edit().putString("camera_log", CameraLog.add(prefs.getString("camera_log", null),
                CameraLog.Entry(System.currentTimeMillis(), title, text))).apply()
            Speaker.speak(this@CameraActivity, VisualSpec.plain(text))
            withContext(Dispatchers.IO) {
                try {
                    ChatHistory.append(applicationContext, "user", "📷 $title")
                    ChatHistory.append(applicationContext, "assistant", text)
                } catch (_: Exception) {}
            }
            ChatHistory.onChanged?.invoke()
        }
    }

    private fun show(text: String) {
        answerBox.visibility = View.VISIBLE; answerHead.visibility = View.VISIBLE; headBtnsVisible(true)
        answer.text = text
        answerBox.post { answerBox.scrollTo(0, 0) }
    }

    // ---------------------------------------------------------------- режимы, жесты, снимок, история

    private var answerButtons: List<View> = emptyList()
    private fun headBtnsVisible(v: Boolean) = answerButtons.forEach { it.visibility = if (v) View.VISIBLE else View.GONE }

    private fun setTextMode(on: Boolean) {
        textMode = on
        if (on) { overlay.set(emptyList()); if (narrate) toggleNarrate() }
        updateMode()
    }

    private fun updateMode() {
        modeBtn.text = if (textMode) "📖 Текст" else "🔲 Предметы"
        modeBtn.contentDescription = "Режим: " + if (textMode) "текст, нажми для предметов" else "предметы, нажми для текста"
        narrateBtn.isEnabled = !textMode
        scene.text = if (textMode) "Наведи на текст и коснись экрана — прочитаю и переведу." else "Смотрю…"
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun setupGestures() {
        val scale = android.view.ScaleGestureDetector(this, object : android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: android.view.ScaleGestureDetector): Boolean {
                val c = camera ?: return false
                val now = c.cameraInfo.zoomState.value?.zoomRatio ?: 1f
                c.cameraControl.setZoomRatio(now * d.scaleFactor)
                return true
            }
        })
        val tap = android.view.GestureDetector(this, object : android.view.GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapUp(e: android.view.MotionEvent): Boolean {
                if (textMode) { read(); return true }
                camera?.let { c ->
                    val point = preview.meteringPointFactory.createPoint(e.x, e.y)
                    c.cameraControl.startFocusAndMetering(androidx.camera.core.FocusMeteringAction.Builder(point).build())
                }
                return true
            }
            override fun onDoubleTap(e: android.view.MotionEvent): Boolean {
                camera?.cameraControl?.setZoomRatio(1f); return true
            }
        })
        overlay.setOnTouchListener { _, ev -> scale.onTouchEvent(ev); if (!scale.isInProgress) tap.onTouchEvent(ev); true }
    }

    private fun copyAnswer() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText("Ответ", answer.text))
        Toast.makeText(this, "Скопировано", Toast.LENGTH_SHORT).show()
    }

    /** Снимок кадра: в Галерею, дальше — дорисовать, поделиться или спросить. */
    private fun snapshot() {
        val bmp = preview.bitmap ?: run { Toast.makeText(this, "Кадр ещё не готов", Toast.LENGTH_SHORT).show(); return }
        ui.launch {
            val stamp = java.text.SimpleDateFormat("yyyy-MM-dd HH-mm-ss", java.util.Locale.getDefault()).format(java.util.Date())
            val (uri, local) = withContext(Dispatchers.IO) {
                val u = GalleryFiles.save(applicationContext, bmp, "Камера $stamp", jpeg = true)
                // Своя копия — чтобы рисовалка могла взять её фоном без доступа к Галерее
                val f = java.io.File(java.io.File(filesDir, "drawings").apply { mkdirs() }, "bg_${System.currentTimeMillis()}.jpg")
                try { f.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 88, it) } } catch (_: Exception) {}
                u to f
            }
            val msg = if (uri != null) "Снимок сохранён в Галерею (${GalleryFiles.FOLDER})." else "${GalleryFiles.lastError} Снимок можно дорисовать."
            val b = AlertDialog.Builder(this@CameraActivity).setTitle("📸 Снимок").setMessage(msg)
                .setPositiveButton("🎨 Дорисовать") { _, _ -> startActivity(DrawActivity.photoIntent(this@CameraActivity, local.absolutePath)) }
                .setNegativeButton("Готово", null)
            if (uri != null) b.setNeutralButton("📤 Поделиться") { _, _ ->
                try {
                    startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("image/jpeg").putExtra(Intent.EXTRA_STREAM, uri)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Поделиться снимком"))
                } catch (_: Exception) { Toast.makeText(this@CameraActivity, "Некуда отправить", Toast.LENGTH_SHORT).show() }
            }
            b.show()
        }
    }

    /** Что спрашивал у камеры раньше: нажатие показывает ответ целиком. */
    private fun showHistory() {
        val log = CameraLog.parse(prefs.getString("camera_log", null))
        if (log.isEmpty()) {
            AlertDialog.Builder(this).setTitle("🕘 История камеры").setMessage("Пока пусто. Нажми «Что это?», «Прочитать» или задай вопрос — ответы сохранятся здесь.")
                .setPositiveButton("OK", null).show(); return
        }
        val f = java.text.SimpleDateFormat("d MMM HH:mm", java.util.Locale("ru"))
        val items = log.map { "${f.format(java.util.Date(it.at))} · ${it.question}\n${it.answer.replace('\n', ' ').take(90)}" }.toTypedArray()
        AlertDialog.Builder(this).setTitle("🕘 История камеры").setItems(items) { _, i ->
            val e = log[i]
            AlertDialog.Builder(this).setTitle(e.question).setMessage(e.answer)
                .setPositiveButton("Показать") { _, _ -> show(e.answer) }
                .setNeutralButton("Удалить") { _, _ -> prefs.edit().putString("camera_log", CameraLog.remove(prefs.getString("camera_log", null), e.at)).apply() }
                .setNegativeButton("Закрыть", null).show()
        }.setNegativeButton("Закрыть", null).show()
    }

    // ---------------------------------------------------------------- рамки поверх видео

    private class Box(val r: FloatArray, val label: String)

    private class Overlay(context: Context) : View(context) {
        private var boxes: List<Box> = emptyList()
        private val d = context.resources.displayMetrics.density
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3 * d; color = Color.rgb(90, 220, 255) }
        private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(190, 0, 70, 110) }
        private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 15 * d; isFakeBoldText = true }

        fun set(list: List<Box>) { boxes = list; invalidate() }

        override fun onDraw(canvas: Canvas) {
            for (b in boxes) {
                val rect = RectF(b.r[0], b.r[1], b.r[2], b.r[3])
                canvas.drawRoundRect(rect, 10 * d, 10 * d, stroke)
                val tw = text.measureText(b.label) + 12 * d
                val top = (rect.top - 24 * d).coerceAtLeast(0f)
                canvas.drawRoundRect(RectF(rect.left, top, rect.left + tw, top + 22 * d), 6 * d, 6 * d, bg)
                canvas.drawText(b.label, rect.left + 6 * d, top + 16 * d, text)
            }
        }
    }
}
