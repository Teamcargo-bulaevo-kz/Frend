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
        val otherwise: List<Step> = emptyList(),
        /** Другие надписи той же кнопки («Мой джем» → «My Jam», «Мой микс») — пробуются, если основной нет. */
        val alts: List<String> = emptyList()
    )

    /** Ответ модели на один круг: что думает, что сказать, какие шаги сделать и закончено ли. */
    data class Reply(val thought: String, val say: String, val steps: List<Step>, val done: Boolean, val ask: Boolean)

    val actions = setOf("tap", "long_press", "type", "send", "enter", "scroll", "swipe", "back", "home", "recents", "open_app", "open_url",
        "wait", "wait_for", "wait_video", "read", "say", "repeat", "if_text", "task", "done", "ask")

    /** Шаги, после которых экран другой и старые номера элементов не годятся. */
    val changesScreen = setOf("tap", "long_press", "send", "enter", "scroll", "swipe", "back", "home", "recents", "open_app", "open_url", "repeat", "if_text", "task")

    private const val MAX_STEPS = 60
    private const val MAX_TIMES = 300

    private val aliases = mapOf(
        "click" to "tap", "press" to "tap", "нажми" to "tap", "input" to "type", "write" to "type", "enter" to "type",
        "scroll_down" to "scroll", "scroll_up" to "scroll", "swipe_up" to "swipe", "swipe_down" to "swipe", "swipe_left" to "swipe", "swipe_right" to "swipe",
        "open" to "open_app", "launch" to "open_app", "sleep" to "wait", "pause" to "wait", "loop" to "repeat", "finish" to "done",
        "stop" to "done", "question" to "ask", "speak" to "say", "if" to "if_text", "submit" to "send",
        "url" to "open_url", "open_site" to "open_url", "browse" to "open_url", "ime_enter" to "enter", "key_enter" to "enter", "goal" to "task", "subtask" to "task",
        "watch" to "wait_video", "wait_end" to "wait_video", "watch_video" to "wait_video", "wait_video_end" to "wait_video"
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
            parseSteps(o.optJSONArray("else"), depth + 1),
            o.optJSONArray("alts")?.let { a -> (0 until a.length()).map { a.optString(it).trim() }.filter { it.isNotBlank() }.take(6) }.orEmpty()
        ).takeIf { valid(it) }
    }

    private fun valid(s: Step): Boolean = when (s.action) {
        "tap", "long_press" -> s.target > 0 || s.text.isNotBlank()
        "type", "open_app", "open_url", "wait_for", "if_text", "task" -> s.text.isNotBlank()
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
                if (s.alts.isNotEmpty()) put("alts", JSONArray(s.alts))
            })
        }
    }

    // ---------------------------------------------------------------- обучение словами

    /**
     * «Открой хром, открой сайт ya.ru, нажми „Войти“, введи почту, нажми ввод» → шаги сценария.
     * Понятное — сразу в шаги (работает без интернета), непонятный кусок становится подзадачей task,
     * которую при запуске доделает управление экраном. Текст для ввода и адреса сохраняются как сказаны.
     */
    fun fromDescription(text: String): List<Step> {
        val parts = text.split(Regex("\\s*(?:[,;\\n]|\\s+потом\\s+|\\s+затем\\s+|\\s+после этого\\s+|\\s+и\\s+(?=(?:открой|нажми|введи|напиши|отправь|листай|пролистай|подожди|жди|прочитай|вернись|зайди|перейди|запусти|свайп)))\\s*"))
            .map { it.trim().trim('.', ' ').replace(Regex("^(?:а\\s+)?(?:потом|затем|после этого|дальше|далее|и)\\s+", RegexOption.IGNORE_CASE), "") }
            .filter { it.isNotEmpty() }
        return parts.mapNotNull { stepFromWords(it) }
    }

    private val urlLike = Regex("^(https?://)?[\\p{L}0-9-]+(\\.[\\p{L}0-9-]+)+(/\\S*)?$")

    private fun unquote(s: String) = s.trim().trim('«', '»', '"', '\'', '“', '”', '„', ' ')

    fun stepFromWords(raw: String): Step? {
        val low = raw.lowercase().replace('ё', 'е').trim()
        fun after(vararg prefixes: String): String? = prefixes.firstOrNull { low.startsWith("$it ") }?.let { unquote(raw.trim().substring(it.length)) }
        fun num(s: String) = Regex("\\d+(?:[.,]\\d+)?").find(Calc.wordsToDigits(s))?.value?.replace(',', '.')?.toDoubleOrNull()
        after("открой сайт", "зайди на сайт", "перейди на сайт", "открой страницу", "зайди на", "перейди на")?.let { return Step("open_url", text = it) }
        after("открой", "запусти", "зайди в")?.let { rest ->
            val r = rest.removePrefix("приложение ").trim()
            return if (urlLike.matches(r)) Step("open_url", text = r) else Step("open_app", text = r)
        }
        if (low in setOf("нажми ввод", "нажми enter", "нажми энтер", "ввод", "enter", "энтер", "подтверди ввод")) return Step("enter")
        after("долго нажми на", "долго нажми", "зажми")?.let { return Step("long_press", text = it.removePrefix("кнопку ").trim()) }
        after("нажми на кнопку", "нажми кнопку", "нажми на", "нажми", "тапни", "кликни", "выбери")?.let { return Step("tap", text = it) }
        after("введи", "напечатай", "впиши", "напиши в поле", "напиши")?.let { return Step("type", text = it) }
        if (low == "отправь" || low == "отправить" || low == "нажми отправить") return Step("send")
        Regex("^(?:листай|пролистай) (?:ленту|видео|рилсы|шортсы)(?: (\\d+) раз\\p{L}*)?").find(Calc.wordsToDigits(low))?.let { m ->
            val n = m.groupValues[1].toIntOrNull() ?: 20
            return Step("repeat", times = n.coerceIn(1, 300), steps = listOf(Step("wait_video"), Step("swipe", dir = "up")))
        }
        if (low.startsWith("листай") || low.startsWith("пролистай") || low.startsWith("прокрути")) return Step("scroll", dir = if (low.contains("вверх") || low.contains("наверх")) "up" else "down")
        if (low.startsWith("свайп")) return Step("swipe", dir = when { low.contains("вниз") -> "down"; low.contains("влево") -> "left"; low.contains("вправо") -> "right"; else -> "up" })
        if (low in setOf("назад", "вернись", "вернись назад", "нажми назад")) return Step("back")
        if (low in setOf("домой", "на главный экран", "выйди на рабочий стол", "на рабочий стол")) return Step("home")
        if (low.startsWith("подожди") || low.startsWith("жди") || low.startsWith("пауза")) return Step("wait", sec = (num(low) ?: 2.0).coerceIn(0.3, 120.0))
        after("дождись", "жди пока появится")?.let { return Step("wait_for", text = it, sec = 10.0) }
        if (low.startsWith("досмотри") || low.startsWith("досматривай") || low.startsWith("смотри до конца") || low == "дождись конца ролика") return Step("wait_video")
        if (low.startsWith("прочитай") || low.startsWith("прочти")) return Step("read")
        after("скажи")?.let { return Step("say", text = it) }
        return if (raw.isNotBlank()) Step("task", text = raw.trim()) else null
    }

    private val teachRe = Regex("^(?:научись|выучи|запомни сценарий|запомни алгоритм|научу тебя|новый сценарий)\\s+(?:сценарию\\s+|алгоритму\\s+|сценарий\\s+)?[«\"]?([^:—–«»\"]{2,60}?)[»\"]?\\s*[:—–]\\s*(.+)$", RegexOption.IGNORE_CASE)

    /** «научись X: шаг, шаг, шаг» → (название, шаги). null — это не обучение сценарию. */
    fun teach(prompt: String): Pair<String, List<AgentScript.Step>>? {
        val m = teachRe.find(prompt.trim()) ?: return null
        val name = TextMatch.normalize(m.groupValues[1])
        if (name.isBlank() || name.startsWith("когда")) return null
        return name to AgentScript.fromDescription(m.groupValues[2])
    }

    /** Названия действий для редактора. */
    val actionTitles = linkedMapOf(
        "open_app" to "Открыть приложение", "open_url" to "Открыть сайт или ссылку", "tap" to "Нажать надпись", "long_press" to "Долго нажать",
        "type" to "Ввести текст", "enter" to "Нажать «Ввод»", "send" to "Нажать «Отправить»", "scroll" to "Листать", "swipe" to "Свайп",
        "back" to "Назад", "home" to "Домой", "recents" to "Недавние приложения", "wait" to "Подождать", "wait_for" to "Дождаться надписи",
        "wait_video" to "Досмотреть ролик", "read" to "Прочитать экран", "say" to "Сказать", "repeat" to "Повторить несколько раз",
        "if_text" to "Если на экране есть надпись…", "task" to "Сделать словами (ИИ доделает)", "done" to "Готово", "ask" to "Спросить меня"
    )

    /** Шаги → фразы, которые понимает [fromDescription] (редактор «словами»). Чистая логика, тесты. */
    fun toWords(steps: List<Step>): List<String> = steps.map { s ->
        fun n(v: Double) = if (v == Math.floor(v)) v.toLong().toString() else v.toString()
        when (s.action) {
            "open_app" -> "открой ${s.text}"
            "open_url" -> "открой сайт ${s.text}"
            "tap" -> "нажми ${s.text}"
            "long_press" -> "долго нажми ${s.text}"
            "type" -> "введи ${s.text}"
            "enter" -> "нажми ввод"
            "send" -> "отправь"
            "scroll" -> if (s.dir == "up") "пролистай вверх" else "пролистай вниз"
            "swipe" -> "свайп " + when (s.dir) { "down" -> "вниз"; "left" -> "влево"; "right" -> "вправо"; else -> "вверх" }
            "back" -> "назад"
            "home" -> "домой"
            "wait" -> "подожди ${n(s.sec)}"
            "wait_for" -> "дождись ${s.text}"
            "wait_video" -> "досмотри ролик"
            "read" -> "прочитай"
            "say" -> "скажи ${s.text}"
            "repeat" -> if (s.steps.size == 2 && s.steps[0].action == "wait_video" && s.steps[1].action == "swipe") "листай ленту ${s.times} раз"
                else "повтори ${s.times} раз: " + toWords(s.steps).joinToString(" и ")
            "task" -> s.text
            else -> s.action
        }
    }

    // ---------------------------------------------------------------- самообучение: варианты

    /** Похожая задача, придуманная по сценарию: название, задача, фразы и шаги. */
    data class Similar(val name: String, val goal: String, val phrases: List<String>, val steps: List<Step>)

    /** Что придумала модель: фразы запуска, другие надписи кнопок, похожие задачи. */
    data class Expansion(val phrases: List<String>, val labels: Map<String, List<String>>, val similar: List<Similar>)

    fun parseExpansion(text: String): Expansion? {
        val start = text.indexOf('{'); val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return try {
            val o = JSONObject(text.substring(start, end + 1))
            fun list(a: JSONArray?, max: Int) = if (a == null) emptyList() else (0 until a.length()).map { a.optString(it).trim() }
                .filter { it.length in 2..80 && !it.contains('{') }.distinct().take(max)
            val labels = LinkedHashMap<String, List<String>>()
            o.optJSONObject("labels")?.let { l -> l.keys().forEach { k -> labels[k] = list(l.optJSONArray(k), 4) } }
            val similar = o.optJSONArray("similar")?.let { a ->
                (0 until a.length()).mapNotNull { i ->
                    val x = a.optJSONObject(i) ?: return@mapNotNull null
                    val steps = parseSteps(x.optJSONArray("steps"), 0)
                    val name = x.optString("name").trim()
                    if (name.isBlank() || steps.isEmpty()) null
                    else Similar(name.take(60), x.optString("goal", name).take(120), list(x.optJSONArray("phrases"), 10), steps)
                }.take(3)
            }.orEmpty()
            Expansion(list(o.optJSONArray("phrases"), 25), labels, similar)
        } catch (_: Exception) { null }
    }

    /** Добавляет к кнопкам сценария их другие надписи (совпадение по смыслу без регистра и знаков). */
    fun applyAlts(steps: List<Step>, labels: Map<String, List<String>>): List<Step> {
        if (labels.isEmpty()) return steps
        val norm = labels.mapKeys { TextMatch.normalize(it.key) }
        return steps.map { s ->
            val extra = if (s.action == "tap" || s.action == "long_press" || s.action == "wait_for") norm[TextMatch.normalize(s.text)].orEmpty() else emptyList()
            s.copy(alts = (s.alts + extra).filter { TextMatch.normalize(it) != TextMatch.normalize(s.text) }.distinct().take(6),
                steps = applyAlts(s.steps, labels), otherwise = applyAlts(s.otherwise, labels))
        }
    }

    /** Надписи кнопок в сценарии — о них спрашиваем модель. */
    fun labelsOf(steps: List<Step>): List<String> = steps.flatMap { s ->
        (if (s.action == "tap" || s.action == "long_press") listOf(s.text) else emptyList()) + labelsOf(s.steps) + labelsOf(s.otherwise)
    }.filter { it.isNotBlank() }.distinct()

    // ---------------------------------------------------------------- фразы запуска и параметры

    /**
     * Фраза запуска сценария: «листай ленту» или с местом для слов — «найди в ютубе {x}».
     * Возвращает значения мест ({x} → «котики») или null, если фраза не та.
     */
    fun matchTrigger(trigger: String, phrase: String): Map<String, String>? {
        val t = TextMatch.normalize(phrase)
        val parts = trigger.trim().lowercase().replace('ё', 'е').split(Regex("\\s+"))
        val names = ArrayList<String>()
        val pattern = parts.joinToString("\\s+") { w ->
            val m = Regex("^\\{(\\w+)\\}$").find(w)
            if (m != null) { names += m.groupValues[1]; "(.+?)" } else Regex.escape(TextMatch.normalize(w))
        }
        val re = Regex("^$pattern$")
        val m = re.find(t) ?: return null
        return names.mapIndexed { i, n -> n to m.groupValues[i + 1] }.toMap()
    }

    /** Подставляет значения мест в шаги («введи {x}» → «введи котики»). */
    fun fill(steps: List<Step>, values: Map<String, String>): List<Step> = if (values.isEmpty()) steps else steps.map { s ->
        var text = s.text
        values.forEach { (k, v) ->
            // в адрес сайта слова вставляются закодированными: «котики смешные» → котики+смешные
            val value = if (s.action == "open_url" && !text.startsWith("{")) java.net.URLEncoder.encode(v, "UTF-8") else v
            text = text.replace("{$k}", value)
        }
        // «листай ленту 10 раз» — число повторов из фразы
        val times = if (s.action == "repeat") values["n"]?.let { Calc.wordsToDigits(it).trim().toIntOrNull() }?.coerceIn(1, 300) ?: s.times else s.times
        s.copy(text = text, times = times, steps = fill(s.steps, values), otherwise = fill(s.otherwise, values))
    }

    /**
     * Можно ли прогнать сценарий самому для проверки (ночью, без человека): ничего не отправляет, не звонит,
     * не вводит текст, не платит и не удаляет, без мест {x}. Чистая логика, тесты.
     */
    fun safeToTest(steps: List<Step>): Boolean = steps.all { s ->
        val t = TextMatch.normalize(s.text)
        when (s.action) {
            "send", "type", "long_press", "ask" -> false
            "tap" -> !risky(s.text, "") && listOf("звон", "call", "вызов", "подписат", "subscribe", "лайк", "like", "записат", "запись", "rec").none { t.contains(it) }
            "open_url" -> !s.text.contains('{') && listOf("tel:", "mailto:", "sms", "smsto:").none { s.text.lowercase().startsWith(it) }
            "task" -> listOf("напиш", "отправ", "позвон", "ответ", "удал", "оплат", "купи", "введи").none { t.contains(it) }
            "repeat" -> s.times <= 3 && safeToTest(s.steps)
            "if_text" -> safeToTest(s.steps) && safeToTest(s.otherwise)
            else -> !s.text.contains('{')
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
