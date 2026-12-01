package com.example.assistant

import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Защита диалога от телевизора и чужой речи. Телевизор звучит ровно и постоянно — это «фон»; твой голос рядом
 * с телефоном заметно громче фона. Движок распознавания сообщает громкость каждого кусочка звука: VoiceGate ведёт
 * уровень фона (нижняя треть за 15 секунд) и для каждой фразы запоминает, насколько она громче фона.
 * Реплики без слова активации (диалог) с маленьким запасом считаются телевизором и пропускаются.
 * Чистая логика, есть тесты.
 */
object VoiceGate {

    /** Уровень фона, дБ относительно полной шкалы. */
    @Volatile var floorDb = -60.0
        private set

    /** Насколько последняя фраза громче фона, дБ. */
    @Volatile var lastMarginDb = 99.0
        private set

    private val utterance = ArrayList<Double>()
    private val history = ArrayList<Double>()

    fun reset() { floorDb = -60.0; lastMarginDb = 99.0; synchronized(utterance) { utterance.clear() }; synchronized(history) { history.clear() } }

    fun db(pcm: ShortArray, n: Int): Double {
        if (n <= 0) return -90.0
        var sum = 0.0
        for (i in 0 until n) { val v = pcm[i] / 32768.0; sum += v * v }
        val rms = sqrt(sum / n)
        return if (rms <= 1e-6) -90.0 else 20 * log10(rms)
    }

    /** Очередной кусочек звука (~0,1 с). */
    fun frame(levelDb: Double) {
        // Фон — нижняя треть громкости за последние 15 секунд. Медиана в тихой комнате «вырастала» от твоей же долгой речи
        // (речь занимала больше половины окна) — и диалог переставал тебя слышать. 30-й процентиль держится на паузах.
        synchronized(history) {
            history += levelDb; if (history.size > 150) history.removeAt(0)
            floorDb = history.sorted()[((history.size - 1) * 0.3).toInt()]
        }
        // Фраза — последние 5 секунд перед концом (кусочки по 0,1 с): долгий ТВ-фон до неё не размывает оценку
        synchronized(utterance) { utterance += levelDb; if (utterance.size > 50) utterance.removeAt(0) }
    }

    /** Конец фразы: считаем, насколько её громкие части выше фона. */
    fun endUtterance() {
        synchronized(utterance) {
            if (utterance.isEmpty()) { lastMarginDb = 99.0; return }
            val sorted = utterance.sorted()
            val loud = sorted[((sorted.size - 1) * 0.8).toInt()]
            lastMarginDb = loud - floorDb
            utterance.clear()
        }
    }

    /** Порог по настройке: off — без защиты, normal — 9 дБ, strong — 14 дБ. */
    fun threshold(level: String): Double = when (level) { "off" -> -99.0; "strong" -> 14.0; else -> 9.0 }

    /** Пропустить ли реплику без слова активации. */
    fun passes(level: String, margin: Double = lastMarginDb): Boolean = margin >= threshold(level)

    /** Сильный ровный фон (телевизор, музыка, шум) — для подсказки в журнале и настройках. */
    fun noisy(): Boolean = floorDb > -42.0
}
