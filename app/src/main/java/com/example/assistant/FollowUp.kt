package com.example.assistant

/**
 * Продолжение разговора. Люди говорят коротко и опираются на прошлое:
 * «включи вайфай» → «а теперь выключи», «и блютуз тоже», «верни как было»;
 * «позвони маме» → «напиши ей что я еду», «нет, папе», «и бабушке тоже»;
 * «какая погода в Москве» → «а завтра?», «а в Питере?»; «громче» → «ещё сильнее», «меньше».
 * Раньше каждая реплика понималась отдельно: «выключи» без объекта, «ему» как имя контакта, «отмени» как
 * «отмени всё запланированное». Здесь короткая реплика восстанавливается в полную просьбу по прошлому шагу.
 *
 * Плюс [blockIntent]: защита понималки от ложных срабатываний (обратный смысл, жалоба вместо команды,
 * рассказ о себе, обрывки вроде «и звук»). Чистый Kotlin, проверяется тестами.
 */
object FollowUp {

    /** Действие прошлого шага: имя функции и её аргументы строками. */
    data class Call(val name: String, val args: Map<String, String>)

    /** Прошлый шаг разговора: как в итоге понята просьба, когда, каким путём, что сделано. */
    data class Turn(val text: String, val at: Long, val route: String = "", val calls: List<Call> = emptyList(), val ok: Boolean = true)

    enum class Kind {
        /** Полная просьба восстановлена — выполнить её. */
        REWRITE,
        /** Похоже на просьбу, но меняет телефон без явного глагола — сначала спросить «да/нет». */
        CONFIRM,
        /** Продолжение, которое без модели не восстановить: модели — подсказка, правила и понималку пропустить. */
        MODEL,
        /** Не хватает объекта, и прошлого нет: переспросить («Что выключить?»). */
        CLARIFY
    }

    /** text: для REWRITE/CONFIRM — полная просьба; для MODEL — прошлая просьба; для CLARIFY — вопрос. */
    data class Result(val kind: Kind, val text: String, val why: String)

    const val FRESH_MS = 5 * 60_000L
    const val PRONOUN_MS = 20 * 60_000L
    const val CLARIFY_ROUTE = "clarify"

    // ---------------------------------------------------------------- словари

    private val onToOff = mapOf(
        "включи" to "выключи", "включить" to "выключи", "вруби" to "выключи", "врубай" to "выключи", "включай" to "выключи",
        "зажги" to "выключи", "активируй" to "выключи", "подключи" to "отключи", "открой" to "закрой", "запусти" to "закрой"
    )
    private val offToOn = mapOf(
        "выключи" to "включи", "выключить" to "включи", "отключи" to "включи", "отключить" to "включи", "выруби" to "включи",
        "вырубай" to "включи", "погаси" to "включи", "отруби" to "включи", "деактивируй" to "включи", "закрой" to "открой",
        "останови" to "включи"
    )
    private val toggleVerbs = onToOff.keys + offToOn.keys
    private val infinitive = mapOf("включи" to "включить", "выключи" to "выключить", "отключи" to "отключить", "открой" to "открыть",
        "закрой" to "закрыть", "запусти" to "запустить", "вруби" to "включить", "выруби" to "выключить", "отмени" to "отменить")

    private val contactVerbs = setOf("позвони", "набери", "звякни", "перезвони", "напиши", "отправь", "скажи", "сообщи", "ответь", "передай", "скинь", "вызови")
    private val otherVerbs = setOf("сделай", "поставь", "найди", "покажи", "удали", "отмени", "верни", "сохрани", "запиши", "напомни", "прочитай",
        "переведи", "посчитай", "расскажи", "убери", "перезагрузи", "перезапусти", "почини", "проверь", "исправь", "настрой", "убавь", "прибавь", "увеличь", "уменьши", "добавь", "измени", "смени", "переключи", "разбуди", "засеки")
    private val allVerbs = toggleVerbs + contactVerbs + otherVerbs

    private val personPronouns = setOf("ему", "ей", "им", "нему", "ней", "нее", "него", "их")
    private val thingPronouns = setOf("его", "ее", "это", "их", "эту", "этот", "ето")

    /** Слова «сильнее/слабее»: громкость и яркость. Слово → противоположное. */
    private val adjust = mapOf(
        "громче" to "тише", "тише" to "громче", "погромче" to "потише", "потише" to "погромче",
        "ярче" to "темнее", "темнее" to "ярче", "поярче" to "потемнее", "потемнее" to "поярче",
        "прибавь" to "убавь", "убавь" to "прибавь", "увеличь" to "уменьши", "уменьши" to "увеличь"
    )

    private val leadFillers = setOf("а", "и", "ну", "теперь", "тогда", "сейчас", "снова", "опять", "давай", "обратно", "пожалуйста", "так", "вот", "ладно", "хорошо", "ок")
    private val tailFillers = setOf("обратно", "снова", "опять", "назад", "теперь", "тоже", "пожалуйста", "все", "уже", "тогда", "его", "ее", "это", "их")

    private val undoPhrases = setOf(
        "верни как было", "верни обратно", "верни назад", "верни", "отмени", "отмени это", "отмена", "откати", "отменить",
        "верни все как было", "верни все", "отмени последнее", "сделай как было", "как было", "назад верни", "отмени что сделал"
    )
    private val morePhrases = setOf(
        "сильнее", "больше", "побольше", "еще больше", "еще сильнее", "еще немного", "еще чуть", "еще чуть чуть", "чуть чуть еще",
        "немного еще", "мало", "маловато", "недостаточно", "еще капельку", "давай еще", "еще чуток", "еще больше давай"
    )
    private val lessPhrases = setOf(
        "меньше", "поменьше", "слабее", "много", "многовато", "слишком", "перебор", "чересчур", "перестарался", "слишком много",
        "слишком сильно", "это слишком", "не так сильно", "чуть меньше", "немного меньше"
    )
    private val questionWords = setOf("что", "как", "почему", "зачем", "где", "когда", "кто", "сколько", "какой", "какая", "какое", "какие", "куда", "откуда", "чей", "чем", "ли")
    private val timeWords = listOf("на выходных", "в выходные", "на неделе", "на неделю", "послезавтра", "сегодня", "завтра", "вчера", "сейчас",
        "утром", "днем", "вечером", "ночью")
    private val preps = setOf("в", "во", "на", "у", "для", "про", "о", "об", "с", "из", "по", "под", "до", "к")
    private val notCorrection = setOf("давай", "спасибо", "конечно", "наверное", "потом", "позже", "пока", "ладно", "не", "нет", "надо", "нужно", "все",
        "хватит", "стоп", "отмена", "отмени", "то", "так", "уже", "ничего", "никого", "никому", "это", "просто", "сейчас", "я", "ты", "не надо", "спс")

    // ---------------------------------------------------------------- разбор

    private fun norm(t: String) = TextMatch.normalize(t).replace('ё', 'е').trim()
    private fun words(t: String) = t.split(' ').filter { it.isNotEmpty() }

    /** Однокоренные: «максиму»/«максим», «маше»/«маша». */
    fun sameStem(a: String, b: String): Boolean {
        val x = a.lowercase().replace('ё', 'е'); val y = b.lowercase().replace('ё', 'е')
        if (x == y) return true
        val common = x.zip(y).takeWhile { it.first == it.second }.size
        val shorter = minOf(x.length, y.length)
        return common >= 3 && common >= shorter - 2 || shorter >= 6 && common >= 4
    }

    private fun hasVerb(w: List<String>) = w.any { it in allVerbs }

    /** Глагол-переключатель и объект: «включи вайфай» → (включи, вайфай). Сначала по сделанному, потом по словам. */
    fun subject(t: Turn): Pair<String, String>? {
        for (c in t.calls.asReversed()) when (c.name) {
            "quick_setting" -> c.args["setting"]?.takeIf { it.isNotBlank() }?.let { s ->
                val off = c.args["state"].orEmpty().lowercase() in setOf("off", "false", "0", "выкл")
                return (if (off) "выключи" else "включи") to norm(s)
            }
            "flashlight" -> return (if (c.args["on"] == "false") "выключи" else "включи") to "фонарик"
            "play_music", "music_wave" -> return "включи" to "музыку"
            "open_app" -> c.args["name"]?.takeIf { it.isNotBlank() }?.let { return "открой" to norm(it) }
            "close_app" -> c.args["name"]?.takeIf { it.isNotBlank() }?.let { return "закрой" to norm(it) }
        }
        val w = words(norm(t.text)).dropWhile { it in leadFillers || it in setOf("можешь", "пожалуйста", "мне") }
        val verb = w.firstOrNull() ?: return null
        if (verb !in toggleVerbs) return null
        val obj = w.drop(1).filter { it !in setOf("пожалуйста", "мне", "please") }
        if (obj.isEmpty() || obj.all { it in thingPronouns }) return null
        return verb to obj.joinToString(" ")
    }

    /** Противоположный глагол: включи ↔ выключи, открой ↔ закрой. */
    fun opposite(verb: String): String? = onToOff[verb] ?: offToOn[verb]

    /** Прошлая просьба меняла громкость или яркость относительно («громче», «сделай ярче»). */
    fun adjustable(t: Turn): Boolean = words(norm(t.text)).any { it in adjust }

    /** «Сделай ярче» → «сделай темнее». */
    fun invert(text: String): String = words(norm(text)).joinToString(" ") { adjust[it] ?: it }

    /** Кому был звонок или сообщение: из аргументов функции или слово после «позвони/напиши». */
    fun contactOf(t: Turn): String? {
        val w = words(norm(t.text))
        for (c in t.calls.asReversed()) if (c.name in setOf("call_contact", "message_contact", "find_contact")) {
            // Имя из функции («Максим»), но в словах просьбы оно в нужном падеже («максиму») — берём его
            c.args["name"]?.takeIf { it.isNotBlank() }?.let { n -> val nn = norm(n); return w.firstOrNull { x -> sameStem(x, words(nn).first()) && x !in contactVerbs } ?: nn }
        }
        val i = w.indexOfFirst { it in contactVerbs }
        if (i < 0) return null
        val rest = w.drop(i + 1).dropWhile { it in setOf("сообщение", "смс", "sms", "в", "ватсап", "whatsapp", "телеграм", "telegram", "мне", "пожалуйста") }
        val name = rest.firstOrNull() ?: return null
        if (name in personPronouns || name in thingPronouns || name in questionWords || name == "что" || name.any { it.isDigit() }) return null
        return name
    }

    /** Приложение прошлого шага: открывал или закрывал. */
    fun appOf(t: Turn): String? {
        for (c in t.calls.asReversed()) if (c.name in setOf("open_app", "close_app")) c.args["name"]?.takeIf { it.isNotBlank() }?.let { return norm(it) }
        val w = words(norm(t.text))
        if (w.size in 2..4 && w[0] in setOf("открой", "запусти", "закрой", "зайди")) {
            val rest = w.drop(1).dropWhile { it == "в" || it == "приложение" }
            if (rest.isNotEmpty() && rest.none { it in thingPronouns }) return rest.joinToString(" ")
        }
        return null
    }

    /** Заменить в тексте слово, однокоренное со [old], на [new]. null — такого слова нет. */
    fun replaceWord(text: String, old: String, new: String): String? {
        val w = words(norm(text)).toMutableList()
        val o = words(old)
        if (o.isEmpty()) return null
        // Сначала целиком (контакт из двух слов), потом по первому слову
        for (i in 0..(w.size - o.size)) {
            if (o.indices.all { j -> sameStem(w[i + j], o[j]) }) {
                repeat(o.size) { w.removeAt(i) }
                w.addAll(i, words(new))
                return w.joinToString(" ")
            }
        }
        return null
    }

    /** «Какая погода в Москве» + «а завтра» → «какая погода в москве завтра»; + «а в Питере» → «какая погода в питере». */
    fun merge(prev: String, add: String): String {
        val p = norm(prev); val x = norm(add)
        val xw = words(x)
        if (xw.isEmpty()) return p
        if (timeWords.any { it == x }) {
            var base = " $p "
            timeWords.forEach { base = base.replace(" $it ", " ") }
            return (base.trim() + " " + x).trim()
        }
        val pw = words(p)
        if (xw[0] in preps) {
            val i = pw.indexOfLast { it == xw[0] || (xw[0] == "во" && it == "в") || (xw[0] == "в" && it == "во") }
            if (i >= 0) {
                // Хвост после предлога до слова времени заменяем
                var end = i + 1
                while (end < pw.size && pw[end] !in preps && timeWords.none { t -> t == pw[end] }) end++
                return (pw.take(i) + xw + pw.drop(end)).joinToString(" ")
            }
        }
        // «Погода в Москве» + «а Питер» — меняем то, что после последнего предлога
        if (xw.size <= 2 && xw.none { it in questionWords }) {
            val i = pw.indexOfLast { it in preps }
            if (i >= 0 && i < pw.lastIndex) {
                var end = i + 1
                while (end < pw.size && timeWords.none { t -> t == pw[end] }) end++
                return (pw.take(i + 1) + xw + pw.drop(end)).joinToString(" ")
            }
        }
        return "$p $x"
    }

    /** Поправка «нет, Максиму», «не Маше, а Максиму»: с ней «нет» не значит «отмена». */
    fun isCorrection(prompt: String): Boolean {
        val t = norm(prompt)
        if (Regex("^(?:нет )?не (\\S+(?: \\S+)?) а (\\S+(?: \\S+)?)$").matches(t)) return true
        val m = Regex("^нет (\\S+(?: \\S+)?)$").find(t) ?: return false
        val y = m.groupValues[1]
        return y !in notCorrection && words(y).none { it in notCorrection }
    }

    // ---------------------------------------------------------------- главное

    /**
     * Восстановить короткую реплику по прошлому. [turns] — прошлые шаги, последний — самый свежий.
     * null — реплика самостоятельная (или продолжать нечего): обычный разбор.
     */
    fun resolve(prompt: String, turns: List<Turn>, now: Long): Result? {
        val t = norm(prompt)
        val w = words(t)
        if (w.isEmpty() || w.size > 9) return null
        val last = turns.lastOrNull()?.takeIf { now - it.at in 0..FRESH_MS }

        // Ответ на «Что выключить?»: «вайфай» → «выключи вайфай»
        if (last != null && last.route == CLARIFY_ROUTE && now - last.at < 2 * 60_000L && !hasVerb(w) && w.size <= 4 && w.none { it in questionWords })
            return Result(Kind.REWRITE, "${last.text} $t", "ответ на «что ${infinitive[last.text] ?: last.text}?»")
        val real = turns.filter { it.route != CLARIFY_ROUTE }
        val lastReal = real.lastOrNull()?.takeIf { now - it.at in 0..FRESH_MS }

        correction(t, lastReal)?.let { return it }
        pronoun(t, w, real, now)?.let { return it }
        if (lastReal == null) return withoutContext(t, w)

        // «Выключи», «а теперь выключи», «включи обратно» — тот же объект
        bareVerb(w)?.let { verb ->
            val s = subject(lastReal)
            if (s != null) {
                val appLike = s.first in setOf("открой", "закрой", "запусти")
                val target = when {
                    appLike && polarity(verb) == -1 -> "закрой"
                    appLike && polarity(verb) == 1 -> "открой"
                    verb in setOf("закрой", "открой") -> return null
                    else -> verb
                }
                return Result(Kind.REWRITE, "$target ${s.second}", "«$t» — про «${s.second}» из прошлой просьбы")
            }
            return Result(Kind.MODEL, lastReal.text, "«$t» без объекта")
        }
        // «Верни как было», «отмени» — обратное прошлому
        if (t in undoPhrases) {
            if (lastReal.route == "schedule") return null
            subject(lastReal)?.let { (v, o) -> opposite(v)?.let { return Result(Kind.REWRITE, "$it $o", "отменяю прошлое: «${lastReal.text}»") } }
            if (adjustable(lastReal)) return Result(Kind.REWRITE, invert(lastReal.text), "отменяю прошлое: «${lastReal.text}»")
            return Result(Kind.MODEL, lastReal.text, "«$t» — отменить прошлое")
        }
        // «Сильнее», «меньше» — после громче/ярче
        if (t in morePhrases || t in lessPhrases) {
            if (adjustable(lastReal)) {
                val more = t in morePhrases
                return Result(Kind.REWRITE, if (more) norm(lastReal.text) else invert(lastReal.text), if (more) "ещё раз то же" else "в обратную сторону")
            }
            return Result(Kind.MODEL, lastReal.text, "«$t» — про прошлое")
        }
        // «То же самое для Маши», «сделай так же»
        Regex("^(?:сделай |давай |а |и )?(?:то же самое|тоже самое|то же|так же|точно так же|аналогично)(?: (?:для|с|у|и|про) (.+))?$").find(t)?.let { m ->
            val x = m.groupValues[1]
            if (x.isBlank()) return Result(Kind.REWRITE, norm(lastReal.text), "повторяю прошлое")
            return swapTarget(lastReal, x) ?: Result(Kind.MODEL, lastReal.text, "«$t» — как прошлое, но для «$x»")
        }
        // «И блютуз тоже», «маме тоже», «и ещё раз»
        val also = Regex("^(?:и|а также|еще и|и еще|также и|а еще|плюс) (.+?)(?: тоже| также)?$").find(t)?.groupValues?.get(1)
            ?: Regex("^(.+?) (?:тоже|также)$").find(t)?.groupValues?.get(1)
        if (also != null) {
            val xw = words(also)
            if (also in setOf("раз", "разок", "еще раз", "раз еще")) return Result(Kind.REWRITE, norm(lastReal.text), "ещё раз")
            if (xw.size <= 3 && !hasVerb(xw) && xw.none { it in questionWords }) {
                swapTarget(lastReal, also)?.let { return it }
                return Result(Kind.REWRITE, merge(lastReal.text, also), "«$t» — к прошлой просьбе «${lastReal.text}»")
            }
        }
        // «А блютуз?», «а завтра?», «а в Питере?»
        if (w.size in 2..5 && w[0] == "а" && !hasVerb(w.drop(1))) {
            val x = w.drop(1).joinToString(" ")
            if (w[1] in questionWords || w[1] in setOf("почему", "зачем", "это", "ты", "я", "мне")) return Result(Kind.MODEL, lastReal.text, "вопрос к прошлому")
            val s = subject(lastReal)
            if (s != null && s.first in toggleVerbs) return Result(Kind.CONFIRM, "${s.first} $x", "«$t» после «${lastReal.text}»")
            if (contactOf(lastReal) != null) return Result(Kind.MODEL, lastReal.text, "«$t» после «${lastReal.text}»")
            return Result(Kind.REWRITE, merge(lastReal.text, x), "«$t» — к прошлой просьбе «${lastReal.text}»")
        }
        return null
    }

    /** Нет свежего прошлого: голый глагол — переспросить, обрывок — не угадывать. */
    private fun withoutContext(t: String, w: List<String>): Result? {
        if (w.size == 1 && (w[0] in toggleVerbs || w[0] == "отмени")) {
            val inf = infinitive[w[0]] ?: return null
            return Result(Kind.CLARIFY, "Что ${inf}?", w[0])
        }
        return null
    }

    /** «Выключи», «а теперь выключи обратно», «включи его» → глагол; иначе null. */
    private fun bareVerb(w: List<String>): String? {
        val core = w.dropWhile { it in leadFillers }.let { c -> c.dropLastWhile { it in tailFillers } }
        if (core.size != 1 || core[0] !in toggleVerbs) return null
        return mapOf("включить" to "включи", "выключить" to "выключи", "отключить" to "отключи")[core[0]] ?: core[0]
    }

    /** Подменить адресата («и маме тоже») или объект («и блютуз тоже») прошлой просьбы. */
    private fun swapTarget(last: Turn, x: String): Result? {
        contactOf(last)?.let { c ->
            replaceWord(last.text, c, x)?.let { return Result(Kind.REWRITE, it, "то же для «$x»") }
        }
        subject(last)?.let { (v, _) -> return Result(Kind.REWRITE, "$v $x", "то же для «$x»") }
        return null
    }

    private fun correction(t: String, last: Turn?): Result? {
        last ?: return null
        Regex("^(?:нет )?не (\\S+(?: \\S+)?) а (\\S+(?: \\S+)?)$").find(t)?.let { m ->
            val (x, y) = m.destructured
            replaceWord(last.text, x, y)?.let { return Result(Kind.REWRITE, it, "поправка: «$y» вместо «$x»") }
            return null
        }
        if (!isCorrection(t)) return null
        val y = t.removePrefix("нет ").trim()
        contactOf(last)?.let { c -> replaceWord(last.text, c, y)?.let { return Result(Kind.REWRITE, it, "поправка: «$y» вместо «$c»") } }
        subject(last)?.let { (v, o) -> if (words(y).none { it in toggleVerbs }) return Result(Kind.REWRITE, "$v $y", "поправка: «$y» вместо «$o»") }
        appOf(last)?.let { a -> replaceWord(last.text, a, y)?.let { return Result(Kind.REWRITE, it, "поправка: «$y» вместо «$a»") } }
        return null
    }

    /** «Позвони ему», «напиши ей что я еду», «закрой его». */
    private fun pronoun(t: String, w: List<String>, turns: List<Turn>, now: Long): Result? {
        if (w.size < 2) return null
        val recent = turns.filter { now - it.at in 0..PRONOUN_MS }.asReversed()
        val i = w.indexOfFirst { it in contactVerbs }
        if (i in 0..1) {
            val j = w.indexOfFirst { it in personPronouns }
            if (j in (i + 1)..(i + 2)) {
                val who = recent.firstNotNullOfOrNull { contactOf(it) }
                    ?: return Result(Kind.MODEL, turns.lastOrNull()?.text.orEmpty(), "«${w[j]}» — неизвестно кто")
                val out = w.toMutableList().also { it[j] = who }.joinToString(" ")
                return Result(Kind.REWRITE, out, "«${w[j]}» — это «$who»")
            }
        }
        val core = w.dropWhile { it in leadFillers }
        if (core.size in 2..3 && core[0] in setOf("открой", "закрой", "запусти", "перезапусти") && core.drop(1).all { it in thingPronouns || it in tailFillers } &&
            core.drop(1).any { it in thingPronouns }) {
            val app = recent.firstNotNullOfOrNull { appOf(it) } ?: return null
            return Result(Kind.REWRITE, "${core[0]} $app", "«${core.drop(1).joinToString(" ")}» — это «$app»")
        }
        return null
    }

    // ---------------------------------------------------------------- подсказка модели

    private fun ago(ms: Long): String = (ms / 60_000L).let { if (it < 1) "только что" else "$it мин назад" }

    /** Что недавно сделано: модель поймёт «его», «туда», «тоже», «ещё», «обратно». null — нечего сказать. */
    fun recentNote(turns: List<Turn>, now: Long): String? {
        val r = turns.filter { it.route != CLARIFY_ROUTE && now - it.at in 0..PRONOUN_MS }.takeLast(3)
        if (r.isEmpty()) return null
        val lines = r.map { t ->
            val did = t.calls.take(3).joinToString("; ") { c -> c.name + c.args.entries.filter { it.value.isNotBlank() }.take(3).joinToString(", ", "(", ")") { "${it.key}=${it.value.take(40)}" } }
            "• ${ago(now - t.at)}: «${t.text.take(80)}»" + (if (did.isNotBlank()) " → $did" else "") + (if (!t.ok) " (не вышло)" else "")
        }
        return "НЕДАВНО (короткие «его/её/ему/это/туда/тоже/ещё/обратно/а …?» — скорее всего про это):\n" + lines.joinToString("\n")
    }

    /** Подсказка модели о том, как понята короткая реплика. */
    fun note(original: String, r: Result): String = when (r.kind) {
        Kind.REWRITE -> "Реплика пользователя «${original.trim()}» продолжает разговор. Понимай её как: «${r.text}» (${r.why})."
        Kind.MODEL -> if (r.text.isBlank()) "Реплика пользователя «${original.trim()}» опирается на что-то, чего в разговоре нет (${r.why}). Коротко переспроси, ничего не делая наугад." else "Реплика пользователя «${original.trim()}» — продолжение прошлой просьбы «${r.text}» (${r.why}). Пойми её в этом контексте; если неясно, о чём речь, — коротко переспроси, ничего не переключая наугад."
        else -> ""
    }

    // ---------------------------------------------------------------- защита понималки

    private val complaintMarkers = listOf(
        "не работает", "не работают", "не подключается", "не подключаются", "не ловит", "не грузит", "не грузится", "не включается",
        "не выключается", "не видит", "не открывается", "не играет", "не слышно", "отваливается", "отключается", "пропадает", "пропал",
        "пропала", "тупит", "глючит", "тормозит", "лагает", "виснет", "плохо", "сел ", "села", "разряжается", "греется", "барахлит", "сбрасывается"
    )

    /** Жалоба или описание проблемы («вайфай отваливается», «блютуз наушники не подключаются»), а не просьба переключить. */
    fun isComplaint(prompt: String): Boolean {
        val t = norm(prompt)
        val w = words(t)
        if (w.isEmpty()) return false
        // Есть просьба-глагол («вайфай тупит, перезагрузи его») — это уже просьба, а не жалоба
        if (w.any { it in allVerbs }) return false
        val tt = "$t "
        return complaintMarkers.any { tt.contains(it) }
    }

    private fun polarity(word: String): Int = when (word) {
        in onToOff.keys -> 1
        in offToOn.keys -> -1
        else -> 0
    }

    /**
     * Понималка нашла похожий пример, но это ошибка: обратный смысл («выключи свет» → «включи фонарик»),
     * жалоба («блютуз не подключается» → «включи блютуз»), рассказ о себе («я еду домой» → «на главный экран»),
     * обрывок без смысла («и звук», «больше», «отмени»).
     */
    fun blockIntent(prompt: String, canonical: String, example: String): Boolean {
        val t = norm(prompt)
        val w = words(t)
        if (w.isEmpty()) return true
        val c = words(norm(canonical))
        // Обратный смысл
        val pp = w.map { polarity(it) }.firstOrNull { it != 0 } ?: 0
        val cp = c.map { polarity(it) }.firstOrNull { it != 0 } ?: 0
        if (pp != 0 && cp != 0 && pp != cp) return true
        // Жалоба не переключает
        if (isComplaint(prompt) && QuestionGuard.changingCanonical(canonical)) return true
        // Рассказ о себе понимаем только своими же примерами («я дома» — навык)
        val ex = words(norm(example))
        if (w[0] in setOf("я", "мы") || t.startsWith("у меня ") || t.startsWith("у нас ")) {
            if (ex.firstOrNull() != w[0]) return true
        }
        // Обрывки
        if (t in undoPhrases || t in morePhrases || t in lessPhrases || t in setOf("еще", "давай", "и", "а", "так", "ок", "ага")) return true
        if (w.size <= 3 && w[0] in setOf("и", "а") && !hasVerb(w)) return true
        // «Отмени» без «все» не отменяет всё запланированное
        if (c.contains("все") && c.firstOrNull()?.startsWith("отмен") == true && "все" !in w && "всё" !in w) return true
        return false
    }
}
