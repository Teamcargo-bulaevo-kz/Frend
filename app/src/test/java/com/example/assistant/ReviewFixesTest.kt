package com.example.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.57: ревью — ложные «не то», вежливые просьбы, диалог в тихой комнате, «почему ты так сделал», учёба по переформулировке. */
class ReviewFixesTest {

    @Test fun negativeOnlyWhenItIsACorrection() {
        assertTrue(Lessons.isNegative("не то"))
        assertTrue(Lessons.isNegative("нет, не то"))
        assertTrue(Lessons.isNegative("опять не то"))
        assertTrue(Lessons.isNegative("ты не понял меня"))
        // Жалобы и просьбы — не поправка прошлого ответа
        assertFalse(Lessons.isNegative("интернет не работает"))
        assertFalse(Lessons.isNegative("почему блютуз не работает"))
        assertFalse(Lessons.isNegative("включи не ту песню а другую"))
        assertFalse(Lessons.isNegative("открой не тот чат"))
    }

    @Test fun politeRequestIsNotAQuestion() {
        assertFalse(QuestionGuard.isQuestion("можешь включить вайфай?"))
        assertFalse(QuestionGuard.isQuestion("пожалуйста выключи блютуз"))
        assertFalse(QuestionGuard.isQuestion("ты не мог бы убавить звук?"))
        assertFalse(QuestionGuard.isQuestion("можно ли включить фонарик"))
        assertFalse(QuestionGuard.isQuestion("давай откроем ютуб?"))
        // Настоящие вопросы остаются вопросами
        assertTrue(QuestionGuard.isQuestion("что с интернетом?"))
        assertTrue(QuestionGuard.isQuestion("работает ли вайфай"))
        assertTrue(QuestionGuard.isQuestion("можешь сказать сколько заряда?"))
        assertTrue(QuestionGuard.isQuestion("вайфай включен?"))
    }

    @Test fun longSpeechInQuietRoomStillPasses() {
        VoiceGate.reset()
        repeat(60) { VoiceGate.frame(-60.0) }      // тихо 6 секунд
        repeat(100) { VoiceGate.frame(-22.0) }     // ты говоришь 10 секунд подряд
        VoiceGate.endUtterance()
        assertTrue("запас ${VoiceGate.lastMarginDb}", VoiceGate.passes("strong"))
        assertFalse(VoiceGate.noisy())
    }

    @Test fun explainLastCommand() {
        assertEquals("explain_last", FeatureCommands.parse("почему ты так сделал"))
        assertEquals("explain_last", FeatureCommands.parse("а зачем ты это включил"))
        assertEquals("open_thoughts", FeatureCommands.parse("покажи свои мысли"))
        val d = Decisions.Decision("вырубай инет", "understood", "отключи мобильный интернет|0.87", listOf("quick_setting"), "Мобильный интернет выключен", 0L)
        val text = Decisions.explain(d)
        assertTrue(text, text.contains("Понималка"))
        assertTrue(text, text.contains("отключи мобильный интернет"))
        assertTrue(text, text.contains("87%"))
        assertTrue(text, text.contains("переключатель"))
        assertTrue(text, text.contains("свяжи"))
        assertTrue(Decisions.explain(null).startsWith("Пока нечего"))
    }

    @Test fun learnsFromRephraseCarefully() {
        // Не понял «мой джем», ты сказал полностью — и сценарий сработал: запоминаем
        assertTrue(Decisions.rephraseWorthy("мой джем", true, false, "включи мой джем в ютуб музыке", "scenario", false, 30_000))
        // «Не то» между ними, общее слово есть
        assertTrue(Decisions.rephraseWorthy("джем", false, true, "включи мой джем в ютуб музыке", "scenario", false, 40_000))
        // Другая песня — не синоним
        assertFalse(Decisions.rephraseWorthy("включи ноггано", true, false, "включи басту", "music", false, 30_000))
        // Прошлое получилось и «не то» не было — просто следующая просьба
        assertFalse(Decisions.rephraseWorthy("мой джем", false, false, "включи мой джем в ютуб музыке", "scenario", false, 30_000))
        // Ответ модели болтовнёй, вопрос, давно, новая тоже не вышла — не учимся
        assertFalse(Decisions.rephraseWorthy("мой джем", true, false, "включи мой джем", "model", false, 30_000))
        assertFalse(Decisions.rephraseWorthy("мой джем", true, false, "что такое мой джем?", "understood", false, 30_000))
        assertFalse(Decisions.rephraseWorthy("мой джем", true, false, "включи мой джем", "scenario", false, 10 * 60_000))
        assertFalse(Decisions.rephraseWorthy("мой джем", true, false, "включи мой джем", "scenario", true, 30_000))
        // Расписание — не синоним
        assertFalse(Decisions.rephraseWorthy("мой джем", true, false, "через 5 минут включи мой джем", "schedule", false, 30_000))
        assertTrue(Decisions.sharesStem(listOf("вруби", "джем"), listOf("включи", "мой", "джем")))
        assertFalse(Decisions.sharesStem(listOf("включи", "ноггано"), listOf("включи", "басту")))
    }
}
