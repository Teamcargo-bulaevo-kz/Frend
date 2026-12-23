package com.example.assistant

import org.json.JSONArray
import org.json.JSONObject

/**
 * Строка под ответом: как понята просьба (правило, понималка, модель, продолжение…), что сделано и за сколько,
 * и 1–3 подсказки-продолжения («Выключить обратно», «А завтра?», «Ещё»). Хранится в сообщении (ChatMessage.meta).
 * Чистый Kotlin, проверяется тестами.
 */
object AnswerMeta {

    data class Meta(
        val route: String,
        val detail: String,
        val did: List<String>,
        val ms: Long,
        val understood: String,
        val chips: List<Pair<String, String>>
    )

    private val routes = mapOf(
        "rules" to "правило", "understood" to "понималка", "learned" to "выучено", "skill" to "навык", "assoc" to "ассоциация",
        "assoc_new" to "новая ассоциация", "model" to "модель", "feature" to "команда", "visual" to "наглядно", "schedule" to "расписание",
        "agent" to "управление экраном", "question" to "состояние телефона", "music" to "музыка", "screen" to "экран", "offline" to "офлайн",
        "guess" to "уточнение", "capability" to "приложение", "connect" to "своё приложение", "scenario" to "сценарий", "apps" to "приложения",
        "goal" to "задача на обучение", "cache" to "из памяти", "plan" to "обдумал"
    )

    fun routeLabel(route: String): String = routes[route] ?: route.ifBlank { "модель" }

    private fun onOff(v: String?) = when (v?.lowercase()) { "off", "false", "0" -> "выкл"; "toggle" -> "переключено"; else -> "вкл" }

    /** Сделанное одним словом: «Wi-Fi: вкл», «звонок: мама». null — служебное, не показываем. */
    fun callLabel(c: FollowUp.Call): String? {
        val a = c.args
        fun v(k: String) = a[k].orEmpty().trim()
        return when (c.name) {
            "quick_setting" -> "${v("setting").ifBlank { "настройка" }}: ${onOff(a["state"])}"
            "flashlight" -> "фонарик: ${onOff(a["on"])}"
            "set_volume" -> "громкость" + (v("percent").takeIf { it.isNotBlank() }?.let { " $it%" } ?: when (v("action")) { "up" -> " +"; "down" -> " −"; "mute" -> ": без звука"; else -> "" })
            "set_brightness" -> "яркость" + (v("percent").takeIf { it.isNotBlank() }?.let { " $it%" } ?: when (v("change")) { "up" -> " +"; "down" -> " −"; else -> "" })
            "call_contact" -> "звонок: ${v("name")}"
            "message_contact" -> "сообщение: ${v("name")}"
            "open_app" -> "открыто: ${v("name")}"
            "close_app" -> "закрыто: ${v("name")}"
            "set_alarm" -> "будильник ${v("hour").padStart(2, '0')}:${v("minute").ifBlank { "0" }.padStart(2, '0')}"
            "play_music" -> "музыка" + (v("query").takeIf { it.isNotBlank() }?.let { ": $it" } ?: "")
            "music_control" -> "плеер: ${v("action")}"
            "web_search" -> "поиск в интернете"
            "device_info" -> "состояние телефона"
            "update_plan" -> null
            else -> c.name.replace('_', ' ')
        }?.take(40)
    }

    /** Подсказки-продолжения: (надпись, что отправить). */
    fun chips(effective: String, route: String, calls: List<FollowUp.Call>, answer: String, failed: Boolean): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        val turn = FollowUp.Turn(effective, 0L, route, calls)
        val t = TextMatch.normalize(effective)
        // Не хватает доступа: кнопка сразу к нему (обрабатывает чат, в модель не уходит)
        Access.idForMessage(answer)?.let { id -> Access.byId(id)?.let { out += "🔐 Выдать «${it.title}»" to "$ACCESS_PREFIX$id" } }
        if (failed) out += "Ещё раз" to "ещё раз"
        FollowUp.subject(turn)?.let { (verb, obj) ->
            FollowUp.opposite(verb)?.let { opp ->
                val label = when (opp) { "закрой" -> "Закрыть"; "открой" -> "Открыть снова"; "выключи", "отключи" -> "Выключить обратно"; else -> "Включить обратно" }
                if (!failed) out += label to "$opp $obj"
            }
        }
        if (FollowUp.adjustable(turn) && !failed) {
            out += "Ещё" to t
            val inv = FollowUp.invert(effective)
            inv.split(' ').firstOrNull { w -> w !in t.split(' ') }?.let { word -> out += word.replaceFirstChar { it.uppercase() } to inv }
        }
        if (t.contains("погод") && !failed) { out += "А завтра?" to "а завтра?"; out += "На выходных?" to "а на выходных?" }
        calls.lastOrNull { it.name in setOf("call_contact", "message_contact") }?.let { c ->
            val name = c.args["name"].orEmpty()
            if (name.isNotBlank() && !failed) out += (if (c.name == "call_contact") "Написать" to "напиши $name" else "Позвонить" to "позвони $name")
        }
        if (calls.any { it.name == "play_music" } && !failed) { out += "Следующая" to "следующая"; out += "Пауза" to "пауза" }
        if (route == "model" && !failed && calls.isEmpty()) {
            val plain = VisualSpec.plain(answer)
            if (plain.length > 700) out += "Короче" to "скажи то же самое короче, в 3–4 предложениях"
            else if (plain.length in 60..700) out += "Подробнее" to "расскажи подробнее"
        }
        // Обдуманный план: открыть тему, выполнить ждущие действия, подумать ещё
        if (route == "plan") {
            val topic = Regex("[Тт]ема «([^»]{1,40})»").find(answer)?.groupValues?.get(1)
            if (answer.contains("Скажи «да» или «нет»")) { out.add(0, "Нет, не надо" to "нет"); out.add(0, "✅ Да, выполнить" to "да") }
            topic?.let { out += "🗂 Открыть «$it»" to TOPIC_PREFIX + it; out += "Подумать ещё" to "подумай ещё и дополни тему «$it»" }
            return out.distinctBy { it.second }.take(3)
        }
        // Ответ из памяти: можно спросить модель заново
        if (route == "cache") out.add(0, "🔄 Свежий ответ" to AnswerCache.FRESH_PREFIX + effective)
        val res = out.distinctBy { it.second }
        // Догадка без модели: кнопка «Не то» сразу перепроверяет просьбу моделью
        if (!failed && route in guessRoutes) return res.take(2) + ("Не то" to "не то")
        return res.take(3)
    }

    /** Подсказка с таким началом открывает тему в экране «Темы». */
    const val TOPIC_PREFIX = "topic:"

    /** Подсказка с таким началом открывает экран доступов, а не отправляется в чат. */
    const val ACCESS_PREFIX = "access:"

    /** Пути, где ассистент мог угадать неверно (не встроенное правило и не модель). */
    val guessRoutes = setOf("understood", "learned", "skill", "assoc", "music")

    fun build(route: String, detail: String, calls: List<FollowUp.Call>, ms: Long, understood: String, chips: List<Pair<String, String>>): String =
        JSONObject().put("r", route).put("d", detail.take(160)).put("ms", ms).put("u", understood.take(160))
            .put("did", JSONArray(calls.mapNotNull { callLabel(it) }.distinct().take(4)))
            .put("c", JSONArray(chips.map { JSONArray().put(it.first).put(it.second) }))
            .toString()

    fun parse(json: String): Meta? = try {
        if (json.isBlank()) null else {
            val o = JSONObject(json)
            val did = o.optJSONArray("did")?.let { a -> (0 until a.length()).map { a.optString(it) } }.orEmpty()
            val chips = o.optJSONArray("c")?.let { a -> (0 until a.length()).mapNotNull { i -> a.optJSONArray(i)?.let { it.optString(0) to it.optString(1) } } }.orEmpty()
            Meta(o.optString("r"), o.optString("d"), did, o.optLong("ms"), o.optString("u"), chips.filter { it.first.isNotBlank() && it.second.isNotBlank() })
        }
    } catch (_: Exception) { null }

    /** После этой метки в подробностях — имя ответившей модели. */
    const val BY = " · ответила "

    private fun seconds(ms: Long): String = if (ms <= 0) "" else if (ms < 10_000) String.format(java.util.Locale.ROOT, "%.1f с", ms / 1000.0).replace('.', ',') else "${ms / 1000} с"

    /** Короткая строка: «понималка · Wi-Fi: вкл · 0,4 с». */
    fun line(m: Meta): String {
        // Понималка: сразу видно, как понята фраза («понял как «повтори эту песню»»), — ошибку заметно без «Почему так?»
        val head = if (m.route == "understood" && m.detail.substringBefore('|').isNotBlank()) "понял как «${m.detail.substringBefore('|').take(50)}»"
            else routeLabel(m.route) + (m.detail.substringAfter(BY, "").takeIf { it.isNotBlank() }?.let { " · $it" } ?: "")
        return (listOf((if (m.understood.isNotBlank()) "продолжение · " else "") + head) + m.did.take(2) + listOf(seconds(m.ms)))
            .filter { it.isNotBlank() }.joinToString(" · ")
    }

    /** Подробно: для «Почему так?». */
    fun details(m: Meta): String = buildString {
        if (m.understood.isNotBlank()) append("Понял как: «${m.understood}»\n")
        append("Путь: ${routeLabel(m.route)}")
        if (m.detail.isNotBlank()) append(" (${m.detail})")
        append('\n')
        append(when (m.route) {
            "rules" -> "Сработало встроенное правило — без интернета и модели."
            "understood" -> "Понималка нашла похожую команду среди примеров (без интернета). Если не то — нажми 👎 или скажи «не то»: дважды не повторю."
            "learned", "assoc", "skill" -> "Это то, чему я научился раньше (у тебя или сам)."
            "model" -> "Ответила модель: она видела разговор, обстановку и недавние действия."
            "offline" -> "Интернета или ключа нет — ответил тем, что умею офлайн."
            else -> ""
        })
        if (m.did.isNotEmpty()) append("\nСделано: " + m.did.joinToString(", "))
        seconds(m.ms).takeIf { it.isNotBlank() }?.let { append("\nВремя ответа: $it") }
    }.trim()
}
