package com.example.assistant

import android.content.Intent
import android.widget.LinearLayout
import androidx.appcompat.app.AlertDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.switchmaterial.SwitchMaterial
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Промпт и навыки: как ассистент думает и что умеет делать по одной фразе.
 *  • «Промпт» — свои указания (уходят в каждый разговор), встроенные инструкции с переключателями
 *    (наглядные ответы, доска и чертёж, план, голос) и свои режимы-инструкции со словами-триггерами.
 *  • «Навыки» — команды из нескольких шагов по одной фразе («доброе утро» → погода, заряд, моя волна):
 *    включить, выключить, изменить, создать, удалить, проверить.
 *  • «Выученное» — фразы, которые ассистент выучил и выполняет без модели; лишнее можно забыть.
 */
class PromptSkillsActivity : KitActivity() {

    override val screenTitle = "Промпт и навыки"

    private var tab = -1
    private var resumedOnce = false

    /** Вернулись из редактора-схемы — показываем свежие сценарии и навыки. */
    override fun onResume() { super.onResume(); if (resumedOnce && (tab == 1 || tab == 2)) rebuild(); resumedOnce = true }

    override fun build() {
        if (tab < 0) tab = intent.getIntExtra("tab", 0).coerceIn(0, 3)
        headerActions.removeAllViews()
        headerButton("+", "Добавить") {
            when (tab) { 1 -> startActivity(FlowEditorActivity.skill(this, null)); 0 -> editInstruction(null); 2 -> startActivity(FlowEditorActivity.scenario(this, null)); else -> toast("Выученное пополняется само") }
        }
        val tabs = MaterialButtonToggleGroup(this).apply { isSingleSelection = true; isSelectionRequired = true }
        listOf("Промпт", "Навыки", "Сценарии", "Выученное").forEachIndexed { i, t ->
            tabs.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply { id = 2000 + i; text = t; isAllCaps = false },
                LinearLayout.LayoutParams(0, -2, 1f))
        }
        tabs.check(2000 + tab)
        tabs.addOnButtonCheckedListener { _, id, checked -> if (checked && id - 2000 != tab) { tab = id - 2000; rebuild() } }
        content.addView(tabs, LinearLayout.LayoutParams(-1, -2))
        when (tab) { 0 -> prompt(); 1 -> skills(); 2 -> screenScripts(); else -> learned() }
    }

    // ---------------------------------------------------------------- промпт

    private fun prompt() {
        section("Мои указания", "Уходят в каждый разговор с моделью. Например: «обращайся на ты», «я учусь в 9 классе», «отвечай подробнее».")
        val box = card()
        val field = field("Пиши как другу, коротко…", PromptStore.custom(this), multiLine = true)
        box.addView(field)
        button("Сохранить указания", box, outlined = false) { PromptStore.setCustom(this, field.text.toString()); toast("Сохранено") }

        section("Уточнения", "Как часто переспрашивать, если не уверен. Голосом: «уточняй чаще», «переспрашивай, если не уверен», «не переспрашивай».")
        val levels = listOf("often" to "Чаще", "normal" to "Если не уверен", "never" to "Не спрашивать")
        val group = MaterialButtonToggleGroup(this).apply { isSingleSelection = true; isSelectionRequired = true }
        levels.forEachIndexed { i, (_, title) ->
            group.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply { id = 3000 + i; text = title; isAllCaps = false; textSize = 13f },
                LinearLayout.LayoutParams(0, -2, 1f))
        }
        group.check(3000 + levels.indexOfFirst { it.first == PromptStore.clarifyLevel(this) }.coerceAtLeast(0))
        group.addOnButtonCheckedListener { _, id, checked -> if (checked) PromptStore.setClarifyLevel(this, levels[id - 3000].first) }
        content.addView(group, LinearLayout.LayoutParams(-1, -2))

        section("Встроенные инструкции", "Подключаются к запросу, когда нужны. Выключи — и модель перестанет так делать. Нажми на название, чтобы прочитать текст.")
        PromptStore.builtIns.forEach { b ->
            val c = card()
            c.addView(SwitchMaterial(this).apply {
                text = b.title; textSize = 15f; setTextColor(color(R.color.chat_text)); isChecked = PromptStore.builtInEnabled(this@PromptSkillsActivity, b.id)
                setOnCheckedChangeListener { _, v -> PromptStore.setBuiltIn(this@PromptSkillsActivity, b.id, v) }
            })
            c.addView(label(b.summary + " · показать текст", 12.5f, dim = true).apply {
                setOnClickListener { showText(b.title, b.text) }
            })
        }

        section("Мои режимы", "Своя инструкция включается словами-триггерами. «Репетитор»: триггеры «объясни, реши», текст «объясняй по шагам на доске, задавай наводящие вопросы». Без триггеров — всегда.")
        val list = PromptStore.instructions(this)
        if (list.isEmpty()) content.addView(label("Режимов пока нет — нажми «+».", 13.5f, dim = true).apply { setPadding(dp(4), dp(4), 0, dp(4)) })
        list.forEach { item ->
            row(if (item.enabled) "✅" else "⏸", item.name, (if (item.triggers.isEmpty()) "всегда" else "когда: " + item.triggers.joinToString(", ")) + "\n" + item.text.take(140),
                onLong = { confirm("Удалить режим «${item.name}»?") { PromptStore.remove(this, item.name); rebuild() } }) { editInstruction(item) }
        }
        button("Шаблон: Репетитор") {
            PromptStore.upsert(this, PromptStore.Instruction("Репетитор", listOf("объясни", "реши", "задач", "урок", "домашк"),
                "Объясняй как учитель: по шагам, на доске (стиль chalk), с простыми примерами; в конце задай 1 проверочный вопрос."))
            rebuild()
        }
        button("Шаблон: Инженер") {
            PromptStore.upsert(this, PromptStore.Instruction("Инженер", listOf("чертеж", "чертёж", "деталь", "размер", "схем"),
                "Отвечай как инженер-конструктор: точные размеры с единицами, чертёж в стиле blueprint по ГОСТ, перечень допущений."))
            rebuild()
        }
    }

    private fun editInstruction(item: PromptStore.Instruction?) {
        val name = field("Название: Репетитор", item?.name.orEmpty())
        val triggers = field("Триггеры через запятую (пусто — всегда)", item?.triggers?.joinToString(", ").orEmpty())
        val text = field("Что делать в этом режиме", item?.text.orEmpty(), multiLine = true)
        val toggle = item?.let { (if (it.enabled) "Выключить" else "Включить") to { PromptStore.upsert(this, it.copy(enabled = !it.enabled)); rebuild() } }
        formDialog(item?.name ?: "Новый режим", listOf(name, triggers, text), extra = toggle) { (n, t, x) ->
            if (n.isBlank() || x.isBlank()) { toast("Нужны название и текст"); return@formDialog }
            PromptStore.upsert(this, PromptStore.Instruction(n, PromptStore.splitTriggers(t), x, item?.enabled ?: true), item?.name)
            rebuild()
        }
    }

    // ---------------------------------------------------------------- навыки

    private fun skills() {
        section("Навыки", "Одна фраза — несколько действий. Шаги — обычные команды, как сказал бы ты. Файлы навыков лежат в папке Assistant/Навыки.")
        ui.launch {
            val list = withContext(Dispatchers.IO) { OfflineBrain.skills(applicationContext) }
            if (list.isEmpty()) empty("Навыков нет — нажми «+» или скажи: «создай навык „утро“: погода, заряд и моя волна».")
            list.forEach { s ->
                val c = card()
                c.addView(SwitchMaterial(this@PromptSkillsActivity).apply {
                    text = s.name; textSize = 15.5f; setTextColor(color(R.color.chat_text)); isChecked = s.enabled
                    setOnCheckedChangeListener { _, v -> OfflineBrain.saveSkill(applicationContext, s.copy(enabled = v)) }
                })
                c.addView(label("Фразы: " + s.triggers.joinToString(", ").ifBlank { "—" }, 12.5f, dim = true))
                c.addView(label("Шаги: " + s.steps.joinToString(" → ").ifBlank { "—" } + if (s.answer.isNotBlank()) "\nОтвет: ${s.answer}" else "", 12.5f, dim = true))
                val actions = LinearLayout(this@PromptSkillsActivity).apply { orientation = LinearLayout.HORIZONTAL }
                fun small(t: String, a: () -> Unit) = actions.addView(MaterialButton(this@PromptSkillsActivity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                    text = t; isAllCaps = false; textSize = 13.5f; setOnClickListener { a() }
                }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(4) })
                small("🔀 Схема") { startActivity(FlowEditorActivity.skill(this@PromptSkillsActivity, s.name)) }
                small("Изменить") { editSkill(s) }
                small("Запустить") { run(s.triggers.firstOrNull() ?: s.name) }
                small("Удалить") { confirm("Удалить навык «${s.name}»?") { OfflineBrain.deleteSkill(applicationContext, s.name); rebuild() } }
                c.addView(actions)
            }
            button("🔀 Новый навык схемой") { startActivity(FlowEditorActivity.skill(this@PromptSkillsActivity, null)) }
            button("Создать навык по описанию (ИИ)") {
                startActivity(Intent(this@PromptSkillsActivity, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra(MainActivity.EXTRA_PREFILL, "Создай навык: ")); finish()
            }
        }
    }

    private fun editSkill(s: Skill?) {
        val name = field("Название: Доброе утро", s?.name.orEmpty())
        val triggers = field("Фразы через запятую: доброе утро, я проснулся", s?.triggers?.joinToString(", ").orEmpty())
        val steps = field("Шаги — по одному в строке:\nкакая погода\nсколько заряда\nвключи мою волну", s?.steps?.joinToString("\n").orEmpty(), multiLine = true)
        val answer = field("Что сказать в конце (необязательно)", s?.answer.orEmpty())
        formDialog(s?.name ?: "Новый навык", listOf(name, triggers, steps, answer)) { (n, t, st, a) ->
            if (n.isBlank() || st.isBlank()) { toast("Нужны название и хотя бы один шаг"); return@formDialog }
            if (s != null && s.name != n) OfflineBrain.deleteSkill(applicationContext, s.name)
            OfflineBrain.saveSkill(applicationContext, Skill(n, PromptStore.splitTriggers(t).ifEmpty { listOf(n.lowercase()) },
                st.lines().map { it.trim().trimStart('-', '•', ' ') }.filter { it.isNotEmpty() }, a, s?.enabled ?: true))
            rebuild()
        }
    }

    // ---------------------------------------------------------------- сценарии экрана

    private fun screenScripts() {
        section("Сценарии экрана", "Что ассистент делал на экране и сохранил: «листай ленту», «ответь Максиму». Запускаются без модели и без интернета. Попроси что-нибудь на экране, потом скажи «сохрани как сценарий …». Файлы — Assistant/Сценарии.")
        button("⏺ Записать показом: делаю сам — ты запоминаешь", outlined = false) {
            val name = field("Как назвать: проверить почту")
            formDialog("Запись сценария", listOf(name), "Начать") { (n) ->
                toast(ScreenRecorder.start(this, n).take(120))
                if (ScreenRecorder.recording) moveTaskToBack(true)
            }
        }
        button("🔀 Нарисовать схемой: блоки, стрелки, ветки") { startActivity(FlowEditorActivity.scenario(this, null)) }
        button("✍ Научить словами: открой хром, открой сайт…, нажми…") { teachScenario() }
        val list = ScreenAgent.scripts(this)
        if (list.isEmpty()) { empty("Сценариев пока нет."); return }
        list.forEach { sc ->
            val c = card()
            c.addView(label(sc.name + (if (sc.auto) "  · придумано" else "") + (if (sc.expanded) "  ✨" else ""), 15.5f, bold = true))
            c.addView(label("Фразы: ${(sc.triggers.ifEmpty { listOf(sc.name) }).joinToString(", ")}", 12.5f, dim = true))
            c.addView(label(sc.steps.take(8).joinToString(" → ") { ScreenRecorder.describe(it) }, 12.5f, dim = true))
            val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            fun small(t: String, a: () -> Unit) = actions.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = t; isAllCaps = false; textSize = 13.5f; setOnClickListener { a() }
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(4) })
            small("Запустить") { run("запусти сценарий ${sc.name}") }
            small("✨ Варианты") {
                toast("Придумываю варианты…")
                ui.launch {
                    val msg = ScenarioTrainer.expand(this@PromptSkillsActivity, sc)
                    androidx.appcompat.app.AlertDialog.Builder(this@PromptSkillsActivity).setMessage(msg).setPositiveButton("OK", null).show()
                    rebuild()
                }
            }
            small("🔀 Схема") { startActivity(FlowEditorActivity.scenario(this, sc.name)) }
            small("Удалить") { confirm("Удалить сценарий «${sc.name}»?") { ScreenAgent.deleteScript(this, sc.name); rebuild() } }
            c.addView(actions)
        }
    }

    /** «+» на вкладке сценариев: название, фразы запуска и шаги словами — по одному в строке. */
    private fun teachScenario() {
        val name = field("Название: проверить почту")
        val triggers = field("Фразы запуска через запятую (можно пусто)")
        val steps = field("Шаги по одному в строке:\nоткрой хром\nоткрой сайт mail.ru\nнажми Войти\nподожди 3\nпрочитай", multiLine = true)
        formDialog("Научить сценарию", listOf(name, triggers, steps)) { (n, t, st) ->
            if (n.isBlank() || st.isBlank()) { toast("Нужны название и шаги"); return@formDialog }
            val parsed = AgentScript.fromDescription(st.replace("\n", ", "))
            toast(ScreenAgent.saveScript(this, n, n, parsed, PromptStore.splitTriggers(t) + n).take(120))
            rebuild()
        }
    }

    // ---------------------------------------------------------------- выученное

    private fun learned() {
        section("Выученные фразы", "Ассистент запомнил, что делать по этим фразам, и выполняет их сразу, без модели. Неверное — забудь (долгое нажатие).")
        ui.launch {
            val dao = NoteDatabase.getInstance(applicationContext).commandPatternDao()
            val list = withContext(Dispatchers.IO) { dao.top(400) }
            if (list.isEmpty()) { empty("Пока ничего не выучено. Пользуйся командами — ассистент будет запоминать."); return@launch }
            content.addView(label("Всего: ${list.size}", 12.5f, dim = true).apply { setPadding(dp(2), dp(4), 0, dp(4)) })
            val box = LinearLayout(this@PromptSkillsActivity).apply { orientation = LinearLayout.VERTICAL }
            fun fill(q: String) {
                box.removeAllViews()
                val words = q.trim().lowercase().split(' ').filter { it.isNotBlank() }
                val shown = list.filter { p -> val hay = (p.phrase + " " + p.functionName).lowercase(); words.all { hay.contains(it) } }
                if (shown.isEmpty()) box.addView(label("Не нашёл «${q.trim()}».", 14f, dim = true).apply { setPadding(dp(8), dp(16), dp(8), 0) })
                shown.take(200).forEach { p ->
                    val what = when {
                        p.functionName == Learning.MACRO -> "несколько действий"
                        p.functionName.startsWith("__") -> p.functionName.trim('_')
                        else -> p.functionName
                    }
                    val title = p.phrase.removePrefix(Learning.TEMPLATE_PREFIX).replace("#", "N")
                    row("", title, "$what · ${p.useCount} ${FileSort.plural(p.useCount, "раз", "раза", "раз")}\n${p.argumentsJson.take(120)}",
                        box, onLong = { forget(p.phrase) }) { forget(p.phrase) }
                }
                if (shown.size > 200) box.addView(label("…и ещё ${shown.size - 200}. Уточни поиск.", 13f, dim = true))
            }
            if (list.size > 10) searchField("Найти фразу или действие") { fill(it) }
            content.addView(box)
            fill("")
            button("Забыть всё выученное") {
                confirm("Забыть все ${list.size} фраз? Команды снова будут понимать через модель.", "Забыть всё") {
                    ui.launch { withContext(Dispatchers.IO) { dao.deleteAll() }; rebuild() }
                }
            }
        }
    }

    private fun forget(phrase: String) = confirm("Забыть «${phrase.removePrefix(Learning.TEMPLATE_PREFIX)}»?", "Забыть") {
        ui.launch { withContext(Dispatchers.IO) { NoteDatabase.getInstance(applicationContext).commandPatternDao().delete(phrase) }; OfflineBrain.invalidate(); rebuild() }
    }

    // ---------------------------------------------------------------- общее

    private fun run(command: String) {
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP).putExtra(MainActivity.EXTRA_RUN, command))
        finish()
    }

    private fun showText(title: String, text: String) {
        AlertDialog.Builder(this).setTitle(title).setMessage(text).setPositiveButton("Закрыть", null).show()
    }
}
