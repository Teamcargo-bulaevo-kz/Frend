package com.example.assistant

import android.graphics.Typeface
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * «Место на телефоне»: сколько занимает Frend и что из этого можно очистить без потерь (кэш, обложки).
 * Внизу — автокопия выученного: включить, сколько копий хранить, список копий.
 */
class StorageActivity : KitActivity() {

    override val screenTitle = "Место на телефоне"

    private var report: Storage.Report? = null
    private var busy = false

    override fun build() {
        val r = report
        if (r == null) {
            content.addView(label("Считаю, что сколько занимает…", 15f).apply { setPadding(dp(4), dp(20), dp(4), dp(8)) })
            if (!busy) scan()
            return
        }
        val top = card()
        top.addView(label("Frend занимает ${Storage.size(r.frend)}", 17f, bold = true))
        top.addView(label("Свободно на телефоне: ${Storage.size(r.freeBytes)}" + (if (r.totalBytes > 0) " из ${Storage.size(r.totalBytes)}" else "") +
            (if (Storage.lowSpace(r)) ". Места мало." else "."), 13.5f, dim = !Storage.lowSpace(r)).apply { setPadding(0, dp(4), 0, dp(4)) })
        if (r.totalBytes > 0) top.addView(bar(r.totalBytes - r.freeBytes, r.totalBytes))
        val cache = r.items.firstOrNull { it.id == "cache" }?.bytes ?: 0L
        button(if (cache > 0) "🧹 Очистить кэш (${Storage.size(cache)})" else "🧹 Кэш уже пуст", top, outlined = cache <= 0) { if (cache > 0) clean(false) }

        section("Что занимает", "Очищается только то, что восстановится само. Выученное, книги, чаты и копии я не трогаю.")
        r.items.sortedByDescending { it.bytes }.forEach { item(it) }

        // Автокопия
        section("Автокопия выученного", "Раз в неделю, на зарядке, в папку «${AutoBackup.where(this)}».")
        val ab = card()
        val sw = com.google.android.material.switchmaterial.SwitchMaterial(this).apply {
            text = "Делать копию сама раз в неделю"; textSize = 15f; setTextColor(color(R.color.chat_text)); isChecked = AutoBackup.on(this@StorageActivity)
            setOnCheckedChangeListener { _, on -> AutoBackup.setOn(this@StorageActivity, on); toast(if (on) "Автокопия включена" else "Автокопия выключена") }
        }
        ab.addView(sw)
        val last = AutoBackup.last(this)
        ab.addView(label(if (last > 0) "Последняя автокопия: " + java.text.SimpleDateFormat("d MMMM, HH:mm", java.util.Locale("ru")).format(java.util.Date(last)) else "Автокопий ещё не было.", 12.5f, dim = true))
        button("Хранить: ${AutoBackup.keepTitle(AutoBackup.keep(this))} ›", ab) {
            val opts = AutoBackup.keepOptions
            AlertDialog.Builder(this).setTitle("Сколько автокопий хранить")
                .setSingleChoiceItems(opts.map { AutoBackup.keepTitle(it).replaceFirstChar { c -> c.uppercase() } + if (it == 0) " (ничего не удалять)" else "" }.toTypedArray(),
                    opts.indexOf(AutoBackup.keep(this))) { d, i -> AutoBackup.setKeep(this, opts[i]); d.dismiss(); rebuild() }
                .setNegativeButton("Отмена", null).show()
        }
        ab.addView(label("Убираются только автокопии сверх выбранного числа. Копии, сделанные вручную, не удаляются никогда.", 12f, dim = true).apply { setPadding(0, dp(4), 0, 0) })
        button("💾 Сделать копию сейчас", ab, outlined = false) {
            toast("Сохраняю…")
            ui.launch {
                val msg = withContext(Dispatchers.IO) { try { Backup.export(this@StorageActivity).let { (f, what) -> "Сохранено: ${f.name} ($what)" } } catch (e: Exception) { "Не получилось: ${e.message}" } }
                toast(msg); report = null; rebuild()
            }
        }
        val copies = AutoBackup.copies(this)
        if (copies.isNotEmpty()) {
            ab.addView(label("Копии (${copies.size}):", 13.5f, bold = true).apply { setPadding(0, dp(8), 0, dp(2)) })
            copies.take(8).forEach { f -> ab.addView(label("• ${f.name} — ${Storage.size(f.length())}", 12.5f, dim = true)) }
            if (copies.size > 8) ab.addView(label("• и ещё ${copies.size - 8}", 12.5f, dim = true))
        }
    }

    private fun bar(used: Long, total: Long): LinearLayout {
        val b = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(6), 0, dp(4)) }
        b.addView(android.view.View(this).apply { setBackgroundColor(color(R.color.chat_accent)) }, LinearLayout.LayoutParams(0, dp(6), used.toFloat().coerceAtLeast(1f)))
        b.addView(android.view.View(this).apply { setBackgroundColor(color(R.color.chat_stroke)) }, LinearLayout.LayoutParams(0, dp(6), (total - used).toFloat().coerceAtLeast(1f)))
        return b
    }

    private fun item(i: Storage.Item) {
        val box = card()
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(label(i.icon, 20f).apply { setPadding(0, 0, dp(10), 0) })
        head.addView(label(i.title, 15f), LinearLayout.LayoutParams(0, -2, 1f))
        head.addView(TextView(this).apply { text = Storage.size(i.bytes); textSize = 14f; setTypeface(typeface, Typeface.BOLD); setTextColor(color(R.color.chat_text)) })
        box.addView(head)
        box.addView(label(i.note, 12.5f, dim = true).apply { setPadding(0, dp(2), 0, 0) })
        if (i.id == "covers" && i.bytes > 0) button("Очистить обложки", box) {
            confirm("Удалить сохранённые обложки музыки (${Storage.size(i.bytes)})? Музыка не удаляется, обложки загрузятся заново.", "Очистить") { clean(true) }
        }
    }

    private fun scan() {
        busy = true
        ui.launch {
            report = withContext(Dispatchers.IO) { try { Storage.scan(this@StorageActivity) } catch (_: Exception) { Storage.Report(emptyList(), -1, -1) } }
            busy = false
            rebuild()
        }
    }

    private fun clean(covers: Boolean) {
        if (busy) return
        busy = true
        ui.launch {
            val freed = withContext(Dispatchers.IO) { if (covers) Storage.cleanCovers(this@StorageActivity) else Storage.clean(this@StorageActivity) }
            busy = false
            toast("Освобождено: ${Storage.size(freed)}")
            report = null
            rebuild()
        }
    }
}
