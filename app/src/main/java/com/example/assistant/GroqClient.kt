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

    private val model = "openai/gpt-oss-120b"
    private val endpoint = "https://api.groq.com/openai/v1/chat/completions"

    /** Короткий системный промпт (экономит токены). Собирается при каждом запросе, чтобы модель знала время. */
    fun systemPrompt(): String {
        val now = SimpleDateFormat("dd.MM.yyyy HH:mm, EEEE", Locale("ru")).format(Date())
        return AssistantPrompt.build(now, TimeZone.getDefault().id, promptContext())
    }

    /**
     * effort — глубина рассуждения модели ("low" для команд, "medium" для беседы), maxTokens — лимит ответа.
     * Если API не принял эти необязательные параметры (ошибка 400), запрос повторяется без них.
     */
    suspend fun sendConversation(
        messages: JSONArray,
        tools: JSONArray?,
        effort: String? = null,
        maxTokens: Int? = null,
        onText: ((String) -> Unit)? = null
    ): GroqResult = withContext(Dispatchers.IO) {
        fun body(withExtras: Boolean) = JSONObject().apply {
            put("model", model)
            put("messages", messages)
            if (tools != null && tools.length() > 0) {
                put("tools", tools)
                put("tool_choice", "auto")
            }
            if (withExtras) {
                if (effort != null) put("reasoning_effort", effort)
                if (maxTokens != null) put("max_completion_tokens", maxTokens)
            }
        }
        val extras = effort != null || maxTokens != null
        // Быстрый голос: ответ приходит по кусочкам, первая фраза звучит раньше. Не вышло — обычный запрос.
        if (onText != null && streamFailures < 2) {
            var got = false
            val streamed = try {
                stream(body(extras)) { got = true; onText(it) }
            } catch (e: GroqApiException) {
                if (e.code == 429 || e.code == 401) throw e
                if (extras && e.code == 400 && !got) {
                    try { stream(body(false)) { got = true; onText(it) } } catch (_: Exception) { null }
                } else null
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (got) throw e else null
            }
            if (streamed != null) { streamFailures = 0; return@withContext streamed }
            streamFailures++   // дважды подряд не вышло — дальше без потока, чтобы не терять время
        }
        try {
            parseResponse(execute(body(extras)))
        } catch (e: GroqApiException) {
            if (extras && e.code == 400) parseResponse(execute(body(false))) else throw e
        }
    }

    /** Потоковый запрос: текст отдаётся кусочками в onPiece, в конце — тот же результат, что и у обычного. */
    private fun stream(body: JSONObject, onPiece: (String) -> Unit): GroqResult {
        body.put("stream", true)
        val request = Request.Builder()
            .url(endpoint)
            .addHeader("Authorization", "Bearer $apiKey")
            .addHeader("Accept", "text/event-stream")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) {
                val raw = resp.body?.string().orEmpty()
                note(resp.headers, null, resp.code, raw)
                throw GroqApiException(resp.code, raw)
            }
            val asm = StreamAssembler()
            val source = resp.body?.source() ?: throw java.io.IOException("Пустой поток")
            while (!asm.done) {
                val line = source.readUtf8Line() ?: break
                asm.line(line)?.let { piece -> try { onPiece(piece) } catch (_: Exception) {} }
                asm.error?.let { throw java.io.IOException(it) }
            }
            note(resp.headers, asm.usageTokens?.toLong(), resp.code, "")
            val calls = asm.toolCalls()
            if (calls.isNotEmpty()) {
                return GroqResult.FunctionCalls(calls.map { (id, name, args) ->
                    ToolCall(id, name, try { JSONObject(args.ifBlank { "{}" }) } catch (_: Exception) { JSONObject() })
                }, asm.assistantMessage())
            }
            val text = asm.content.toString()
            return GroqResult.FinalText(if (text.isBlank()) "Пустой ответ от модели" else text)
        }
    }

    /** Лимиты и потраченное — в учёт (ModelBudget). Ошибки учёта не мешают ответу. */
    private fun note(headers: okhttp3.Headers, tokens: Long?, code: Int, errorBody: String) {
        val c = appContext ?: return
        try {
            val map = HashMap<String, String>()
            for (name in headers.names()) headers[name]?.let { map[name.lowercase()] = it }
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
        fun body(extras: Boolean) = JSONObject().apply {
            put("model", model)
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
        val response = try {
            execute(body(true))
        } catch (e: GroqApiException) {
            if (e.code == 400) execute(body(false)) else throw e
        }
        val content = response.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
            ?.optString("content", "").orEmpty().trim()
        if (content.isEmpty()) return@withContext "Поиск ничего не вернул."
        // В content бывают выдержки из найденных страниц, а итог идёт после маркера
        val marker = content.lastIndexOf("ИТОГ:")
        (if (marker >= 0) content.substring(marker + 5) else content.takeLast(maxOf(1500, maxTokens / 2))).trim()
    }

    /** Модели Groq, которые понимают картинки. Если первая недоступна, пробуем следующую. */
    // Быстрая модель первой: «что на экране» отвечает за 2–4 с; если она недоступна — запасная
    private val visionModels = listOf("meta-llama/llama-4-scout-17b-16e-instruct", "meta-llama/llama-4-maverick-17b-128e-instruct", "qwen/qwen3.8-27b")

    /** Распознаёт картинку (JPEG в base64) по заданию, например «перепиши весь текст». */
    suspend fun vision(imageBase64: String, task: String, maxTokens: Int = 3000): String = withContext(Dispatchers.IO) {
        var last: Exception? = null
        for (visionModel in visionModels) {
            try {
                val content = JSONArray()
                    .put(JSONObject().put("type", "text").put("text", task))
                    .put(JSONObject().put("type", "image_url").put("image_url",
                        JSONObject().put("url", "data:image/jpeg;base64,$imageBase64")))
                val body = JSONObject().apply {
                    put("model", visionModel)
                    put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", content)))
                    put("temperature", 0)
                    put("max_completion_tokens", maxTokens)
                }
                val message = execute(body).optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
                val text = message?.optString("content", "").orEmpty().trim()
                if (text.isNotEmpty()) return@withContext text
            } catch (e: Exception) {
                last = e
            }
        }
        throw last ?: IllegalStateException("Модель не вернула текст")
    }

    private fun execute(body: JSONObject): JSONObject {
        val requestBody = body.toString().toRequestBody("application/json".toMediaType())
        val request = Request.Builder()
            .url(endpoint)
            .addHeader("Authorization", "Bearer $apiKey")
            .post(requestBody)
            .build()

        client.newCall(request).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                note(resp.headers, null, resp.code, raw)
                throw GroqApiException(resp.code, raw)
            }
            val json = JSONObject(raw)
            note(resp.headers, json.optJSONObject("usage")?.optLong("total_tokens", -1L)?.takeIf { it >= 0 }, resp.code, "")
            return json
        }
    }

    private fun parseResponse(response: JSONObject): GroqResult {
        val choices = response.optJSONArray("choices") ?: JSONArray()
        if (choices.length() == 0) {
            return GroqResult.FinalText("Модель не вернула ответ")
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
                    id = call.getString("id"),
                    name = function.getString("name"),
                    arguments = arguments
                )
            }
            return GroqResult.FunctionCalls(calls, message)
        }

        val text = message.optString("content", "")
        return GroqResult.FinalText(if (text.isBlank()) "Пустой ответ от модели" else text)
    }
}
