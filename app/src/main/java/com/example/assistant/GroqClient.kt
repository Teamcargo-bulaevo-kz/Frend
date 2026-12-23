package com.example.assistant

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/** Один вызов функции, который запросила модель. */
data class ToolCall(val id: String, val name: String, val arguments: JSONObject)

sealed class GroqResult {
    /** Модель просит выполнить одну или несколько функций; assistantMessage надо вернуть ей в историю. */
    data class FunctionCalls(
        val calls: List<ToolCall>,
        val assistantMessage: JSONObject
    ) : GroqResult()

    data class FinalText(val text: String) : GroqResult()
}

class GroqApiException(val code: Int, body: String) : Exception("Groq API error $code: $body")

class GroqClient(private val apiKey: String, private val appContext: android.content.Context? = null) {

    companion object {
        /** Сколько раз подряд потоковый ответ не удался (общий счётчик на всё приложение). */
        @Volatile private var streamFailures = 0
    }

    private fun promptContext(): PromptContext = appContext?.let { DeviceInfo.promptContext(it) } ?: PromptContext()

    private var cachedClient: OkHttpClient? = null
    private var cachedKey = ""

    /** Клиент переиспользуется (общий пул соединений) и пересоздаётся только при смене тайм-аутов в настройках. */
    private val client: OkHttpClient
        @Synchronized get() {
            val read = appContext?.let { AppSettings.int(it, AppSettings.REQUEST_TIMEOUT_S) } ?: 45
            val connect = appContext?.let { AppSettings.int(it, AppSettings.CONNECT_TIMEOUT_S) } ?: 30
            val key = "$connect/$read"
            cachedClient?.let { if (key == cachedKey) return it }
            return OkHttpClient.Builder()
                .connectTimeout(connect.toLong(), TimeUnit.SECONDS)
                .readTimeout(read.toLong(), TimeUnit.SECONDS)
                .build().also { cachedClient = it; cachedKey = key }
        }

    // Поиск в интернете есть только у моделей gpt-oss на Groq: он всегда идёт сюда
    private val searchRoutes = listOf("openai/gpt-oss-120b", "openai/gpt-oss-20b").map { ModelRoutes.Route(ModelRoutes.GROQ, it) }

    private fun url(r: ModelRoutes.Route) = ModelRouter.base(r.service).trimEnd('/') + "/chat/completions"
    private fun key(r: ModelRoutes.Route) = ModelRouter.key(r.service).ifBlank { if (r.service == ModelRoutes.GROQ) apiKey else "" }

    /** Короткий системный промпт (экономит токены). Собирается при каждом запросе, чтобы модель знала время. */
    fun systemPrompt(): String {
        val now = SimpleDateFormat("dd.MM.yyyy HH:mm, EEEE", Locale("ru")).format(Date())
        return AssistantPrompt.build(now, TimeZone.getDefault().id, promptContext())
    }

    /**
     * effort — глубина рассуждения модели ("low" для команд, "medium" для беседы, "high" для обдумывания), maxTokens — лимит ответа.
     * По глубине выбирается и модель ([ModelRoutes.roleFor]); role задаёт её прямо. Если у модели кончился лимит, она не отвечает
     * или не приняла запрос, тот же вопрос идёт к следующей в очереди.
     */
    suspend fun sendConversation(
        messages: JSONArray,
        tools: JSONArray?,
        effort: String? = null,
        maxTokens: Int? = null,
        onText: ((String) -> Unit)? = null,
        role: String? = null
    ): GroqResult = withContext(Dispatchers.IO) {
        val routes = ModelRouter.plan(role ?: ModelRoutes.roleFor(effort), ModelRoutes.lastMaker(messages))
        overRoutes(routes) { r, spoke ->
            val result = ask(r, messages, tools, effort, maxTokens, onText?.let { say -> { piece: String -> spoke(); say(piece) } })
            if (result is GroqResult.FinalText && result.text.isBlank()) null else result
        }
    }

    /**
     * Пробует модели по очереди. block возвращает null, если модель ответила пусто. Когда ответ уже начал звучать, к другой не переходим.
     */
    private suspend fun <T : Any> overRoutes(routes: List<ModelRoutes.Route>, block: suspend (ModelRoutes.Route, () -> Unit) -> T?): T {
        if (routes.isEmpty()) {
            if (!ModelRouter.any()) throw IllegalStateException("нет ключа ни одной модели: меню, «Модели ИИ»")
            val s = ModelRouter.nextIn() / 1000 + 1
            throw GroqApiException(429, "все модели отдыхают, try again in ${s}s")
        }
        refreshModels(routes.map { it.service }.distinct())
        val started = System.currentTimeMillis()
        var limit: GroqApiException? = null
        var last: Exception? = null
        var offline = 0
        for (r in routes.take(6)) {
            if (ModelRouter.asleep(r)) continue   // сервис не принял ключ на соседней модели: вторую не мучаем
            var spoke = false
            try {
                val out = block(r) { spoke = true }
                if (out != null) { ModelRouter.ok(r); return out }
                last = last ?: java.io.IOException("Модель ответила пусто")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: GroqApiException) {
                if (spoke) throw e
                if (e.code == 429 && limit == null) limit = e
                last = e
            } catch (e: Exception) {
                // Завис — минуту не ждём его в следующих вопросах
                if (e is java.net.SocketTimeoutException) ModelRouter.failed(r, 504, emptyMap(), "")
                if (spoke) throw e
                last = e
                // Два сервиса подряд недоступны — это нет интернета, а не они сломались
                if (e is java.net.UnknownHostException || e is java.net.ConnectException) { if (++offline >= 2) throw e }
            }
            if (System.currentTimeMillis() - started > 60_000L) break   // дольше ждать ответа нет смысла
        }
        throw limit ?: last ?: java.io.IOException("Модель не ответила")
    }

    /** Один вопрос одной модели. Не принял необязательные поля (400) — повтор без них. */
    private fun ask(r: ModelRoutes.Route, messages: JSONArray, tools: JSONArray?, effort: String?, maxTokens: Int?, onText: ((String) -> Unit)?): GroqResult {
        fun body(extras: Boolean) = ModelRoutes.body(r, messages, tools, effort, maxTokens, extras)
        val extras = effort != null || maxTokens != null
        fun <T> tolerant(send: (JSONObject) -> T): T = try { send(body(extras)) } catch (e: GroqApiException) {
            if (extras && e.code == 400 && !ModelRoutes.badKey(e.code, e.message.orEmpty())) send(body(false)) else throw e
        }
        // Быстрый голос: ответ приходит по кусочкам, первая фраза звучит раньше. Не вышло — обычный запрос.
        // Qwen может прислать размышления текстом: его не озвучиваем на ходу.
        if (onText != null && streamFailures < 2 && "qwen" !in r.model) {
            var got = false
            try {
                return tolerant { b -> stream(r, b) { got = true; onText(it) } }.also { streamFailures = 0 }
            } catch (e: GroqApiException) {
                throw e
            } catch (e: Exception) {
                if (got || e is java.net.UnknownHostException || e is java.net.ConnectException) throw e
                streamFailures++   // дважды подряд не вышло — дальше без потока, чтобы не терять время
            }
        }
        return tolerant { b -> parseResponse(r, execute(r, b)) }
    }

    /** Свежий список моделей сервиса, раз в сутки, в фоне: ответ его не ждёт. */
    private fun refreshModels(services: List<String>) {
        for (s in services) if (ModelRouter.modelsStale(s)) {
            ModelRouter.touchModels(s)
            Thread { try { ModelRouter.setModels(s, listModels(s)) } catch (_: Exception) {} }.start()
        }
    }

    /** Какие модели есть у сервиса (заодно проверка ключа). */
    fun listModels(service: String): List<String> {
        val req = Request.Builder().url(ModelRouter.base(service).trimEnd('/') + "/models").addHeader("Authorization", "Bearer ${ModelRouter.key(service)}").build()
        client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw GroqApiException(resp.code, raw)
            return ModelRoutes.parseModels(service, raw)
        }
    }

    /** Проверка ключа: список моделей и один короткий вопрос лучшей из них. Возвращает имя модели и время ответа. */
    suspend fun check(service: String): Pair<String, Long> = withContext(Dispatchers.IO) {
        if (service != ModelRoutes.CUSTOM) ModelRouter.setModels(service, listModels(service))
        ModelRouter.wake(service)
        val q = JSONArray().put(JSONObject().put("role", "user").put("content", "Ответь одним словом: готов"))
        val routes = ModelRouter.plan(ModelRoutes.SMART).filter { it.service == service }
        if (routes.isEmpty()) throw IllegalStateException("у сервиса нет подходящих бесплатных моделей")
        var at = System.currentTimeMillis()
        val model = overRoutes(routes) { r, _ -> at = System.currentTimeMillis(); ask(r, q, null, "low", 50, null); r.model }
        model to System.currentTimeMillis() - at
    }

    /** Потоковый запрос: текст отдаётся кусочками в onPiece, в конце — тот же результат, что и у обычного. */
    private fun stream(r: ModelRoutes.Route, body: JSONObject, onPiece: (String) -> Unit): GroqResult {
        body.put("stream", true)
        val request = Request.Builder()
            .url(url(r))
            .addHeader("Authorization", "Bearer ${key(r)}")
            .addHeader("Accept", "text/event-stream")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) {
                val raw = resp.body?.string().orEmpty()
                note(r, resp.headers, null, resp.code, raw)
                throw GroqApiException(resp.code, raw)
            }
            val asm = StreamAssembler()
            val source = resp.body?.source() ?: throw java.io.IOException("Пустой поток")
            while (!asm.done) {
                val line = source.readUtf8Line() ?: break
                asm.line(line)?.let { piece -> try { onPiece(piece) } catch (_: Exception) {} }
                asm.error?.let { throw java.io.IOException(it) }
            }
            note(r, resp.headers, asm.usageTokens?.toLong(), resp.code, "")
            val calls = asm.toolCalls()
            if (calls.isNotEmpty()) {
                return GroqResult.FunctionCalls(calls.map { (id, name, args) ->
                    ToolCall(id, name, try { JSONObject(args.ifBlank { "{}" }) } catch (_: Exception) { JSONObject() })
                }, asm.assistantMessage().put(ModelRoutes.MADE_BY, r.key))
            }
            return GroqResult.FinalText(ModelRoutes.clean(asm.content.toString()))
        }
    }

    /** Лимиты и потраченное — в учёт: очередь моделей, а для основной модели Groq ещё и ModelBudget. Ошибки учёта не мешают ответу. */
    private fun note(r: ModelRoutes.Route, headers: okhttp3.Headers, tokens: Long?, code: Int, errorBody: String) {
        try {
            val map = HashMap<String, String>()
            for (name in headers.names()) headers[name]?.let { map[name.lowercase()] = it }
            if (code !in 200..299) ModelRouter.failed(r, code, map, errorBody)
            val c = appContext ?: return
            if (r.key != ModelRouter.GROQ_MAIN) return
            val retry = if (code == 429) (ModelBudget.parseDuration(map["retry-after"]) ?: MusicTagger.retryDelayMs(errorBody)) else null
            ModelBudget.record(c, map, tokens, code, retry)
        } catch (_: Exception) {}
    }

    /**
     * Поиск свежей информации в интернете: встроенный инструмент browser_search моделей gpt-oss на Groq
     * (тот же ключ). Возвращает короткий ответ с названиями источников.
     */
    suspend fun webSearch(query: String): String {
        val system = AssistantPrompt.search(promptContext())
        return webAsk(system, query, 2000)
    }

    /**
     * Запрос с обязательным поиском в интернете. В system нужно попросить начать итоговый ответ со слова «ИТОГ:»;
     * возвращается текст после этого маркера.
     */
    suspend fun webAsk(system: String, user: String, maxTokens: Int): String = withContext(Dispatchers.IO) {
        if (key(searchRoutes[0]).isBlank()) throw IllegalStateException("для поиска в интернете нужен ключ Groq: меню, «Модели ИИ»")
        val routes = searchRoutes.filterNot { ModelRouter.asleep(it) }.ifEmpty { searchRoutes.take(1) }
        fun body(r: ModelRoutes.Route, extras: Boolean) = JSONObject().apply {
            put("model", r.model)
            put("messages", JSONArray()
                .put(JSONObject().put("role", "system").put("content", system + " Сейчас: " +
                    SimpleDateFormat("dd.MM.yyyy HH:mm", Locale("ru")).format(Date()) + " (${TimeZone.getDefault().id})."))
                .put(JSONObject().put("role", "user").put("content", user)))
            put("tools", JSONArray().put(JSONObject().put("type", "browser_search")))
            put("tool_choice", "required")
            if (extras) {
                put("reasoning_effort", "low")
                put("max_completion_tokens", maxTokens)
            }
        }
        fun search(r: ModelRoutes.Route) = try {
            execute(r, body(r, true))
        } catch (e: GroqApiException) {
            if (e.code == 400) execute(r, body(r, false)) else throw e
        }
        val response = try { search(routes[0]) } catch (e: GroqApiException) {
            // У большой модели кончился лимит — ищет младшая
            if (e.code == 429 && routes.size > 1) search(routes[1]) else throw e
        }
        val content = response.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
            ?.optString("content", "").orEmpty().trim()
        if (content.isEmpty()) return@withContext "Поиск ничего не вернул."
        // В content бывают выдержки из найденных страниц, а итог идёт после маркера
        val marker = content.lastIndexOf("ИТОГ:")
        (if (marker >= 0) content.substring(marker + 5) else content.takeLast(maxOf(1500, maxTokens / 2))).trim()
    }

    /** Распознаёт картинку (JPEG в base64) по заданию, например «перепиши весь текст». Если модель занята, спрашивает следующую. */
    suspend fun vision(imageBase64: String, task: String, maxTokens: Int = 3000): String = withContext(Dispatchers.IO) {
        val content = JSONArray()
            .put(JSONObject().put("type", "text").put("text", task))
            .put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$imageBase64")))
        val messages = JSONArray().put(JSONObject().put("role", "user").put("content", content))
        overRoutes(ModelRouter.plan(ModelRoutes.VISION)) { r, _ ->
            (ask(r, messages, null, "low", maxTokens, null) as? GroqResult.FinalText)?.text?.takeIf { it.isNotBlank() }
        }
    }

    private fun execute(r: ModelRoutes.Route, body: JSONObject): JSONObject {
        val requestBody = body.toString().toRequestBody("application/json".toMediaType())
        val request = Request.Builder()
            .url(url(r))
            .addHeader("Authorization", "Bearer ${key(r)}")
            .post(requestBody)
            .build()

        client.newCall(request).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                note(r, resp.headers, null, resp.code, raw)
                throw GroqApiException(resp.code, raw)
            }
            val json = JSONObject(raw)
            note(r, resp.headers, json.optJSONObject("usage")?.optLong("total_tokens", -1L)?.takeIf { it >= 0 }, resp.code, "")
            return json
        }
    }

    private fun parseResponse(r: ModelRoutes.Route, response: JSONObject): GroqResult {
        val choices = response.optJSONArray("choices") ?: JSONArray()
        if (choices.length() == 0) {
            return GroqResult.FinalText("")
        }
        val message = choices.getJSONObject(0).optJSONObject("message") ?: JSONObject()
        val toolCalls = message.optJSONArray("tool_calls")

        if (toolCalls != null && toolCalls.length() > 0) {
            val calls = mutableListOf<ToolCall>()
            for (i in 0 until toolCalls.length()) {
                val call = toolCalls.getJSONObject(i)
                val function = call.getJSONObject("function")
                val argsString = function.optString("arguments", "{}")
                val arguments = try {
                    JSONObject(argsString.ifBlank { "{}" })
                } catch (e: Exception) {
                    JSONObject()
                }
                calls += ToolCall(
                    id = call.optString("id").ifBlank { "call_$i" }.also { call.put("id", it) },
                    name = function.getString("name"),
                    arguments = arguments
                )
            }
            return GroqResult.FunctionCalls(calls, message.put(ModelRoutes.MADE_BY, r.key))
        }

        return GroqResult.FinalText(if (message.isNull("content")) "" else ModelRoutes.clean(message.optString("content", "")))
    }
}
