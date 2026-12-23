package com.example.assistant

import org.json.JSONArray
import org.json.JSONObject

/**
 * Потоковый ответ модели (stream = true, строки «data: {…}»): собирает текст и вызовы функций по кусочкам.
 * Формат совместим с OpenAI: choices[0].delta.content и choices[0].delta.tool_calls[index].
 * Чистый Kotlin, есть тесты.
 */
class StreamAssembler {

    private class CallBuf { var id = ""; var name = ""; val args = StringBuilder(); var extra: JSONObject? = null }

    val content = StringBuilder()
    private val calls = java.util.TreeMap<Int, CallBuf>()
    private val alias = HashMap<Int, Int>()

    /** Токены за запрос, если модель прислала usage в последнем куске. */
    var usageTokens: Int? = null
        private set
    var done = false
        private set
    var error: String? = null
        private set

    /** Одна строка потока. Возвращает новый кусок текста ответа (или null). */
    fun line(raw: String): String? {
        val s = raw.trim()
        if (!s.startsWith("data:")) return null
        val payload = s.removePrefix("data:").trim()
        if (payload.isEmpty()) return null
        if (payload == "[DONE]") { done = true; return null }
        val obj = try { JSONObject(payload) } catch (_: Exception) { return null }
        obj.optJSONObject("error")?.let { error = it.optString("message", it.toString()); return null }
        usage(obj.optJSONObject("usage") ?: obj.optJSONObject("x_groq")?.optJSONObject("usage"))
        val choice = obj.optJSONArray("choices")?.optJSONObject(0) ?: return null
        val delta = choice.optJSONObject("delta") ?: return null
        delta.optJSONArray("tool_calls")?.let { arr ->
            for (i in 0 until arr.length()) {
                val c = arr.optJSONObject(i) ?: continue
                var n = c.optInt("index", i)
                // Новый вызов под тем же номером (так делает Gemini): другой id — отдельный вызов
                val id = c.optString("id", "")
                val same = calls.entries.firstOrNull { id.isNotEmpty() && it.value.id == id }?.key
                if (same != null) n = same
                else if (id.isNotEmpty() && calls[n]?.id.orEmpty().isNotEmpty()) n = calls.lastKey() + 1
                else if (id.isEmpty()) alias[n]?.let { n = it }
                alias[c.optInt("index", i)] = n
                val buf = calls.getOrPut(n) { CallBuf() }
                c.optJSONObject("extra_content")?.let { buf.extra = it }
                c.optString("id", "").takeIf { it.isNotEmpty() }?.let { buf.id = it }
                c.optJSONObject("function")?.let { f ->
                    f.optString("name", "").takeIf { it.isNotEmpty() }?.let { buf.name = it }
                    if (f.has("arguments") && !f.isNull("arguments")) buf.args.append(f.optString("arguments", ""))
                }
            }
        }
        if (!delta.has("content") || delta.isNull("content")) return null
        val piece = delta.optString("content", "")
        if (piece.isEmpty()) return null
        content.append(piece)
        return piece
    }

    private fun usage(u: JSONObject?) {
        if (u == null) return
        val t = u.optInt("total_tokens", -1)
        if (t >= 0) usageTokens = t
    }

    /** Вызовы функций: (id, имя, аргументы JSON-строкой). Без имени не считаем. */
    fun toolCalls(): List<Triple<String, String, String>> =
        calls.entries.filter { it.value.name.isNotBlank() }.map { (i, b) -> Triple(b.id.ifBlank { "call_$i" }, b.name, b.args.toString()) }

    /** Сообщение ассистента для истории (его надо вернуть модели вместе с результатами функций). */
    fun assistantMessage(): JSONObject = JSONObject().apply {
        put("role", "assistant")
        put("content", if (content.isEmpty()) JSONObject.NULL else content.toString())
        val list = toolCalls()
        if (list.isNotEmpty()) put("tool_calls", JSONArray().apply {
            val extras = calls.values.filter { it.name.isNotBlank() }.map { it.extra }
            list.forEachIndexed { i, (id, name, args) ->
                put(JSONObject().put("id", id).put("type", "function")
                    .put("function", JSONObject().put("name", name).put("arguments", args.ifBlank { "{}" }))
                    // Подпись размышлений Gemini: без неё следующий шаг с функциями не примут
                    .apply { extras.getOrNull(i)?.let { put("extra_content", it) } })
            }
        })
    }
}

/**
 * Быстрый голосовой отклик: пока модель дописывает ответ, первая законченная фраза уже звучит.
 * Схемы, таблицы и код не озвучиваются заранее. Остаток договаривается после ([remainder]).
 * Чистый Kotlin, есть тесты.
 */
class EarlySpeech(private val minChars: Int = 25, private val maxWait: Int = 400) {

    private val buf = StringBuilder()
    var first: String? = null
        private set
    var blocked = false
        private set

    /** Новый кусок текста. Возвращает первую фразу один раз, когда она готова. */
    fun feed(piece: String): String? {
        if (first != null || blocked) return null
        buf.append(piece)
        val s = buf.toString()
        val lead = s.trimStart()
        if (lead.isEmpty()) return null
        if (lead[0] in "`{|<[" || s.contains("```") || s.contains('|')) { blocked = true; return null }
        val end = sentenceEnd(s, minChars)
        if (end < 0) {
            if (s.length > maxWait) blocked = true   // слишком длинная фраза без точки: скажем целиком в конце
            return null
        }
        val sentence = s.substring(0, end + 1).trim()
        first = sentence
        return sentence
    }

    companion object {
        private val shortWord = Regex("(?:^|[\\s(])([\\p{L}]{1,2})$")

        /** Индекс конца первой фразы: «.», «!», «?», «…» с пробелом после, или перевод строки. -1 — ещё не готово. */
        fun sentenceEnd(s: String, minChars: Int = 25): Int {
            for (i in s.indices) {
                val c = s[i]
                val next = s.getOrNull(i + 1) ?: return -1   // после знака ещё ничего не пришло: может быть «т.д.» или «3.5»
                if (c == '\n') {
                    if (s.substring(0, i).trim().length >= minChars) return i
                    continue
                }
                if (c !in ".!?…" || !next.isWhitespace()) continue
                val head = s.substring(0, i)
                if (head.trim().length < minChars) continue
                if (c == '.') {
                    val prev = head.lastOrNull()
                    if (prev != null && prev.isDigit()) continue                       // «1.», «в 2025.»
                    if (shortWord.find(head)?.groupValues?.get(1)?.let { it[0].isLowerCase() } == true) continue   // «т. е.», «г.», «ул.»
                }
                return i
            }
            return -1
        }

        private fun flat(t: String) = t.replace(Regex("\\s+"), " ").trim()

        /** Что осталось договорить после уже сказанной фразы. null — сказанное не совпало с ответом, говорить заново. */
        fun remainder(spokenFull: String, early: String): String? {
            val a = flat(spokenFull)
            val e = flat(early)
            if (e.isEmpty()) return null
            if (!a.lowercase().startsWith(e.lowercase())) return null
            return a.substring(e.length).trim()
        }
    }
}
