package com.example.assistant

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Выводы из опыта с голосами «за» и «против» (как в ExpeL: агент сравнивает удачи и неудачи и правит свой
 * список выводов операциями ДОБАВИТЬ / ЗА / ПРОТИВ / УТОЧНИТЬ). Новый вывод начинает с 2 голосов; подтвердился —
 * +1, опроверг себя — −1, дошёл до нуля — забыт. Сильные выводы идут модели первыми. Сами правила — те же,
 * что «Правила, которые он вывел сам» в настройках. Чистая логика — здесь же, есть тесты.
 */
object Insights {

    data class Op(val op: String, val n: Int, val text: String)

    const val START_VOTES = 2
    private const val MAX_VOTES = 10
    private const val MAX_RULES = 40

    fun parseOps(text: String): List<Op> {
        val s = text.indexOf('{'); val e = text.lastIndexOf('}')
        if (s < 0 || e <= s) return emptyList()
        return try {
            val a = JSONObject(text.substring(s, e + 1)).optJSONArray("ops") ?: return emptyList()
            (0 until a.length()).mapNotNull { a.optJSONObject(it) }.mapNotNull { o ->
                val op = o.optString("op").lowercase().trim()
                if (op !in setOf("add", "upvote", "downvote", "edit")) null
                else Op(op, o.optInt("n", 0), o.optString("text").trim().take(200))
            }.take(10)
        } catch (_: Exception) { emptyList() }
    }

    /** Применить операции к списку (правило, голоса). n — номер правила с 1. Чистая логика. */
    fun apply(rules: List<Pair<String, Int>>, ops: List<Op>): List<Pair<String, Int>> {
        val list = rules.toMutableList()
        for (o in ops) {
            val i = o.n - 1
            when (o.op) {
                "add" -> if (o.text.length >= 8 && list.none { TextMatch.similarity(TextMatch.normalize(it.first), TextMatch.normalize(o.text)) > 0.85 }) list += o.text to START_VOTES
                "upvote" -> if (i in list.indices) list[i] = list[i].first to (list[i].second + 1).coerceAtMost(MAX_VOTES)
                "downvote" -> if (i in list.indices) list[i] = list[i].first to list[i].second - 1
                "edit" -> if (i in list.indices && o.text.length >= 8) list[i] = o.text to list[i].second
            }
        }
        return list.filter { it.second > 0 }.distinctBy { it.first }.sortedByDescending { it.second }.take(MAX_RULES)
    }

    // ---------------------------------------------------------------- хранение

    private fun file(c: Context) = File(OfflineBrain.dataDir(c), "выводы.json")

    /** Правила с голосами: текст — из PromptStore, голоса — свои (у новых — 2). */
    fun current(c: Context): List<Pair<String, Int>> {
        val votes = try { JSONObject(file(c).readText()) } catch (_: Exception) { JSONObject() }
        return PromptStore.selfRules(c).map { it to votes.optInt(it, START_VOTES) }
    }

    fun save(c: Context, list: List<Pair<String, Int>>) {
        val old = PromptStore.selfRules(c)
        old.filter { r -> list.none { it.first == r } }.forEach { PromptStore.removeSelfRule(c, it) }
        // Порядок — по силе: сначала удаляем и добавляем заново
        list.forEach { PromptStore.removeSelfRule(c, it.first) }
        PromptStore.addSelfRules(c, list.map { it.first })
        file(c).writeText(JSONObject().apply { list.forEach { put(it.first, it.second) } }.toString())
    }

    fun vote(c: Context, rule: String, delta: Int) = save(c, current(c).map { if (it.first == rule) it.first to it.second + delta else it }.filter { it.second > 0 })

    /** Ночной разбор опыта моделью: сравнить удачи и неудачи, поправить выводы. */
    suspend fun review(c: Context, episodes: List<Experience.Episode>): List<String> {
        if (BuildConfig.GROQ_API_KEY.isBlank() || episodes.size < 3) return emptyList()
        val rules = current(c)
        val prompt = "Ты — голосовой ассистент в Android-телефоне владельца и учишься на своём опыте.\n" +
            "Твои выводы сейчас (номер, голоса, текст):\n" + (if (rules.isEmpty()) "пока нет\n" else rules.mapIndexed { i, (t, v) -> "${i + 1}. [$v] $t" }.joinToString("\n") + "\n") +
            "\nСамые важные эпизоды за последнее время (✓ удача, ✗ неудача/«не то»; как понял; что ответил):\n" +
            episodes.joinToString("\n") { e -> (if (e.ok && e.reward >= 0) "✓" else "✗") + " «${e.prompt.take(80)}» → ${e.route}${if (e.detail.isNotBlank()) " (" + e.detail.take(50) + ")" else ""}: ${e.answer.take(100).replace('\n', ' ')}" } +
            "\n\nСравни удачи и неудачи. Что общего у неудач? Что делал иначе, когда получалось? Поправь выводы операциями:\n" +
            "add {text} — новый общий вывод (конкретный: приложение, кнопка, порядок, как понимать слова владельца), если его ещё нет;\n" +
            "upvote {n} — опыт подтверждает вывод n; downvote {n} — вывод n мешал или устарел; edit {n, text} — уточнить.\n" +
            "Не больше 6 операций. Никаких выводов про оплату, удаление или отправку без спроса. Ответь ТОЛЬКО JSON {\"ops\":[…]}"
        val text = try {
            (GroqClient(BuildConfig.GROQ_API_KEY, c).sendConversation(JSONArray().put(JSONObject().put("role", "user").put("content", prompt)), null,
                effort = "medium", maxTokens = 1500) as? GroqResult.FinalText)?.text.orEmpty()
        } catch (_: Exception) { "" }
        val ops = parseOps(text)
        if (ops.isEmpty()) return emptyList()
        val updated = apply(rules, ops)
        save(c, updated)
        val added = ops.count { it.op == "add" }; val up = ops.count { it.op == "upvote" }; val down = ops.count { it.op == "downvote" }
        return listOf("Выводы из опыта: новых $added, подтверждено $up, ослаблено $down, всего ${updated.size}.") +
            ops.filter { it.op == "add" }.take(3).map { "Новый вывод: ${it.text}" }
    }
}
