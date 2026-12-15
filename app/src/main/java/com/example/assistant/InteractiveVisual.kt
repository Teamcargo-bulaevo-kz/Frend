package com.example.assistant

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Живые наглядные блоки: график формулы с ползунками параметров (двигаешь «a» — кривая меняется сразу),
 * значения по касанию, картинка-карточка по запросу (фото и короткая справка из Википедии).
 */
object InteractiveVisual {

    private val io = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val http by lazy { OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS).readTimeout(12, TimeUnit.SECONDS).build() }

    /** Блок для чата или окна на весь экран. interactive — касание показывает значения. */
    fun view(context: Context, visual: Visual, scale: Float = 1f, interactive: Boolean = false, onOpen: (() -> Unit)? = null): View {
        if (visual is Visual.Picture) return picture(context, visual, onOpen)
        val v = VisualView(context, visual, scale).apply { this.interactive = interactive }
        if (!interactive && onOpen != null) v.setOnClickListener { onOpen() }
        if (visual !is Visual.Plot || visual.params.isEmpty()) return v
        val box = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        box.addView(v, LinearLayout.LayoutParams(-1, -2))
        val d = context.resources.displayMetrics.density
        for (p in visual.params) {
            val steps = 400
            val label = TextView(context).apply { setTextColor(VisualView.DIM); textSize = 13f; setPadding((12 * d).toInt(), (6 * d).toInt(), 0, 0) }
            fun value(progress: Int): Double {
                val raw = p.min + (p.max - p.min) * progress / steps
                return if (p.step > 0) Math.round(raw / p.step) * p.step else Math.round(raw * 100) / 100.0
            }
            fun show(x: Double) { label.text = "${p.name} = ${Calc.format(x)}   (от ${Calc.format(p.min)} до ${Calc.format(p.max)})" }
            show(p.value)
            val bar = SeekBar(context).apply {
                max = steps
                progress = ((p.value - p.min) / (p.max - p.min) * steps).toInt().coerceIn(0, steps)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(s: SeekBar?, progress: Int, fromUser: Boolean) {
                        if (!fromUser) return
                        val x = value(progress); show(x); v.setParam(p.name, x)
                    }
                    override fun onStartTrackingTouch(s: SeekBar?) { s?.parent?.requestDisallowInterceptTouchEvent(true) }
                    override fun onStopTrackingTouch(s: SeekBar?) {}
                })
            }
            box.addView(label); box.addView(bar, LinearLayout.LayoutParams(-1, -2))
        }
        return box
    }

    // ---------------------------------------------------------------- картинка

    data class Found(val title: String, val extract: String, val imageUrl: String, val pageUrl: String)

    /** Разбор ответа Википедии (REST summary). Чистая логика. */
    fun parseSummary(json: String): Found? = try {
        val o = JSONObject(json)
        if (o.optString("type") == "disambiguation") null else {
            val img = o.optJSONObject("originalimage")?.optString("source")?.takeIf { it.isNotBlank() }
                ?: o.optJSONObject("thumbnail")?.optString("source").orEmpty()
            val page = o.optJSONObject("content_urls")?.optJSONObject("mobile")?.optString("page").orEmpty()
            Found(o.optString("title"), o.optString("extract"), img, page).takeIf { it.imageUrl.isNotBlank() || it.extract.isNotBlank() }
        }
    } catch (_: Exception) { null }

    /** Поиск в Википедии: сначала по-русски, потом по-английски. */
    private fun find(query: String): Found? {
        for (lang in listOf("ru", "en")) {
            try {
                // Точное название не всегда совпадает — берём лучший результат поиска
                val search = "https://$lang.wikipedia.org/w/rest.php/v1/search/title?limit=1&q=" + URLEncoder.encode(query, "UTF-8")
                val title = http.newCall(Request.Builder().url(search).header("User-Agent", "FrendAssistant/1.0").build()).execute().use { r ->
                    JSONObject(r.body?.string().orEmpty()).optJSONArray("pages")?.optJSONObject(0)?.optString("key")
                } ?: continue
                val url = "https://$lang.wikipedia.org/api/rest_v1/page/summary/" + URLEncoder.encode(title, "UTF-8").replace("+", "%20")
                val body = http.newCall(Request.Builder().url(url).header("User-Agent", "FrendAssistant/1.0").build()).execute().use { it.body?.string().orEmpty() }
                parseSummary(body)?.let { return it }
            } catch (_: Exception) {}
        }
        return null
    }

    private fun load(context: Context, url: String, maxSide: Int): Bitmap? {
        val f = File(File(context.cacheDir, "pictures").apply { mkdirs() }, url.hashCode().toString() + ".img")
        if (!f.exists()) http.newCall(Request.Builder().url(url).header("User-Agent", "FrendAssistant/1.0").build()).execute().use { r ->
            if (!r.isSuccessful) return null
            f.writeBytes(r.body?.bytes() ?: return null)
        }
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.path, o)
        var sample = 1
        while (maxOf(o.outWidth, o.outHeight) / (sample * 2) >= maxSide) sample *= 2
        return BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    private fun picture(context: Context, v: Visual.Picture, onOpen: (() -> Unit)?): View {
        val d = context.resources.displayMetrics.density
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((10 * d).toInt(), (10 * d).toInt(), (10 * d).toInt(), (10 * d).toInt())
            background = android.graphics.drawable.GradientDrawable().apply { setColor(VisualView.BG); cornerRadius = 14 * d }
        }
        val title = TextView(context).apply { text = v.title; setTextColor(VisualView.TEXT); textSize = 15f; setTypeface(typeface, android.graphics.Typeface.BOLD) }
        val image = ImageView(context).apply { adjustViewBounds = true; scaleType = ImageView.ScaleType.FIT_CENTER; visibility = View.GONE }
        val caption = TextView(context).apply { setTextColor(VisualView.DIM); textSize = 13.5f; text = v.caption.ifBlank { "Ищу картинку…" } }
        val link = TextView(context).apply { setTextColor(Color.rgb(140, 170, 255)); textSize = 13f; visibility = View.GONE }
        box.addView(title)
        box.addView(image, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = (6 * d).toInt() })
        box.addView(caption, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (6 * d).toInt() })
        box.addView(link)
        io.launch {
            val found = withContext(Dispatchers.IO) { find(v.query) }
            if (found == null) { caption.text = v.caption.ifBlank { "Картинку «${v.query}» не нашёл (нужен интернет)." }; return@launch }
            title.text = v.title.ifBlank { found.title }
            caption.text = v.caption.ifBlank { found.extract.take(400) }
            if (found.pageUrl.isNotBlank()) {
                link.visibility = View.VISIBLE; link.text = "Википедия: ${found.title} ›"
                link.setOnClickListener { try { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(found.pageUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {} }
            }
            if (found.imageUrl.isNotBlank()) {
                val bmp = withContext(Dispatchers.IO) { try { load(context, found.imageUrl, 1200) } catch (_: Exception) { null } }
                if (bmp != null) {
                    image.setImageBitmap(bmp); image.visibility = View.VISIBLE
                    image.setOnClickListener { showFull(context, bmp, found.title) }
                }
            }
        }
        onOpen?.let { o -> title.setOnClickListener { o() } }
        return box
    }

    private fun showFull(context: Context, bmp: Bitmap, title: String) {
        val iv = ImageView(context).apply { setImageBitmap(bmp); adjustViewBounds = true }
        androidx.appcompat.app.AlertDialog.Builder(context).setTitle(title).setView(iv).setPositiveButton("Закрыть", null).show()
    }
}
