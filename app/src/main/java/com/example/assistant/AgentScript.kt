package com.example.assistant

import org.json.JSONArray
import org.json.JSONObject

/**
 * Сценарий управления экраном — то, что ассистент пишет сам для себя: «листай ленту каждые 6 секунд 30 раз»,
 * «открой WhatsApp, найди чат Максим, напиши „хорошо“, отправь». Шаги:
 *  tap {target: номер элемента | text: надпись}, long_press, type {text}, send, scroll {dir}, swipe {dir},
 *  back, home, recents, open_app {app}, wait {sec}, wait_for {text, sec}, read, say {text},
 *  repeat {times, steps:[…]}, if_text {text, then:[…], else:[…]}, done {say}, ask {say}.
 * Номера элементов действуют только до первого шага, меняющего экран; надписи ищутся заново каждый раз.
 * Чистый Kotlin, есть тесты.
 */
object AgentScript {

    data class Step(
        val action: String,
        val target: Int = 0,
        val text: String = "",
        val dir: String = "",
        val sec: Double = 0.0,
        val times: Int = 1,
        val steps: List<Step> = emptyList(),
        val otherwise: List<Step> = emptyList()
    )

    /** Ответ модели на один круг: что думает, что сказать, какие шаги сделать и закончено ли. */
    data class Reply(val thought: String, val say: String, val steps: List<Step>, val done: Boolean, val ask: Boolean)

    val actions = setOf("tap", "long_press", "type", "send", "scroll", "swipe", "back", "home", "recents", "open_app",
        "wait", "wait_for", "read", "say", "repeat", "if_text", "done", "ask")

    /** Шаги, после которых экран другой и старые номера элементов не годятся. */
    val changesScreen = setOf("tap", "long_press", "send", "scroll", "swipe", "back", "home", "recents", "open_app", "repeat", "if_text")

    private const val MAX_STEPS = 60
    private const val MAX_TIMES = 300

    private val aliases = mapOf(
        "click" to "tap", "press" to "tap", "нажми" to "tap", "input" to "type", "write" to "type", "enter" to "type",
        "scroll_down" to "scroll", "scroll_up" to "scroll", "swipe_up" to "swipe", "swipe_down" to "swipe", "swipe_left" to "swipe", "swipe_right" to "swipe",
        "open" to "open_app", "launch" to "open_app", "sleep" to "wait", "pause" to "wait", "loop" to "repeat", "finish" to "done",
        "stop" to "done", "question" to "ask", "speak" to "say", "if" to "if_text", "submit" to "send"
    )

    fun parseReply(text: String): Reply? {
        val start = text.indexOf('{'); val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return try {
            val o = JSONObject(text.substring(start, end + 1))
            val steps = parseSteps(o.optJSONArray("steps") ?: o.optJSONArray("actions"), 0)
            val done = o.optBoolean("done", false) || steps.any { it.action == "done" }
            val ask = steps.any { it.action == "ask" }
            Reply(o.optString("thought").take(300), o.optString("say").take(200), limit(steps), done, ask)
        } catch (_: Exception) { null }
    }

    fun parseSteps(a: JSONArray?, depth: Int): List<Step> {
        if (a == null || depth > 3) return emptyList()
        return (0 until a.length()).mapNotNull { i -> a.optJSONObject(i)?.let { step(it, depth) } }
    }

    private fun step(o: JSONObject, depth: Int): Step? {
        val raw = o.optString("action", o.optString("a", o.optString("do", ""))).lowercase().trim()
        val action = aliases[raw] ?: raw
        if (action !in actions) return null
        val dir = o.optString("dir", o.optString("direction", when (raw) {
            "scroll_down", "swipe_up" -> if (raw == "swipe_up") "up" else "down"
            "scroll_up", "swipe_down" -> if (raw == "swipe_down") "down" else "up"
            "swipe_left" -> "left"; "swipe_right" -> "right"
            else -> ""
        })).lowercase()
        val text = o.optString("text", o.optString("label", o.optString("app", o.optString("say", "")))).take(500)
        val sec = o.optDouble("sec", o.optDouble("seconds", o.optDouble("every_sec", 0.0))).let { if (it.isNaN()) 0.0 else it }.coerceIn(0.0, 120.0)
        return Step(
            action, o.optInt("target", o.optInt("index", 0)).coerceAtLeast(0), text,
            dir.ifBlank { if (action == "scroll") "down" else if (action == "swipe") "up" else "" },
            sec, o.optInt("times", o.optInt("count", 1)).coerceIn(1, MAX_TIMES),
            parseSteps(o.optJSONArray("steps") ?: o.optJSONArray("then") ?: o.optJSONArray("do"), depth + 1),
            parseSteps(o.optJSONArray("else"), depth + 1)
        ).takeIf { valid(it) }
    }

    private fun valid(s: Step): Boolean = when (s.action) {
        "tap", "long_press" -> s.target > 0 || s.text.isNotBlank()
        "type", "open_app", "wait_for", "if_text" -> s.text.isNotBlank()
        "repeat" -> s.steps.isNotEmpty()
        else -> true
    }

    /** Не больше MAX_STEPS шагов верхнего уровня. */
    private fun limit(steps: List<Step>) = steps.take(MAX_STEPS)

    /** Сколько действий выполнится всего с учётом повторов — для оценки времени. */
    fun cost(steps: List<Step>): Int = steps.sumOf { s ->
        when (s.action) {
            "repeat" -> s.times * cost(s.steps).coerceAtLeast(1)
            "if_text" -> maxOf(cost(s.steps), cost(s.otherwise)) + 1
            else -> 1
        }
    }

    fun toJson(steps: List<Step>): JSONArray = JSONArray().apply {
        steps.forEach { s ->
            put(JSONObject().apply {
                put("action", s.action)
                if (s.target > 0) put("target", s.target)
                if (s.text.isNotBlank()) put("text", s.text)
                if (s.dir.isNotBlank() && (s.action == "scroll" || s.action == "swipe")) put("dir", s.dir)
                if (s.sec > 0) put("sec", s.sec)
                if (s.times > 1) put("times", s.times)
                if (s.steps.isNotEmpty()) put("steps", toJson(s.steps))
                if (s.otherwise.isNotEmpty()) put("else", toJson(s.otherwise))
            })
        }
    }

    /**
     * Опасное, что без явной просьбы не нажимается: оплата, удаление, переводы денег, выход из аккаунта.
     * «Отправить» разрешено, если в задаче просят написать или отправить.
     */
    fun risky(label: String, goal: String): Boolean {
        val t = TextMatch.normalize(label)
        val g = TextMatch.normalize(goal)
        val money = listOf("оплат", "купить", "куплю", "заказать", "перевест", "перевод средств", "pay", "buy", "checkout", "подписаться за", "оформить подписку")
        val destroy = listOf("удал", "стереть", "очист", "сброс", "выйти из аккаунта", "delete", "erase", "reset", "log out", "logout")
        if (money.any { t.contains(it) } && money.none { g.contains(it) }) return true
        if (destroy.any { t.contains(it) } && destroy.none { g.contains(it) }) return true
        val send = listOf("отправ", "send")
        val wantsSend = listOf("напиш", "отправ", "ответ", "скинь", "пришли", "send").any { g.contains(it) }
        return send.any { t.contains(it) } && !wantsSend
    }

    /** Фраза просит что-то сделать на экране, а не спрашивает. Для режима «Управление экраном». */
    fun looksLikeTask(prompt: String): Boolean {
        val t = TextMatch.normalize(prompt)
        if (t.isBlank()) return false
        val first = t.substringBefore(' ')
        val questions = setOf("что", "как", "почему", "зачем", "сколько", "кто", "где", "когда", "какой", "какая", "какие", "какое", "чем", "ли")
        val verbs = listOf("открой", "зайди", "найди", "нажми", "листай", "пролист", "прокрут", "листни", "смотри", "посмотри", "прочитай", "прочти",
            "напиши", "отправь", "ответь", "поставь", "включи", "выключи", "запусти", "лайкни", "лайк", "подпишись", "сохрани", "скопируй", "вставь",
            "введи", "набери", "выбери", "перейди", "вернись", "назад", "закрой", "сделай", "скачай", "обнови", "проверь", "отметь", "добавь", "удали", "очисти")
        if (first in questions && verbs.none { t.contains(it) }) return false
        return verbs.any { v -> t.split(' ').any { it.startsWith(v) } }
    }
}
