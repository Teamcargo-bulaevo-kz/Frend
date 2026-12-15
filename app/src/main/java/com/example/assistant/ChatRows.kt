package com.example.assistant

import java.util.Calendar

/** Ряды ленты: разделитель дня или сообщение. Чистая логика, тесты. */
object ChatRows {
    sealed class Row {
        data class Day(val label: String) : Row()
        data class Msg(val index: Int) : Row()
    }

    private val months = listOf("января", "февраля", "марта", "апреля", "мая", "июня", "июля", "августа", "сентября", "октября", "ноября", "декабря")

    private fun cal(ts: Long) = Calendar.getInstance().apply { timeInMillis = ts }
    private fun dayKey(ts: Long) = cal(ts).let { it.get(Calendar.YEAR) * 1000 + it.get(Calendar.DAY_OF_YEAR) }

    fun dayLabel(ts: Long, now: Long): String {
        val y = cal(now).apply { add(Calendar.DAY_OF_YEAR, -1) }
        return when (dayKey(ts)) {
            dayKey(now) -> "Сегодня"
            dayKey(y.timeInMillis) -> "Вчера"
            else -> cal(ts).let { c -> "${c.get(Calendar.DAY_OF_MONTH)} ${months[c.get(Calendar.MONTH)]}" + if (c.get(Calendar.YEAR) != cal(now).get(Calendar.YEAR)) " ${c.get(Calendar.YEAR)}" else "" }
        }
    }

    fun rows(messages: List<ChatMessage>, now: Long): List<Row> {
        val out = ArrayList<Row>()
        var lastDay = -1
        messages.forEachIndexed { i, m ->
            val d = dayKey(m.timestamp)
            if (d != lastDay) { out += Row.Day(dayLabel(m.timestamp, now)); lastDay = d }
            out += Row.Msg(i)
        }
        return out
    }

    /** Где в тексте встречается запрос (без учёта регистра). */
    fun matches(text: String, query: String): List<IntRange> {
        if (query.isBlank()) return emptyList()
        val t = text.lowercase(); val q = query.lowercase()
        val out = ArrayList<IntRange>()
        var i = t.indexOf(q)
        while (i >= 0) { out += i until i + q.length; i = t.indexOf(q, i + q.length) }
        return out
    }
}
