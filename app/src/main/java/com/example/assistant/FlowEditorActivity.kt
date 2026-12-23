package com.example.assistant

import android.content.Intent
import android.view.Gravity
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import androidx.appcompat.app.AlertDialog
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Визуальный редактор: алгоритм — схемой из блоков со стрелками, а не кодом.
 * Сценарии (управление экраном), навыки («я дома» → команды) и ассоциации — в одном редакторе.
 *  • нажми блок — понятная форма (только нужные поля: надпись, текст, секунды, направление…);
 *  • «+» на стрелке — палитра действий по группам, шаг встаёт ровно туда;
 *  • удерживай блок и тащи — перенос на любой «+», в том числе внутрь повтора и в ветку «да»/«нет»;
 *  • удерживай и отпусти — меню: дублировать, удалить, обернуть в повтор или «если», убрать рамку;
 *  • ↶ — отмена, «🤖 Поправь» — сказать словами, что изменить, ИИ перестроит схему (отмена вернёт как было).
 * Режимы: EXTRA_KIND = scenario | skill | assoc, EXTRA_NAME — имя сценария/навыка или id ассоциации.
 */
class FlowEditorActivity : KitActivity() {

    companion object {
        const val EXTRA_KIND = "kind"
        const val EXTRA_NAME = "name"

        fun scenario(ctx: android.content.Context, name: String?) =
            Intent(ctx, FlowEditorActivity::class.java).putExtra(EXTRA_KIND, "scenario").putExtra(EXTRA_NAME, name)
        fun skill(ctx: android.content.Context, name: String?) =
            Intent(ctx, FlowEditorActivity::class.java).putExtra(EXTRA_KIND, "skill").putExtra(EXTRA_NAME, name)
        fun assoc(ctx: android.content.Context, id: String?) =
            Intent(ctx, FlowEditorActivity::class.java).putExtra(EXTRA_KIND, "assoc").putExtra(EXTRA_NAME, id)
    }

    override val screenTitle = "Схема"
    override val scrollable = false

    private val kind by lazy { intent.getStringExtra(EXTRA_KIND) ?: "scenario" }
    private val steps = mutableListOf<FlowStep>()
    private val undo = ArrayDeque<List<FlowStep>>()
    private var dirty = false

    // Свойства
    private var originalName = ""
    private var name = ""
    private var goal = ""
    private var phrases = ""
    private var note = ""
    private var expanded = false
    private var enabled = true
    private var assocId = ""
    private var history = JSONArray()

    private lateinit var canvas: FlowCanvasView
    private lateinit var hint: android.widget.TextView
    private val fmt = SimpleDateFormat("d MMM HH:mm", Locale("ru"))

    // ---------------------------------------------------------------- загрузка

    private var restored: android.os.Bundle? = null

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        restored = savedInstanceState
        super.onCreate(savedInstanceState)
    }

    /** Поворот экрана или выгрузка из памяти — несохранённая схема не теряется. */
    override fun onSaveInstanceState(out: android.os.Bundle) {
        super.onSaveInstanceState(out)
        out.putString("flow", FlowStep.toJson(steps).toString())
        out.putStringArray("props", arrayOf(originalName, name, goal, phrases, note, assocId))
        out.putBoolean("enabled", enabled); out.putBoolean("expanded", expanded); out.putBoolean("dirty", dirty)
    }

    private fun load() {
        restored?.let { b ->
            val p = b.getStringArray("props")
            if (p != null && p.size == 6) {
                originalName = p[0]; name = p[1]; goal = p[2]; phrases = p[3]; note = p[4]; assocId = p[5]
                enabled = b.getBoolean("enabled", true); expanded = b.getBoolean("expanded"); dirty = b.getBoolean("dirty")
                steps += FlowStep.fromJson(try { JSONArray(b.getString("flow") ?: "[]") } catch (_: Exception) { JSONArray() })
                if (kind == "scenario" && originalName.isNotBlank()) try {
                    ScreenAgent.scripts(this).firstOrNull { it.name.equals(originalName, true) }?.let { history = JSONObject(it.file.readText()).optJSONArray("history") ?: JSONArray() }
                } catch (_: Exception) {}
                return
            }
        }
        val n = intent.getStringExtra(EXTRA_NAME)
        when (kind) {
            "skill" -> {
                val s = n?.let { x -> OfflineBrain.skills(this).firstOrNull { it.name.equals(x, true) } }
                if (s != null) { originalName = s.name; name = s.name; phrases = s.triggers.joinToString(", "); enabled = s.enabled; steps += FlowAdapters.fromSkill(s) }
            }
            "assoc" -> {
                val a = n?.let { Associations.byId(this, it) }
                if (a != null) { assocId = a.id; phrases = a.phrases.joinToString(", "); note = a.note; steps += FlowAdapters.fromAssoc(a) }
                else assocId = "a${System.currentTimeMillis()}"
            }
            else -> {
                val sc = n?.let { x -> ScreenAgent.scripts(this).firstOrNull { it.name.equals(x, true) } }
                if (sc != null) {
                    originalName = sc.name; name = sc.name; goal = sc.goal; phrases = sc.triggers.joinToString(", "); expanded = sc.expanded
                    steps += sc.steps.map { FlowStep.from(it) }
                    try { val o = JSONObject(sc.file.readText()); note = o.optString("note"); history = o.optJSONArray("history") ?: JSONArray() } catch (_: Exception) {}
                } else {
                    goal = intent.getStringExtra("goal").orEmpty(); name = goal.take(40)
                    intent.getStringExtra("steps")?.let { js ->
                        steps += AgentScript.parseSteps(JSONArray(js), 0).map { FlowStep.from(it) }
                        note = "Собрано из хода мыслей — проверь шаги и сохрани."; dirty = true
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------- экран

    override fun build() {
        load()
        setScreenTitle(when (kind) { "skill" -> "Навык: схема"; "assoc" -> "Ассоциация: схема"; else -> "Сценарий: схема" })
        headerButton("↶", "Отменить") { doUndo() }
        headerButton("💾", "Сохранить") { if (save()) { toast("Сохранено"); finish() } }
        headerButton("⋯", "Ещё") { moreMenu() }

        hint = label("", 12.5f, dim = true).apply { setPadding(dp(14), 0, dp(14), dp(4)) }
        content.addView(hint)
        canvas = FlowCanvasView(this)
        content.addView(canvas, LinearLayout.LayoutParams(-1, 0, 1f))
        canvas.onBoxTap = { b -> if (b.step == null) { if (b.index == -1) properties() else toast("Конец. Нажми «+» на стрелке, чтобы добавить шаг.") } else editStep(b.step) }
        canvas.onBoxMenu = { b -> boxMenu(b) }
        canvas.onPlusTap = { p -> palette(p.list, p.index, p.depth) }
        canvas.onMove = { b, p ->
            snapshot()
            if (FlowOps.move(steps, b.list!!, b.index, p.list, p.index)) { changed(b.step) } else { undo.removeLastOrNull(); toast("Сюда нельзя (слишком глубоко или внутрь самого себя)") }
        }

        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(8), dp(6), dp(8), dp(10)); gravity = Gravity.CENTER_VERTICAL }
        fun small(t: String, a: () -> Unit) = bar.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = t; isAllCaps = false; textSize = 13f; setPadding(dp(4), 0, dp(4), 0); setOnClickListener { a() }
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(4) })
        small("＋ Шаг") { if (canAdd(steps, steps.size)) palette(steps, steps.size, 0) else toast("У ассоциации одно действие — нажми на него, чтобы изменить") }
        if (kind == "scenario") small("🤖 Поправь") { aiFix() }
        small("▶ Проверить") { check() }
        small("⤢") { canvas.fit() }
        content.addView(bar)
        render(keepView = false)
    }

    private fun canAdd(list: MutableList<FlowStep>, i: Int) = kind != "assoc" || steps.isEmpty()

    private fun render(keepView: Boolean = true) {
        val startTitle = when (kind) { "assoc" -> "Когда говорю"; else -> name.ifBlank { if (kind == "skill") "Новый навык" else "Новый сценарий" } }
        val ph = PromptStore.splitTriggers(phrases)
        val startDetail = (if (ph.isEmpty()) "нажми — задать фразы" else ph.take(3).joinToString(", ") { "«$it»" } + if (ph.size > 3) " и ещё ${ph.size - 3}" else "") +
            if (kind == "skill" && !enabled) " · выключен" else ""
        canvas.show(FlowLayout.layout(steps, startTitle, startDetail, if (kind == "assoc") "Сделано" else "Готово", ::canAdd), keepView)
        val problems = FlowOps.problems(steps)
        hint.text = when {
            problems.isNotEmpty() -> "⚠ " + problems.first() + if (problems.size > 1) " (и ещё ${problems.size - 1})" else ""
            steps.isEmpty() -> "Нажми «+» под «Старт», чтобы добавить первый шаг. Нажми «Старт» — название и фразы."
            else -> "Нажми блок — изменить · держи и тащи — переставить · держи и отпусти — меню · «+» — вставить" + if (dirty) " · есть несохранённое" else ""
        }
    }

    private fun snapshot() {
        undo.addLast(FlowStep.copyList(steps))
        while (undo.size > 40) undo.removeFirst()
    }

    private fun changed(flash: FlowStep? = null) { dirty = true; render(); canvas.flash(flash) }

    private fun doUndo() {
        val prev = undo.removeLastOrNull() ?: run { toast("Отменять нечего"); return }
        steps.clear(); steps += prev; dirty = true; render()
    }

    override fun onBack() {
        if (!dirty) { finish(); return }
        AlertDialog.Builder(this).setMessage("Сохранить изменения?")
            .setPositiveButton("Сохранить") { _, _ -> if (save()) finish() }
            .setNegativeButton("Не сохранять") { _, _ -> finish() }
            .setNeutralButton("Отмена", null).show()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() { onBack() }

    // ---------------------------------------------------------------- свойства «Старт»

    private fun properties() {
        val fields = ArrayList<EditText>()
        val nameF = field("Название", name)
        val goalF = field("Задача: что делает", goal)
        val phrF = field("Фразы через запятую ({x} — место для слов)", phrases, multiLine = true)
        val noteF = field("Заметка", note, multiLine = true)
        when (kind) {
            "skill" -> { fields += nameF; fields += phrF }
            "assoc" -> { fields += phrF; fields += noteF }
            else -> { fields += nameF; fields += goalF; fields += phrF; fields += noteF }
        }
        val extra = if (kind == "skill") (if (enabled) "Выключить навык" else "Включить навык") to { enabled = !enabled; dirty = true; render() } else null
        formDialog("Старт: название и фразы", fields, "Готово", extra) { v ->
            when (kind) {
                "skill" -> { name = v[0]; phrases = v[1] }
                "assoc" -> { phrases = v[0]; note = v[1] }
                else -> { name = v[0]; goal = v[1]; phrases = v[2]; note = v[3] }
            }
            dirty = true; render()
        }
    }

    // ---------------------------------------------------------------- палитра

    private class Pal(val group: String, val action: String, val title: String)

    private fun paletteItems(depth: Int): List<Pal> = when (kind) {
        "skill" -> listOf(Pal("Навык", "say", "💬 Сказать (ответ)"), Pal("Навык", "command", "⚡ Команда, как ты её говоришь"), Pal("Навык", "scenario", "📜 Запустить сценарий"))
        "assoc" -> listOf(Pal("Что значит", "command", "⚡ Команда"), Pal("Что значит", "scenario", "📜 Сценарий"), Pal("Что значит", "answer", "💬 Ответ текстом"), Pal("Что значит", "app", "🧩 Команда моего приложения"))
        else -> listOfNotNull(
            Pal("Открыть", "open_app", "📱 Открыть приложение"), Pal("Открыть", "open_url", "🌐 Открыть сайт или ссылку"),
            Pal("Нажать и ввести", "tap", "👆 Нажать надпись"), Pal("Нажать и ввести", "long_press", "✋ Долго нажать"), Pal("Нажать и ввести", "type", "⌨ Ввести текст"),
            Pal("Нажать и ввести", "enter", "↵ Нажать «Ввод»"), Pal("Нажать и ввести", "send", "📤 Нажать «Отправить»"),
            Pal("Двигаться", "scroll", "↕ Листать"), Pal("Двигаться", "swipe", "👉 Свайп"), Pal("Двигаться", "back", "◀ Назад"), Pal("Двигаться", "home", "🏠 Домой"),
            Pal("Ждать", "wait", "⏱ Подождать N секунд"), Pal("Ждать", "wait_for", "👀 Дождаться надписи"), Pal("Ждать", "wait_video", "🎬 Досмотреть ролик"),
            if (depth < FlowOps.MAX_DEPTH) Pal("Логика", "if_text", "❓ Если на экране есть надпись → да / нет") else null,
            if (depth < FlowOps.MAX_DEPTH) Pal("Логика", "repeat", "🔁 Повторить несколько раз") else null,
            Pal("Логика", "task", "🤖 Сделать словами (ИИ доделает)"),
            Pal("Говорить", "say", "💬 Сказать"), Pal("Говорить", "read", "📖 Прочитать экран"), Pal("Говорить", "ask", "🙋 Спросить меня"), Pal("Говорить", "done", "✅ Готово (закончить)")
        )
    }

    private fun palette(list: MutableList<FlowStep>, index: Int, depth: Int) {
        if (!canAdd(list, index)) return
        val items = paletteItems(depth)
        var lastGroup = ""
        val titles = items.map { p -> (if (p.group != lastGroup) { lastGroup = p.group; "${p.group.uppercase()}\n" } else "") + p.title }
        AlertDialog.Builder(this).setTitle("Что сделать здесь?").setItems(titles.toTypedArray()) { _, k ->
            val s = FlowStep(items[k].action)
            if (s.action == "scroll") s.dir = "down"; if (s.action == "swipe") s.dir = "up"; if (s.action == "wait") s.sec = 2.0
            if (needsForm(s.action)) stepForm(s, isNew = true) { insert(list, index, it) } else insert(list, index, s)
        }.setNegativeButton("Отмена", null).show()
    }

    private fun insert(list: MutableList<FlowStep>, index: Int, s: FlowStep) {
        snapshot(); list.add(index.coerceIn(0, list.size), s); changed(s)
    }

    private fun needsForm(a: String) = a !in setOf("enter", "send", "back", "home", "recents", "read")

    // ---------------------------------------------------------------- форма шага

    private fun editStep(s: FlowStep) {
        if (!needsForm(s.action)) { toast("«${FlowLayout.shortTitle(s.action)}» — без настроек. Держи блок для меню."); return }
        stepForm(s, isNew = false) { changed(it) }
    }

    /** Форма шага: только нужные поля. Изменения применяются по «Готово» (с отменой через ↶). */
    private fun stepForm(s: FlowStep, isNew: Boolean, onDone: (FlowStep) -> Unit) {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0) }
        fun add(v: android.view.View) = box.addView(v, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        fun caption(t: String) = add(label(t, 12.5f, dim = true))
        fun num(v: Double) = if (v <= 0) "" else if (v == Math.floor(v)) v.toLong().toString() else v.toString()

        var text: EditText? = null; var alts: EditText? = null; var sec: EditText? = null; var times: EditText? = null
        var dirGroup: RadioGroup? = null
        val textHint = when (s.action) {
            "open_app" -> "Приложение (например, YouTube Music)"; "open_url" -> "Адрес (ya.ru или https://…)"
            "tap", "long_press" -> "Надпись на кнопке (как на экране)"; "type" -> "Текст, который ввести ({x} — слова из фразы)"
            "wait_for" -> "Какую надпись ждать"; "if_text" -> "Если на экране есть надпись…"; "task" -> "Что сделать — словами, ИИ доделает"
            "say", "answer" -> "Что сказать"; "ask" -> "Что спросить"; "done" -> "Фраза в конце (можно пусто)"
            "command" -> "Команда, как ты её говоришь: «включи вайфай»"; "scenario" -> "Название сценария"; "app" -> "Пакет|команда (из «Приложения и интеграции»)"
            else -> null
        }
        if (textHint != null) {
            caption(FlowLayout.shortTitle(s.action))
            val t = field(textHint, s.text, multiLine = s.action in setOf("task", "say", "answer", "type"))
            add(t); text = t
            when (s.action) {
                "open_app" -> button("Выбрать из установленных", box) { pickApp { t.setText(it) } }
                "scenario" -> button("Выбрать из сценариев", box) { pickScenario { t.setText(it) } }
            }
        }
        if (s.action == "tap" || s.action == "long_press") {
            caption("Если такой надписи нет — попробовать эти (через запятую)")
            alts = field("Например: My Jam, Мой микс", s.alts.joinToString(", ")).also { add(it) }
        }
        when (s.action) {
            "wait" -> { caption("Сколько секунд"); sec = field("2", num(s.sec)).also { it.inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL; add(it) } }
            "wait_for" -> { caption("Ждать не дольше, секунд"); sec = field("10", num(s.sec)).also { it.inputType = android.text.InputType.TYPE_CLASS_NUMBER; add(it) } }
            "wait_video" -> { caption("Не дольше, секунд (пусто — до конца ролика)"); sec = field("", num(s.sec)).also { it.inputType = android.text.InputType.TYPE_CLASS_NUMBER; add(it) } }
            "repeat" -> { caption("Сколько раз"); times = field("3", if (s.times > 1) s.times.toString() else "").also { it.inputType = android.text.InputType.TYPE_CLASS_NUMBER; add(it) } }
            "scroll", "swipe" -> {
                caption("Куда")
                val g = RadioGroup(this); g.orientation = RadioGroup.HORIZONTAL
                listOf("up" to "вверх", "down" to "вниз", "left" to "влево", "right" to "вправо").forEachIndexed { i, (k, t) ->
                    val rb = RadioButton(this); rb.id = 100 + i; rb.text = t; rb.tag = k; rb.setTextColor(color(R.color.chat_text))
                    g.addView(rb); if (s.dir == k) g.check(rb.id)
                }
                add(g); dirGroup = g
            }
        }
        AlertDialog.Builder(this).setTitle((if (isNew) "Новый шаг: " else "") + FlowLayout.icon(s.action) + " " + FlowLayout.shortTitle(s.action))
            .setView(android.widget.ScrollView(this).apply { addView(box) })
            .setPositiveButton("Готово") { _, _ ->
                if (!isNew) snapshot()
                text?.let { s.text = it.text.toString().trim() }
                alts?.let { s.alts = PromptStore.splitTriggers(it.text.toString()).toMutableList() }
                sec?.let { s.sec = it.text.toString().replace(',', '.').toDoubleOrNull()?.coerceIn(0.0, 120.0) ?: if (s.action == "wait") 2.0 else 0.0 }
                times?.let { s.times = it.text.toString().toIntOrNull()?.coerceIn(1, 300) ?: 3 }
                dirGroup?.let { g -> g.findViewById<RadioButton>(g.checkedRadioButtonId)?.let { s.dir = it.tag as String } }
                if (s.action == "repeat" && s.steps.isEmpty()) toast("Теперь добавь шаги внутрь рамки — «+» внутри неё")
                onDone(s)
            }.setNegativeButton("Отмена", null).show()
    }

    private fun pickApp(onPick: (String) -> Unit) {
        ui.launch {
            val labels = withContext(Dispatchers.IO) {
                val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                packageManager.queryIntentActivities(i, 0).map { it.loadLabel(packageManager).toString() }.distinct().sortedBy { it.lowercase() }
            }
            AlertDialog.Builder(this@FlowEditorActivity).setTitle("Приложение").setItems(labels.toTypedArray()) { _, k -> onPick(labels[k]) }.show()
        }
    }

    private fun pickScenario(onPick: (String) -> Unit) {
        val names = ScreenAgent.scripts(this).map { it.name }
        if (names.isEmpty()) { toast("Сценариев пока нет"); return }
        AlertDialog.Builder(this).setTitle("Сценарий").setItems(names.toTypedArray()) { _, k -> onPick(names[k]) }.show()
    }

    // ---------------------------------------------------------------- меню блока

    private fun boxMenu(b: FlowLayout.Box) {
        val list = b.list ?: return; val i = b.index; val s = b.step ?: return
        val items = mutableListOf("Изменить", "Дублировать", "Удалить")
        if (i > 0) items += "Выше"; if (i < list.size - 1) items += "Ниже"
        if (kind == "scenario") {
            items += "Обернуть в повтор"; items += "Обернуть в «если на экране…»"
            if (s.container) items += "Убрать рамку (оставить шаги)"
        }
        AlertDialog.Builder(this).setTitle(FlowLayout.icon(s.action) + " " + FlowLayout.describe(s).first).setItems(items.toTypedArray()) { _, k ->
            when (items[k]) {
                "Изменить" -> editStep(s)
                "Дублировать" -> if (kind == "assoc") toast("У ассоциации одно действие") else { snapshot(); val c = s.deepCopy(); list.add(i + 1, c); changed(c) }
                "Удалить" -> { snapshot(); list.removeAt(i); changed() ; toast("Удалено. ↶ — вернуть") }
                "Выше" -> { snapshot(); list.add(i - 1, list.removeAt(i)); changed(s) }
                "Ниже" -> { snapshot(); list.add(i + 1, list.removeAt(i)); changed(s) }
                "Обернуть в повтор" -> { snapshot(); if (FlowOps.wrapRepeat(steps, list, i, 3)) { changed(list[i]); editStep(list[i]) } else { undo.removeLastOrNull(); toast("Слишком глубоко") } }
                "Обернуть в «если на экране…»" -> {
                    val f = field("Надпись, которую проверить")
                    formDialog("Если на экране есть…", listOf(f), "Готово") { (t) ->
                        snapshot(); if (FlowOps.wrapIf(steps, list, i, t)) changed(list[i]) else { undo.removeLastOrNull(); toast("Нужна надпись (или слишком глубоко)") }
                    }
                }
                "Убрать рамку (оставить шаги)" -> { snapshot(); FlowOps.unwrap(list, i); changed() }
            }
        }.show()
    }

    // ---------------------------------------------------------------- ещё

    private fun moreMenu() {
        val items = mutableListOf("Название и фразы")
        if (kind == "scenario") { items += "✍ Алгоритм словами"; items += "История версий (${history.length()})"; items += "Открыть списком"; items += "{ } JSON" }
        if (kind == "scenario" && note.isNotBlank()) items += "💭 Мысль ассистента"
        items += "Удалить целиком"
        AlertDialog.Builder(this).setItems(items.toTypedArray()) { _, k ->
            when {
                items[k] == "Название и фразы" -> properties()
                items[k] == "✍ Алгоритм словами" -> editWords()
                items[k].startsWith("История") -> showHistory()
                items[k] == "Открыть списком" -> { if (save()) { startActivity(Intent(this, ScenarioEditorActivity::class.java).putExtra("name", name)); finish() } }
                items[k] == "{ } JSON" -> editJson()
                items[k] == "💭 Мысль ассистента" -> AlertDialog.Builder(this).setTitle("Мысль ассистента").setMessage(note).setPositiveButton("OK", null).show()
                items[k] == "Удалить целиком" -> confirm("Удалить целиком?") { deleteAll(); finish() }
            }
        }.show()
    }

    private fun deleteAll() {
        when (kind) {
            "skill" -> if (originalName.isNotBlank()) OfflineBrain.deleteSkill(this, originalName)
            "assoc" -> Associations.remove(this, assocId)
            else -> if (originalName.isNotBlank()) ScreenAgent.deleteScript(this, originalName)
        }
    }

    private fun editWords() {
        val f = field("По шагу в строке: открой хром / открой сайт mail.ru / нажми Войти / подожди 3",
            AgentScript.toWords(steps.map { it.toStep() }).joinToString("\n"), multiLine = true)
        formDialog("Алгоритм словами", listOf(f), "Применить") { (t) ->
            val parsed = AgentScript.fromDescription(t.replace("\n", ", "))
            if (parsed.isEmpty()) toast("Не понял ни одного шага") else { snapshot(); steps.clear(); steps += parsed.map { FlowStep.from(it) }; changed() }
        }
    }

    private fun editJson() {
        val f = field("JSON шагов", AgentScript.toJson(steps.map { it.toStep() }).toString(2), multiLine = true).apply { textSize = 12f; maxLines = 30 }
        formDialog("Шаги (JSON)", listOf(f), "Применить") { (t) ->
            val parsed = try { AgentScript.parseSteps(JSONArray(t), 0) } catch (e: Exception) { toast("Ошибка JSON: ${e.message?.take(80)}"); return@formDialog }
            snapshot(); steps.clear(); steps += parsed.map { FlowStep.from(it) }; changed()
        }
    }

    private fun showHistory() {
        if (history.length() == 0) { toast("Прошлых версий нет"); return }
        val versions = (history.length() - 1 downTo 0).map { history.getJSONObject(it) }
        val titles = versions.map { v -> "${fmt.format(Date(v.optLong("at")))} — ${v.optString("reason")}\n" +
            AgentScript.parseSteps(v.optJSONArray("steps"), 0).take(4).joinToString(" → ") { ScreenRecorder.describe(it) } }
        AlertDialog.Builder(this).setTitle("Вернуть версию (↶ — отменить)").setItems(titles.toTypedArray()) { _, i ->
            snapshot(); steps.clear(); steps += AgentScript.parseSteps(versions[i].optJSONArray("steps"), 0).map { FlowStep.from(it) }; changed()
            toast("Возвращена версия от ${fmt.format(Date(versions[i].optLong("at")))}. Сохрани, чтобы применить.")
        }.setNegativeButton("Закрыть", null).show()
    }

    // ---------------------------------------------------------------- ИИ поправляет словами

    private fun aiFix() {
        if (!ModelRouter.any()) { toast("Нужен интернет-ассистент: меню, «Модели ИИ». Можно поправить руками или «✍ словами».") ; return }
        val f = field("Например: после открытия подожди 3 секунды; если нет кнопки «Мой джем» — нажми «Поиск» и введи мой джем", multiLine = true)
        formDialog("🤖 Что изменить в схеме?", listOf(f), "Поправить") { (wish) ->
            if (wish.isBlank()) return@formDialog
            hint.text = "🤖 Думаю, как поправить…"
            ui.launch {
                val prompt = "Ты правишь сценарий управления Android-телефоном по просьбе владельца. Сценарий «$name» (задача: ${goal.ifBlank { name }}).\n" +
                    "Текущие шаги (JSON): ${AgentScript.toJson(steps.map { it.toStep() })}\n\nПросьба: $wish\n\n" +
                    "Верни ВЕСЬ сценарий с изменениями. Формат шага: {action, text, alts[], sec, times, dir, steps[], else[]}; действия: " +
                    AgentScript.actions.joinToString(", ") + ". Условие — if_text {text, steps (да), else (нет)}, повтор — repeat {times, steps}. " +
                    "Нажимай по надписям, без номеров элементов. Остальное не меняй. Ответь ТОЛЬКО JSON {\"steps\":[…],\"explain\":\"что поменял, коротко\"}"
                val text = withContext(Dispatchers.IO) {
                    try {
                        (GroqClient(ModelRouter.key(ModelRoutes.GROQ), applicationContext).sendConversation(
                            JSONArray().put(JSONObject().put("role", "user").put("content", prompt)), null, effort = "medium", maxTokens = 3000) as? GroqResult.FinalText)?.text.orEmpty()
                    } catch (e: Exception) { "" }
                }
                val o = try { JSONObject(text.substring(text.indexOf('{'), text.lastIndexOf('}') + 1)) } catch (_: Exception) { null }
                val parsed = AgentScript.parseSteps(o?.optJSONArray("steps"), 0)
                if (parsed.isEmpty()) { render(); toast("Не получилось — попробуй сказать иначе"); return@launch }
                snapshot(); steps.clear(); steps += parsed.map { FlowStep.from(it) }; changed()
                AlertDialog.Builder(this@FlowEditorActivity).setTitle("🤖 Поправил")
                    .setMessage(o?.optString("explain").orEmpty().ifBlank { "Схема обновлена." } + "\n\nНе то — нажми ↶.")
                    .setPositiveButton("OK", null).show()
            }
        }
    }

    // ---------------------------------------------------------------- сохранить и проверить

    private fun save(): Boolean {
        val ph = PromptStore.splitTriggers(phrases)
        when (kind) {
            "skill" -> {
                if (name.isBlank()) { toast("Нужно название — нажми «Старт»"); properties(); return false }
                val sk = FlowAdapters.toSkill(name, ph.ifEmpty { listOf(name.lowercase()) }, enabled, steps)
                if (sk.steps.isEmpty() && sk.answer.isBlank()) { toast("Добавь хотя бы одну команду или ответ"); return false }
                if (originalName.isNotBlank() && !originalName.equals(name, true)) OfflineBrain.deleteSkill(this, originalName)
                OfflineBrain.saveSkill(this, sk); originalName = sk.name
            }
            "assoc" -> {
                val a = FlowAdapters.toAssoc(assocId, ph, note, steps)
                if (a == null) { toast(if (ph.isEmpty()) "Нужны фразы — нажми «Когда говорю»" else "Нужно действие — нажми «+»"); return false }
                Associations.upsert(this, a)
            }
            else -> {
                if (name.isBlank()) { toast("Нужно название — нажми «Старт»"); properties(); return false }
                val clean = AgentScript.parseSteps(AgentScript.toJson(steps.map { it.toStep() }), 0)
                if (clean.isEmpty()) { toast("Нет ни одного заполненного шага"); return false }
                val problems = FlowOps.problems(steps)
                if (problems.isNotEmpty()) toast("Незаполненные шаги не сохранились: ${problems.size}")
                if (originalName.isNotBlank() && !originalName.equals(name, true)) ScreenAgent.deleteScript(this, originalName)
                ScreenAgent.saveScript(this, name, goal.ifBlank { name }, clean, ph + name, expanded = expanded, auto = false,
                    reason = ScreenAgent.EDITOR_REASON, note = note.ifBlank { null })
                originalName = name
            }
        }
        dirty = false; render()
        return true
    }

    private fun check() {
        if (!save()) return
        val ph = PromptStore.splitTriggers(phrases)
        val cmd = when (kind) {
            "scenario" -> "запусти сценарий $name"
            "skill" -> ph.firstOrNull() ?: name
            else -> ph.firstOrNull { !it.contains('{') } ?: run { toast("Фраза с местом {x} — проверь голосом"); return }
        }
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP).putExtra(MainActivity.EXTRA_RUN, cmd))
        finish()
    }
}
