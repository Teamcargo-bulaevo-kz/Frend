package com.example.assistant

import android.content.Intent
import android.view.Gravity
import android.widget.EditText
import android.widget.LinearLayout
import androidx.appcompat.app.AlertDialog
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Редактор сценария: видно весь алгоритм — каждый шаг, вложенные повторы и условия, фразы запуска,
 * заметку ассистента (что он понял и почему так) и историю версий (самопочинка, ночной разбор, твои правки).
 * Шаги можно менять, переставлять, вставлять и удалять; править «словами» (открой хром, нажми войти…) или JSON;
 * вернуть любую прошлую версию; сохранить и сразу проверить.
 */
class ScenarioEditorActivity : KitActivity() {

    override val screenTitle = "Редактор сценария"

    private class MStep(var action: String, var text: String, var alts: MutableList<String>, var sec: Double, var times: Int, var dir: String,
                        val steps: MutableList<MStep>, val otherwise: MutableList<MStep>) {
        fun toStep(): AgentScript.Step = AgentScript.Step(action, 0, text, dir, sec, times, steps.map { it.toStep() }, otherwise.map { it.toStep() }, alts.toList())
        companion object {
            fun from(s: AgentScript.Step): MStep = MStep(s.action, s.text, s.alts.toMutableList(), s.sec, s.times, s.dir,
                s.steps.map { from(it) }.toMutableList(), s.otherwise.map { from(it) }.toMutableList())
        }
    }

    private var loaded = false
    private var originalName = ""
    private var name = ""
    private var goal = ""
    private var triggers = ""
    private var note = ""
    private var expanded = false
    private var history = JSONArray()
    private val steps = ArrayList<MStep>()
    private var nameField: EditText? = null
    private var goalField: EditText? = null
    private var trigField: EditText? = null
    private val fmt = SimpleDateFormat("d MMM HH:mm", Locale("ru"))

    private fun load() {
        loaded = true
        val n = intent.getStringExtra("name")
        val sc = n?.let { x -> ScreenAgent.scripts(this).firstOrNull { it.name.equals(x, true) } }
        if (sc != null) {
            originalName = sc.name; name = sc.name; goal = sc.goal; triggers = sc.triggers.joinToString(", "); expanded = sc.expanded
            steps += sc.steps.map { MStep.from(it) }
            try { val o = JSONObject(sc.file.readText()); note = o.optString("note"); history = o.optJSONArray("history") ?: JSONArray() } catch (_: Exception) {}
        } else {
            goal = intent.getStringExtra("goal").orEmpty(); name = goal.take(40)
            val js = intent.getStringExtra("steps")
            if (js != null) steps += AgentScript.parseSteps(JSONArray(js), 0).map { MStep.from(it) }
            note = if (js != null) "Собрано из хода мыслей — проверь шаги и сохрани." else ""
        }
    }

    /** Перед перестройкой экрана — сохраняем набранное в полях. */
    private fun sync() {
        nameField?.let { name = it.text.toString().trim() }
        goalField?.let { goal = it.text.toString().trim() }
        trigField?.let { triggers = it.text.toString() }
    }

    private fun refresh() { sync(); rebuild() }

    override fun build() {
        if (!loaded) load()
        setScreenTitle(if (originalName.isBlank()) "Новый сценарий" else "Сценарий")
        nameField = field("Название", name).also { content.addView(label("Название", 12.5f, dim = true)); content.addView(it) }
        goalField = field("Задача: что делает сценарий", goal).also { content.addView(label("Задача", 12.5f, dim = true)); content.addView(it) }
        trigField = field("Фразы запуска через запятую ({x} — место для слов)", triggers, multiLine = true).also {
            content.addView(label("Как попросить (фразы запуска)", 12.5f, dim = true)); content.addView(it)
        }
        if (note.isNotBlank()) {
            val c = card(); c.addView(label("💭 Мысль ассистента", 12.5f, dim = true)); c.addView(label(note, 14f))
        }
        section("Алгоритм (${AgentScript.cost(steps.map { it.toStep() })} действий)", "Нажми на шаг — изменить, переставить, вставить, удалить. Повторы и условия — с отступом.")
        if (steps.isEmpty()) content.addView(label("Шагов пока нет — нажми «+ Шаг» или «Словами».", 13.5f, dim = true))
        renderList(steps, 0, "")
        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun small(t: String, parent: LinearLayout, a: () -> Unit) = parent.addView(com.google.android.material.button.MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = t; isAllCaps = false; textSize = 13f; setOnClickListener { a() }
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(4) })
        small("+ Шаг", row1) { editStep(null) { s -> steps += s; refresh() } }
        small("✍ Словами", row1) { editWords() }
        small("{ } JSON", row1) { editJson() }
        content.addView(row1)
        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        small("История (${history.length()})", row2) { showHistory() }
        small("▶ Проверить", row2) { if (save()) { startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP).putExtra(MainActivity.EXTRA_RUN, "запусти сценарий $name")); finish() } }
        content.addView(row2)
        button("💾 Сохранить", outlined = false) { if (save()) { toast("Сохранено"); finish() } }
        if (originalName.isNotBlank()) button("🗑 Удалить сценарий") { confirm("Удалить сценарий «$originalName»?") { ScreenAgent.deleteScript(this, originalName); finish() } }
    }

    private fun renderList(list: MutableList<MStep>, depth: Int, prefix: String) {
        list.forEachIndexed { i, s ->
            val number = "$prefix${i + 1}"
            val alts = if (s.alts.isNotEmpty()) "  (или: ${s.alts.joinToString(", ")})" else ""
            content.addView(label("$number. ${ScreenRecorder.describe(s.toStep())}$alts", 14.5f).apply {
                setPadding(dp(8 + depth * 22), dp(10), dp(8), dp(10))
                setBackgroundResource(android.R.drawable.list_selector_background)
                setOnClickListener { stepMenu(list, i) }
            })
            if (s.action == "repeat" || s.action == "if_text") {
                if (s.action == "if_text") content.addView(label("${" ".repeat(depth * 4)}   то:", 12.5f, dim = true).apply { setPadding(dp(8 + (depth + 1) * 22), 0, 0, 0) })
                renderList(s.steps, depth + 1, "$number.")
                if (s.action == "if_text") {
                    content.addView(label("   иначе:", 12.5f, dim = true).apply { setPadding(dp(8 + (depth + 1) * 22), 0, 0, 0) })
                    renderList(s.otherwise, depth + 1, "$number.и")
                }
            }
        }
    }

    private fun stepMenu(list: MutableList<MStep>, i: Int) {
        val s = list[i]
        val items = mutableListOf("Изменить", "Вверх", "Вниз", "Вставить шаг после", "Удалить")
        if (s.action == "repeat" || s.action == "if_text") items += "Добавить шаг внутрь"
        if (s.action == "if_text") items += "Добавить шаг в «иначе»"
        AlertDialog.Builder(this).setTitle(ScreenRecorder.describe(s.toStep())).setItems(items.toTypedArray()) { _, k ->
            when (items[k]) {
                "Изменить" -> editStep(s) { refresh() }
                "Вверх" -> if (i > 0) { list.add(i - 1, list.removeAt(i)); refresh() }
                "Вниз" -> if (i < list.size - 1) { list.add(i + 1, list.removeAt(i)); refresh() }
                "Вставить шаг после" -> editStep(null) { n -> list.add(i + 1, n); refresh() }
                "Удалить" -> { list.removeAt(i); refresh() }
                "Добавить шаг внутрь" -> editStep(null) { n -> s.steps += n; refresh() }
                "Добавить шаг в «иначе»" -> editStep(null) { n -> s.otherwise += n; refresh() }
            }
        }.show()
    }

    /** Диалог шага: действие, надпись/текст, другие надписи, секунды, сколько раз, направление. */
    private fun editStep(existing: MStep?, onDone: (MStep) -> Unit) {
        val s = existing ?: MStep("tap", "", mutableListOf(), 0.0, 1, "", mutableListOf(), mutableListOf())
        var action = s.action
        val keys = AgentScript.actionTitles.keys.toList()
        val actionBtn = com.google.android.material.button.MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "Действие: " + (AgentScript.actionTitles[action] ?: action); isAllCaps = false
            setOnClickListener {
                AlertDialog.Builder(this@ScenarioEditorActivity).setSingleChoiceItems(AgentScript.actionTitles.values.toTypedArray(), keys.indexOf(action)) { d, k ->
                    action = keys[k]; text = "Действие: " + AgentScript.actionTitles[action]; d.dismiss()
                }.show()
            }
        }
        val text = field("Надпись / текст / приложение / адрес", s.text)
        val alts = field("Другие надписи этой кнопки через запятую", s.alts.joinToString(", "))
        val sec = field("Секунды (подождать, дождаться, досмотреть)", if (s.sec > 0) VisualView.fmt(s.sec).replace(',', '.') else "")
        val times = field("Сколько раз (для «повторить»)", if (s.times > 1) s.times.toString() else "")
        val dir = field("Направление: вверх / вниз / влево / вправо", when (s.dir) { "up" -> "вверх"; "down" -> "вниз"; "left" -> "влево"; "right" -> "вправо"; else -> "" })
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0); gravity = Gravity.START }
        listOf(actionBtn, text, alts, sec, times, dir).forEach { box.addView(it, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) }) }
        AlertDialog.Builder(this).setTitle(if (existing == null) "Новый шаг" else "Шаг").setView(android.widget.ScrollView(this).apply { addView(box) })
            .setPositiveButton("Готово") { _, _ ->
                s.action = action
                s.text = text.text.toString().trim()
                s.alts = PromptStore.splitTriggers(alts.text.toString()).toMutableList()
                s.sec = sec.text.toString().replace(',', '.').toDoubleOrNull()?.coerceIn(0.0, 180.0) ?: 0.0
                s.times = times.text.toString().toIntOrNull()?.coerceIn(1, 300) ?: 1
                s.dir = when (TextMatch.normalize(dir.text.toString())) { "вверх", "up" -> "up"; "вниз", "down" -> "down"; "влево", "left" -> "left"; "вправо", "right" -> "right"; else -> "" }
                if (action in setOf("scroll") && s.dir.isBlank()) s.dir = "down"
                if (action in setOf("swipe") && s.dir.isBlank()) s.dir = "up"
                onDone(s)
            }.setNegativeButton("Отмена", null).show()
    }

    private fun editWords() {
        sync()
        val f = field("По шагу в строке: открой хром / открой сайт mail.ru / нажми Войти / подожди 3", AgentScript.toWords(steps.map { it.toStep() }).joinToString("\n"), multiLine = true)
        formDialog("Алгоритм словами", listOf(f), "Применить") { (t) ->
            val parsed = AgentScript.fromDescription(t.replace("\n", ", "))
            if (parsed.isEmpty()) toast("Не понял ни одного шага") else { steps.clear(); steps += parsed.map { MStep.from(it) }; refresh() }
        }
    }

    private fun editJson() {
        sync()
        val f = field("JSON шагов", AgentScript.toJson(steps.map { it.toStep() }).toString(2), multiLine = true).apply { textSize = 12f; maxLines = 30 }
        formDialog("Шаги (JSON)", listOf(f), "Применить") { (t) ->
            val parsed = try { AgentScript.parseSteps(JSONArray(t), 0) } catch (e: Exception) { toast("Ошибка JSON: ${e.message?.take(80)}"); return@formDialog }
            steps.clear(); steps += parsed.map { MStep.from(it) }; refresh()
        }
    }

    private fun showHistory() {
        sync()
        if (history.length() == 0) { toast("Прошлых версий нет"); return }
        val versions = (history.length() - 1 downTo 0).map { history.getJSONObject(it) }
        val titles = versions.map { v -> "${fmt.format(Date(v.optLong("at")))} — ${v.optString("reason")}\n" +
            AgentScript.parseSteps(v.optJSONArray("steps"), 0).take(4).joinToString(" → ") { ScreenRecorder.describe(it) } }
        AlertDialog.Builder(this).setTitle("Вернуть версию").setItems(titles.toTypedArray()) { _, i ->
            val st = AgentScript.parseSteps(versions[i].optJSONArray("steps"), 0)
            steps.clear(); steps += st.map { MStep.from(it) }; note = "Возвращена версия от ${fmt.format(Date(versions[i].optLong("at")))}. Сохрани, чтобы применить."
            refresh()
        }.setNegativeButton("Закрыть", null).show()
    }

    private fun save(): Boolean {
        sync()
        val clean = AgentScript.parseSteps(AgentScript.toJson(steps.map { it.toStep() }), 0)
        if (name.isBlank()) { toast("Нужно название"); return false }
        if (clean.isEmpty()) { toast("Нет ни одного правильного шага"); return false }
        if (clean.size < steps.size) toast("Пропущено неполных шагов: ${steps.size - clean.size}")
        if (originalName.isNotBlank() && !originalName.equals(name, true)) ScreenAgent.deleteScript(this, originalName)
        ScreenAgent.saveScript(this, name, goal.ifBlank { name }, clean, PromptStore.splitTriggers(triggers) + name, expanded = expanded, auto = false,
            reason = ScreenAgent.EDITOR_REASON, note = note.ifBlank { null })
        originalName = name
        return true
    }
}
