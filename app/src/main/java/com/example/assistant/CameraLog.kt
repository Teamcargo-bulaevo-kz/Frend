package com.example.assistant

import org.json.JSONArray
import org.json.JSONObject

/**
 * История камеры: что спрашивали и что ответила модель («Что это?», «Прочитать», свои вопросы).
 * Хранится строкой JSON в настройках, новые сверху, не больше [MAX] записей.
 */
object CameraLog {
    const val MAX = 40

    data class Entry(val at: Long, val question: String, val answer: String)

    fun parse(json: String?): List<Entry> = try {
        val arr = JSONArray(json ?: "[]")
        (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let { o -> Entry(o.optLong("at"), o.optString("q"), o.optString("a")).takeIf { it.answer.isNotBlank() } }
        }
    } catch (_: Exception) { emptyList() }

    fun add(json: String?, e: Entry, max: Int = MAX): String {
        val list = (listOf(e) + parse(json)).take(max)
        return JSONArray().apply { list.forEach { put(JSONObject().put("at", it.at).put("q", it.question).put("a", it.answer)) } }.toString()
    }

    fun remove(json: String?, at: Long): String =
        JSONArray().apply { parse(json).filter { it.at != at }.forEach { put(JSONObject().put("at", it.at).put("q", it.question).put("a", it.answer)) } }.toString()
}
