package com.example.assistant

import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * Книги на телефоне без интернета (чистый Kotlin, есть тесты): разбор txt, fb2 и epub в главы и абзацы,
 * поиск по книге, поиск ответа на вопрос в тексте и короткий пересказ главы (выбор главных предложений).
 */
object Books {

    data class Chapter(val title: String, val paragraphs: List<String>)
    data class Book(val title: String, val author: String, val chapters: List<Chapter>) {
        val totalChars: Int by lazy { chapters.sumOf { c -> c.paragraphs.sumOf { it.length } } }
    }
    data class Pos(val chapter: Int, val paragraph: Int)
    data class Hit(val pos: Pos, val snippet: String, val score: Double = 0.0)

    // ---------------------------------------------------------------- кодировка и сущности

    /** UTF-8, UTF-16 по BOM, иначе Windows-1251 (старые русские txt и fb2). */
    fun decode(bytes: ByteArray, declared: String? = null): String {
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        declared?.let { d -> try { if (!d.equals("utf-8", true)) return String(bytes, Charset.forName(d)) } catch (_: Exception) {} }
        val start = if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) 3 else 0
        return try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes, start, bytes.size - start)).toString()
        } catch (_: Exception) { String(bytes, Charset.forName("windows-1251")) }
    }

    private val entities = mapOf("nbsp" to " ", "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "laquo" to "«", "raquo" to "»",
        "mdash" to "—", "ndash" to "–", "hellip" to "…", "bdquo" to "„", "ldquo" to "“", "rdquo" to "”", "shy" to "", "copy" to "©")

    fun unescape(s: String): String = Regex("&(#x[0-9a-fA-F]+|#\\d+|[a-zA-Z]+);").replace(s) { m ->
        val e = m.groupValues[1]
        when {
            e.startsWith("#x") -> e.drop(2).toIntOrNull(16)?.let { String(Character.toChars(it)) } ?: m.value
            e.startsWith("#") -> e.drop(1).toIntOrNull()?.let { String(Character.toChars(it)) } ?: m.value
            else -> entities[e.lowercase()] ?: m.value
        }
    }

    private fun stripTags(s: String) = unescape(s.replace(Regex("<[^>]+>"), " ")).replace(Regex("\\s+"), " ").trim()

    // ---------------------------------------------------------------- txt

    private val chapterLine = Regex("^(глава|часть|книга|chapter|part|пролог|эпилог|предисловие|послесловие|вступление|заключение)(\\s|\\.|$).{0,70}$", RegexOption.IGNORE_CASE)
    private val numberLine = Regex("^([IVXLC]{1,7}|\\d{1,3})\\.?$")

    fun parseTxt(text: String, fileName: String = "Книга"): Book {
        val lines = text.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val blank = lines.count { it.isBlank() }
        // Абзацы через пустые строки (тогда строки внутри склеиваем) или по строке на абзац
        val byBlank = blank > lines.size / 6
        val chapters = ArrayList<Chapter>()
        var title = ""
        var paras = ArrayList<String>()
        val sb = StringBuilder()
        fun flushPara() { val p = sb.toString().replace(Regex("\\s+"), " ").trim(); if (p.isNotEmpty()) paras.add(p); sb.clear() }
        fun flushChapter(newTitle: String) {
            flushPara()
            if (paras.isNotEmpty() || title.isNotEmpty()) chapters.add(Chapter(title.ifEmpty { "Начало" }, paras))
            paras = ArrayList(); title = newTitle
        }
        for (raw in lines) {
            val line = raw.trim()
            if (line.isEmpty()) { flushPara(); continue }
            if (line.length <= 80 && (chapterLine.matches(line) || numberLine.matches(line))) { flushChapter(line); continue }
            if (byBlank) { if (sb.isNotEmpty()) sb.append(' '); sb.append(line) } else { flushPara(); sb.append(line); flushPara() }
        }
        flushChapter("")
        val clean = chapters.filter { it.paragraphs.isNotEmpty() }
        val result = if (clean.size >= 2) clean else splitParts(clean.flatMap { it.paragraphs })
        // Первая короткая строка часто название
        val bookTitle = fileName.substringBeforeLast('.').replace('_', ' ').trim().ifEmpty { "Книга" }
        return Book(bookTitle, "", result)
    }

    /** Глав нет — режем на части примерно по 40 абзацев. */
    private fun splitParts(paras: List<String>): List<Chapter> =
        if (paras.isEmpty()) emptyList() else paras.chunked(40).mapIndexed { i, p -> Chapter("Часть ${i + 1}", p) }

    // ---------------------------------------------------------------- fb2

    fun parseFb2(raw: String): Book {
        var x = raw
        x.indexOf("<binary").takeIf { it > 0 }?.let { x = x.substring(0, it) }
        val desc = Regex("<title-info>(.*?)</title-info>", RegexOption.DOT_MATCHES_ALL).find(x)?.groupValues?.get(1).orEmpty()
        val title = Regex("<book-title>(.*?)</book-title>", RegexOption.DOT_MATCHES_ALL).find(desc)?.groupValues?.get(1)?.let { stripTags(it) }.orEmpty()
        val author = Regex("<author>(.*?)</author>", RegexOption.DOT_MATCHES_ALL).find(desc)?.groupValues?.get(1)?.let { a ->
            listOf("first-name", "middle-name", "last-name").mapNotNull { Regex("<$it>(.*?)</$it>", RegexOption.DOT_MATCHES_ALL).find(a)?.groupValues?.get(1)?.let { v -> stripTags(v) } }
                .filter { it.isNotBlank() }.joinToString(" ")
        }.orEmpty()
        // Основное тело без сносок
        val bodies = Regex("<body([^>]*)>(.*?)</body>", RegexOption.DOT_MATCHES_ALL).findAll(x).filter { !it.groupValues[1].contains("notes") }.map { it.groupValues[2] }.toList()
        val chapters = ArrayList<Chapter>()
        var curTitle = ""
        var paras = ArrayList<String>()
        fun flush() { if (paras.isNotEmpty()) chapters.add(Chapter(curTitle.ifEmpty { if (chapters.isEmpty()) "Начало" else "Глава ${chapters.size + 1}" }, paras)); paras = ArrayList() }
        val token = Regex("<title>(.*?)</title>|<(p|v|subtitle|text-author)(\\s[^>]*)?>(.*?)</\\2>", RegexOption.DOT_MATCHES_ALL)
        for (body in bodies) for (m in token.findAll(body)) {
            if (m.groupValues[1].isNotEmpty() || m.value.startsWith("<title>")) {
                val t = Regex("<p>(.*?)</p>", RegexOption.DOT_MATCHES_ALL).findAll(m.groupValues[1]).joinToString(". ") { stripTags(it.groupValues[1]) }.ifBlank { stripTags(m.groupValues[1]) }
                // Заголовки подряд без текста (часть, затем глава) — один заголовок
                if (paras.isEmpty() && curTitle.isNotEmpty() && t.isNotBlank()) { curTitle = "$curTitle. $t".take(120); continue }
                flush(); curTitle = t
            } else {
                stripTags(m.groupValues[4]).takeIf { it.isNotBlank() }?.let { paras.add(it) }
            }
        }
        flush()
        // Первая «глава» — название книги без текста: склеиваем
        return Book(title.ifBlank { "Книга" }, author, chapters.filter { it.paragraphs.isNotEmpty() })
    }

    fun fb2Encoding(head: ByteArray): String? =
        Regex("encoding=[\"']([\\w-]+)[\"']").find(String(head, 0, minOf(head.size, 200), Charsets.ISO_8859_1))?.groupValues?.get(1)

    // ---------------------------------------------------------------- epub

    /** [entries] — файлы архива по пути внутри zip. */
    fun parseEpub(entries: Map<String, ByteArray>): Book {
        fun text(name: String) = entries[name]?.let { decode(it) }.orEmpty()
        val container = text("META-INF/container.xml")
        val opfPath = Regex("full-path=\"([^\"]+)\"").find(container)?.groupValues?.get(1) ?: entries.keys.firstOrNull { it.endsWith(".opf") } ?: return Book("Книга", "", emptyList())
        val opf = text(opfPath)
        val base = opfPath.substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" }
        val title = Regex("<dc:title[^>]*>(.*?)</dc:title>", RegexOption.DOT_MATCHES_ALL).find(opf)?.groupValues?.get(1)?.let { stripTags(it) }.orEmpty()
        val author = Regex("<dc:creator[^>]*>(.*?)</dc:creator>", RegexOption.DOT_MATCHES_ALL).find(opf)?.groupValues?.get(1)?.let { stripTags(it) }.orEmpty()
        val manifest = Regex("<item\\s[^>]*>").findAll(opf).mapNotNull { m ->
            val tag = m.value
            val id = Regex("id=\"([^\"]+)\"").find(tag)?.groupValues?.get(1)
            val href = Regex("href=\"([^\"]+)\"").find(tag)?.groupValues?.get(1)
            if (id != null && href != null) id to href else null
        }.toMap()
        val spine = Regex("<itemref\\s[^>]*idref=\"([^\"]+)\"").findAll(opf).map { it.groupValues[1] }.toList()
        val chapters = ArrayList<Chapter>()
        for (id in spine) {
            val href = manifest[id] ?: continue
            val path = normalizePath(base + java.net.URLDecoder.decode(href.substringBefore('#'), "UTF-8"))
            val html = text(path)
            if (html.isEmpty()) continue
            val (t, paras) = htmlChapter(html)
            if (paras.isEmpty()) continue
            chapters.add(Chapter(t.ifBlank { "Глава ${chapters.size + 1}" }, paras))
        }
        return Book(title.ifBlank { "Книга" }, author, chapters)
    }

    private fun normalizePath(p: String): String {
        val out = ArrayList<String>()
        p.split('/').forEach { s -> when (s) { "", "." -> {}; ".." -> if (out.isNotEmpty()) out.removeAt(out.lastIndex); else -> out.add(s) } }
        return out.joinToString("/")
    }

    /** Заголовок и абзацы из xhtml главы. */
    fun htmlChapter(html: String): Pair<String, List<String>> {
        val body = Regex("<body[^>]*>(.*)</body>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)).find(html)?.groupValues?.get(1) ?: html
        val cleaned = body.replace(Regex("<(script|style)[^>]*>.*?</\\1>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)), " ")
        val heading = Regex("<h[1-3][^>]*>(.*?)</h[1-3]>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)).find(cleaned)?.groupValues?.get(1)?.let { stripTags(it) }.orEmpty()
        val blocks = cleaned.split(Regex("</?(p|div|h[1-6]|li|br|blockquote|tr)[^>]*>", RegexOption.IGNORE_CASE))
            .map { stripTags(it) }.filter { it.isNotBlank() }
        val paras = if (heading.isNotEmpty() && blocks.firstOrNull() == heading) blocks.drop(1) else blocks
        return heading.take(120) to paras
    }

    // ---------------------------------------------------------------- хранение

    fun toJson(b: Book): String = JSONObject().put("title", b.title).put("author", b.author).put("chapters", JSONArray().apply {
        b.chapters.forEach { c -> put(JSONObject().put("t", c.title).put("p", JSONArray(c.paragraphs))) }
    }).toString()

    fun fromJson(s: String): Book? = try {
        val o = JSONObject(s)
        val arr = o.getJSONArray("chapters")
        Book(o.optString("title"), o.optString("author"), (0 until arr.length()).map { i ->
            val c = arr.getJSONObject(i); val p = c.getJSONArray("p")
            Chapter(c.optString("t"), (0 until p.length()).map { p.getString(it) })
        })
    } catch (_: Exception) { null }

    // ---------------------------------------------------------------- позиция

    fun progress(b: Book, pos: Pos): Int {
        if (b.totalChars == 0) return 0
        var before = 0
        for (i in 0 until pos.chapter.coerceAtMost(b.chapters.size)) before += b.chapters[i].paragraphs.sumOf { it.length }
        b.chapters.getOrNull(pos.chapter)?.paragraphs?.take(pos.paragraph)?.forEach { before += it.length }
        return (before * 100L / b.totalChars).toInt().coerceIn(0, 100)
    }

    fun next(b: Book, pos: Pos): Pos? {
        val ch = b.chapters.getOrNull(pos.chapter) ?: return null
        if (pos.paragraph + 1 < ch.paragraphs.size) return Pos(pos.chapter, pos.paragraph + 1)
        var c = pos.chapter + 1
        while (c < b.chapters.size) { if (b.chapters[c].paragraphs.isNotEmpty()) return Pos(c, 0); c++ }
        return null
    }

    fun clamp(b: Book, pos: Pos): Pos {
        val c = pos.chapter.coerceIn(0, maxOf(0, b.chapters.size - 1))
        val p = pos.paragraph.coerceIn(0, maxOf(0, (b.chapters.getOrNull(c)?.paragraphs?.size ?: 1) - 1))
        return Pos(c, p)
    }

    // ---------------------------------------------------------------- поиск и вопросы

    private val stop = setOf("и", "в", "во", "не", "на", "что", "как", "это", "кто", "где", "когда", "почему", "зачем", "ли", "а", "но", "по", "из", "у", "о", "об", "за", "к", "с", "со",
        "от", "до", "для", "был", "была", "было", "были", "он", "она", "они", "оно", "его", "ее", "её", "их", "там", "тут", "так", "же", "бы", "то", "этот", "эта", "эти", "книге", "книга",
        "книги", "главе", "глава", "такой", "такая", "такое", "какой", "какая", "какое", "чем", "сделал", "делал", "скажи", "расскажи", "найди", "мне")

    private fun stems(text: String): List<String> = TextMatch.normalize(text).split(' ').filter { it.length >= 3 && it !in stop }.map { it.take(if (it.length > 6) it.length - 2 else maxOf(3, it.length - 1)) }.distinct()

    /** Абзацы, где есть все слова запроса (по основам), с отрывком вокруг. */
    fun search(b: Book, query: String, limit: Int = 30): List<Hit> {
        val q = stems(query).ifEmpty { listOf(TextMatch.normalize(query)) }.filter { it.isNotBlank() }
        if (q.isEmpty()) return emptyList()
        val out = ArrayList<Hit>()
        for ((ci, c) in b.chapters.withIndex()) for ((pi, p) in c.paragraphs.withIndex()) {
            val n = TextMatch.normalize(p)
            if (q.all { n.contains(it) }) {
                val at = n.indexOf(q.first()).coerceAtLeast(0)
                out += Hit(Pos(ci, pi), snippet(p, at))
                if (out.size >= limit) return out
            }
        }
        return out
    }

    private fun snippet(p: String, at: Int): String {
        val from = (at - 70).coerceAtLeast(0); val to = (at + 150).coerceAtMost(p.length)
        return (if (from > 0) "…" else "") + p.substring(from, to).trim() + (if (to < p.length) "…" else "")
    }

    /** Самые подходящие к вопросу абзацы (для ответа по книге): чем больше слов вопроса и чем они реже, тем выше. */
    fun relevant(b: Book, question: String, k: Int = 5): List<Hit> {
        val q = stems(question)
        if (q.isEmpty()) return emptyList()
        val all = b.chapters.withIndex().flatMap { (ci, c) -> c.paragraphs.withIndex().map { (pi, p) -> Triple(ci, pi, TextMatch.normalize(p)) } }
        val df = q.associateWith { s -> all.count { it.third.contains(s) }.coerceAtLeast(1) }
        return all.mapNotNull { (ci, pi, n) ->
            val found = q.filter { n.contains(it) }
            if (found.isEmpty()) null else {
                val score = found.sumOf { kotlin.math.ln(1.0 + all.size.toDouble() / df.getValue(it)) } * (found.size.toDouble() / q.size)
                Hit(Pos(ci, pi), b.chapters[ci].paragraphs[pi].take(700), score)
            }
        }.sortedByDescending { it.score }.take(k)
    }

    /** Пересказ без интернета: [n] главных предложений главы в исходном порядке. */
    fun summary(c: Chapter, n: Int = 5): String {
        val sentences = c.paragraphs.flatMap { p -> p.split(Regex("(?<=[.!?…])\\s+")) }.map { it.trim() }.filter { it.length in 25..400 }
        if (sentences.isEmpty()) return c.paragraphs.take(2).joinToString(" ").take(500)
        val freq = HashMap<String, Int>()
        sentences.forEach { s -> stems(s).forEach { freq[it] = (freq[it] ?: 0) + 1 } }
        val scored = sentences.mapIndexed { i, s ->
            val st = stems(s)
            val score = if (st.isEmpty()) 0.0 else st.sumOf { (freq[it] ?: 0).toDouble() } / kotlin.math.sqrt(st.size.toDouble()) + (if (i == 0) 2.0 else 0.0)
            i to score
        }
        return scored.sortedByDescending { it.second }.take(n).map { it.first }.sorted().joinToString(" ") { sentences[it] }
    }

    /** Найти книгу по словам из названия или автора. */
    fun <T> find(items: List<T>, query: String, label: (T) -> String): T? {
        val q = TextMatch.normalize(query)
        if (q.isEmpty()) return null
        items.firstOrNull { TextMatch.normalize(label(it)) == q }?.let { return it }
        items.firstOrNull { TextMatch.normalize(label(it)).contains(q) }?.let { return it }
        val qs = stems(query)
        return items.map { it to stems(label(it)).count { s -> qs.any { q2 -> s.startsWith(q2) || q2.startsWith(s) } } }
            .filter { it.second > 0 }.maxByOrNull { it.second }?.first
            ?: items.maxByOrNull { TextMatch.similarity(TextMatch.key(label(it)), TextMatch.key(query)) }?.takeIf { TextMatch.similarity(TextMatch.key(label(it)), TextMatch.key(query)) > 0.6 }
    }

    // ---------------------------------------------------------------- голосовые команды

    sealed class Cmd {
        data class Open(val query: String) : Cmd()
        object Resume : Cmd()
        object Stop : Cmd()
        object Where : Cmd()
        object Summary : Cmd()
        object NextChapter : Cmd()
        object PrevChapter : Cmd()
        object List : Cmd()
        data class Find(val query: String) : Cmd()
        data class Ask(val question: String) : Cmd()
        data class Timer(val minutes: Int) : Cmd()
    }

    /** [reading] — сейчас читается вслух (тогда «стоп», «дальше» относятся к книге). */
    fun parse(text: String, reading: Boolean): Cmd? {
        val t = TextMatch.normalize(text)
        if (t.isEmpty()) return null
        if (t in setOf("мои книги", "какие у меня книги", "список книг", "покажи книги", "открой книги", "библиотека", "открой библиотеку", "книги")) return Cmd.List
        if (Regex("^(продолжи|продолжай|давай продолжим|продолжим)( читать| чтение)?( книгу)?$").matches(t) && (reading || t.contains("чит") || t.contains("книг"))) return Cmd.Resume
        if (t in setOf("читай дальше", "почитай дальше", "читай книгу", "почитай книгу", "почитай мне", "почитай что нибудь", "продолжи книгу", "включи книгу", "давай почитаем")) return Cmd.Resume
        if (t in setOf("стоп чтение", "останови чтение", "хватит читать", "перестань читать", "закончи чтение", "прекрати читать", "выключи книгу", "не читай") ||
            (reading && t in setOf("стоп", "хватит", "пауза", "стой", "замолчи", "тихо"))) return Cmd.Stop
        if (Regex("^(где|на чем|на каком месте|докуда) (я )?(остановил(ся|ась)|закончил|дочитал)( читать)?$").matches(t) || t == "сколько осталось дочитать") return Cmd.Where
        if (Regex("^(о чем|про что)( была| эта| эта была)? глав[аеу]( была)?$").matches(t) || Regex("^(перескажи|кратко перескажи|расскажи кратко)( эту| текущую| прошлую)? глав[уа]$").matches(t)) return Cmd.Summary
        if (t in setOf("следующая глава", "дальше глава", "к следующей главе", "переключи главу", "пропусти главу")) return Cmd.NextChapter
        if (t in setOf("предыдущая глава", "прошлая глава", "назад на главу", "вернись на главу назад")) return Cmd.PrevChapter
        Regex("^(читай|почитай|включи|ставь таймер чтения на)( еще)? (\\d{1,3}) минут[ыу]?$").find(t)?.let { return Cmd.Timer(it.groupValues[3].toInt()) }
        Regex("^(найди|поищи|где) (в книге|по книге) (.+)$").find(t)?.let { return Cmd.Find(it.groupValues[3]) }
        Regex("^(найди|поищи) (.+) в книге$").find(t)?.let { return Cmd.Find(it.groupValues[2]) }
        Regex("^(открой|почитай|прочитай|прочти|читай|включи) (мне )?(книгу|книжку) (.+)$").find(t)?.let { return Cmd.Open(it.groupValues[4]) }
        if (Regex("(^| )(в|по) (этой |моей )?(книге|книжке)( |$)").containsMatchIn(t) && t.split(' ').size >= 4) return Cmd.Ask(text.trim())
        return null
    }
}
