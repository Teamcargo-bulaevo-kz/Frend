package com.example.assistant

import org.json.JSONArray
import org.json.JSONObject

/**
 * Обдумывание важных задач: «Пятница, составь список дел по работе на неделю», «спланируй переезд»,
 * «подумай и подготовь план встречи с поставщиком, потом напомни мне завтра в 9».
 * Простые команды («включи музыку», «выключи вайфай») сюда не попадают: они выполняются сразу.
 *
 * Как работает: сначала модель думает над задачей и возвращает план целиком (тема, разделы с пунктами,
 * как поняла задачу, что сделать на телефоне); план сохраняется в «Темы» (дополняет тему, ничего не удаляя),
 * показывается деревом, и только потом выполняются действия. Сообщения, звонки и действия на экране —
 * после «да». Без интернета — простой план по словам самой просьбы.
 * Чистый Kotlin, есть тесты.
 */
object Deliberate {

    data class Section(val title: String, val items: List<String>)

    data class Plan(
        val topic: String,
        val title: String,
        val understood: String,
        val sections: List<Section>,
        val actions: List<String>,
        val notes: List<String>,
        val offline: Boolean = false
    ) {
        val itemCount: Int get() = sections.sumOf { it.items.size }
    }

    const val EXPLICIT = "explicit"
    const val STRUCTURE = "structure"
    const val MULTI = "multi"
    const val REMEMBER = "remember"

    private fun n(t: String) = TextMatch.normalize(t).replace('ё', 'е')

    private val L = "(?<![\\p{L}])"
    private val explicitRe = Regex("$L(подумай|обдумай|продумай|спланируй|распланируй|поразмысли|прикинь план|" +
        "помоги (спланировать|организовать|составить|продумать|подготовить|распланировать|структурировать|разобраться с планом))(?![\\p{L}])")
    private val structureRe = Regex("$L(составь|сделай|собери|подготовь|создай|набросай|распиши|оформи|сформируй|накидай)( мне| нам| для меня)? " +
        "(подробный |полный |общий |четкий |пошаговый )?(список|списки|план|планы|чек ?лист|чеклист|программу|расписание|меню|структуру|задачи|перечень|смету|бюджет|конспект|тз|техзадание|повестку)(?![\\p{L}])")
    private val organizeRe = Regex("$L(структурируй|систематизируй|упорядочь|разложи по полочкам|организуй|рассортируй мои задачи)(?![\\p{L}])")
    /** «Запомни список продуктов: молоко, хлеб…» — запомнить не как сказано, а разложив по смыслу. */
    private val rememberRe = Regex("^(?:запомни|запиши|сохрани|занеси)(?: себе| мне| пожалуйста)*(?: что| это)?(?:\\s*[:,—-])?\\s+(.+)$", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val listWordRe = Regex("$L(список|списки|перечень|продукты|покупки|рецепт|ингредиенты|расписание|лекарства)(?![\\p{L}])")
    /** Такое не уходит в модель: остаётся обычной заметкой на телефоне. */
    private val secretRe = Regex("$L(парол\\p{L}*|пин ?код\\p{L}*|пин|код\\p{L}*|cvv|cvc|карт[аыуе]|паспорт\\p{L}*|иин|инн|снилс|логин\\p{L}*|реквизит\\p{L}*)(?![\\p{L}])|\\d{4} ?\\d{4} ?\\d{4}")

    /** Что именно просят запомнить, если это стоит обдумать (список, перечисление, длинный текст); иначе null — обычная заметка. */
    fun rememberContent(text: String): String? {
        val m = rememberRe.matchEntire(text.trim()) ?: return null
        val body = m.groupValues[1].trim()
        val t = n(body)
        if (secretRe.containsMatchIn(t)) return null
        if (Regex("^(факт|когда |если |ассоциаци|сценари|алгоритм|навык|как |мои действия|я живу|зови |в базу|в заметк|заметку|это место|место |меня |мой город|мое имя|видео|аудио|звук|экран)").containsMatchIn(t)) return null
        val words = t.split(' ').filter { it.isNotBlank() }
        val separators = Regex("[,;\\n]").findAll(body).count() + Regex("\\s+и\\s+").findAll(body).count()
        return if ((separators >= 2 && words.size >= 3) || (listWordRe.containsMatchIn(t) && words.size >= 3) || words.size >= 14) body else null
    }

    private val optOutRe = Regex("$L(без плана|не думай|не обдумывай|просто сделай|сразу сделай|делай сразу)(?![\\p{L}])")

    /** Весомые самостоятельные действия: из-за нескольких таких просьба становится «важной задачей». Переключатели не в счёт. */
    private val weighty = setOf("напиши", "отправь", "позвони", "набери", "напомни", "запланируй", "подготовь", "запиши", "создай", "закажи", "купи", "составь", "добавь", "перешли")
    /** Следующий шаг зависит от результата этого («найди номер и отправь его»): такие просьбы ведёт обычный агент с функциями. */
    private val dependent = setOf("найди", "узнай", "посчитай", "сравни", "проверь", "переведи", "прочитай", "посмотри", "выбери")

    /** Наглядное (доска, чертёж, таблица) и списки из данных телефона — у них свои функции. */
    private val otherFeatureRe = Regex("$L(на доске|чертеж|начерти|нарисуй|схем|комнат|график|таблиц|диаграмм|карт[ау] мыслей|файл|песен|песн|трек|плейлист|музык|приложени|контакт|уведомлени|фото|над опытом|поспи)")
    /** «Подумай, почему небо синее» — вопрос: нужен ответ, а не план. */
    private val thinkQuestionRe = Regex("$L(почему|зачем|сколько|кто|что такое|что значит|какой|какая|какое|какие|когда|где|чей|правда ли|ответь|скажи)(?![\\p{L}])")
    private val againRe = Regex("^(?:подумай|обдумай)(?: еще| получше| хорошо| хорошенько| подольше| раз)*$")

    /** Почему просьбу стоит обдумать (REMEMBER, EXPLICIT, STRUCTURE, MULTI) или null — выполнять сразу как обычно. */
    fun reason(text: String): String? {
        val t = n(text)
        val words = t.split(' ').filter { it.isNotBlank() }
        if (words.size < 3 || optOutRe.containsMatchIn(t) || againRe.matches(t)) return null
        if (rememberRe.matches(text.trim())) return if (rememberContent(text) != null) REMEMBER else null
        if (otherFeatureRe.containsMatchIn(t)) return null
        val structure = structureRe.containsMatchIn(t) || organizeRe.containsMatchIn(t)
        if (explicitRe.containsMatchIn(t)) return if (!structure && thinkQuestionRe.containsMatchIn(t)) null else EXPLICIT
        if (structure) return STRUCTURE
        if (QuestionGuard.isQuestion(text) || words.any { it in dependent }) return null
        val verbs = words.count { it in weighty }
        return if (verbs >= 3 || (verbs >= 2 && words.size >= 10)) MULTI else null
    }

    private val timeStartRe = Regex("^(через |в \\d|в полночь|в полдень|завтра |послезавтра |сегодня |каждый |каждую |каждое |ежедневно |по расписанию|запланируй|отложи|утром |вечером )")

    /** Просьба начинается со времени: «в 9 утра составь план дня» — отложенная команда, а не «составь план: в 9 встреча». */
    fun startsWithTime(text: String) = timeStartRe.containsMatchIn(n(text))

    fun reasonTitle(r: String) = when (r) { EXPLICIT -> "попросил подумать"; STRUCTURE -> "нужен список или план"; REMEMBER -> "запомнить и разложить"; else -> "несколько важных дел" }

    /** Сообщения, звонки, деньги, удаление, нажатия на экране — никогда без «да». */
    fun risky(action: String): Boolean {
        val t = " " + n(action) + " "
        return listOf("напиши", "отправь", "перешли", "скинь", "сообщи", "скажи", "ответь", "позвони", "набери", "вызови", "удали", "сотри", "очисти", "забудь",
            "отмени", "закрой", "оплати", "заплати", "закажи", "купи", "нажми", "перезагрузи").any { t.contains(" $it ") } || t.contains(" на экране ") ||
            Regex(" переведи (\\d|деньги|денег|рубл|тенге|сумм)").containsMatchIn(t)
    }

    private val autoVerbs = setOf("напомни", "запланируй", "поставь", "включи", "выключи", "запиши", "запомни", "открой")

    /** Можно выполнить сразу: только известные безобидные команды. Всё прочее ждёт «да» (действия придумала модель). */
    fun auto(action: String): Boolean = !risky(action) && n(action).split(' ').any { it in autoVerbs }

    /** «Да» на шаг плана разрешает именно его: «напиши Максиму» — сообщение, но не звонок и не удаление. */
    fun approves(step: String, tool: String): Boolean {
        val w = n(step).split(' ')
        fun has(vararg v: String) = v.any { it in w }
        return when (tool) {
            "message_contact" -> has("напиши", "отправь", "перешли", "скинь", "сообщи", "скажи", "ответь")
            "call_contact" -> has("позвони", "набери", "вызови")
            "quick_setting" -> has("включи", "выключи", "поставь")
            "schedule_command" -> has("напиши", "отправь", "сообщи", "позвони", "включи", "выключи", "запланируй", "напомни", "поставь")
            else -> false
        }
    }

    // ---------------------------------------------------------------- модель

    /** Системная инструкция для обдумывания. name — как пользователь зовёт ассистента. */
    fun systemPrompt(name: String, now: String, topics: List<String>, related: String?, remember: Boolean = false): String = buildString {
        append("Ты — личный ассистент «$name» на телефоне пользователя. Сейчас $now. ")
        if (remember) {
            append("Пользователь просит ЗАПОМНИТЬ. Ничего не выполняй (actions пустой). Сначала обдумай, что это и зачем ему, ")
            append("и разложи так, чтобы потом самому легко и понятно ответить на любой вопрос об этом: сгруппируй по смыслу ")
            append("(например, продукты — по отделам магазина: молочное, хлеб, овощи и фрукты, мясо; дела — по срочности или по месту), ")
            append("приведи к единому виду, сохрани количества, сроки и детали. Ничего не теряй и не добавляй от себя, кроме названий разделов. ")
            append("Если это дополняет уже записанное — добавь только новое; но пункт с пометкой [сделано], о котором просят снова, повтори. В understood — одной фразой, что запомнил.\n")
        }
        append("Пользователь дал ВАЖНУЮ задачу. Не выполняй её сразу: сначала обдумай. Пойми, чего он хочет на самом деле, ")
        append("определи тему (сфера жизни или проект: «Работа», «Дом», «Покупки», «Переезд», «Здоровье», «Поездка в Алматы»…), ")
        append("собери результат полноценно и структурно: разделы с конкретными пунктами, по порядку и по смыслу, а не так, как сказано вслух. ")
        if (!remember) append("Дополни очевидно нужным, что пользователь забыл, но не выдумывай фактов (имён, цен, дат), которых нет. ")
        append("Пункты короткие и конкретные (что сделать или что взять), без нумерации и без эмодзи.\n")
        if (topics.isNotEmpty()) append("Темы, которые уже есть (если подходит — используй то же название): ${topics.take(30).joinToString(", ") { "«$it»" }}.\n")
        if (!related.isNullOrBlank()) append("Что уже записано в похожей теме (не повторяй это, добавляй только новое):\n$related\n")
        append("Действия на телефоне (actions) — только те, о которых пользователь попросил или которые прямо следуют из просьбы: ")
        append("напоминания, запланированные команды, сообщения, звонки, будильники. Каждое — одной командой по-русски, как сказал бы человек, ")
        append("с временем, если оно названо: «напомни завтра в 9:00 позвонить поставщику», «в 18:00 напиши Максиму, что отчёт готов». ")
        append("Если просили только список или план — actions пустой. Никаких оплат и удалений.\n")
        append("Ответь ТОЛЬКО JSON без пояснений вокруг:\n")
        append("{\"topic\":\"Работа\",\"title\":\"Дела на неделю\",\"understood\":\"как понял задачу одним предложением\",")
        append("\"sections\":[{\"title\":\"Раздел\",\"items\":[\"пункт\",\"пункт\"]}],\"actions\":[\"команда\"],\"notes\":[\"что предположил или что стоит уточнить\"]}")
    }

    private fun cleanLine(s: String, max: Int) = s.replace(Regex("^\\s*(?:[-•*▪]|\\d+[.)])\\s*"), "").replace(Regex("\\s+"), " ").trim().take(max)

    /** Название темы: с большой буквы, коротко. */
    fun topicName(raw: String): String {
        val t = raw.replace(Regex("[«»\"'`]"), "").replace(Regex("\\s+"), " ").trim().take(40)
        return t.replaceFirstChar { it.uppercase() }
    }

    private fun strings(a: JSONArray?, max: Int, len: Int): List<String> =
        if (a == null) emptyList() else (0 until a.length()).mapNotNull { i ->
            when (val v = a.opt(i)) { is String -> v; is JSONObject -> v.optString("text", v.optString("title", "")); else -> null }
        }.map { cleanLine(it, len) }.filter { it.isNotBlank() }.distinct().take(max)

    /** Разбор ответа модели (JSON, возможно в ```json … ``` или с текстом вокруг). null — не план. */
    fun parse(text: String, request: String): Plan? {
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        val o = try { JSONObject(text.substring(start, end + 1)) } catch (_: Exception) { return null }
        val sections = o.optJSONArray("sections")?.let { a ->
            (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { s ->
                Section(cleanLine(s.optString("title"), 80).ifBlank { "Список" }, strings(s.optJSONArray("items"), 30, 200))
            }.filter { it.items.isNotEmpty() }.take(12)
        } ?: emptyList()
        val actions = strings(o.optJSONArray("actions"), 8, 200)
        if (sections.isEmpty() && actions.isEmpty()) return null
        val topic = topicName(o.optString("topic")).ifBlank { guessTopic(request) }
        return Plan(topic, cleanLine(o.optString("title"), 80).ifBlank { topic }, cleanLine(o.optString("understood"), 300),
            sections, actions, strings(o.optJSONArray("notes"), 3, 200))
    }

    // ---------------------------------------------------------------- без интернета

    private val topicWords = listOf(
        "Работа" to listOf("работ", "офис", "склад", "клиент", "отчет", "совещан", "начальник", "поставщик", "заказчик", "сотрудник", "проект", "планерк", "договор", "смен"),
        "Покупки" to listOf("купи", "покуп", "магазин", "продукт", "рынок"),
        "Дом" to listOf("дом", "квартир", "ремонт", "уборк", "убрат", "кухн"),
        "Здоровье" to listOf("врач", "здоров", "таблет", "лекарств", "спорт", "трениров", "зал", "анализ"),
        "Учёба" to listOf("учеб", "экзамен", "урок", "курс", "лекци", "домашк"),
        "Поездка" to listOf("поездк", "отпуск", "путешеств", "билет", "отел", "чемодан", "командировк"),
        "Финансы" to listOf("деньг", "бюджет", "расход", "кредит", "оплат", "зарплат", "налог"),
        "Машина" to listOf("машин", "авто", "шин", "техосмотр", "бензин", "страховк"),
        "Праздник" to listOf("день рождени", "праздник", "подар", "гост", "юбилей", "свадьб")
    )

    fun guessTopic(text: String): String {
        // «Вайфай работает?» — не про работу
        val t = " " + n(text).split(' ').filterNot { it.startsWith("работает") || it.startsWith("работают") || it.startsWith("работал") }.joinToString(" ") + " "
        val best = topicWords.map { (name, stems) -> name to stems.count { s -> t.contains(" $s") } }.maxByOrNull { it.second }
        return if (best != null && best.second > 0) best.first else "Разное"
    }

    private val joinRe = Regex("\\s*(?:,|;|\\n| и потом | а потом | потом | затем | после этого | а также | и ещё | и еще )\\s*")
    private val leadRe = Regex("^(?:пятница|френд|frend|слушай|пожалуйста|подумай|обдумай|продумай|запомни|запиши|сохрани|себе|мне|что|и|а|ну)\\s+")
    private val listHeadRe = Regex("^(?:список|перечень)(?: (?:продуктов|покупок|дел|задач|вещей|лекарств))?\\s*")

    /** Простой план без модели: пункты из перечисления, действия из частей с весомым глаголом. */
    fun offline(request: String): Plan {
        // Делим по запятым и связкам до нормализации (она убирает знаки препинания)
        val parts = request.lowercase().split(joinRe).map { var p = n(it); while (leadRe.containsMatchIn(p)) p = p.replaceFirst(leadRe, ""); p }.filter { it.isNotBlank() }
        val actions = parts.filter { p -> p.substringBefore(' ') in weighty && !structureRe.containsMatchIn(p) && p.split(' ').size >= 3 && Regex("\\d|завтра|сегодня|через|утром|вечером|в понедельник|во вторник|в среду|в четверг|в пятницу|в субботу|в воскресенье").containsMatchIn(p) }
        // Пункты: после двоеточия или после «список/план … :»
        // Двоеточие с пробелом: «9:30» — это время
        val afterColon = request.split(Regex(":\\s+"), 2).getOrElse(1) { "" }.trim()
        val itemsSource = if (afterColon.isNotBlank()) afterColon.split(joinRe).flatMap { it.split(Regex("\\s+и\\s+")) } else parts.filter { it !in actions }
        val items = itemsSource.map { cleanLine(it.replace(structureRe, "").replace(explicitRe, ""), 200).trim().trim(',', '.') }
            .map { var x = it; while (leadRe.containsMatchIn(x)) x = x.replaceFirst(leadRe, ""); x.replaceFirst(listHeadRe, "") }
            .map { it.replaceFirst(Regex("^(?:по работе|для работы|на неделю|на завтра|на сегодня|на день)\\s*"), "") }
            .filter { it.split(' ').any { w -> w.length >= 3 } }
            .map { it.replaceFirstChar { c -> c.uppercase() } }.distinct().take(30)
        val topic = guessTopic(request)
        val sections = if (items.isEmpty()) emptyList() else listOf(Section("Список", items))
        return Plan(topic, topic, "", sections.ifEmpty { if (actions.isEmpty()) listOf(Section("Список", listOf(cleanLine(request, 200)))) else emptyList() },
            actions, listOf("Модель сейчас недоступна: разложил по словам просьбы. Позже скажи «подумай ещё над темой «$topic»»."), offline = true)
    }

    /**
     * «Запомни»: ничего не должно потеряться. Перечисленное, чего нет в плане модели (по словам и числам), добавляется разделом «Ещё».
     */
    fun keepAll(p: Plan, content: String): Plan {
        val body = content.split(Regex(":\\s+"), 2).let { if (it.size == 2 && it[0].split(' ').size <= 6) it[1] else content }
        val pieces = body.split(Regex("[,;\\n]")).map { it.trim() }.filter { it.isNotBlank() }
        if (pieces.size < 2) return p
        val have = p.sections.flatMap { s -> s.items + s.title }.flatMap { n(it).split(' ') }.toSet()
        fun known(w: String) = if (w.any { it.isDigit() }) w in have else have.any { h -> SelfStem.eq(h, w) }
        val lost = pieces.filter { piece ->
            val w = n(piece).split(' ').filter { x -> x.length >= 4 || x.any { it.isDigit() } }
            w.isNotEmpty() && (w.filter { x -> x.any { it.isDigit() } }.any { !known(it) } || w.count { known(it) } * 2 < w.size)
        }.map { cleanLine(it, 200).replaceFirstChar { c -> c.uppercase() } }
        return if (lost.isEmpty()) p else p.copy(sections = p.sections + Section("Ещё", lost))
    }

    /** Одна основа слова: «молока» и «молоко». */
    object SelfStem {
        fun eq(a: String, b: String): Boolean {
            if (a == b) return true
            val common = a.zip(b).takeWhile { it.first == it.second }.size
            val shorter = minOf(a.length, b.length)
            return shorter >= 3 && common >= maxOf(3, shorter - 2)
        }
    }

    // ---------------------------------------------------------------- показ

    /** Схема показывает до 20 пунктов раздела: остальное не прячем молча. */
    fun shown(items: List<String>): List<String> = if (items.size <= 20) items else items.take(19) + "…и ещё ${items.size - 19} — в «Темах»"

    /** План деревом: тема → разделы → пункты. */
    fun visual(p: Plan): String {
        val root = JSONArray()
        p.sections.forEach { s -> root.put(JSONObject().put("text", s.title).put("children", JSONArray(shown(s.items)))) }
        return VisualSpec.block(JSONObject().put("type", "tree").put("title", "${p.topic}: ${p.title}".take(80)).put("root", root))
    }

    /**
     * Ответ в чат. Первая фраза — итог для голоса. added — сколько пунктов новых (остальные уже были в теме),
     * done — выполненные действия с результатом, waiting — ждут «да».
     */
    fun render(p: Plan, added: Int, newTopic: Boolean, done: List<Pair<String, String>>, waiting: List<String>, remember: Boolean = false,
               saved: Boolean = true, failed: Int = 0): String {
        val head = StringBuilder(if (!saved) "Обдумал, но сохранить не получилось: проверь место на телефоне. " else if (remember) "Запомнил и разложил. " else "Обдумал. ")
        if (p.itemCount > 0) {
            head.append(if (newTopic) "Новая тема «${p.topic}»" else "Тема «${p.topic}»")
            head.append(": ${p.itemCount} ${plural(p.itemCount, "пункт", "пункта", "пунктов")}")
            if (p.sections.size > 1) head.append(" в ${p.sections.size} ${plural(p.sections.size, "разделе", "разделах", "разделах")}")
            if (!newTopic && added < p.itemCount) head.append(", новых $added")
            head.append(if (saved) ", сохранил." else ".")
        }
        val okCount = done.size - failed
        if (okCount > 0) head.append(" Выполнил $okCount ${plural(okCount, "действие", "действия", "действий")}.")
        if (failed > 0) head.append(" Не получилось: $failed.")
        if (waiting.isNotEmpty()) head.append(" Ещё ${waiting.size} ${plural(waiting.size, "действие", "действия", "действий")} — после твоего «да».")
        val out = StringBuilder(head.toString().replace("  ", " ").trim())
        if (p.understood.isNotBlank()) out.append("\nКак понял: ").append(p.understood)
        if (p.sections.isNotEmpty()) out.append("\n").append(visual(p))
        if (done.isNotEmpty()) {
            out.append("\n\nДействия:")
            done.forEach { (a, r) -> out.append("\n• ").append(a).append(" — ").append(r.lines().firstOrNull { it.isNotBlank() }.orEmpty().take(120)) }
        }
        if (waiting.isNotEmpty()) {
            out.append("\n\nСделать? Скажи «да» или «нет»:")
            waiting.forEach { out.append("\n• ").append(it) }
        }
        if (p.notes.isNotEmpty()) {
            out.append("\n\nУчёл:")
            p.notes.forEach { out.append("\n• ").append(it) }
        }
        return out.toString()
    }

    private fun plural(n: Int, one: String, few: String, many: String): String {
        val a = n % 100; val b = n % 10
        return if (a in 11..14) many else when (b) { 1 -> one; in 2..4 -> few; else -> many }
    }
}
