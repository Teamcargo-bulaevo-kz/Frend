package com.example.assistant

import android.content.Intent
import android.widget.LinearLayout
import androidx.appcompat.app.AlertDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Обучение ассистента — всё, чему он учится, видно и правится:
 *  • Задачи — «научись …»: очередь, статус, разбор неудач; «учиться сейчас».
 *  • Ассоциации — твои слова → что они значат (команда, сценарий, ответ, команда приложения); фразы, которые
 *    понималка выучила сама (можно поправить и удалить); предложения модели — принимаешь сам.
 *  • Мысли — ход мыслей по каждому заданию: что думал, что сделал, где ошибся; удачное — сохранить сценарием и править.
 */
class LearningActivity : KitActivity() {

    override val screenTitle = "Обучение"

    private var tab = -1
    private val fmt = SimpleDateFormat("d MMM HH:mm", Locale("ru"))

    override fun build() {
        if (tab < 0) tab = intent.getIntExtra("tab", 0).coerceIn(0, 3)
        headerActions.removeAllViews()
        headerButton("+", "Добавить") { if (tab == 0) addGoal() else if (tab == 1) editAssoc(null) else if (tab == 3) toast("Опыт копится сам: пользуйся, говори «спасибо» или «не то»") else toast("Мысли появляются сами, когда ассистент работает") }
        val tabs = MaterialButtonToggleGroup(this).apply { isSingleSelection = true; isSelectionRequired = true }
        listOf("Задачи", "Ассоциации", "Мысли", "Опыт").forEachIndexed { i, t ->
            tabs.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply { id = 4000 + i; text = t; isAllCaps = false },
                LinearLayout.LayoutParams(0, -2, 1f))
        }
        tabs.check(4000 + tab)
        tabs.addOnButtonCheckedListener { _, id, checked -> if (checked && id - 4000 != tab) { tab = id - 4000; rebuild() } }
        content.addView(tabs, LinearLayout.LayoutParams(-1, -2))
        when (tab) { 0 -> goals(); 1 -> associations(); 2 -> thoughts(); else -> experience() }
    }

    private fun chat(command: String) {
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP).putExtra(MainActivity.EXTRA_RUN, command))
        finish()
    }

    // ---------------------------------------------------------------- задачи

    private fun goals() {
        section("Задачи на обучение", "Скажи или впиши, чему научиться. Ассистент сделает учебную попытку на экране (без отправки, звонков и оплат), разберёт свои ошибки и сохранит чистый сценарий. Ночью — сам.")
        button("🎓 Учиться сейчас", outlined = false) { chat("учись сейчас") }
        button("🌙 Ночное обучение (задачи + разбор ошибок + приложения)") { chat("начни ночное обучение") }
        val list = LearningGoals.all(this)
        if (list.isEmpty()) { empty("Задач пока нет. Нажми «+» или скажи: «научись включать мой джем в YouTube Music»."); return }
        list.sortedByDescending { it.updated }.forEach { g ->
            val st = when (g.status) { "done" -> "✅ выучено"; "failed" -> "❌ не вышло (попыток ${g.attempts})"; else -> "🕓 в очереди" }
            row("", g.text, st + (if (g.result.isNotBlank()) "\n${g.result.take(160)}" else "") + if (g.scenario.isNotBlank()) "\nСценарий: «${g.scenario}»" else "") { goalMenu(g) }
        }
    }

    private fun addGoal() {
        val f = field("Чему научиться: включать мой джем в YouTube Music")
        formDialog("Новая задача", listOf(f), "Добавить") { (t) -> if (t.isNotBlank()) { LearningGoals.add(this, t); rebuild() } }
    }

    private fun goalMenu(g: LearningGoals.Goal) {
        val items = listOfNotNull("Изменить", "Учиться снова", if (g.scenario.isNotBlank()) "Открыть сценарий в редакторе" else null, "Удалить").toTypedArray()
        AlertDialog.Builder(this).setTitle(g.text).setItems(items) { _, i ->
            when (items[i]) {
                "Изменить" -> { val f = field("Задача", g.text); formDialog("Задача", listOf(f)) { (t) -> LearningGoals.update(this, g.copy(text = t, status = "new", attempts = 0)); rebuild() } }
                "Учиться снова" -> { LearningGoals.update(this, g.copy(status = "new", attempts = 0)); chat("учись сейчас") }
                "Открыть сценарий в редакторе" -> startActivity(FlowEditorActivity.scenario(this, g.scenario))
                "Удалить" -> confirm("Удалить задачу «${g.text}»?") { LearningGoals.remove(this, g.id); rebuild() }
            }
        }.show()
    }

    // ---------------------------------------------------------------- ассоциации

    private fun associations() {
        section("Мои ассоциации", "Твои слова → что они значат. Можно с местом {x}: «найди песню {x}» → команда «включи {x}». Голосом: «свяжи „мой джем“ с „включи мой джем в ютуб музыке“».")
        button("✨ Предложить ассоциации (по ошибкам и частым просьбам)") { suggest() }
        val own = Associations.all(this)
        if (own.isEmpty()) content.addView(label("Своих ассоциаций пока нет — нажми «+».", 13.5f, dim = true).apply { setPadding(dp(4), dp(4), 0, dp(4)) })
        own.forEach { a ->
            row(if (a.auto) "✨" else "🔗", a.phrases.joinToString(" · "), "${Associations.kinds[a.kind] ?: a.kind}: ${a.value}" + if (a.note.isNotBlank()) "\n${a.note}" else "",
                onLong = { assocMenu(a) }) { editAssoc(a) }
        }
        section("Что понималка выучила сама", "Фразы, которые ассистент понял по твоим «да», ночью и из придуманных вариантов: фраза → команда. Нажми — поправь список фраз (пусто — удалить).")
        ui.launch {
            val ex = withContext(Dispatchers.IO) { OfflineBrain.userExamples(applicationContext) }
            if (ex.isEmpty()) content.addView(label("Пока ничего.", 13.5f, dim = true))
            ex.entries.sortedBy { it.key }.take(150).forEach { (canonical, phrases) ->
                row("🧠", canonical, phrases.take(8).joinToString(", ") + if (phrases.size > 8) " … ещё ${phrases.size - 8}" else "") { editExamples(canonical, phrases) }
            }
        }
    }

    private fun assocMenu(a: Associations.Assoc) {
        val items = arrayOf("🔀 Открыть схемой", "Изменить", "Удалить")
        AlertDialog.Builder(this).setItems(items) { _, i ->
            when (i) {
                0 -> startActivity(FlowEditorActivity.assoc(this, a.id))
                1 -> editAssoc(a)
                else -> confirm("Удалить ассоциацию?") { Associations.remove(this, a.id); rebuild() }
            }
        }.show()
    }

    override fun onResume() { super.onResume(); if (resumedOnce) rebuild(); resumedOnce = true }
    private var resumedOnce = false

    private fun editAssoc(a: Associations.Assoc?) {
        val phrases = field("Фразы через запятую: мой джем, включи джем", a?.phrases?.joinToString(", ").orEmpty())
        val value = field("Что значит: включи мой джем в ютуб музыке", a?.value.orEmpty())
        val note = field("Заметка (необязательно)", a?.note.orEmpty())
        val kinds = Associations.kinds.keys.toList()
        var kind = a?.kind ?: "command"
        val kindBtn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "Тип: " + Associations.kinds[kind]; isAllCaps = false
            setOnClickListener {
                AlertDialog.Builder(this@LearningActivity).setSingleChoiceItems(Associations.kinds.values.toTypedArray(), kinds.indexOf(kind)) { d, i ->
                    kind = kinds[i]; text = "Тип: " + Associations.kinds[kind]; d.dismiss()
                }.show()
            }
        }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0) }
        listOf(phrases, kindBtn, value, note).forEach { box.addView(it, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) }) }
        val b = AlertDialog.Builder(this).setTitle(if (a == null) "Новая ассоциация" else "Ассоциация").setView(android.widget.ScrollView(this).apply { addView(box) })
            .setPositiveButton("Сохранить") { _, _ ->
                val list = PromptStore.splitTriggers(phrases.text.toString()).map { it.lowercase() }
                if (list.isEmpty() || value.text.isBlank()) { toast("Нужны фраза и значение"); return@setPositiveButton }
                if (kind == "scenario" && ScreenAgent.scripts(this).none { it.name.equals(value.text.toString().trim(), true) }) toast("Нет сценария с таким именем — проверь")
                Associations.upsert(this, Associations.Assoc(a?.id ?: "a${System.currentTimeMillis()}", list, kind, value.text.toString().trim(), note.text.toString().trim(), false))
                rebuild()
            }.setNegativeButton("Отмена", null)
        if (a != null) b.setNeutralButton("Проверить") { _, _ -> chat(a.phrases.first().replace("{x}", "тест")) }
        b.show()
    }

    private fun editExamples(canonical: String, phrases: List<String>) {
        val f = field("Фразы — по одной в строке", phrases.joinToString("\n"), multiLine = true)
        formDialog(canonical, listOf(f), extra = "Удалить все" to { OfflineBrain.setUserExamples(this, canonical, emptyList()); rebuild() }) { (t) ->
            OfflineBrain.setUserExamples(this, canonical, t.lines().map { it.trim() }.filter { it.isNotBlank() }); rebuild()
        }
    }

    private fun suggest() {
        toast("Думаю, какие ассоциации пригодятся…")
        ui.launch {
            val list = Associations.suggest(this@LearningActivity)
            if (list.isEmpty()) { toast("Предложить нечего (или нет связи)"); return@launch }
            val checked = BooleanArray(list.size) { true }
            AlertDialog.Builder(this@LearningActivity).setTitle("Принять ассоциации")
                .setMultiChoiceItems(list.map { "«${it.phrases.first()}» → ${it.value}" + if (it.note.isNotBlank()) " (${it.note.take(60)})" else "" }.toTypedArray(), checked) { _, i, v -> checked[i] = v }
                .setPositiveButton("Принять") { _, _ -> list.filterIndexed { i, _ -> checked[i] }.forEach { Associations.upsert(this@LearningActivity, it) }; rebuild() }
                .setNegativeButton("Отмена", null).show()
        }
    }

    // ---------------------------------------------------------------- мысли

    /** Опыт: кривая обучения, привычки, оценки связок, выводы с голосами, возможности телефона. */
    private fun experience() {
        section("Как я учусь", "Каждая просьба — эпизод в памяти. «Спасибо»/«молодец» — награда, «не то» — наказание: дважды наказанное " +
            "больше не повторяю. Похожий опыт подсказываю себе перед ответом. Ночью — «сон»: перебираю удивительные эпизоды, вывожу правила, " +
            "разучиваю ошибки, забываю ненужное, нахожу привычки и то, что умеют приложения.")
        ui.launch {
            val now = System.currentTimeMillis()
            val data = withContext(Dispatchers.IO) {
                val eps = Experience.episodes(applicationContext)
                val obs = Observations.all(applicationContext)
                listOf(eps, Experience.curve(eps, now, 14), Experience.habits((eps + Observations.asEpisodes(obs)).sortedBy { it.at }, now), Experience.ranked(applicationContext),
                    Insights.current(applicationContext), PhoneCapabilities.saved(applicationContext),
                    Situations.rules(applicationContext), Observations.situational(obs, eps, now), obs,
                    ContextSense.describe(ContextSense.current(applicationContext)))
            }
            @Suppress("UNCHECKED_CAST") val eps = data[0] as List<Experience.Episode>
            @Suppress("UNCHECKED_CAST") val curve = data[1] as List<Experience.Day>
            @Suppress("UNCHECKED_CAST") val habits = data[2] as List<Experience.Habit>
            @Suppress("UNCHECKED_CAST") val ranked = data[3] as List<Pair<String, Experience.Value>>
            @Suppress("UNCHECKED_CAST") val rules = data[4] as List<Pair<String, Int>>
            @Suppress("UNCHECKED_CAST") val caps = data[5] as List<PhoneCapabilities.Cap>
            @Suppress("UNCHECKED_CAST") val sitRules = data[6] as List<Situations.Rule>
            @Suppress("UNCHECKED_CAST") val sitLearned = data[7] as List<Observations.SitHabit>
            @Suppress("UNCHECKED_CAST") val obs = data[8] as List<Observations.Obs>
            val around = data[9] as String

            val c = card()
            val week = Experience.rate(curve.takeLast(7)); val prev = Experience.rate(curve.take(7))
            c.addView(label("Эпизодов в памяти: ${eps.size}" + (week?.let { " · удачно за неделю ${(it * 100).toInt()}%" } ?: "") +
                (prev?.let { " (неделей раньше ${(it * 100).toInt()}%)" } ?: ""), 14.5f, bold = true))
            curve.filter { it.total > 0 }.takeLast(10).forEach { d ->
                val r = d.ok.toDouble() / d.total
                c.addView(label("${d.label.padEnd(6)} " + "▇".repeat((r * 10).toInt().coerceAtLeast(1)) + " ${(r * 100).toInt()}% (${d.total})", 12.5f, dim = true).apply { typeface = android.graphics.Typeface.MONOSPACE })
            }
            if (around.isNotBlank()) c.addView(label("Сейчас: $around", 12.5f, dim = true))
            button("📅 Отчёт за неделю (в чат, с графиками)") {
                ui.launch {
                    val text = withContext(Dispatchers.IO) { WeeklyReport.make(applicationContext) }
                    withContext(Dispatchers.IO) { ChatHistory.append(applicationContext, "assistant", text) }
                    ChatHistory.onChanged?.invoke()
                    startActivity(android.content.Intent(this@LearningActivity, MainActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
                }
            }
            button("🌙 Перебрать опыт сейчас (сон без экрана)") {
                ui.launch {
                    val lines = withContext(Dispatchers.IO) { Experience.sleep(applicationContext) + PhoneCapabilities.scan(applicationContext) }
                    AlertDialog.Builder(this@LearningActivity).setTitle("Разобрал опыт").setMessage(lines.joinToString("\n") { "• $it" })
                        .setPositiveButton("OK") { _, _ -> rebuild() }.show()
                }
            }

            section("Привычки", "Одна и та же просьба примерно в одно время 4+ дня. Нажми — буду делать сам каждый день (можно отменить в «Запланировано»).")
            if (habits.isEmpty()) content.addView(label("Пока не вижу — нужно несколько дней.", 13.5f, dim = true))
            habits.take(10).forEach { h ->
                row("⏰", "«${h.prompt}»", "около ${Experience.hhmm(h.minuteOfDay)}" + (if (h.weekdaysOnly) " по будням" else "") + " · ${h.days} дн. · уверенность ${(h.confidence * 100).toInt()}%") {
                    confirm("Каждый день в ${Experience.hhmm(h.minuteOfDay)} делать «${h.prompt}»?", "Делать") {
                        val cal = java.util.Calendar.getInstance().apply {
                            set(java.util.Calendar.HOUR_OF_DAY, h.minuteOfDay / 60); set(java.util.Calendar.MINUTE, h.minuteOfDay % 60); set(java.util.Calendar.SECOND, 0)
                            if (timeInMillis <= System.currentTimeMillis()) add(java.util.Calendar.DAY_OF_YEAR, 1)
                        }
                        toast(ScheduledCommands.add(this@LearningActivity, h.prompt, cal.timeInMillis, true))
                    }
                }
            }

            section("Ситуации", "Что делать, когда подключается машина или наушники, ставишь на зарядку, приходишь в свой Wi-Fi. " +
                "«Сам» — делаю молча, «спрошу» — уведомление с кнопкой. Нажми — режим, удержи — удалить.")
            sitRules.forEach { rule ->
                val mode = when (rule.mode) { "auto" -> "делаю сам"; "ask" -> "спрошу"; else -> "выключено" }
                row(if (rule.mode == "off") "⏸" else "⚡", "Когда ${Observations.eventWords(rule.event)}", "→ «${rule.command}» · $mode",
                    onLong = { confirm("Удалить ситуацию?") { Situations.remove(this@LearningActivity, rule.id); rebuild() } }) {
                    val modes = arrayOf("auto", "ask", "off")
                    AlertDialog.Builder(this@LearningActivity).setTitle("«${rule.command}»")
                        .setItems(arrayOf("Делать сам", "Спрашивать уведомлением", "Выключить")) { _, i -> Situations.setMode(this@LearningActivity, rule.id, modes[i]); rebuild() }.show()
                }
            }
            sitLearned.filter { h -> sitRules.none { it.event == h.event && TextMatch.normalize(it.command) == TextMatch.normalize(h.command) } }.take(8).forEach { h ->
                row("👀", "Заметил: когда ${Observations.eventWords(h.event)}", "ты обычно «${h.command}» · ${h.days} из ${h.eventDays} дн. Нажми — сделать правилом") {
                    AlertDialog.Builder(this@LearningActivity).setTitle("«${h.command}»").setMessage("Когда ${Observations.eventWords(h.event)}:")
                        .setPositiveButton("Делать сам") { _, _ -> Situations.add(this@LearningActivity, h.event, h.command, "auto"); rebuild() }
                        .setNeutralButton("Спрашивать") { _, _ -> Situations.add(this@LearningActivity, h.event, h.command, "ask"); rebuild() }
                        .setNegativeButton("Не предлагать") { _, _ -> Situations.decline(this@LearningActivity, h.event, h.command); rebuild() }.show()
                }
            }
            if (sitRules.isEmpty() && sitLearned.isEmpty()) content.addView(label("Пока нет: через несколько дней замечу, что ты делаешь после этих событий, и предложу.", 13.5f, dim = true))
            button("➕ Своя ситуация") { newSituation(obs) }

            val weekApps = Observations.topApps(obs, System.currentTimeMillis() - 7 * 86_400_000L, 6)
            section("Мои действия без команд", "Какие приложения ты открываешь сам (только названия; банки и личное не записываю). Из этого — привычки и ситуации. Выключить — в Настройках.")
            content.addView(label(if (weekApps.isEmpty()) "Пока ничего — нужен «Доступ к статистике использования» (Настройки → Разрешения)." else
                "За неделю: " + weekApps.joinToString(", ") { "${it.first} ×${it.second}" }, 13.5f, dim = weekApps.isEmpty()))

            val words = Synonyms.learned(applicationContext)
            if (words.isNotEmpty()) {
                section("Выученные слова", "Понял сам из переформулировок: эти слова теперь понимаю во всех командах. Удержи — забыть.")
                words.entries.take(30).forEach { (w, t) -> row("🔤", "«$w» = «$t»", null, onLong = { Synonyms.forget(this@LearningActivity, w); rebuild() }) { toast("Удержи, чтобы забыть") } }
            }

            section("Выводы из опыта", "Правила, которые я вывел сам. Цифра — голоса: подтвердилось — растёт, мешало — падает, до нуля — забываю. Нажми — «за»/«против», удержи — удалить.")
            if (rules.isEmpty()) content.addView(label("Пока нет — появятся после ночного обучения.", 13.5f, dim = true))
            rules.forEach { (t, v) ->
                row("▲$v", t, null, onLong = { confirm("Удалить вывод?") { Insights.save(this@LearningActivity, rules.filter { it.first != t }); rebuild() } }) {
                    AlertDialog.Builder(this@LearningActivity).setMessage(t)
                        .setPositiveButton("👍 За") { _, _ -> Insights.vote(this@LearningActivity, t, 1); rebuild() }
                        .setNegativeButton("👎 Против") { _, _ -> Insights.vote(this@LearningActivity, t, -1); rebuild() }
                        .setNeutralButton("Закрыть", null).show()
                }
            }

            val good = ranked.filter { it.second.q >= 0.6 && it.second.n >= 2 }.sortedByDescending { it.second.q * it.second.n }.take(8)
            val bad = ranked.filter { Experience.punished(it.second) }.sortedBy { it.second.q }.take(15)
            section("Оценки", "Как я понимаю твои слова и насколько это работает. Удержи — забыть оценку.")
            if (good.isEmpty() && bad.isEmpty()) content.addView(label("Оценок пока мало.", 13.5f, dim = true))
            bad.forEach { (k, v) -> row("🚫", Experience.describeKey(k), "не повторяю: оценка ${"%.1f".format(v.q)} после ${v.n} раз", onLong = { Experience.forget(this@LearningActivity, k); rebuild() }) { toast("Удержи, чтобы снова разрешить") } }
            good.forEach { (k, v) -> row("✅", Experience.describeKey(k), "работает: оценка ${"%.1f".format(v.q)} · ${v.n} раз", onLong = { Experience.forget(this@LearningActivity, k); rebuild() }) { } }

            button("Стереть опыт (эпизоды, оценки, привычки)") {
                confirm("Стереть опыт? Ассоциации, навыки, сценарии, заметки и выводы останутся.", "Стереть") {
                    Experience.eraseAll(this@LearningActivity); rebuild()
                }
            }

            section("Что умеет телефон", "Нашёл сам: какие приложения что умеют. «Включи … в Spotify» работает напрямую.")
            if (caps.isEmpty()) content.addView(label("Ещё не сканировал — нажми «Перебрать опыт сейчас».", 13.5f, dim = true))
            caps.filter { it.apps.isNotEmpty() }.forEach { cap -> row("🧩", cap.title, cap.apps.take(8).joinToString(", ") { it.label }) { } }
        }
    }

    /** Своя ситуация: событие из уже виденных (или общее) + команда. */
    private fun newSituation(obs: List<Observations.Obs>) {
        val seen = obs.filter { it.kind == "event" }.map { it.value }.distinct().takeLast(12)
        val events = (listOf("hp_on", "hp_off", "charge_on", "charge_off") + seen).distinct()
        AlertDialog.Builder(this).setTitle("Когда…")
            .setItems(events.map { Observations.eventWords(it) }.toTypedArray()) { _, i ->
                val ev = events[i]
                val input = android.widget.EditText(this).apply { hint = "например: включи музыку" }
                AlertDialog.Builder(this).setTitle(Observations.eventWords(ev).replaceFirstChar { it.uppercase() } + " — что сделать?")
                    .setView(input)
                    .setPositiveButton("Делать сам") { _, _ -> input.text.toString().trim().takeIf { it.isNotBlank() }?.let { Situations.add(this, ev, it, "auto"); rebuild() } }
                    .setNeutralButton("Спрашивать") { _, _ -> input.text.toString().trim().takeIf { it.isNotBlank() }?.let { Situations.add(this, ev, it, "ask"); rebuild() } }
                    .setNegativeButton("Отмена", null).show()
            }.show()
    }

    private fun thoughts() {
        section("Ход мыслей", "Как ассистент думал и что делал: по каждому кругу — мысль, шаги, ошибки, итог. Удачное можно сохранить сценарием и поправить в редакторе.")
        val runs = AgentTrace.all(this)
        if (runs.isEmpty()) { empty("Пока пусто — появится, когда ассистент поработает на экране, поучится или проведёт ночной разбор."); return }
        runs.forEach { r ->
            val kind = when (r.kind) { "practice" -> "учёба"; "goal" -> "разбор задачи"; "night" -> "ночной разбор"; else -> "задание" }
            row(if (r.ok) "✅" else "❌", r.goal.take(80), "$kind · ${fmt.format(Date(r.at))} · кругов: ${r.rounds.size}\n${r.result.take(120)}") { showRun(r) }
        }
    }

    private fun showRun(r: AgentTrace.Run) {
        val tv = label(AgentTrace.describe(r), 13.5f).apply { setPadding(dp(20), dp(8), dp(20), dp(8)); setTextIsSelectable(true) }
        val b = AlertDialog.Builder(this).setTitle(r.goal.take(60)).setView(android.widget.ScrollView(this).apply { addView(tv) }).setPositiveButton("Закрыть", null)
        val steps = try { AgentScript.parseSteps(org.json.JSONArray(r.script.ifBlank { "[]" }), 0) } catch (_: Exception) { emptyList() }
        if (steps.isNotEmpty()) b.setNeutralButton("Сценарий из этого") { _, _ ->
            startActivity(FlowEditorActivity.scenario(this, null).putExtra("goal", r.goal).putExtra("steps", AgentScript.toJson(steps).toString()))
        }
        b.show()
    }
}
