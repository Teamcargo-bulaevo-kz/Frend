package com.example.assistant

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * «Изучи приложение Telegram» / «изучи все приложения»: ассистент сам открывает приложение, смотрит главный экран,
 * по очереди заходит во вкладки и разделы (только смотрит — ничего не отправляет, не удаляет, не звонит и не платит),
 * возвращается назад и составляет карту: какие экраны и кнопки есть. Потом Groq по карте пишет, что приложение умеет,
 * и 4–8 готовых сценариев с фразами запуска — дальше ими можно пользоваться сразу, а неудачный шаг сценарий сам
 * починит при первом запуске. Изученное — в Assistant/Приложения и в базе знаний.
 */
object AppLearner {

    private const val MAX_SCREENS = 7

    /** Элемент похож на переход (вкладка, пункт меню), а не на действие. Чистая логика, тесты. */
    fun navigable(label: String, role: String): Boolean {
        val l = TextMatch.normalize(label)
        if (l.isBlank() || l.length > 28 || role.startsWith("поле")) return false
        if (AgentScript.risky(label, "")) return false
        val danger = listOf("позвон", "звонок", "вызов", "call", "камер", "запис", "сним", "фото", "видеозв", "выйти", "выход", "log out", "удал", "очист",
            "отправ", "send", "купить", "оплат", "подписаться", "subscribe", "follow", "лайк", "like", "нрав", "поделит", "share", "новый чат", "создать", "new")
        return danger.none { l.contains(it) }
    }

    /** Карта экранов → короткий текст для модели и подсказок агенту. */
    fun mapText(screens: List<Pair<String, List<String>>>): String =
        screens.joinToString("; ") { (name, labels) -> "$name: ${labels.take(18).joinToString(", ")}" }

    suspend fun learn(context: Context, appName: String): String {
        val service = AssistantAccessibilityService.instance
            ?: return "Нужна служба специальных возможностей «Assistant» (или «Выдать все разрешения через Shizuku»)."
        val app = context.applicationContext
        val (label, pkg) = ScreenActions.findApp(app, appName) ?: return "Не нашёл приложение «$appName» на телефоне."
        if (AppCatalog.isSensitive(app, pkg, label)) return "«$label» — защищённое приложение (деньги, пароли или документы). Его я не изучаю и не трогаю."
        return ScreenAgent.work(app, "Изучаю «$label»") { explore(app, service, label, pkg) }
    }

    private suspend fun snapshot(s: AssistantAccessibilityService): List<AssistantAccessibilityService.UiNode> =
        withContext(Dispatchers.Main) { s.interactiveNodes(60) }

    private suspend fun explore(context: Context, s: AssistantAccessibilityService, label: String, pkg: String): String {
        ScreenAgent.status("🔎 Изучаю «$label»: открываю")
        withContext(Dispatchers.Main) { PhoneActions.openApp(context, label) }
        delay(3000)
        if (withContext(Dispatchers.Main) { s.currentPackage() } != pkg) { delay(2000) }
        if (withContext(Dispatchers.Main) { s.currentPackage() } != pkg) return "Не получилось открыть «$label» — попробуй открыть его и сказать «изучи это приложение»."
        val main = snapshot(s)
        val screens = ArrayList<Pair<String, List<String>>>()
        screens += "Главный экран" to main.map { it.label }
        val candidates = main.filter { navigable(it.label, it.role) }
            // вкладки внизу и вверху экрана — первыми
            .sortedBy { if (it.role == "вкладка") 0 else 1 }.map { it.label }.distinct().take(MAX_SCREENS)
        for ((i, target) in candidates.withIndex()) {
            if (ScreenAgent.stopped()) break
            ScreenAgent.status("🔎 «$label»: смотрю «$target» (${i + 1} из ${candidates.size})")
            val clicked = withContext(Dispatchers.Main) { s.clickText(target).startsWith("Нажал") }
            if (!clicked) continue
            delay(1800)
            val nowPkg = withContext(Dispatchers.Main) { s.currentPackage() }
            if (nowPkg == pkg) screens += target to snapshot(s).map { it.label }.filter { it != target }
            // назад к главному экрану (или открыть заново, если ушли из приложения)
            withContext(Dispatchers.Main) { s.globalAction("back") }
            delay(1200)
            if (withContext(Dispatchers.Main) { s.currentPackage() } != pkg) {
                withContext(Dispatchers.Main) { PhoneActions.openApp(context, label) }; delay(2500)
            }
        }
        val map = mapText(screens)
        ScreenAgent.status("🧠 «$label»: составляю сценарии")
        var about = ""; var functions = emptyList<String>(); var made = 0
        if (BuildConfig.GROQ_API_KEY.isNotBlank()) {
            val known = AppCatalog.describe(context, pkg, label).orEmpty()
            val prompt = "Ассистент в Android-телефоне изучил приложение «$label» ($pkg). ${if (known.isNotBlank()) "Уже известно: $known. " else ""}" +
                "Карта экранов (экран: кнопки): $map\n" +
                "Напиши по-русски: about — что это за приложение (1–2 предложения); functions — 5–10 полезных функций; " +
                "scenarios — 4–8 полезных сценариев, которые пользователь будет просить голосом. Каждый: name (коротко, начни с «$label: »), " +
                "goal, triggers (5–8 фраз; место для слов — {x}, например «найди в $label {x}»), steps — шаги: " +
                "{\"action\":\"open_app\",\"text\":\"$label\"}, {\"action\":\"tap\",\"text\":\"надпись с карты\",\"alts\":[\"другие варианты\"]}, type {text}, enter, send, scroll {dir}, swipe {dir}, wait {sec}, read, " +
                "task {text} — сложный шаг словами. Только надписи с карты. Никаких оплат, удалений и выходов из аккаунта. " +
                "Ответь ТОЛЬКО JSON {\"about\":\"…\",\"functions\":[…],\"scenarios\":[{\"name\":\"…\",\"goal\":\"…\",\"triggers\":[…],\"steps\":[…]}]}"
            val text = try {
                (GroqClient(BuildConfig.GROQ_API_KEY, context).sendConversation(
                    JSONArray().put(JSONObject().put("role", "user").put("content", prompt)), null, effort = "low", maxTokens = 3500) as? GroqResult.FinalText)?.text.orEmpty()
            } catch (_: Exception) { "" }
            parse(text)?.let { r ->
                about = r.about; functions = r.functions
                r.scenarios.forEach { sc ->
                    if (sc.steps.none { st -> st.action == "tap" && AgentScript.risky(st.text, "") }) {
                        ScreenAgent.saveScript(context, sc.name, sc.goal, sc.steps, sc.phrases + sc.name, expanded = true, auto = true); made++
                    }
                }
            }
        }
        AppCatalog.learnedFile(context, pkg).writeText(JSONObject().put("label", label).put("package", pkg).put("about", about)
            .put("functions", JSONArray(functions)).put("map", map).put("learned", System.currentTimeMillis()).toString(2))
        try { OfflineBrain.addFact(context, "Приложение $label", (about.ifBlank { "Изучено ассистентом." }) +
            (if (functions.isNotEmpty()) " Умеет: ${functions.joinToString(", ")}." else "") + " Экраны: ${map.take(600)}", "изучено") } catch (_: Exception) {}
        withContext(Dispatchers.Main) { s.globalAction("home") }
        return "Изучил «$label»: экранов ${screens.size}" + (if (made > 0) ", сделал сценариев: $made" else "") + ". " +
            (if (about.isNotBlank()) about else "Без интернета — запомнил только карту экранов.") +
            (if (functions.isNotEmpty()) VisualSpec.block(VisualSpec.listJson("«$label» умеет", "check", functions.map { Visual.Item(it, done = true) })) else "")
    }

    data class Learned(val about: String, val functions: List<String>, val scenarios: List<AgentScript.Similar>)

    /** Ответ модели про приложение. Чистая логика, тесты. */
    fun parse(text: String): Learned? {
        val start = text.indexOf('{'); val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return try {
            val o = JSONObject(text.substring(start, end + 1))
            val fn = o.optJSONArray("functions")?.let { a -> (0 until a.length()).map { a.optString(it).trim() }.filter { it.isNotBlank() } }.orEmpty().take(12)
            val sc = o.optJSONArray("scenarios")?.let { a ->
                (0 until a.length()).mapNotNull { i ->
                    val x = a.optJSONObject(i) ?: return@mapNotNull null
                    val steps = AgentScript.parseSteps(x.optJSONArray("steps"), 0)
                    val name = x.optString("name").trim()
                    if (name.isBlank() || steps.isEmpty()) null
                    else AgentScript.Similar(name.take(60), x.optString("goal", name), x.optJSONArray("triggers")?.let { t -> (0 until t.length()).map { t.optString(it).trim().lowercase() }.filter { it.length in 2..80 } }.orEmpty(), steps)
                }.take(8)
            }.orEmpty()
            Learned(o.optString("about").trim(), fn, sc)
        } catch (_: Exception) { null }
    }

    /** «Изучи все приложения»: самые нужные незащищённые и ещё не изученные (до 8 за раз). */
    suspend fun learnAll(context: Context): String {
        val app = context.applicationContext
        val skipSystem = setOf("com.android.settings", "com.android.vending", "com.miui.securitycenter", "com.android.camera", "com.miui.cleanmaster")
        val list = AppCatalog.installed(app).filter { !it.sensitive && !it.learned && it.pkg !in skipSystem }
        val order = try { UsageRank.top(app) } catch (_: Exception) { emptyList() }
        val picked = list.sortedBy { a -> order.indexOf(a.pkg).let { if (it < 0) 999 else it } }.take(8)
        if (picked.isEmpty()) return "Все приложения уже изучены (защищённые — банки, кошельки, пароли — я не трогаю)."
        val results = ArrayList<String>()
        for (a in picked) {
            if (ScreenAgent.stopped()) break
            results += try { learn(app, a.label).substringBefore('.') } catch (e: Exception) { "${a.label}: ${e.message}" }
        }
        return "Изучил приложений: ${results.size}.\n" + results.joinToString("\n") { "• $it" } +
            "\nСкажи «изучи все приложения» ещё раз — продолжу с остальными."
    }
}

/** Самые используемые приложения за неделю (если есть доступ к истории использования). */
object UsageRank {
    fun top(context: Context): List<String> {
        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as android.app.usage.UsageStatsManager
        val now = System.currentTimeMillis()
        return usm.queryUsageStats(android.app.usage.UsageStatsManager.INTERVAL_WEEKLY, now - 7 * 86_400_000L, now)
            .orEmpty().sortedByDescending { it.totalTimeInForeground }.map { it.packageName }.distinct()
    }
}
