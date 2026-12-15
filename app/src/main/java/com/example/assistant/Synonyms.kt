package com.example.assistant

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * Понимание по смыслу без интернета: словарь синонимов и разговорных слов («вруби» = «включи», «инет» = «интернет»,
 * «музон» = «музыку»), встроенный (assets/brain/synonyms.tsv) и выученный из жизни.
 * Учится так: ты сказал «вруби музон», я не понял, ты сказал «включи музон» — и получилось. Отличается одно слово —
 * значит «вруби» = «включи». То же при «да» на «ты имеешь в виду …?».
 * Перед сравнением с примерами фраза переписывается в «нормальные» слова — понималка узнаёт смысл, даже если
 * такого слова в примерах не было. Это словарь и сравнение по буквам, а не нейросеть, — зато мгновенно и офлайн.
 */
object Synonyms {

    private val stop = setOf("пожалуйста", "ну", "а", "и", "мне", "давай", "можешь", "ка", "плиз", "эй", "слушай", "так", "же", "вот", "мне", "там")

    // ---------------------------------------------------------------- чистая логика

    private fun norm(t: String) = TextMatch.normalize(t).replace('ё', 'е')

    /** Разбор файла: «нормальное слово<TAB>вариант|вариант». */
    fun parseTsv(text: String): Map<String, String> {
        val m = LinkedHashMap<String, String>()
        text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") && it.contains('\t') }.forEach { line ->
            val target = norm(line.substringBefore('\t'))
            line.substringAfter('\t').split('|').map { norm(it) }.filter { it.isNotBlank() && it != target }.forEach { m[it] = target }
        }
        return m
    }

    /** Переписать фразу нормальными словами. Сначала словосочетания (длинные первыми), потом отдельные слова. */
    fun rewrite(text: String, map: Map<String, String>): String {
        if (map.isEmpty()) return text
        var t = " " + norm(text) + " "
        map.keys.filter { it.contains(' ') }.sortedByDescending { it.length }.forEach { k -> t = t.replace(" $k ", " ${map.getValue(k)} ") }
        return t.trim().split(' ').filter { it.isNotEmpty() }.joinToString(" ") { map[it] ?: it }
    }

    /**
     * Выравнивание двух формулировок: если отличаются ровно одним словом — это пара «непонятое → понятое».
     * null — отличий больше, слова однокоренные, числа или служебные.
     */
    fun align(failed: String, worked: String): Pair<String, String>? {
        val a = norm(failed).split(' ').filter { it.isNotEmpty() && it !in stop }
        val b = norm(worked).split(' ').filter { it.isNotEmpty() && it !in stop }
        if (a.isEmpty() || b.isEmpty() || a.size > 8 || b.size > 8) return null
        val onlyA = a.filter { it !in b }; val onlyB = b.filter { it !in a }
        if (onlyA.size != 1 || onlyB.size != 1) return null
        if (a.size - onlyA.size == 0) return null  // общего ничего — это разные просьбы
        val x = onlyA[0]; val y = onlyB[0]
        if (x.length < 2 || y.length < 2 || x.any { it.isDigit() } || y.any { it.isDigit() }) return null
        if (SelfCheck.sameStem(x, y)) return null  // «включи»/«включай» — понималка и так справится
        return x to y
    }

    /** Можно ли выучить пару: непонятое слово не должно быть обычным словом из примеров (иначе испорчу другие команды). */
    fun acceptable(pair: Pair<String, String>, vocabulary: Set<String>, builtin: Map<String, String>): Boolean =
        pair.first !in vocabulary && pair.first !in builtin && pair.second != pair.first

    // ---------------------------------------------------------------- хранение

    private fun file(c: Context) = File(OfflineBrain.dataDir(c), "синонимы.json")
    @Volatile private var builtinCache: Map<String, String>? = null

    fun builtin(c: Context): Map<String, String> = builtinCache ?: try {
        parseTsv(c.assets.open("brain/synonyms.tsv").bufferedReader().use { it.readText() })
    } catch (_: Exception) { emptyMap() }.also { builtinCache = it }

    @Synchronized
    fun learned(c: Context): Map<String, String> = try {
        val o = JSONObject(file(c).readText()); o.keys().asSequence().associateWith { o.getString(it) }
    } catch (_: Exception) { emptyMap() }

    @Synchronized
    private fun saveLearned(c: Context, m: Map<String, String>) {
        try { file(c).writeText(JSONObject(m).toString(1)) } catch (_: Exception) {}
        OfflineBrain.invalidate()
    }

    /** Всё вместе: выученное не перебивает встроенное. */
    fun all(c: Context): Map<String, String> = learned(c) + builtin(c)

    /** Выучить из пары «не понял → понял». Возвращает выученную пару или null. */
    fun learnPair(c: Context, failed: String, worked: String): Pair<String, String>? {
        val p = align(failed, worked) ?: return null
        val vocab = try { OfflineBrain.model(c).vocabulary } catch (_: Exception) { emptySet() }
        if (!acceptable(p, vocab, builtin(c))) return null
        val target = all(c)[p.second] ?: p.second
        saveLearned(c, learned(c) + (p.first to target))
        return p.first to target
    }

    fun forget(c: Context, word: String) = saveLearned(c, learned(c) - norm(word))
}
