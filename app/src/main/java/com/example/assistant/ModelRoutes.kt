package com.example.assistant

import org.json.JSONArray
import org.json.JSONObject

/**
 * Несколько моделей вместо одной: какая модель на какую просьбу, в каком порядке пробовать следующую,
 * сколько «отдыхать» той, у которой кончился лимит, и как подогнать запрос под сервис.
 * Все сервисы говорят на одном языке (OpenAI chat/completions). Чистый Kotlin, есть тесты.
 */
object ModelRoutes {

    const val GROQ = "groq"
    const val GEMINI = "gemini"
    const val OPENROUTER = "openrouter"
    const val CUSTOM = "custom"

    /** Команды и короткое: важна скорость. */
    const val FAST = "fast"
    /** Обычный разговор и вопросы. */
    const val GOOD = "good"
    /** Обдумывание, планы, «не то»: самая умная из доступных. */
    const val SMART = "smart"
    const val VISION = "vision"

    data class Service(val id: String, val title: String, val base: String, val keyUrl: String, val about: String)

    val services = listOf(
        Service(GEMINI, "Google Gemini", "https://generativelanguage.googleapis.com/v1beta/openai", "https://aistudio.google.com/apikey",
            "Умные модели Google: обдумывание, разговор, картинки. Ключ бесплатный, карта не нужна."),
        Service(GROQ, "Groq", "https://api.groq.com/openai/v1", "https://console.groq.com/keys",
            "Самый быстрый: команды и поиск в интернете."),
        Service(OPENROUTER, "OpenRouter", "https://openrouter.ai/api/v1", "https://openrouter.ai/keys",
            "Один ключ на много бесплатных моделей. Запасной, когда у других кончился лимит.")
    )

    fun service(id: String): Service? = services.firstOrNull { it.id == id }
    fun title(id: String) = service(id)?.title ?: "Свой сервис"

    /** Модель у сервиса. key — ключ для «отдыха» после отказа. */
    data class Route(val service: String, val model: String) { val key get() = "$service|$model" }

    fun roleFor(effort: String?): String = when (effort) { "high" -> SMART; "medium" -> GOOD; else -> FAST }

    // ---------------------------------------------------------------- какие модели есть

    private fun gemini(ids: Collection<String>, suffix: String): List<String> {
        val re = Regex("^gemini-(\\d+(?:\\.\\d+)?)-$suffix$")
        return ids.mapNotNull { id -> re.find(id)?.let { id to it.groupValues[1].toDouble() } }.sortedByDescending { it.second }.map { it.first }
    }

    private val geminiKnown = listOf("gemini-3.8-flash", "gemini-3.6-flash", "gemini-3.5-flash-lite", "gemini-3.1-flash-lite")
    private val groqKnown = listOf("openai/gpt-oss-120b", "qwen/qwen3.8-27b", "openai/gpt-oss-20b")
    private val routerWish = listOf("nemotron-3-ultra", "gemma-4-31b", "nemotron-3.5-super", "gemma-4-26b")
    private val routerKnown = listOf("nvidia/nemotron-3-ultra-550b-a55b:free", "google/gemma-4-31b-it:free", "nvidia/nemotron-3.5-super-vl:free")

    /**
     * Модели сервиса по ролям. available — что сервис сам сообщил (пусто — ещё не спрашивали, берём известные):
     * устаревшие модели отпадают, а новые версии Gemini подхватываются без обновления приложения.
     */
    fun models(service: String, available: Collection<String>, role: String, custom: String = ""): List<String> = when (service) {
        GEMINI -> {
            val ids = available.ifEmpty { geminiKnown }
            val flash = gemini(ids, "flash").take(3)
            val lite = gemini(ids, "flash-lite").take(2)
            when (role) {
                SMART -> flash.take(2) + lite.take(1)
                GOOD -> flash.drop(1).take(1) + lite + flash.take(1)
                VISION -> lite.take(1) + flash.take(2)
                else -> lite + flash.drop(1).take(1)
            }
        }
        GROQ -> {
            // Новая версия той же модели подхватится; ни одной знакомой — пробуем известные имена
            val ids = listOf("gpt-oss-120b", "qwen/", "gpt-oss-20b").mapNotNull { w -> available.filter { w in it }.maxOrNull() }.ifEmpty { groqKnown }
            if (role == VISION) ids.filter { "qwen" in it } else ids
        }
        OPENROUTER -> {
            val free = available.filter { it.endsWith(":free") }
            val list = if (free.isEmpty()) routerKnown else routerWish.mapNotNull { w -> free.firstOrNull { w in it } }.ifEmpty { free.take(2) }
            if (role == VISION) list.filter { "gemma" in it || "-vl" in it }.take(2) else list.take(2)
        }
        else -> if (custom.isBlank() || role == VISION) emptyList() else listOf(custom.trim())
    }

    // ---------------------------------------------------------------- очередь

    /** Порядок сервисов для роли: быстрые команды — Groq, разговор и обдумывание — Gemini. */
    private fun order(role: String) = when (role) {
        SMART -> listOf(GEMINI, OPENROUTER, GROQ, CUSTOM)
        GOOD -> listOf(GEMINI, GROQ, OPENROUTER, CUSTOM)
        VISION -> listOf(GEMINI, GROQ, OPENROUTER)
        else -> listOf(GROQ, GEMINI, OPENROUTER, CUSTOM)
    }

    /**
     * Какие модели пробовать и в каком порядке.
     * keys — сервисы с ключом; main — «главный» сервис по выбору пользователя (или пусто);
     * resting — до какого времени отдыхает модель или весь сервис; prefer — кто начал этот разговор с функциями, тот и продолжает.
     */
    fun plan(role: String, keys: Set<String>, available: Map<String, Collection<String>>, main: String, custom: String,
             resting: Map<String, Long>, now: Long, prefer: String? = null): List<Route> {
        val services = order(role).filter { it in keys }.sortedByDescending { it == main }
        val lists = services.map { s -> models(s, available[s].orEmpty(), role, custom).map { Route(s, it) } }
        // Сначала лучшая модель каждого сервиса, потом запасные: отказ одного сервиса не съедает время на его же вторую модель
        val all = ArrayList<Route>()
        for (i in 0 until (lists.maxOfOrNull { it.size } ?: 0)) lists.forEach { l -> l.getOrNull(i)?.let { all += it } }
        // Запасной OpenRouter с малым дневным лимитом на простое не тратим, пока есть кому ответить
        val sorted = all.distinct().sortedBy { if (it.service == OPENROUTER && role != SMART && main != OPENROUTER) 1 else 0 }
        val ready = sorted.filter { (resting[it.key] ?: 0L) <= now && (resting[it.service] ?: 0L) <= now }
        // Начатый разговор с функциями продолжает та же модель, даже если для этой роли её нет в списке
        val same = prefer?.split('|', limit = 2)?.takeIf { it.size == 2 && it[0] in keys }?.let { Route(it[0], it[1]) }
            ?.takeIf { (resting[it.key] ?: 0L) <= now && (resting[it.service] ?: 0L) <= now }
        return if (same == null) ready else listOf(same) + ready.filter { it != same }
    }

    // ---------------------------------------------------------------- отказы

    /** Сколько отдыхать после отказа. all — отдыхает весь сервис (плохой ключ), а не одна модель. */
    data class Rest(val ms: Long, val all: Boolean = false)

    fun badKey(code: Int, body: String): Boolean {
        val b = body.lowercase()
        return code == 401 || code == 403 || code == 400 && ("api key" in b || "api_key" in b)
    }

    fun rest(service: String, code: Int, headers: Map<String, String>, body: String, now: Long, untilDailyReset: Long): Rest? {
        val b = body.lowercase()
        val retry = ModelBudget.parseDuration(headers["retry-after"])
            ?: Regex("\"retrydelay\"\\s*:\\s*\"([0-9.]+s)\"").find(b)?.let { ModelBudget.parseDuration(it.groupValues[1]) }
            ?: Regex("try again in ([0-9hms.]+)").find(b)?.let { ModelBudget.parseDuration(it.groupValues[1].trimEnd('.')) }
        return when {
            badKey(code, body) -> Rest(HOUR, all = true)
            code == 402 -> Rest(12 * HOUR, all = true)
            code == 429 -> {
                val daily = listOf("perday", "per day", "per-day", "(rpd)", "(tpd)").any { it in b }
                val none = Regex("limit:\\s*0(?!\\d)").containsMatchIn(b)   // эта модель на бесплатном тарифе недоступна
                val resetAt = headers["x-ratelimit-reset"]?.trim()?.toLongOrNull()?.takeIf { it > now }
                when {
                    none -> Rest(24 * HOUR)
                    // У OpenRouter дневной лимит общий на все бесплатные модели
                    daily -> Rest(resetAt?.let { it - now } ?: retry?.takeIf { it > 60_000L } ?: if (service == GEMINI) untilDailyReset else HOUR, all = service == OPENROUTER)
                    else -> Rest((retry ?: 30_000L).coerceIn(1_000L, 24 * HOUR))
                }
            }
            // OpenRouter: бесплатные модели не разрешены в настройках приватности
            dataPolicy(body) -> Rest(10 * 60_000L, all = true)
            code == 404 || "decommissioned" in b || "model_not_found" in b -> Rest(24 * HOUR)
            code >= 500 -> Rest(60_000L)
            else -> null
        }
    }

    private const val HOUR = 3_600_000L

    fun dataPolicy(body: String) = "data policy" in body.lowercase()

    // ---------------------------------------------------------------- запрос под сервис

    /** Отметка в сообщении с вызовом функций: какая модель его сделала. В сеть не уходит. */
    const val MADE_BY = "_by"

    fun lastMaker(messages: JSONArray): String? {
        for (i in messages.length() - 1 downTo 0) messages.optJSONObject(i)?.optString(MADE_BY, "")?.takeIf { it.isNotBlank() }?.let { return it }
        return null
    }

    /**
     * Сообщения под конкретную модель: чужие служебные поля убираются (другой сервис их не примет),
     * системные собираются в одно (кроме Groq), для Gemini добавляется подпись вызова функции и имя функции в результате.
     */
    fun adapt(messages: JSONArray, route: Route): JSONArray {
        val list = ArrayList<JSONObject>()
        val names = HashMap<String, String>()
        for (i in 0 until messages.length()) {
            val src = messages.optJSONObject(i) ?: continue
            val calls = src.optJSONArray("tool_calls")
            val own = src.optString(MADE_BY, "") == route.key
            val o = JSONObject()
            val keep = if (own) src.keys().asSequence().filter { it != MADE_BY }.toList() else listOf("role", "content", "tool_calls", "tool_call_id", "name")
            for (k in keep) if (src.has(k)) o.put(k, src.get(k))
            if (calls != null && calls.length() > 0) {
                val out = JSONArray()
                for (j in 0 until calls.length()) {
                    val c = calls.optJSONObject(j) ?: continue
                    val f = c.optJSONObject("function") ?: JSONObject()
                    names[c.optString("id")] = f.optString("name")
                    val n = if (own) JSONObject(c.toString()) else JSONObject().put("id", c.optString("id")).put("type", "function")
                        .put("function", JSONObject().put("name", f.optString("name")).put("arguments", f.optString("arguments", "{}").ifBlank { "{}" }))
                    // Подпись нужна только первому вызову; для чужого — разрешённая Google заглушка
                    if (route.service == GEMINI && j == 0 && !n.has("extra_content"))
                        n.put("extra_content", JSONObject().put("google", JSONObject().put("thought_signature", "skip_thought_signature_validator")))
                    out.put(n)
                }
                o.put("tool_calls", out)
                if (route.service != GROQ && (o.isNull("content") || o.optString("content").isEmpty())) o.remove("content")
            }
            if (o.optString("role") == "tool" && o.optString("content").isBlank()) o.put("content", "готово")
            if (route.service == GEMINI && o.optString("role") == "tool" && !o.has("name"))
                names[o.optString("tool_call_id")]?.takeIf { it.isNotBlank() }?.let { o.put("name", it) }
            list += o
        }
        val result = JSONArray()
        if (route.service == GROQ) { list.forEach { result.put(it) }; return result }
        val system = list.filter { it.optString("role") == "system" }.joinToString("\n\n") { it.optString("content") }
        if (system.isNotBlank()) result.put(JSONObject().put("role", "system").put("content", system))
        list.filter { it.optString("role") != "system" }.forEach { result.put(it) }
        // Одни указания без реплики — часть сервисов откажет
        if (result.length() == 1 && system.isNotBlank()) result.getJSONObject(0).put("role", "user")
        return result
    }

    /** Gemini не принимает пустой список параметров: у функций без параметров его убираем. */
    fun plainTools(tools: JSONArray): JSONArray = JSONArray().apply {
        for (i in 0 until tools.length()) {
            val t = JSONObject(tools.getJSONObject(i).toString())
            val f = t.optJSONObject("function")
            val p = f?.optJSONObject("parameters")
            if (f != null && p != null) {
                if ((p.optJSONObject("properties")?.length() ?: 0) == 0) f.remove("parameters")
                else if (p.optJSONArray("required")?.length() == 0) p.remove("required")
            }
            put(t)
        }
    }

    /** Тело запроса. extras = false — без необязательных полей (сервис их не принял). */
    fun body(route: Route, messages: JSONArray, tools: JSONArray?, effort: String?, maxTokens: Int?, extras: Boolean): JSONObject = JSONObject().apply {
        put("model", route.model)
        put("messages", adapt(messages, route))
        if (tools != null && tools.length() > 0) { put("tools", if (route.service == GEMINI) plainTools(tools) else tools); put("tool_choice", "auto") }
        if (!extras) return@apply
        val qwen = "qwen" in route.model
        when (route.service) {
            GROQ -> {
                if (qwen) put("reasoning_format", "hidden") else if (effort != null) put("reasoning_effort", effort)
                // У Qwen размышления длиннее и входят в лимит ответа
                if (maxTokens != null) put("max_completion_tokens", if (qwen) maxTokens + 2000 else maxTokens)
            }
            else -> {
                if (effort != null) { if (route.service == OPENROUTER) put("reasoning", JSONObject().put("effort", effort)) else if (route.service == GEMINI) put("reasoning_effort", effort) }
                // Размышления входят в лимит: даём запас, иначе ответ оборвётся на полуслове
                if (maxTokens != null) put("max_tokens", maxTokens + when (effort) { "high" -> 8000; "medium" -> 4000; else -> 2000 })
            }
        }
    }

    /** Некоторые модели пишут размышления прямо в ответ. */
    fun clean(text: String): String = text.replace(Regex("(?s)^\\s*<think>.*?</think>"), "").trim()

    // ---------------------------------------------------------------- список моделей и подписи

    /** Имена моделей из ответа /models. У OpenRouter берём только бесплатные и умеющие вызывать функции. */
    fun parseModels(service: String, json: String): List<String> = try {
        val a = JSONObject(json).optJSONArray("data") ?: JSONArray()
        (0 until a.length()).mapNotNull { a.optJSONObject(it) }.filter { o ->
            if (service != OPENROUTER) true else {
                val p = o.optJSONArray("supported_parameters")
                o.optString("id").endsWith(":free") && (p == null || (0 until p.length()).any { p.optString(it) == "tools" })
            }
        }.map { it.optString("id").removePrefix("models/") }.filter { it.isNotBlank() }
    } catch (_: Exception) { emptyList() }

    /** «gemini-3.8-flash» → «Gemini 3.8 Flash». */
    fun nice(model: String): String {
        val m = model.substringAfterLast('/').removeSuffix(":free")
        return m.split('-').joinToString(" ") { w -> if (w == "gpt") "GPT" else if (w == "oss") "OSS" else w.replaceFirstChar { it.uppercase() } }
    }

    /** Ключ из буфера: без пробелов, кавычек и случайного «Bearer». null — на ключ не похоже. */
    fun cleanKey(raw: String): String? {
        val k = raw.trim().trim('"', '\'', '«', '»').removePrefix("Bearer ").trim()
        return k.takeIf { it.length in 16..400 && it.all { c -> c.code in 33..126 } && "://" !in it }
    }

    /** Чей это ключ по началу; null — не узнал (тогда решает проверка). */
    fun keyOwner(key: String): String? = when {
        key.startsWith("gsk_") -> GROQ
        key.startsWith("sk-or-") -> OPENROUTER
        key.startsWith("AIza") -> GEMINI
        else -> null
    }

    /** Адрес своего сервиса: только https, без хвоста /chat/completions. */
    fun cleanBase(raw: String): String? {
        val u = raw.trim().trimEnd('/').removeSuffix("/chat/completions").trimEnd('/')
        return u.takeIf { Regex("^https://[A-Za-z0-9.-]+\\.[A-Za-z]{2,}(:\\d+)?(/[A-Za-z0-9._/-]*)?$").matches(it) }
    }
}
