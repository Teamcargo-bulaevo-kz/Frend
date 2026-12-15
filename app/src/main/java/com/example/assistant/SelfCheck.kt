package com.example.assistant

import org.json.JSONObject

/**
 * Самопроверка перед важным действием (отправить сообщение, переключить сеть, управлять экраном, разложить файлы):
 * если модель решила это сама, просьба такого раньше не встречала и в ней нет явного указания на цель —
 * сначала показываю план и спрашиваю «делать?». Знакомое и явно сказанное выполняется сразу.
 */
object SelfCheck {

    /** Удаление, звонок, закрытие и раскладка файлов и так всегда спрашивают — их здесь нет. */
    val important = setOf("message_contact", "quick_setting", "screen_agent", "screen_guide", "schedule_command", "app_command")

    private fun norm(t: String) = TextMatch.normalize(t).replace('ё', 'е')

    /** Подсказки по экрану («покажи как») — не действие; «сделай сам» — действие. */
    fun isImportant(tool: String, args: JSONObject): Boolean = when (tool) {
        "screen_guide" -> args.optBoolean("auto", false)
        else -> tool in important
    }

    /** Цель действия прямо названа в просьбе: имя контакта, настройка, приложение (по основе слова). */
    fun mentioned(tool: String, args: JSONObject, prompt: String): Boolean {
        val p = norm(prompt)
        if (tool == "quick_setting") {
            val want = QuickSettings.resolve(args.optString("setting"))
            return want != null && QuickSettings.resolve(prompt) == want
        }
        val fields = when (tool) { "message_contact" -> listOf("name"); "app_command" -> listOf("app"); "schedule_command" -> listOf("command"); else -> listOf("goal") }
        val words = fields.map { args.optString(it) }
            .flatMap { norm(it).split(' ') }.filter { it.length >= 3 }
        if (words.isEmpty()) return false
        val pw = p.split(' ').filter { it.length >= 3 }
        return words.any { w -> pw.any { sameStem(it, w) } }
    }

    /** Одна основа с учётом падежей: «мама»/«маме», «такси»/«такси» (для коротких слов хватает 3 букв). */
    fun sameStem(a: String, b: String): Boolean {
        val common = a.zip(b).takeWhile { it.first == it.second }.size
        val need = if (minOf(a.length, b.length) <= 5) 3 else 4
        return common >= need
    }

    /** Похожую просьбу уже выполнял этим же действием и «не то» за неё не было. */
    fun familiar(episodes: List<Experience.Episode>, prompt: String, tool: String): Boolean? {
        val p = norm(prompt)
        val similar = episodes.filter { tool in it.tools && TextMatch.similarity(norm(it.prompt), p) >= 0.8 }
        if (similar.any { it.reward < 0 }) return false   // за похожее ругали — точно спросить
        return if (similar.any { it.ok && it.reward >= 0.5 }) true else null
    }

    fun needsCheck(tool: String, args: JSONObject, prompt: String, episodes: List<Experience.Episode>): Boolean {
        if (!isImportant(tool, args)) return false
        return when (familiar(episodes, prompt, tool)) {
            false -> true
            true -> false
            null -> !mentioned(tool, args, prompt)
        }
    }

    /** План словами: что именно собираюсь сделать. */
    fun plan(tool: String, a: JSONObject): String = when (tool) {
        "message_contact" -> "написать ${a.optString("name")}" + (a.optString("text").takeIf { it.isNotBlank() }?.let { ": «${it.take(80)}»" } ?: "") +
            (a.optString("app").takeIf { it.isNotBlank() }?.let { " через $it" } ?: "")
        "quick_setting" -> (when (a.optString("state")) { "on" -> "включить"; "off" -> "выключить"; else -> "переключить" }) + " «${a.optString("setting")}»"
        "screen_agent", "screen_guide" -> "сам выполнить на экране: «${a.optString("goal").take(100)}»"
        "schedule_command" -> "запланировать команду «${a.optString("command").take(80)}»"
        "app_command" -> "выполнить в приложении ${a.optString("app")} команду «${a.optString("command")}»"
        else -> "выполнить $tool"
    }

    fun question(tool: String, a: JSONObject): String = "Проверю себя — такого ты раньше не просил. План: ${plan(tool, a)}. Делать?"
}
