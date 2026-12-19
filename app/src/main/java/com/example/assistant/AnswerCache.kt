package com.example.assistant

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Ответы из памяти: тот же вопрос («что такое фотосинтез», «как варить гречку») второй раз не тратит лимит модели.
 * Запоминаются только вопросы, ответ на которые не зависит от времени, места, телефона и разговора:
 * без «сейчас», «сегодня», погоды, курсов, «у меня», «это» и т. п. Ответы с действиями не запоминаются.
 * Хранится 7 дней, не больше 200 ответов. Под ответом пометка «из памяти» и кнопка «Свежий ответ».
 * Чистая часть проверяется тестами.
 */
object AnswerCache {

    data class Entry(val key: String, val answer: String, val at: Long, val hits: Int = 0)

    const val TTL_MS = 7 * 24 * 3_600_000L
    const val MAX = 200
    /** Подсказка «Свежий ответ»: чат отправляет вопрос заново мимо памяти. */
    const val FRESH_PREFIX = "fresh:"

    /** Следующий вопрос — мимо памяти (нажата «Свежий ответ»). */
    @Volatile var skipNext = false

    private val volatileWords = Regex(
        "(?<![\\p{L}])(сейчас|сегодня|сегодняшн\\p{L}*|завтра|вчера|послезавтра|недел\\p{L}*|месяц\\p{L}*|год[ау]?|утр\\p{L}*|вечер\\p{L}*|ноч\\p{L}*|" +
        "погод\\p{L}*|нов(ое|ого|ые|ых|ая|ую)|температур\\p{L}*|курс\\p{L}*|новост\\p{L}*|цен\\p{L}*|стоит|стоимост\\p{L}*|время|час[аов]*|дат\\p{L}*|числ\\p{L}*|" +
        "последн\\p{L}*|свеж\\p{L}*|актуальн\\p{L}*|счет|матч\\p{L}*|рядом|ближайш\\p{L}*|где|здесь|тут|там|" +
        "я|мне|меня|мной|мой|моя|мое|мои|моего|моей|моих|нас|наш\\p{L}*|ты|тебя|тебе|твой|твоя|твое|твои|" +
        "это|этот|эта|эти|этого|этой|того|он|она|оно|они|его|ее|их|ему|ей|им|него|нее|них|такое же|еще|подробнее|короче|дальше|" +
        "телефон\\p{L}*|экран\\p{L}*|батаре\\p{L}*|заряд\\p{L}*|интернет\\p{L}*|вайфай|wifi|блютуз|музык\\p{L}*|песн\\p{L}*|трек\\p{L}*|" +
        "найди|поищи|загугли|напомни|позвони|напиши|отправь|включи|выключи|открой|закрой|поставь|сделай|запусти|покажи)(?![\\p{L}])"
    )

    private val questionStart = Regex("^(что|как|почему|зачем|кто|какой|какая|какое|какие|сколько|чем|откуда|когда|в чем|объясни|расскажи|что такое|что значит|что означает|переведи|в каком|из чего)(?![\\p{L}])")

    fun key(prompt: String): String = TextMatch.normalize(prompt).replace('ё', 'е').trim().trimEnd('?', '!', '.').trim()

    /** Ответ на этот вопрос можно запомнить и выдать снова. */
    fun cacheable(prompt: String): Boolean {
        val k = key(prompt)
        val words = k.split(' ').filter { it.isNotBlank() }
        if (words.size < 3 || k.length < 12 || k.length > 160) return false
        if (!questionStart.containsMatchIn(k)) return false
        if (Regex("\\d").containsMatchIn(k) && Regex("(?<![\\p{L}])(в|на|до|после|к)\\s+\\d").containsMatchIn(k)) return false   // «в 5 вечера»
        return !volatileWords.containsMatchIn(k)
    }

    /** Ответ годится для памяти: не ошибка, не пустой, без действий. */
    fun answerOk(answer: String): Boolean {
        val a = answer.trim()
        if (a.length < 20) return false
        val low = a.lowercase()
        return listOf("ошибка", "не получилось", "лимит", "нет связи", "нет интернета", "не понял", "повтори", "пустой ответ", "модель не вернула")
            .none { low.startsWith(it) || low.contains("$it.") }
    }

    fun lookup(list: List<Entry>, key: String, now: Long, ttl: Long = TTL_MS): Entry? =
        list.firstOrNull { it.key == key && now - it.at in 0..ttl }

    fun put(list: List<Entry>, key: String, answer: String, now: Long, max: Int = MAX, ttl: Long = TTL_MS): List<Entry> =
        (list.filter { it.key != key && now - it.at in 0..ttl } + Entry(key, answer, now)).takeLast(max)

    fun hit(list: List<Entry>, key: String): List<Entry> = list.map { if (it.key == key) it.copy(hits = it.hits + 1) else it }

    /** Когда был получен ответ: «только что», «3 ч назад», «2 дн. назад». */
    fun ago(at: Long, now: Long): String {
        val h = ((now - at) / 3_600_000L).toInt()
        return when { h < 1 -> "только что"; h < 24 -> "$h ч назад"; else -> "${h / 24} дн. назад" }
    }

    fun toJson(list: List<Entry>) = JSONArray().apply { list.forEach { put(JSONObject().put("k", it.key).put("a", it.answer).put("t", it.at).put("h", it.hits)) } }
    fun parse(a: JSONArray) = (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { Entry(it.optString("k"), it.optString("a"), it.optLong("t"), it.optInt("h")) }

    // ---------------------------------------------------------------- хранение

    private fun file(c: Context) = File(c.filesDir, "answer_cache.json")
    private fun prefs(c: Context) = c.getSharedPreferences("assistant_prefs", Context.MODE_PRIVATE)

    /** Включено в настройках (по умолчанию да). При почти кончившемся лимите работает всегда. */
    fun on(c: Context) = prefs(c).getBoolean("answer_cache", true) || ModelBudget.tight(c)
    fun setOn(c: Context, v: Boolean) = prefs(c).edit().putBoolean("answer_cache", v).apply()

    @Synchronized
    fun all(c: Context): List<Entry> = try { parse(JSONArray(file(c).readText())) } catch (_: Exception) { emptyList() }

    @Synchronized
    private fun save(c: Context, list: List<Entry>) { try { file(c).writeText(toJson(list).toString()) } catch (_: Exception) {} }

    /** Ответ из памяти и когда он получен, или null. */
    fun get(c: Context, prompt: String): Entry? {
        if (skipNext) { skipNext = false; return null }
        if (!on(c) || !cacheable(prompt)) return null
        val k = key(prompt)
        val now = System.currentTimeMillis()
        val list = all(c)
        val e = lookup(list, k, now) ?: return null
        save(c, hit(list, k))
        return e
    }

    fun remember(c: Context, prompt: String, answer: String) {
        if (!on(c) || !cacheable(prompt) || !answerOk(answer)) return
        save(c, put(all(c), key(prompt), answer, System.currentTimeMillis()))
    }

    fun clear(c: Context) { try { file(c).delete() } catch (_: Exception) {} }
    fun count(c: Context) = all(c).size
}
