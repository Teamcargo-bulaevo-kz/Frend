package com.example.assistant

/**
 * Ответ на сообщение из уведомления голосом: «ответь Максиму буду через 10 минут», «ответь в телеграме Маше привет», «ответь ок».
 * Чистая логика (есть тесты): разбор фразы и выбор, кому отвечать. Отправка — через кнопку «Ответить» самого уведомления.
 */
object Reply {

    data class Req(val app: String?, val rest: String)
    data class Target(val key: String, val app: String, val title: String, val at: Long)
    data class Pick(val target: Target, val message: String, val byName: Boolean)

    private val apps = linkedMapOf(
        "whatsapp" to listOf("ватсап", "ватсапе", "вотсап", "вотсапе", "вацап", "вацапе", "whatsapp"),
        "telegram" to listOf("телеграм", "телеграме", "телеграмм", "телеграмме", "телеге", "телега", "тг", "telegram"),
        "vk" to listOf("вк", "вконтакте", "контакте"),
        "viber" to listOf("вайбер", "вайбере", "viber"),
        "сообщения" to listOf("смс", "эсэмэс", "сообщениях")
    )

    private val start = Regex("^(?:ответь|ответьте|ответить|напиши в ответ|отпиши)(?:\\s+(?:на сообщение|на последнее сообщение|в ответ))?(?:\\s+(?:в|во|по|через)\\s+(\\S+))?[\\s,:]*(.*)$", RegexOption.IGNORE_CASE)

    fun parse(text: String): Req? {
        val m = start.find(text.trim()) ?: return null
        var app: String? = null
        var rest = m.groupValues[2].trim()
        val word = m.groupValues[1].lowercase()
        if (word.isNotEmpty()) {
            app = apps.entries.firstOrNull { (_, v) -> word.replace('ё', 'е') in v }?.key
            if (app == null) rest = (m.groupValues[1] + " " + rest).trim()  // «ответь в восемь…» — не приложение
        }
        rest = rest.removePrefix("что ").removePrefix("Что ").trim()
        // «Ответь мне», «ответь на вопрос …», «ответь честно» — это вопрос ко мне, а не ответ на сообщение
        val low = TextMatch.normalize(rest)
        if (app == null && Regex("^(мне|на (мой |этот |мои |)вопрос|на вопросы|честно|подробно|кратко|коротко|по русски|по-русски|быстро)( |$)").containsMatchIn(low)) return null
        return Req(app, rest)
    }

    private fun commonPrefix(a: String, b: String): Int { var i = 0; while (i < a.length && i < b.length && a[i] == b[i]) i++; return i }

    /** «Максиму» ~ «Максим», «Маше» ~ «Маша», «маме» ~ «Мама»: имя в любом падеже. */
    fun nameMatches(word: String, title: String): Boolean {
        val kw = TextMatch.key(word)
        if (kw.length < 2) return false
        return TextMatch.normalize(title).split(' ').any { t ->
            val kt = TextMatch.key(t)
            kt.length >= 2 && (kw == kt || commonPrefix(kw, kt) >= maxOf(3, minOf(kw.length, kt.length) - 1))
        }
    }

    private fun appMatches(app: String?, label: String): Boolean {
        if (app == null) return true
        val l = TextMatch.key(label)
        return l.contains(TextMatch.key(app)) || apps[app].orEmpty().any { l.contains(TextMatch.key(it)) }
    }

    /**
     * Кому отвечаем: если первые одно-два слова — имя из уведомления, то ему (и остальное — текст ответа),
     * иначе самому свежему сообщению (в нужном приложении).
     */
    fun pick(req: Req, targets: List<Target>): Pick? {
        val list = targets.filter { appMatches(req.app, it.app) }.sortedByDescending { it.at }
        if (list.isEmpty()) return null
        val words = req.rest.split(Regex("\\s+")).filter { it.isNotBlank() }
        for (n in 2 downTo 1) {
            if (words.size < n) continue
            val name = words.take(n)
            val hit = list.firstOrNull { t -> name.all { nameMatches(it, t.title) } }
            if (hit != null) return Pick(hit, words.drop(n).joinToString(" ").trim(), true)
        }
        return Pick(list.first(), req.rest, false)
    }
}
