package com.example.assistant

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Уроки: что пошло не так днём — материал для ночного обучения.
 *  • fail — ассистент сам ответил неудачей («не понял», «не получилось», «не нашёл»);
 *  • negative — пользователь поправил: «не то», «неправильно», «я не это имел в виду»;
 *  • retry — пришлось просить «ещё раз»;
 *  • agent — как прошло управление экраном (цель, шаги, итог).
 * Ночью модель разбирает уроки, находит причину и сама учится: новые примеры для понималки, сценарии, правила.
 * Хранится в Assistant/База/уроки.json (видно в проводнике). Чистая логика распознавания — с тестами.
 */
object Lessons {

    data class Lesson(val at: Long, val kind: String, val prompt: String, val answer: String, val steps: String = "")

    private const val MAX = 300

    // ---------------------------------------------------------------- распознавание (чистая логика)

    private val retryPhrases = setOf(
        "еще раз", "ещё раз", "еще разок", "ещё разок", "повтори", "повтори еще раз", "попробуй еще раз", "попробуй снова", "давай еще раз",
        "сделай еще раз", "снова", "заново", "и еще раз", "ну еще раз", "еще раз пожалуйста", "и еще разок", "повтори попытку", "еще попытка", "попробуй ещё", "попробуй еще", "давай снова", "еще"
    )

    /** «Ещё раз», «попробуй снова» — повторить прошлую просьбу. */
    fun isRetry(text: String): Boolean = TextMatch.normalize(text).replace('ё', 'е') in retryPhrases.map { it.replace('ё', 'е') }

    private val negativePhrases = listOf(
        "не то", "не так", "неправильно", "не правильно", "ты не понял", "ты меня не понял", "я не это", "не это имел", "не это просил",
        "ошибся", "ты ошибся", "не туда", "не тот", "не та", "не те", "это не то", "плохо сделал", "ничего не произошло",
        "не получилось у тебя", "не отправил", "не отправилось", "не сработало"
    )

    /** «Не то», «неправильно», «ты не понял» — пользователь поправляет прошлый ответ. */
    fun isNegative(text: String): Boolean {
        // Только когда поправка — вся фраза или её начало: «интернет не работает» и «включи не ту песню» — это не поправка
        var t = TextMatch.normalize(text)
        if (t.split(' ').size > 7) return false
        if (t.startsWith("нет ")) t = t.removePrefix("нет ").trim()
        if (t.startsWith("опять ")) t = t.removePrefix("опять ").trim()
        return negativePhrases.any { t == it || t.startsWith("$it ") }
    }

    private val failStarts = listOf("не понял", "не получилось", "не удалось", "не нашёл", "не нашел", "не смог", "не могу", "ошибка",
        "нет связи", "без интернета на это", "не знаю", "окно не открылось", "сам нажать", "экран не меняется", "не получилось понять")

    /** Ответ ассистента — неудача. */
    fun looksFailed(answer: String): Boolean {
        val t = answer.trimStart().lowercase()
        return failStarts.any { t.startsWith(it) } || t.contains("не получилось") && t.length < 220
    }

    /** Последняя просьба пользователя до текущей реплики (не «ещё раз» и не поправка). */
    fun previousRequest(history: List<ChatMessage>): String? {
        val users = history.filter { it.role == "user" }.map { it.text.removePrefix("⏰ ").trim() }
        // последняя — это сама «ещё раз»; ищем раньше
        return users.dropLast(1).lastOrNull { !isRetry(it) && !isNegative(it) && it.isNotBlank() }
    }

    // ---------------------------------------------------------------- хранение

    private fun file(context: Context) = File(OfflineBrain.dataDir(context), "уроки.json")

    @Synchronized
    fun add(context: Context, kind: String, prompt: String, answer: String, steps: String = "") {
        try {
            val f = file(context)
            val a = if (f.exists()) JSONArray(f.readText()) else JSONArray()
            a.put(JSONObject().put("at", System.currentTimeMillis()).put("kind", kind).put("prompt", prompt.take(300))
                .put("answer", VisualSpec.plain(answer).take(400)).put("steps", steps.take(1200)))
            val keep = JSONArray()
            for (i in maxOf(0, a.length() - MAX) until a.length()) keep.put(a.get(i))
            f.writeText(keep.toString())
        } catch (_: Exception) {}
    }

    fun all(context: Context): List<Lesson> = try {
        val f = file(context)
        if (!f.exists()) emptyList() else {
            val a = JSONArray(f.readText())
            (0 until a.length()).map { a.getJSONObject(it) }.map {
                Lesson(it.optLong("at"), it.optString("kind"), it.optString("prompt"), it.optString("answer"), it.optString("steps"))
            }
        }
    } catch (_: Exception) { emptyList() }

    /** Уроки после момента since (то, что ещё не разобрано ночью). */
    fun since(context: Context, since: Long) = all(context).filter { it.at > since }
}
