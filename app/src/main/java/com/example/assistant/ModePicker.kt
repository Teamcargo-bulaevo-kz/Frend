package com.example.assistant

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.card.MaterialCardView
import com.google.android.material.switchmaterial.SwitchMaterial

/**
 * Панель быстрого выбора снизу (как выбор модели и уровня усилий): режим питания, мозг, глубина ответа, вид чата.
 * Открывается кнопкой у поля ввода в чате, из меню, с домашнего экрана. Меняется сразу, без перезапуска.
 */
object ModePicker {

    private fun prefs(c: Context) = c.getSharedPreferences("assistant_prefs", Context.MODE_PRIVATE)
    fun depth(c: Context): String = prefs(c).getString("answer_depth", Modes.NORMAL)?.takeIf { it in Modes.depths } ?: Modes.NORMAL
    fun setDepth(c: Context, d: String) = prefs(c).edit().putString("answer_depth", d.takeIf { it in Modes.depths } ?: Modes.NORMAL).apply()

    /** Подпись кнопки: «⚡ Обычный · 🧠 Авто · 💭 Обычно ▾». */
    fun pill(c: Context): String = try {
        val p = Modes.pill(PowerMode.chosen(c), PowerMode.current(c), OfflineBrain.mode(c), depth(c))
        if (ModelBudget.blocked(c)) "⛔ $p" else p   // лимит модели кончился: видно сразу
    } catch (_: Exception) { "⚡ Режимы ▾" }

    fun show(c: Context, onChanged: () -> Unit = {}) {
        val d = c.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        fun col(id: Int) = ContextCompat.getColor(c, id)
        val dialog = BottomSheetDialog(c)
        val box = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(12), dp(16), dp(20)); setBackgroundColor(col(R.color.chat_bg)) }
        val status = TextView(c).apply { textSize = 12.5f; setTextColor(col(R.color.chat_text_dim)); setPadding(dp(4), dp(2), dp(4), dp(8)) }

        fun header(t: String) = box.addView(TextView(c).apply {
            text = t; textSize = 15f; setTypeface(typeface, Typeface.BOLD); setTextColor(col(R.color.chat_text)); setPadding(dp(4), dp(14), dp(4), dp(6))
        })

        // Группа вариантов: карточки, выбранная с галочкой и рамкой цвета акцента
        fun group(options: List<String>, selected: () -> String, title: (String) -> String, about: (String) -> String, pick: (String) -> Unit) {
            val cards = ArrayList<Pair<String, MaterialCardView>>()
            fun paint() = cards.forEach { (v, card) ->
                val on = v == selected()
                card.strokeWidth = dp(if (on) 2 else 1)
                card.setStrokeColor(col(if (on) R.color.chat_accent else R.color.chat_stroke))
                (card.getChildAt(0) as LinearLayout).getChildAt(1).let { (it as TextView).text = if (on) "✓" else "" }
            }
            for (v in options) {
                val row = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), dp(10), dp(12), dp(10)) }
                val texts = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
                texts.addView(TextView(c).apply { text = title(v); textSize = 15f; setTextColor(col(R.color.chat_text)) })
                texts.addView(TextView(c).apply { text = about(v); textSize = 12.5f; setTextColor(col(R.color.chat_text_dim)) })
                row.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
                row.addView(TextView(c).apply { textSize = 18f; setTextColor(col(R.color.chat_accent)); setPadding(dp(8), 0, 0, 0) })
                val card = MaterialCardView(c).apply {
                    radius = dp(14).toFloat(); cardElevation = 0f; setCardBackgroundColor(col(R.color.chat_surface))
                    isClickable = true; addView(row)
                }
                card.setOnClickListener { pick(v); paint(); status.text = statusText(c); onChanged() }
                box.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
                cards += v to card
            }
            paint()
        }

        box.addView(TextView(c).apply { text = "Режимы Frend"; textSize = 19f; setTypeface(typeface, Typeface.BOLD); setTextColor(col(R.color.chat_text)); setPadding(dp(4), 0, dp(4), dp(2)) })
        status.text = statusText(c)
        box.addView(status)

        header("⚡ Энергопотребление")
        group(PowerMode.levels, { PowerMode.chosen(c) }, { PowerMode.title(it) }, { PowerMode.describe(it) }) { PowerMode.set(c, it) }
        box.addView(SwitchMaterial(c).apply {
            text = "Экономить при заряде ниже 20%"; textSize = 14f; setTextColor(col(R.color.chat_text)); isChecked = PowerMode.autoEco(c)
            setOnCheckedChangeListener { _, on -> prefs(c).edit().putBoolean("power_auto_eco", on).apply(); PowerMode.apply(c); status.text = statusText(c); onChanged() }
        })

        header("🧠 Мозг")
        group(Modes.brains, { OfflineBrain.mode(c) }, { Modes.brainTitle(it) }, { Modes.brainDescribe(it) }) { OfflineBrain.setMode(c, it) }

        // Лимит модели: сколько осталось, когда восстановится, экономия
        box.addView(TextView(c).apply {
            text = "📶 " + try { ModelBudget.describe(c) } catch (_: Exception) { "Лимит модели: пока нет данных." }
            textSize = 12.5f; setTextColor(col(if (ModelBudget.tight(c)) R.color.chat_accent else R.color.chat_text_dim)); setPadding(dp(4), dp(2), dp(4), dp(4))
        })
        box.addView(TextView(c).apply {
            text = "🤖 Модели и ключи ›"; textSize = 13.5f; setTextColor(col(R.color.chat_accent)); setPadding(dp(4), dp(2), dp(4), dp(6))
            setOnClickListener { dialog.dismiss(); c.startActivity(Intent(c, ModelsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        })
        if (ModelBudget.blocked(c)) box.addView(TextView(c).apply {
            text = "Попробовать модель снова ›"; textSize = 13.5f; setTextColor(col(R.color.chat_accent)); setPadding(dp(4), dp(2), dp(4), dp(6))
            setOnClickListener { ModelBudget.unblock(c); text = "Хорошо: следующий вопрос пойдёт к модели." }
        })

        header("💭 Глубина ответа")
        group(Modes.depths, { depth(c) }, { Modes.depthTitle(it) }, { Modes.depthDescribe(it) }) { setDepth(c, it) }

        header("🎨 Вид чата")
        group(Modes.looks, { if (prefs(c).getBoolean("simple_ui", true)) Modes.SIMPLE else Modes.FULL }, { Modes.lookTitle(it) }, { Modes.lookDescribe(it) }) {
            prefs(c).edit().putBoolean("simple_ui", it == Modes.SIMPLE).apply()
        }

        box.addView(TextView(c).apply {
            text = "Все настройки ›"; textSize = 14f; setTextColor(col(R.color.chat_accent)); setPadding(dp(4), dp(14), dp(4), dp(4))
            setOnClickListener { dialog.dismiss(); c.startActivity(Intent(c, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        })
        dialog.setContentView(ScrollView(c).apply { addView(box) })
        dialog.show()
    }

    private fun statusText(c: Context): String = try {
        val (b, ch) = PowerMode.battery(c)
        val chosen = PowerMode.chosen(c); val eff = PowerMode.current(c)
        "Заряд $b%" + (if (ch) ", заряжается" else "") + (if (eff != chosen) ". Сейчас работаю как «${PowerMode.title(eff)}»" else "")
    } catch (_: Exception) { "" }
}
