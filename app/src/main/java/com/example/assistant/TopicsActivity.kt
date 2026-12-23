package com.example.assistant

import android.content.Context
import android.content.Intent
import androidx.appcompat.app.AlertDialog
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * «Темы»: что ассистент обдумал и собрал по твоим просьбам — «Работа», «Покупки», «Переезд»…
 * Пункты отмечаются нажатием, долгое нажатие — изменить или удалить. Тему удаляешь только ты, с подтверждением.
 */
class TopicsActivity : KitActivity() {

    companion object {
        const val EXTRA_ID = "topic_id"
        fun intent(c: Context, id: String? = null) = Intent(c, TopicsActivity::class.java).apply { id?.let { putExtra(EXTRA_ID, it) } }
    }

    override val screenTitle = "Темы и планы"
    private var openId: String? = null
    private var built = false
    private val dateFmt = SimpleDateFormat("d MMM, HH:mm", Locale("ru"))

    override fun build() {
        if (!built) { openId = intent.getStringExtra(EXTRA_ID); built = true }
        val t = openId?.let { Topics.byId(this, it) }
        if (t == null) { openId = null; list() } else detail(t)
    }

    private fun list() {
        setScreenTitle("Темы и планы")
        val all = Topics.all(this).sortedByDescending { it.updated }
        content.addView(label("Скажи сложную задачу, например «Пятница, составь список дел по работе на неделю» или «спланируй переезд»: " +
            "я сначала обдумаю, соберу по разделам, сохраню сюда и только потом сделаю, что нужно на телефоне.", 13.5f, dim = true)
            .apply { setPadding(dp(4), dp(4), dp(4), dp(8)) })
        button("🧠 Обдумать задачу", outlined = false) { chat(prefill = "Подумай и составь ") }
        if (all.isEmpty()) { empty("Тем пока нет."); return }
        section("Мои темы")
        all.forEach { t ->
            val left = t.total - t.doneCount
            row("🗂", t.name, "${t.total} ${Topics.plural(t.total, "пункт", "пункта", "пунктов")}" +
                (if (t.doneCount > 0) ", осталось $left" else "") + " · ${dateFmt.format(Date(t.updated))}",
                onClick = { openId = t.id; rebuild() })
        }
        button("+ Новая тема") {
            val f = field("Название: Работа, Дом, Переезд…")
            formDialog("Новая тема", listOf(f), positive = "Создать") { v ->
                val name = v.firstOrNull().orEmpty()
                if (name.isBlank()) return@formDialog
                val existing = Topics.find(Topics.all(this), name)
                val t = existing ?: Topics.create(name, System.currentTimeMillis()).also { Topics.put(this, it) }
                openId = t.id; rebuild()
            }
        }
    }

    private fun detail(t: Topics.Topic) {
        setScreenTitle(t.name)
        content.addView(label("${t.total} ${Topics.plural(t.total, "пункт", "пункта", "пунктов")}, сделано ${t.doneCount}. " +
            "Нажми на пункт — отметить, долгое нажатие — изменить.", 13f, dim = true).apply { setPadding(dp(4), dp(4), dp(4), dp(4)) })
        if (t.sections.isEmpty()) empty("Пунктов пока нет.")
        t.sections.forEachIndexed { si, s ->
            section(s.title)
            s.items.forEachIndexed { ii, item ->
                row(if (item.done) "☑" else "☐", item.text, null,
                    onLong = { itemMenu(t, si, ii) },
                    onClick = { Topics.put(this, Topics.setDone(t, si, ii, !item.done, System.currentTimeMillis())); rebuild() })
            }
        }
        button("+ Добавить пункт", outlined = false) { addItem(t) }
        button("🧠 Дополнить с ассистентом") { chat(prefill = "Подумай и дополни тему «${t.name}»: ") }
        button("📤 Поделиться") {
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, Topics.shareText(t)), t.name))
        }
        button("✏️ Переименовать") {
            val f = field("Название", t.name)
            formDialog("Переименовать тему", listOf(f)) { v ->
                val name = Deliberate.topicName(v.firstOrNull().orEmpty())
                if (name.isNotBlank()) { Topics.put(this, t.copy(name = name, updated = System.currentTimeMillis())); rebuild() }
            }
        }
        if (t.requests.isNotEmpty()) {
            section("Из каких просьб", null)
            t.requests.takeLast(5).reversed().forEach { content.addView(label("«${it.take(200)}»", 12.5f, dim = true).apply { setPadding(dp(4), dp(2), dp(4), dp(2)) }) }
        }
        button("🗑 Удалить тему") {
            confirm("Удалить тему «${t.name}» целиком (${t.total} ${Topics.plural(t.total, "пункт", "пункта", "пунктов")})? Это нельзя отменить.") {
                Topics.remove(this, t.id); openId = null; rebuild()
            }
        }
    }

    private fun itemMenu(t: Topics.Topic, si: Int, ii: Int) {
        val item = t.sections.getOrNull(si)?.items?.getOrNull(ii) ?: return
        AlertDialog.Builder(this).setTitle(item.text.take(80))
            .setItems(arrayOf("Изменить", "Удалить пункт")) { _, k ->
                if (k == 0) {
                    val f = field("Пункт", item.text, multiLine = true)
                    formDialog("Изменить пункт", listOf(f)) { v ->
                        val text = v.firstOrNull().orEmpty()
                        if (text.isNotBlank()) { Topics.put(this, Topics.editItem(t, si, ii, text, System.currentTimeMillis())); rebuild() }
                    }
                } else confirm("Удалить пункт «${item.text.take(80)}»?") {
                    Topics.put(this, Topics.removeItem(t, si, ii, System.currentTimeMillis())); rebuild()
                }
            }.show()
    }

    private fun addItem(t: Topics.Topic) {
        val f = field("Что добавить", multiLine = true)
        formDialog("Добавить в «${t.name}»", listOf(f), positive = "Добавить") { v ->
            val text = v.firstOrNull().orEmpty()
            if (text.isBlank()) return@formDialog
            val sections = t.sections.map { it.title }
            if (sections.size <= 1) {
                val (nt, ok) = Topics.addItem(t, text, System.currentTimeMillis())
                if (ok) Topics.put(this, nt) else toast("Такой пункт уже есть")
                rebuild()
            } else {
                AlertDialog.Builder(this).setTitle("В какой раздел?")
                    .setItems((sections + Topics.OTHER).distinct().toTypedArray()) { _, k ->
                        val title = (sections + Topics.OTHER).distinct()[k]
                        val (nt, added) = Topics.merge(t, listOf(Deliberate.Section(title, listOf(text.trim().replaceFirstChar { it.uppercase() }))), null, System.currentTimeMillis())
                        if (added > 0) Topics.put(this, nt) else toast("Такой пункт уже есть")
                        rebuild()
                    }.show()
            }
        }
    }

    private fun chat(prefill: String) {
        startActivity(Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_PREFILL, prefill).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        finish()
    }

    override fun onBack() {
        if (openId != null && intent.getStringExtra(EXTRA_ID) == null) { openId = null; rebuild() } else finish()
    }

    override fun onResume() {
        super.onResume()
        if (built) rebuild()
    }
}

