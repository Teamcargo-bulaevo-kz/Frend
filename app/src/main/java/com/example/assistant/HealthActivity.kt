package com.example.assistant

import android.content.Intent
import android.graphics.Typeface
import android.provider.Settings
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * «Проверка Frend»: что работает, что нет и кнопка «Исправить» у каждой проблемы.
 * Запускается сама после обновления (если что-то не так) и из меню; «Проверить снова» — новый прогон.
 */
class HealthActivity : KitActivity() {

    override val screenTitle = "Проверка Frend"

    private var items: List<HealthCheck.Item>? = null
    private var at = 0L
    private var busy = false
    private var built = false

    override fun build() {
        built = true
        if (items == null) HealthCheck.last(this)?.let { (l, t) -> items = l; at = t }
        val list = items
        val top = card()
        if (list == null) {
            top.addView(label("Проверяю доступы, голос, сеть и модель…", 15f))
            if (!busy) recheck()
            return
        }
        top.addView(label(HealthCheck.headline(list), 16f, bold = true))
        top.addView(label("Проверено " + SimpleDateFormat("d MMMM, HH:mm", Locale("ru")).format(Date(at)) + ", версия ${BuildConfig.VERSION_NAME}", 12.5f, dim = true)
            .apply { setPadding(0, dp(4), 0, 0) })
        button(if (busy) "Проверяю…" else "🔄 Проверить снова", top) { if (!busy) recheck() }

        val bad = HealthCheck.sorted(list).filter { !it.ok }
        if (bad.isNotEmpty()) {
            section("Что исправить", "Нажми «Исправить»: открою нужный экран или сделаю сам.")
            bad.forEach { item(it) }
        }
        val good = list.filter { it.ok }
        if (good.isNotEmpty()) {
            section("Работает")
            val box = card()
            good.forEach { box.addView(label("✅ ${it.title}: ${it.detail}", 13.5f).apply { setPadding(0, dp(2), 0, dp(2)) }) }
        }
    }

    private fun item(i: HealthCheck.Item) {
        val box = card()
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(label(i.icon, 22f).apply { setPadding(0, 0, dp(10), 0) })
        head.addView(label(i.title, 15.5f, bold = true), LinearLayout.LayoutParams(0, -2, 1f))
        head.addView(TextView(this).apply {
            text = if (i.level == HealthCheck.FAIL) "не работает" else "замечание"
            textSize = 12.5f; setTypeface(typeface, Typeface.BOLD)
            setTextColor(color(if (i.level == HealthCheck.FAIL) R.color.chat_accent else R.color.chat_text_dim))
        })
        box.addView(head)
        box.addView(label(i.detail, 13.5f).apply { setPadding(0, dp(4), 0, dp(2)) })
        val fix = i.fix ?: return
        button(fixLabel(fix), box, outlined = false) { fix(fix) }
    }

    private fun fixLabel(fix: String) = when {
        fix.startsWith("access:") -> "Исправить: выдать доступ"
        fix == "crash" -> "Скопировать отчёт о падении"
        fix == "service" -> "Запустить фоновую службу"
        fix == "storage" -> "Посмотреть, что занимает место"
        fix == "modes" -> "Открыть режимы"
        fix == "models" -> "Открыть модели"
        fix == "network" -> "Открыть настройки сети"
        fix == "tts" -> "Открыть настройки голоса"
        fix == "shizuku" -> "Как включить Shizuku"
        else -> "Исправить"
    }

    private fun fix(fix: String) {
        try {
            when {
                fix.startsWith("access:") -> startActivity(AccessActivity.intent(this, fix.removePrefix("access:")))
                fix == "shizuku" -> startActivity(AccessActivity.intent(this))
                fix == "service" -> {
                    getSharedPreferences("assistant_prefs", MODE_PRIVATE).edit().putBoolean("quick_access_enabled", true).apply()
                    AssistantService.start(this)
                    toast("Запускаю фоновую службу")
                    content.postDelayed({ recheck() }, 1500)
                }
                fix == "storage" -> startActivity(Intent(this, StorageActivity::class.java))
                fix == "modes" -> ModePicker.show(this) { }
                fix == "models" -> startActivity(android.content.Intent(this, ModelsActivity::class.java))
                fix == "network" -> startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS))
                fix == "tts" -> startActivity(Intent("com.android.settings.TTS_SETTINGS"))
                fix == "crash" -> {
                    toast("Готовлю отчёт…")
                    Thread { try { DevReport.share(this) } catch (_: Exception) {} }.start()
                    CrashLog.markSeen(this)
                }
            }
        } catch (_: Exception) {
            toast("Не открылось: найди это в настройках Android")
        }
    }

    private fun recheck() {
        busy = true
        if (built) rebuild()
        ui.launch {
            val list = withContext(Dispatchers.IO) { try { HealthCheck.run(this@HealthActivity, pingModel = true) } catch (_: Exception) { emptyList() } }
            HealthCheck.save(this@HealthActivity, list)
            items = list; at = System.currentTimeMillis(); busy = false
            rebuild()
        }
    }

    override fun onRestart() {
        super.onRestart()
        // Вернулись из настроек: проверить снова, без модели (быстро)
        if (busy) return
        busy = true
        ui.launch {
            val list = withContext(Dispatchers.IO) { try { HealthCheck.run(this@HealthActivity, pingModel = false) } catch (_: Exception) { null } }
            busy = false
            if (list != null) {
                // Результат модели оставляем от прошлой полной проверки
                val prevModel = items?.firstOrNull { it.id == "model" }
                items = list.map { if (it.id == "model" && prevModel != null && it.ok) prevModel else it }
                at = System.currentTimeMillis()
                HealthCheck.save(this@HealthActivity, items!!)
            }
            rebuild()
        }
    }
}
