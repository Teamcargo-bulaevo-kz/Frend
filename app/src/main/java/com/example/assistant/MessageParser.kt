package com.example.assistant

/** Часть ответа: обычный текст или блок кода (между тройными кавычками ```). Чистый Kotlin, есть тесты. */
sealed class Segment {
    data class Text(val text: String) : Segment()
    data class Code(val lang: String, val code: String) : Segment()
}

object MessageParser {

    private val fence = Regex("```([\\p{L}\\p{N}_+#.-]*)[ \\t]*\\r?\\n?(.*?)(```|$)", RegexOption.DOT_MATCHES_ALL)

    fun split(text: String): List<Segment> {
        val result = ArrayList<Segment>()
        var last = 0
        for (m in fence.findAll(text)) {
            val before = text.substring(last, m.range.first).trim('\n', '\r')
            if (before.isNotBlank()) result.add(Segment.Text(before))
            val code = m.groupValues[2].trimEnd('\n', '\r', ' ')
            if (code.isNotEmpty()) result.add(Segment.Code(m.groupValues[1].lowercase(), code))
            last = m.range.last + 1
        }
        val tail = if (last <= text.length) text.substring(last).trim('\n', '\r') else ""
        if (tail.isNotBlank()) result.add(Segment.Text(tail))
        if (result.isEmpty()) result.add(Segment.Text(text))
        return result
    }

    /**
     * Текст с разметкой: жирный, код, курсив, зачёркнутый, заголовки (#), цитаты (>), пункты списков (с отступом),
     * ссылки [текст](адрес) и разделитель (---). Диапазоны — в итоговом тексте [text].
     */
    data class Styled(
        val text: String,
        val bold: List<IntRange>,
        val mono: List<IntRange>,
        val italic: List<IntRange> = emptyList(),
        val strike: List<IntRange> = emptyList(),
        val headings: List<Pair<IntRange, Int>> = emptyList(),
        val quotes: List<IntRange> = emptyList(),
        val items: List<IntRange> = emptyList(),
        val links: List<Pair<IntRange, String>> = emptyList(),
        val rules: List<IntRange> = emptyList()
    )

    private val inline = Regex(
        "\\*\\*(.+?)\\*\\*|`([^`\\n]+)`|~~(.+?)~~|\\[([^\\]\\n]+)\\]\\((https?://[^)\\s]+)\\)" +
            "|(?<![\\p{L}\\p{N}*])\\*([^*\\n]+?)\\*(?![\\p{L}\\p{N}*])|(?<![\\p{L}\\p{N}_])_([^_\\n]+?)_(?![\\p{L}\\p{N}_])"
    )
    private val headingRe = Regex("^(#{1,3})\\s+(.+)$")
    private val bulletRe = Regex("^\\s*[-*•]\\s+(.+)$")
    private val numberRe = Regex("^\\s*(\\d{1,3})[.)]\\s+(.+)$")
    private val ruleRe = Regex("^\\s*(?:-{3,}|\\*{3,}|_{3,})\\s*$")

    fun styled(raw: String): Styled {
        val sb = StringBuilder()
        val bold = ArrayList<IntRange>(); val mono = ArrayList<IntRange>(); val italic = ArrayList<IntRange>(); val strike = ArrayList<IntRange>()
        val headings = ArrayList<Pair<IntRange, Int>>(); val quotes = ArrayList<IntRange>(); val items = ArrayList<IntRange>()
        val links = ArrayList<Pair<IntRange, String>>(); val rules = ArrayList<IntRange>()

        fun inlineInto(line: String) {
            var last = 0
            for (m in inline.findAll(line)) {
                sb.append(line, last, m.range.first)
                val start = sb.length
                val g = m.groups
                when {
                    g[1] != null -> { sb.append(g[1]!!.value); bold.add(start until sb.length) }
                    g[2] != null -> { sb.append(g[2]!!.value); mono.add(start until sb.length) }
                    g[3] != null -> { sb.append(g[3]!!.value); strike.add(start until sb.length) }
                    g[4] != null -> { sb.append(g[4]!!.value); links.add((start until sb.length) to g[5]!!.value) }
                    g[6] != null -> { sb.append(g[6]!!.value); italic.add(start until sb.length) }
                    else -> { sb.append(g[7]!!.value); italic.add(start until sb.length) }
                }
                last = m.range.last + 1
            }
            sb.append(line, last, line.length)
        }

        val lines = raw.split('\n')
        lines.forEachIndexed { i, line ->
            val start = sb.length
            when {
                ruleRe.matches(line) -> { sb.append("─".repeat(18)); rules.add(start until sb.length) }
                headingRe.matches(line) -> {
                    val m = headingRe.find(line)!!
                    inlineInto(m.groupValues[2].trimEnd('#', ' '))
                    if (sb.length > start) headings.add((start until sb.length) to m.groupValues[1].length)
                }
                line.startsWith(">") -> {
                    inlineInto(line.removePrefix(">").trimStart())
                    if (sb.length > start) quotes.add(start until sb.length)
                }
                bulletRe.matches(line) -> {
                    sb.append("•  "); inlineInto(bulletRe.find(line)!!.groupValues[1])
                    items.add(start until sb.length)
                }
                numberRe.matches(line) -> {
                    val m = numberRe.find(line)!!
                    sb.append(m.groupValues[1]).append(". "); inlineInto(m.groupValues[2])
                    items.add(start until sb.length)
                }
                else -> inlineInto(line)
            }
            if (i < lines.lastIndex) sb.append('\n')
        }
        return Styled(sb.toString(), bold, mono, italic, strike, headings, quotes, items, links, rules)
    }
}
