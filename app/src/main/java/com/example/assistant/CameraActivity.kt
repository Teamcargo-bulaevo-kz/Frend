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
 * Частота распознавания зависит от режима энергопотребления. Ответы попадают в чат.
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
        outState.putBoolean("front", front); outState.putBoolean("narrate", narrate)
    }

    override fun onDestroy() {
        ui.cancel()
        try { detector.close(); labeler.close() } catch (_: Exception) {}
        analysisExecutor.shutdown()
        if (narrate) Speaker.stop()
        super.onDestroy()
    }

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
        top.addView(chip("✕") { finish() })
        top.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        narrateBtn = chip(if (narrate) "🗣 Озвучиваю" else "🗣 Озвучивать") { toggleNarrate() }
        top.addView(narrateBtn)
        top.addView(chip("🔦") { camera?.let { c -> c.cameraControl.enableTorch(c.cameraInfo.torchState.value != 1) } })
        top.addView(chip("🔄") { front = !front; startCamera() })
        root.addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(8), dp(12), dp(20))
            setBackgroundColor(Color.argb(170, 0, 0, 0))
        }
        scene = TextView(this).apply { setTextColor(Color.WHITE); textSize = 14f; text = "Смотрю…" }
        bottom.addView(scene)
        answer = TextView(this).apply { setTextColor(Color.rgb(230, 240, 255)); textSize = 15f; setTextIsSelectable(true) }
        answerBox = ScrollView(this).apply { addView(answer); visibility = View.GONE }
        bottom.addView(answerBox, LinearLayout.LayoutParams(-1, dp(140)).apply { topMargin = dp(6) })
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(chip("🔍 Что это?") { describe() })
        row.addView(chip("📖 Прочитать") { read() })
        row.addView(chip("❓ Спросить") { askDialog() })
        row.addView(chip("💬 В чат") { startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)) })
        bottom.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(row) }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        root.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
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
                scene.text = "Камера не запустилась: ${e.message}"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    @androidx.annotation.OptIn(ExperimentalGetImage::class)
    private fun analyze(proxy: ImageProxy) {
        val now = SystemClock.elapsedRealtime()
        val media = proxy.image
        if (busy || media == null || now - lastAt < intervalMs()) { proxy.close(); return }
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
                overlay.set(boxes)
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
        answerBox.visibility = View.VISIBLE
        answer.text = text
        answerBox.post { answerBox.scrollTo(0, 0) }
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
