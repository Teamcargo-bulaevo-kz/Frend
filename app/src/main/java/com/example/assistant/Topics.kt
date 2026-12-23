package com.example.assistant

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Темы: то, что ассистент обдумал и собрал (Deliberate) — «Работа», «Покупки», «Переезд»… Разделы с пунктами,
 * отметки «сделано», какие просьбы привели к теме. Новое обдумывание по той же теме ДОПОЛНЯЕТ её: похожие пункты
 * не дублируются, ничего не удаляется. Удалить можно только самому, в экране «Темы», с подтверждением.
 * Команды: «мои темы», «что у меня по работе», «добавь в работу позвонить в банк», «отметь позвонить в банк в работе».
 * Хранится только на телефоне: Assistant/База/темы.json. Чистая часть проверяется тестами.
 */
object Topics {

    data class Item(val text: String, val done: Boolean = false, val at: Long = 0L)
    data class Section(val title: String, val items: List<Item>)
    data class Topic(val id: String, val name: String, val sections: List<Section>, val created: Long, val updated: Long, val requests: List<String> = emptyList()) {
        val total: Int get() = sections.sumOf { it.items.size }
        val doneCount: Int get() = sections.sumOf { s -> s.items.count { it.done } }
    }

    sealed class Cmd {
        object List : Cmd()
        data class Show(val name: String) : Cmd()
        /** rest — «работу позвонить в банк»: тема и пункт разделяются по известным темам. */
        data class Add(val rest: String) : Cmd()
        data class AddTo(val item: String, val name: String) : Cmd()
        data class Done(val item: String, val name: String) : Cmd()
        data class Remove(val name: String) : Cmd()
    }

    const val OTHER = "Разное"
    private const val SAVE_FAILED = "Не получилось сохранить тему: проверь место на телефоне."

    // ---------------------------------------------------------------- чистая логика

    private fun n(t: String) = TextMatch.normalize(t).replace('ё', 'е')
    private val preps = setOf("по", "про", "в", "во", "на", "о", "об", "для", "из", "тему", "теме", "темы", "список", "списку", "списке", "проект", "проекту", "проекте", "план", "плану", "плане", "мою", "мой", "моя", "моей")

    private fun stemEq(a: String, b: String) = Deliberate.SelfStem.eq(a, b)

    private fun words(raw: String) = n(raw).split(' ').filter { it.isNotBlank() }.dropWhile { it in preps }

    /** Тема по названию из фразы с учётом падежей: «по работе», «в работу», «тему переезд». */
    fun find(topics: List<Topic>, raw: String): Topic? {
        val w = words(raw)
        if (w.isEmpty()) return null
        val joined = w.joinToString(" ")
        topics.firstOrNull { n(it.name) == joined }?.let { return it }
        return topics.firstOrNull { t ->
            val tw = n(t.name).split(' ')
            tw.size == w.size && tw.zip(w).all { (x, y) -> stemEq(x, y) }
        }
    }

    /** «работу позвонить в банк» → тема «Работа» и пункт «позвонить в банк» (тема — первые 1–3 слова). */
    fun splitAdd(topics: List<Topic>, rest: String): Pair<Topic, String>? {
        val w = n(rest).split(' ').filter { it.isNotBlank() }.dropWhile { it in preps }
        for (k in 3 downTo 1) {
            if (w.size <= k) continue
            val t = find(topics, w.take(k).joinToString(" ")) ?: continue
            val item = w.drop(k).joinToString(" ").trimStart(':').trim()
            if (item.isNotBlank()) return t to item
        }
        return null
    }

    private fun same(a: String, b: String): Boolean {
        val x = n(a); val y = n(b)
        if (x == y) return true
        if (x.length < 4 || y.length < 4) return false
        // «Молоко 1 л» и «молоко 2 л» — разное: числа должны совпадать
        if (x.filter { it.isDigit() } != y.filter { it.isDigit() }) return false
        return TextMatch.similarity(x, y) >= 0.85
    }

    /**
     * Дополнить тему разделами плана: раздел с тем же названием дополняется, новые — в конец; пункт, похожий на уже
     * записанный в любом разделе, не добавляется. Ничего не удаляется.
     * reopen — если уже сделанный пункт просят снова («запомни купить молоко»), отметка снимается (считается добавленным).
     * @return тема и сколько пунктов добавлено
     */
    fun merge(t: Topic, add: List<Deliberate.Section>, request: String?, now: Long, reopen: Boolean = false): Pair<Topic, Int> {
        val sections = t.sections.toMutableList()
        var added = 0
        for (s in add) for (text in s.items) {
            val si = sections.indexOfFirst { sec -> sec.items.any { same(it.text, text) } }
            if (si >= 0) {
                val old = sections[si]
                val ii = old.items.indexOfFirst { same(it.text, text) }
                if (reopen && old.items[ii].done) {
                    sections[si] = old.copy(items = old.items.mapIndexed { i, x -> if (i == ii) x.copy(done = false, at = now) else x })
                    added++
                }
                continue
            }
            val idx = sections.indexOfFirst { same(it.title, s.title) }
            if (idx >= 0) sections[idx] = sections[idx].copy(items = sections[idx].items + Item(text, false, now))
            else sections += Section(s.title, listOf(Item(text, false, now)))
            added++
        }
        // Просьба хранится как сказана: всегда можно сверить, что ничего не потерялось
        val reqs = if (request.isNullOrBlank()) t.requests else (t.requests + request.trim().take(3000)).takeLast(20)
        return t.copy(sections = sections, updated = now, requests = reqs) to added
    }

    fun create(name: String, now: Long) = Topic(now.toString(36), Deliberate.topicName(name).ifBlank { OTHER }, emptyList(), now, now)

    /** Добавить один пункт (в «Разное» или в последний раздел, если он один). */
    fun addItem(t: Topic, text: String, now: Long): Pair<Topic, Boolean> {
        val item = text.trim().replaceFirstChar { it.uppercase() }
        if (item.isBlank()) return t to false
        val target = if (t.sections.size == 1) t.sections[0].title else OTHER
        val (nt, added) = merge(t, listOf(Deliberate.Section(target, listOf(item))), null, now, reopen = true)
        return if (added > 0) nt to true else t to false
    }

    /** Отметить пункт сделанным (или снять отметку): по похожему тексту. */
    fun mark(t: Topic, text: String, done: Boolean, now: Long): Pair<Topic, Item?> {
        val q = n(text)
        var hit: Item? = null
        fun matches(i: Item): Boolean { val x = n(i.text); return x == q || x.contains(q) && q.length >= 4 || same(x, q) }
        val sections = t.sections.map { s ->
            s.copy(items = s.items.map { i -> if (hit == null && matches(i)) i.copy(done = done).also { hit = it } else i })
        }
        return (if (hit != null) t.copy(sections = sections, updated = now) else t) to hit
    }

    fun setDone(t: Topic, section: Int, item: Int, done: Boolean, now: Long): Topic = t.copy(updated = now, sections = t.sections.mapIndexed { si, s ->
        if (si != section) s else s.copy(items = s.items.mapIndexed { ii, i -> if (ii == item) i.copy(done = done) else i })
    })

    fun editItem(t: Topic, section: Int, item: Int, text: String, now: Long): Topic = t.copy(updated = now, sections = t.sections.mapIndexed { si, s ->
        if (si != section) s else s.copy(items = s.items.mapIndexed { ii, i -> if (ii == item) i.copy(text = text.trim()) else i })
    })

    /** Удалить пункт (только из экрана, по кнопке с подтверждением). Пустой раздел убирается. */
    fun removeItem(t: Topic, section: Int, item: Int, now: Long): Topic = t.copy(updated = now, sections = t.sections.mapIndexed { si, s ->
        if (si != section) s else s.copy(items = s.items.filterIndexed { ii, _ -> ii != item })
    }.filter { it.items.isNotEmpty() })

    fun plural(n: Int, one: String, few: String, many: String): String {
        val a = n % 100; val b = n % 10
        return if (a in 11..14) many else when (b) { 1 -> one; in 2..4 -> few; else -> many }
    }

    /** Коротко текстом (для модели и голоса). */
    fun outline(t: Topic, maxChars: Int = 1500): String {
        val sb = StringBuilder("«${t.name}»")
        for (s in t.sections) {
            sb.append("\n").append(s.title).append(":")
            for (i in s.items) {
                val line = "\n• " + (if (i.done) "[сделано] " else "") + i.text
                if (sb.length + line.length > maxChars) { sb.append("\n…"); return sb.toString() }
                sb.append(line)
            }
        }
        return sb.toString()
    }

    /**
     * Понятный ответ словами (в чат и голосом): «В теме «Покупки» осталось 4. Молочное: молоко, сыр. Хлеб: батон.»
     * Спросили про раздел («какие овощи?») — только он. Сделанное не перечисляется.
     */
    fun answer(t: Topic, question: String = ""): String {
        if (t.total == 0) return "В теме «${t.name}» пока ничего нет."
        val w = n(question).split(' ').filter { it.length >= 4 }
        val asked = t.sections.filter { s -> n(s.title).split(' ').any { x -> x.length >= 4 && w.any { stemEq(it, x) } } && !stemEq(n(s.title), n(t.name)) }
        val left = (asked.ifEmpty { t.sections }).map { s -> s.title to s.items.filter { !it.done }.map { it.text } }.filter { it.second.isNotEmpty() }
        val count = left.sumOf { it.second.size }
        if (count == 0) return "В теме «${t.name}» всё сделано: ${t.doneCount} из ${t.total}."
        val head = "В теме «${t.name}» " + (if (t.doneCount > 0) "осталось $count" else "$count ${plural(count, "пункт", "пункта", "пунктов")}") + "."
        return head + " " + left.joinToString(" ") { (title, items) ->
            (if (left.size == 1 && title in setOf("Список", OTHER)) "" else "$title: ") + items.joinToString(", ") { it.trimEnd('.') } + "."
        }
    }

    /** Для чата: ответ словами и дерево с галочками. */
    fun show(t: Topic): String {
        if (t.total == 0) return answer(t)
        val root = JSONArray()
        t.sections.forEach { s -> root.put(JSONObject().put("text", s.title).put("children", JSONArray(Deliberate.shown(s.items.map { (if (it.done) "✓ " else "") + it.text })))) }
        return answer(t) + "\n" + VisualSpec.block(JSONObject().put("type", "tree").put("title", t.name).put("root", root))
    }

    /** Текст, чтобы поделиться темой. */
    fun shareText(t: Topic): String = buildString {
        append(t.name)
        t.sections.forEach { s ->
            append("\n\n").append(s.title)
            s.items.forEach { i -> append("\n").append(if (i.done) "☑ " else "☐ ").append(i.text) }
        }
    }

    /** Похожая тема для просьбы: названа прямо или угадана по словам. */
    fun related(topics: List<Topic>, request: String): Topic? {
        val w = n(request).split(' ').filter { it.length >= 3 }
        topics.firstOrNull { t -> n(t.name).split(' ').filter { it.length >= 3 }.let { tw -> tw.isNotEmpty() && tw.all { x -> w.any { stemEq(it, x) } } } }?.let { return it }
        val guess = Deliberate.guessTopic(request)
        if (guess == OTHER) return null
        // Тема названа иначе, но о том же: «что купить» → тема «Продукты»; или вопрос про пункт из темы
        return topics.firstOrNull { n(it.name) == n(guess) }
            ?: topics.firstOrNull { t -> Deliberate.guessTopic(t.name + " " + t.sections.joinToString(" ") { it.title }) == guess }
    }

    private val asksRecordedRe = Regex("(?<![\\p{L}])(купить|докупить|надо|нужно|список|списке|списка|запис\\p{L}*|запомн\\p{L}*|просил\\p{L}*|тема|теме|дела|задачи|план|плане|планах|осталось)(?![\\p{L}])")
    private val asksRe = Regex("^(а )?(что|чего|какие|какой|какая|сколько|есть ли|напомни что|покажи что|перечисли|прочитай|зачитай)(?![\\p{L}])")

    /**
     * Вопрос именно по записанному («что мне купить?», «какие дела по работе?», «я записал молоко?») — тема, по которой отвечать.
     * «Вайфай работает?», «какая погода дома» — не сюда.
     */
    fun forQuestion(topics: List<Topic>, question: String): Topic? {
        val t = n(question)
        if (!(QuestionGuard.isQuestion(question) || asksRe.containsMatchIn(t)) || !asksRecordedRe.containsMatchIn(t)) return null
        related(topics, question)?.let { return it }
        if (!Regex("запис|запомн|спис|просил").containsMatchIn(t)) return null
        // По словам пунктов: «а молоко я записал?»
        val w = t.split(' ').filter { it.length >= 4 && !asksRecordedRe.matches(it) }
        return topics.map { top -> top to top.sections.sumOf { s -> s.items.count { i -> n(i.text).split(' ').any { x -> x.length >= 4 && w.any { q -> stemEq(q, x) } } } } }
            .filter { it.second > 0 }.maxByOrNull { it.second }?.first
    }

    /** Тема для показа по названию или по смыслу: «в списке продуктов» → «Покупки». */
    fun findOrRelated(topics: List<Topic>, raw: String): Topic? =
        find(topics, raw) ?: if (words(raw).size in 1..2) related(topics, words(raw).joinToString(" ")) else null

    private val listRe = Regex("^(?:покажи |открой |какие )?(?:мои |все )?(?:темы|списки|проекты|планы)(?: и планы| и списки)?(?: у меня)?$|^что (?:я )?просил(?:а)?(?: тебя)? запомнить$")
    private val showRe1 = Regex("^(?:что у меня|что там|что есть|что осталось|что записано)(?: есть)? (?:по|про|в) (.+)$")
    private val showRe2 = Regex("^(?:покажи|открой|прочитай|зачитай|напомни)(?: мне)? (?:тему|список|проект|план)(?: по| про)? (.+)$")
    private val addRe1 = Regex("^(?:добавь|допиши|внеси|запиши) (?:в|во) (.+)$")
    private val addRe2 = Regex("^(?:добавь|допиши|внеси|запиши) (.+) (?:в|во) (?:тему|список|проект|план) (.+)$")
    private val doneRe = Regex("^(?:отметь|вычеркни|отметь как сделанное|отметь сделанным|отметь выполненным)(?: пункт)? (.+) (?:в|во|из) (?:теме |списке |проекте |плане )?(.+)$")
    private val removeRe = Regex("^(?:удали|сотри|забудь) (?:тему|список|проект) (.+)$")

    /** Разбор фразы про темы. Show/Add/Done выполняются, только если такая тема есть (иначе фраза идёт дальше). */
    fun parse(text: String): Cmd? {
        val t = n(text)
        if (listRe.matches(t)) return Cmd.List
        removeRe.matchEntire(t)?.let { return Cmd.Remove(it.groupValues[1]) }
        doneRe.matchEntire(t)?.let { return Cmd.Done(it.groupValues[1], it.groupValues[2]) }
        addRe2.matchEntire(t)?.let { return Cmd.AddTo(it.groupValues[1], it.groupValues[2]) }
        addRe1.matchEntire(t)?.let { return Cmd.Add(it.groupValues[1]) }
        showRe2.matchEntire(t)?.let { return Cmd.Show(it.groupValues[1]) }
        showRe1.matchEntire(t)?.let { return Cmd.Show(it.groupValues[1]) }
        return null
    }

    fun toJson(list: List<Topic>) = JSONArray().apply {
        list.forEach { t ->
            put(JSONObject().put("id", t.id).put("n", t.name).put("c", t.created).put("u", t.updated).put("r", JSONArray(t.requests))
                .put("s", JSONArray().apply {
                    t.sections.forEach { s -> put(JSONObject().put("t", s.title).put("i", JSONArray().apply {
                        s.items.forEach { i -> put(JSONObject().put("x", i.text).put("d", i.done).put("a", i.at)) }
                    })) }
                }))
        }
    }

    fun parseAll(a: JSONArray): List<Topic> = (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { o ->
        val secs = o.optJSONArray("s")?.let { sa -> (0 until sa.length()).mapNotNull { sa.optJSONObject(it) }.map { s ->
            Section(s.optString("t"), s.optJSONArray("i")?.let { ia -> (0 until ia.length()).mapNotNull { ia.optJSONObject(it) }.map { i ->
                Item(i.optString("x"), i.optBoolean("d"), i.optLong("a"))
            } }.orEmpty())
        } }.orEmpty()
        val reqs = o.optJSONArray("r")?.let { ra -> (0 until ra.length()).map { ra.optString(it) } }.orEmpty()
        Topic(o.optString("id"), o.optString("n"), secs, o.optLong("c"), o.optLong("u"), reqs)
    }.filter { it.id.isNotBlank() && it.name.isNotBlank() }

    // ---------------------------------------------------------------- хранение (телефон)

    private fun file(c: Context) = File(OfflineBrain.dataDir(c), "темы.json")

    @Synchronized
    fun all(c: Context): List<Topic> = try { parseAll(JSONArray(file(c).readText())) } catch (_: Exception) { emptyList() }

    /** true — записано. */
    @Synchronized
    private fun store(c: Context, list: List<Topic>): Boolean = try {
        val f = file(c)
        // Файл есть, но не читается: откладываем его в сторону, а не затираем
        if (f.exists() && f.length() > 0 && try { JSONArray(f.readText()); false } catch (_: Exception) { true })
            f.copyTo(File(f.parentFile, "темы-повреждено-${System.currentTimeMillis()}.json"), overwrite = true)
        // Сначала во временный файл: оборванная запись не испортит темы
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(toJson(list).toString(1))
        if (!tmp.renameTo(f)) { tmp.copyTo(f, overwrite = true); tmp.delete() }
        true
    } catch (_: Exception) { false }

    @Synchronized
    fun put(c: Context, t: Topic): Boolean = store(c, all(c).filterNot { it.id == t.id } + t)

    @Synchronized
    fun remove(c: Context, id: String): Boolean = store(c, all(c).filterNot { it.id == id })

    fun byId(c: Context, id: String): Topic? = all(c).firstOrNull { it.id == id }

    /** Сохранить обдуманный план: дополнить подходящую тему или создать новую. @return тема, новых пунктов, новая ли тема; null — не записалось */
    @Synchronized
    fun save(c: Context, p: Deliberate.Plan, request: String, remember: Boolean): Triple<Topic, Int, Boolean>? {
        val list = all(c)
        val now = System.currentTimeMillis()
        val existing = find(list, p.topic) ?: if (remember) findOrRelated(list, p.topic) else null
        val base = existing ?: create(p.topic, now)
        val (t, added) = merge(base, p.sections, request, now, reopen = remember)
        return if (put(c, t)) Triple(t, added, existing == null) else null
    }

    /** Подсказка модели: тема, упомянутая в просьбе (чтобы ассистент «помнил», что собрано). */
    fun hintFor(c: Context, prompt: String): String? {
        val list = all(c)
        if (list.isEmpty()) return null
        val hit = forQuestion(list, prompt) ?: related(list, prompt) ?: return null
        return "Записано у пользователя (тема «${hit.name}», он просил запомнить или собрать). ЕСЛИ вопрос об этом — ответь по записи понятно, " +
            "человеческим языком и по делу: спрашивают часть — только её; [сделано] не перечисляй; ничего не выдумывай сверх записанного. " +
            "Если вопрос о другом — не упоминай запись.\n" + outline(hit, 2500)
    }

    /** Выполнить команду. null — темы с таким названием нет: фраза идёт дальше обычным путём. */
    fun run(c: Context, cmd: Cmd): String? {
        val app = c.applicationContext
        val list = all(app)
        val now = System.currentTimeMillis()
        fun open(t: Topic?) {
            val i = android.content.Intent(app, TopicsActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            t?.let { i.putExtra(TopicsActivity.EXTRA_ID, it.id) }
            PhoneActions.launch(app, i)
        }
        return when (cmd) {
            Cmd.List -> {
                open(null)
                if (list.isEmpty()) "Тем пока нет. Скажи, например: «составь список дел по работе на неделю» — я обдумаю и сохраню."
                else "Твои темы: " + list.sortedByDescending { it.updated }.joinToString(", ") { "${it.name} (${it.total - it.doneCount} из ${it.total})" } + ". Открыл «Темы»."
            }
            is Cmd.Show -> findOrRelated(list, cmd.name)?.let { show(it) }
            is Cmd.Add -> splitAdd(list, cmd.rest)?.let { (t, item) ->
                val (nt, ok) = addItem(t, item, now)
                if (ok) { if (!put(app, nt)) return SAVE_FAILED; "Добавил в «${t.name}»: ${item.replaceFirstChar { it.uppercase() }}." } else "Это уже есть в «${t.name}»."
            }
            is Cmd.AddTo -> find(list, cmd.name)?.let { t ->
                val (nt, ok) = addItem(t, cmd.item, now)
                if (ok) { if (!put(app, nt)) return SAVE_FAILED; "Добавил в «${t.name}»: ${cmd.item.replaceFirstChar { it.uppercase() }}." } else "Это уже есть в «${t.name}»."
            }
            is Cmd.Done -> find(list, cmd.name)?.let { t ->
                val (nt, hit) = mark(t, cmd.item, true, now)
                if (hit == null) "В «${t.name}» не нашёл «${cmd.item}»." else { if (!put(app, nt)) return SAVE_FAILED; "Отметил: ${hit.text}. В «${t.name}» осталось ${nt.total - nt.doneCount}." }
            }
            is Cmd.Remove -> find(list, cmd.name)?.let { t ->
                open(t)
                "Удаляю только с подтверждением: открыл тему «${t.name}», внизу кнопка «Удалить тему»."
            }
        }
    }
}
