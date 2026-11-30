package com.example.assistant

/**
 * Команды про приложения со словами: «изучи приложение Telegram», «что умеет мой трекер», «мой гитхаб …»,
 * «защити приложение Каспи», «разреши приложение …». Чистый Kotlin, есть тесты.
 */
object AppCommands {

    private val rules = listOf(
        Regex("^(?:изучи|исследуй|разберись в|разберись с|научись пользоваться|освой|выучи) (?:приложени\\p{L}*|программ\\p{L}*) (.+)$") to "learn",
        Regex("^(?:научись пользоваться|освой приложение|разберись в приложении) (.+)$") to "learn",
        Regex("^(?:что умеет|какие функции у|какие функции в|что можно делать в|что ты знаешь о приложении|расскажи о приложении) (?:приложени\\p{L}* )?(.+)$") to "info",
        Regex("^(?:мой|мой аккаунт на|мой профиль на|я на) (?:гитхаб\\p{L}*|github) (.+)$") to "github_owner",
        Regex("^(?:защити|заблокируй|не трогай|запрети) (?:приложени\\p{L}* )?(.+)$") to "protect",
        Regex("^(?:разреши|разблокируй|можешь управлять|разреши управлять) (?:приложени\\p{L}* )?(.+)$") to "unprotect"
    )

    private val notApps = setOf("все приложения", "все", "это приложение", "это", "мои приложения", "мои приложения с гитхаба", "себя", "меня")

    fun parse(text: String): Pair<String, String>? {
        val t = TextMatch.normalize(text)
        // имя на GitHub берём как написано: в нём бывают дефисы и точки
        Regex("^(?:мой|мой аккаунт на|мой профиль на|я на)\\s+(?:гитхаб\\p{L}*|github)\\s+([A-Za-z0-9._-]+)\\s*$", RegexOption.IGNORE_CASE).find(text.trim())?.let {
            return "github_owner" to it.groupValues[1]
        }
        for ((re, action) in rules) {
            val m = re.find(t) ?: continue
            val arg = m.groupValues[1].trim()
            if (arg.isEmpty() || arg in notApps || arg.split(' ').size > 4) continue
            // «защити/разреши» — только про приложения, а не «разреши доступ к …»
            if ((action == "protect" || action == "unprotect") && !t.contains("приложени") && !t.startsWith("не трогай") && !t.startsWith("можешь управлять")) continue
            return action to arg
        }
        return null
    }
}
