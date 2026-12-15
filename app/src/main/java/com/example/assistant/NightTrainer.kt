package com.example.assistant

import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.BatteryManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Calendar

/**
 * Ночное обучение: нажал «🌙» перед сном (телефон на зарядке, экран не блокируется) — ассистент сам:
 *  1. Разбирает ошибки за день (уроки: неудачи, «не то», «ещё раз», неудачные задания на экране) — модель думает,
 *     почему так вышло, и что исправить: новые фразы для понималки, новые сценарии, правила для себя.
 *  2. Изучает ещё не изученные приложения (ходит по экранам, делает сценарии).
 *  3. Проверяет безопасные сценарии — прогоняет их сам; сломанные чинит и пересохраняет.
 *  4. Придумывает варианты фраз и надписей к сценариям.
 *  5. Дообучает понималку.
 * Подтверждений не спрашивает: всё, что отправляет, звонит, вводит текст, платит или удаляет, просто пропускает;
 * банковские и защищённые приложения не трогает. Утром — отчёт в чате и уведомлением.
 * Если телефон заблокирован паролем, делает только то, что не требует экрана (1, 4, 5) — так работает и автоматический
 * режим «каждую ночь на зарядке».
 */
object NightTrainer {

    private const val PREFS = "assistant_prefs"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    @Volatile var running = false
        private set

    data class Fix(val lesson: String, val kind: String, val phrase: String, val canonical: String, val rule: String, val scenario: AgentScript.Similar?)

    /** Ответ модели при разборе ошибок. Чистая логика, тесты. */
    fun parseFixes(text: String): List<Fix> {
        val start = text.indexOf('{'); val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) return emptyList()
        return try {
            val a = JSONObject(text.substring(start, end + 1)).optJSONArray("insights") ?: return emptyList()
            (0 until a.length()).mapNotNull { i ->
                val o = a.optJSONObject(i) ?: return@mapNotNull null
                val sc = o.optJSONObject("scenario")?.let { x ->
                    val steps = AgentScript.parseSteps(x.optJSONArray("steps"), 0)
                    val name = x.optString("name").trim()
                    if (name.isBlank() || steps.isEmpty()) null
                    else AgentScript.Similar(name.take(60), x.optString("goal", name), x.optJSONArray("triggers")?.let { t -> (0 until t.length()).map { t.optString(it).trim().lowercase() }.filter { it.length in 2..80 } }.orEmpty(), steps)
                }
                Fix(o.optString("lesson").trim().take(300), o.optString("fix", "none").trim(), o.optString("phrase").trim().lowercase().take(80),
                    o.optString("canonical").trim(), o.optString("rule").trim().take(200), sc)
            }.take(30)
        } catch (_: Exception) { emptyList() }
    }

    fun start(context: Context): String {
        if (running) return "Ночное обучение уже идёт. «■ Стоп» на полоске сверху — остановить."
        val app = context.applicationContext
        scope.launch {
            val report = try { runFull(app) } catch (e: Exception) { "Ночное обучение прервалось: ${e.message}" }
            deliver(app, report)
        }
        return "Начинаю ночное обучение: разберу ошибки за день, изучу приложения, проверю и починю сценарии, придумаю варианты. " +
            "Оставь телефон на зарядке с открытым экраном (сам не погаснет). Ничего не отправляю, не звоню и не плачу. Утром — отчёт. «■ Стоп» — остановить."
    }

    private suspend fun runFull(context: Context): String {
        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        val ui = AssistantAccessibilityService.instance != null && !km.isKeyguardLocked && batteryOk(context)
        return if (ui) ScreenAgent.work(context, "🌙 Ночное обучение") { run(context, ui = true) } else run(context, ui = false)
    }

    private fun batteryOk(context: Context): Boolean {
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        return bm.isCharging || bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) >= 40
    }

    private suspend fun status(text: String, ui: Boolean) { if (ui) ScreenAgent.status("🌙 $text") }

    /** Само обучение. ui — можно ли работать с экраном. Возвращает отчёт. */
    suspend fun run(context: Context, ui: Boolean): String {
        running = true
        if (!ui) ScreenAgent.clearStop()
        val lines = ArrayList<String>()
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        try {
            // 0. Сон: консолидация опыта (без интернета) и самоинтеграция — что умеют приложения телефона
            status("Сон: перебираю опыт дня", ui)
            lines += try { Experience.sleep(context) } catch (e: Exception) { listOf("Опыт: не вышло (${e.message})") }
            lines += try { PhoneCapabilities.scan(context) } catch (e: Exception) { "Возможности: не вышло (${e.message})" }

            // 1. Разбор ошибок
            status("1/5 Разбираю ошибки за день", ui)
            val since = prefs.getLong("night_last", 0L)
            val lessons = Lessons.since(context, since).filter { it.kind != "agent_ok" }
            if (lessons.isEmpty()) lines += "Ошибок за день не было — разбирать нечего."
            else lines += reflect(context, lessons)
            // 1а. Приоритетное воспроизведение: самые «удивительные» эпизоды (удачи и неудачи) → выводы с голосами
            if (!ScreenAgent.stopped()) {
                status("1/5 Сравниваю удачи и неудачи", ui)
                lines += try { Insights.review(context, Experience.prioritized(Experience.episodes(context), since, 30)) } catch (_: Exception) { emptyList() }
            }

            // 1б. Задачи на обучение — учебные попытки и разбор
            if (ui && !ScreenAgent.stopped() && LearningGoals.pending(context).isNotEmpty()) {
                status("1/5 Учусь по задачам", ui)
                lines += LearningGoals.practice(context, limit = 4)
            }

            // 2. Изучение приложений
            if (ui && !ScreenAgent.stopped()) {
                status("2/5 Изучаю приложения", ui)
                val r = try { AppLearner.learnAll(context) } catch (e: Exception) { "не вышло: ${e.message}" }
                lines += "Приложения: " + r.lineSequence().first()
            }

            // 3. Проверка и починка сценариев
            if (ui && !ScreenAgent.stopped()) {
                status("3/5 Проверяю сценарии", ui)
                lines += testScenarios(context)
            }

            // 4. Варианты фраз и надписей
            if (!ScreenAgent.stopped() && BuildConfig.GROQ_API_KEY.isNotBlank()) {
                status("4/5 Придумываю варианты", ui)
                val n = try { ScenarioTrainer.expandAll(context) } catch (_: Exception) { 0 }
                if (n > 0) lines += "Варианты фраз и кнопок придуманы для $n сценариев."
            }

            // 5. Понималка
            if (!ScreenAgent.stopped() && BuildConfig.GROQ_API_KEY.isNotBlank()) {
                status("5/5 Дообучаю понималку", ui)
                val client = GroqClient(BuildConfig.GROQ_API_KEY, context)
                lines += try { OfflineBrain.train(context, client).substringBefore(". ") } catch (e: Exception) { "Понималка: не вышло (${e.message})" }
            }
            try { WeeklyReport.maybeSend(context)?.let { lines += it } } catch (_: Exception) {}
            if (ScreenAgent.stopped()) lines += "Остановлено по кнопке «Стоп»."
            prefs.edit().putLong("night_last", System.currentTimeMillis()).apply()
            if (ui) withContext(Dispatchers.Main) { AssistantAccessibilityService.instance?.globalAction("home") }
        } finally {
            running = false
        }
        val report = "🌙 Ночное обучение" + (if (!ui) " (без экрана — телефон был заблокирован)" else "") + ":\n" + lines.joinToString("\n") { "• $it" }
        try { OfflineBrain.addFact(context, "Ночное обучение " + java.text.SimpleDateFormat("d MMM", java.util.Locale("ru")).format(System.currentTimeMillis()), VisualSpec.plain(report).take(1500), "обучение") } catch (_: Exception) {}
        saveReport(context, report)
        return report
    }

    /** Модель разбирает уроки и предлагает исправления; применяем безопасные. */
    private suspend fun reflect(context: Context, lessons: List<Lessons.Lesson>): List<String> {
        if (BuildConfig.GROQ_API_KEY.isBlank()) return listOf("Ошибок за день: ${lessons.size}. Разобрать без интернета не могу.")
        val canon = (OfflineBrain.canonicals(context) + FeatureCommands.canonicals).distinct()
        val scenarios = ScreenAgent.scripts(context).map { it.name }
        val apps = try { AppCatalog.installed(context).filter { !it.sensitive }.take(50).map { it.label } } catch (_: Exception) { emptyList() }
        val out = ArrayList<String>()
        var examples = 0; var newScenarios = 0; val rules = ArrayList<String>(); val insights = ArrayList<String>()
        for (chunk in lessons.takeLast(60).chunked(15)) {
            val prompt = "Ты — голосовой ассистент в Android-телефоне и разбираешь свои ошибки за день, чтобы стать умнее.\n" +
                "Ошибки (вид, что просили, что ты ответил/сделал, шаги на экране):\n" +
                chunk.joinToString("\n") { "- [${it.kind}] «${it.prompt}» → «${it.answer.take(200)}»" + if (it.steps.length > 4) " шаги: ${it.steps.take(400)}" else "" } +
                "\n\nЧто ты уже умеешь без модели (канонические команды): ${canon.take(150).joinToString("; ")}\n" +
                "Сценарии на экране: ${scenarios.take(60).joinToString("; ")}\nПриложения: ${apps.joinToString(", ")}\n" +
                "Для КАЖДОЙ ошибки подумай, почему так вышло, и предложи одно исправление:\n" +
                "fix=example — фраза пользователя должна означать существующую команду: phrase (как сказал пользователь) и canonical (точно из списка выше или «scenario:имя»);\n" +
                "fix=scenario — нужен новый сценарий на экране: scenario {name, goal, triggers[5], steps — формат: open_app {text}, open_url {text}, tap {text, alts[]}, wait {sec}, wait_video, swipe {dir}, scroll {dir}, enter, read, task {text}};\n" +
                "fix=rule — правило для себя на будущее (одно предложение, конкретно: приложение, кнопка, порядок действий);\n" +
                "fix=none — исправлять нечего (сбой сети, пользователь передумал).\n" +
                "lesson — что ты понял, одно предложение. Никаких оплат, удалений и отправки сообщений в сценариях.\n" +
                "Ответь ТОЛЬКО JSON {\"insights\":[{\"lesson\":\"…\",\"fix\":\"example|scenario|rule|none\",\"phrase\":\"…\",\"canonical\":\"…\",\"rule\":\"…\",\"scenario\":{…}}]}"
            val text = try {
                (GroqClient(BuildConfig.GROQ_API_KEY, context).sendConversation(
                    JSONArray().put(JSONObject().put("role", "user").put("content", prompt)), null, effort = "medium", maxTokens = 4000) as? GroqResult.FinalText)?.text.orEmpty()
            } catch (_: Exception) { "" }
            for (f in parseFixes(text)) {
                if (f.lesson.isNotBlank()) insights += f.lesson
                when (f.kind) {
                    "example" -> if (f.phrase.isNotBlank() && (f.canonical in canon || f.canonical.startsWith("scenario:") && f.canonical.removePrefix("scenario:") in scenarios)) {
                        OfflineBrain.addExample(context, f.canonical, f.phrase); examples++
                    }
                    "scenario" -> f.scenario?.let { sc ->
                        if (sc.steps.none { st -> st.action == "send" || st.action == "tap" && AgentScript.risky(st.text, "") }) {
                            ScreenAgent.saveScript(context, sc.name, sc.goal, sc.steps, sc.phrases + sc.name, expanded = false, auto = true,
                                reason = "ночной разбор", note = f.lesson); newScenarios++
                        }
                    }
                    "rule" -> if (f.rule.isNotBlank()) rules += f.rule
                }
            }
        }
        if (rules.isNotEmpty()) PromptStore.addSelfRules(context, rules)
        AgentTrace.note(context, "night", "Разбор ошибок за день (${lessons.size})", insights.distinct().take(20) + rules.map { "Правило: $it" },
            "Новых фраз: $examples, сценариев: $newScenarios, правил: ${rules.size}", true)
        out += "Разобрал ошибок: ${lessons.size}. Новых фраз понял: $examples, новых сценариев: $newScenarios, правил для себя: ${rules.size}."
        insights.distinct().take(5).forEach { out += "Понял: $it" }
        return out
    }

    /** Прогоняет безопасные сценарии, которые давно не проверялись; сломанные чинит replay (самопочинка). */
    private suspend fun testScenarios(context: Context): List<String> {
        val now = System.currentTimeMillis()
        val all = ScreenAgent.scripts(context)
        val candidates = all.filter { sc ->
            val tested = try { JSONObject(sc.file.readText()).optLong("tested", 0L) } catch (_: Exception) { 0L }
            now - tested > 3 * 86_400_000L && AgentScript.safeToTest(sc.steps) &&
                sc.steps.none { st -> st.action == "open_app" && (ScreenActions.findApp(context, st.text)?.let { (l, p) -> AppCatalog.isSensitive(context, p, l) } ?: true) }
        }.take(8)
        if (candidates.isEmpty()) return listOf("Сценарии: проверять нечего (безопасные уже проверены или их нет).")
        var ok = 0; var fixed = 0; val broken = ArrayList<String>()
        for (sc in candidates) {
            if (ScreenAgent.stopped()) break
            ScreenAgent.status("🌙 3/5 Проверяю «${sc.name}»")
            val r = try { ScreenAgent.replay(context, sc) } catch (e: Exception) { "Не получилось: ${e.message}" }
            val good = r.contains("выполнен") || r.contains("обновил сценарий")
            if (r.contains("обновил сценарий")) fixed++ else if (good) ok++ else broken += sc.name
            markTested(sc.file, good)
            withContext(Dispatchers.Main) { AssistantAccessibilityService.instance?.globalAction("home") }
            kotlinx.coroutines.delay(1500)
        }
        return listOf("Сценарии проверены: работают $ok, починил $fixed" + if (broken.isNotEmpty()) ", не вышло: ${broken.joinToString(", ") { "«$it»" }}." else ".")
    }

    private fun markTested(f: File, ok: Boolean) {
        try { val o = JSONObject(f.readText()); o.put("tested", System.currentTimeMillis()).put("test_ok", ok); f.writeText(o.toString(2)) } catch (_: Exception) {}
    }

    private fun deliver(context: Context, report: String) {
        ChatHistory.append(context, "assistant", report); ChatHistory.onChanged?.invoke()
        ReminderReceiver.notify(context, VisualSpec.plain(report).take(500), "🌙 Ночное обучение — готово")
    }

    // ---------------------------------------------------------------- журнал и расписание

    private fun reportsFile(context: Context) = File(OfflineBrain.dataDir(context), "обучение.json")

    private fun saveReport(context: Context, report: String) {
        try {
            val f = reportsFile(context)
            val a = if (f.exists()) JSONArray(f.readText()) else JSONArray()
            a.put(JSONObject().put("at", System.currentTimeMillis()).put("report", report))
            val keep = JSONArray(); for (i in maxOf(0, a.length() - 30) until a.length()) keep.put(a.get(i))
            f.writeText(keep.toString())
        } catch (_: Exception) {}
    }

    fun reports(context: Context): List<Pair<Long, String>> = try {
        val a = JSONArray(reportsFile(context).readText())
        (0 until a.length()).map { a.getJSONObject(it) }.map { it.optLong("at") to it.optString("report") }.reversed()
    } catch (_: Exception) { emptyList() }

    fun auto(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("night_auto", false)

    /** Каждую ночь в окне для обработки опыта (Настройки → Энергопотребление): с экраном, если он не под паролем и телефон на зарядке. */
    fun setAuto(context: Context, on: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("night_auto", on).apply()
        PowerMode.schedule(context)
    }

    /**
     * В разрешённое время: обработка опыта и памяти (без экрана), а при «каждую ночь на зарядке» — и учёба на экране.
     * Не начинает вне окна и если режим питания не позволяет (заряд); в конце окна или при падении заряда — останавливается.
     */
    fun autoRun(context: Context, done: () -> Unit) {
        val app = context.applicationContext
        val wanted = PowerMode.processingOn(app) || auto(app)
        val (battery, charging) = PowerMode.battery(app)
        if (running || !wanted || !PowerMode.inWindowNow(app) || PowerMode.doneThisWindow(app) ||
            !PowerMode.allowProcessing(PowerMode.current(app), battery, charging)) { done(); return }
        scope.launch {
            val (from, to) = PowerMode.window(app)
            val guard = launch {
                val end = System.currentTimeMillis() + PowerMode.minutesLeft(PowerMode.nowMinute(), from, to) * 60_000L
                while (System.currentTimeMillis() < end) {
                    kotlinx.coroutines.delay(60_000L)
                    val (b, ch) = PowerMode.battery(app)
                    if (!PowerMode.allowProcessing(PowerMode.current(app), b, ch)) break
                }
                ScreenAgent.stop()
            }
            try {
                val km = app.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
                // С экраном — только если включено «каждую ночь на зарядке», телефон заряжается и экран не под паролем
                val ui = auto(app) && charging && AssistantAccessibilityService.instance != null && !km.isKeyguardLocked
                val report = if (ui) ScreenAgent.work(app, "🌙 Ночное обучение") { run(app, ui = true) } else run(app, ui = false)
                PowerMode.markDone(app)
                // Тихая обработка опыта — без сообщений (отчёт в Настройки → Самообучение); с экраном — утром отчёт
                if (ui || auto(app)) deliver(app, report)
            } catch (_: Exception) {} finally { guard.cancel(); done() }
        }
    }
}

class NightReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        NightTrainer.autoRun(context) { try { pending.finish() } catch (_: Exception) {} }
    }
}
