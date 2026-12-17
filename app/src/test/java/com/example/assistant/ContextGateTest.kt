package com.example.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Команды плеера и книги только к месту: «сначала» без музыки не отвечает «ничего не играет». */
class ContextGateTest {

    private val empty = ContextGate.Now()
    private val playing = ContextGate.Now(track = "Believer", playing = true)

    @Test fun musicWords() {
        assertTrue(ContextGate.aboutMusic("что играет"))
        assertTrue(ContextGate.aboutMusic("кто поёт эту песню"))
        assertTrue(ContextGate.aboutMusic("включи трек сначала"))
        assertFalse(ContextGate.aboutMusic("начни сначала"))
        assertFalse(ContextGate.aboutMusic("давай заново"))
        assertFalse(ContextGate.aboutMusic("поиграем в города"))
        assertTrue(ContextGate.aboutBook("почитай дальше"))
        assertFalse(ContextGate.aboutBook("что дальше"))
    }

    @Test fun playerRulesNeedPlayer() {
        // Фраза, которую правила понимают как плеер
        assertEquals("music_control", LocalCommands.parse("заново")?.name)
        assertTrue(ContextGate.skipPlayerRule("music_control", "restart", "заново", empty))
        assertTrue(ContextGate.skipPlayerRule("music_wave", "dislike_skip", "надоела", empty))
        assertFalse(ContextGate.skipPlayerRule("music_control", "restart", "заново", playing))
        assertFalse(ContextGate.skipPlayerRule("music_control", "now_playing", "что играет", empty))
        // Пауза и следующая работают и для чужих плееров
        assertFalse(ContextGate.skipPlayerRule("music_control", "next", "дальше", empty))
    }

    @Test fun rerouteWrongGuess() {
        assertTrue(ContextGate.reroute("начни сначала", "understood", "Сейчас ничего не играет"))
        assertTrue(ContextGate.reroute("повторяй", "rules", "Сейчас ничего не играет. Скажи название песни."))
        assertFalse(ContextGate.reroute("что за песня", "rules", "Сейчас ничего не играет"))
        assertFalse(ContextGate.reroute("начни сначала", "model", "Сейчас ничего не играет"))
        assertFalse(ContextGate.reroute("начни сначала", "understood", "Включаю «Believer»"))
        assertTrue(ContextGate.reroute("что дальше", "feature", "Сейчас ничего не читаю."))
        assertFalse(ContextGate.reroute("читай дальше", "feature", "Сейчас ничего не читаю."))
    }

    @Test fun hintForModel() {
        val h = ContextGate.hint(empty)
        assertTrue(h.contains("музыка не играет"))
        assertTrue(h.contains("НЕ про музыку"))
        val p = ContextGate.hint(playing.copy(book = "Мастер и Маргарита"))
        assertTrue(p.contains("играет «Believer»"))
        assertTrue(p.contains("Мастер и Маргарита"))
        assertFalse(p.contains("НЕ про музыку"))
    }

    @Test fun answerButtons() {
        // Угаданное без модели: кнопка «Не то» под ответом
        val chips = AnswerMeta.chips("вруби инет", "understood", emptyList(), "Включил мобильный интернет", false)
        assertEquals("Не то" to "не то", chips.last())
        assertTrue(AnswerMeta.chips("включи вайфай", "rules", emptyList(), "Включил", false).none { it.first == "Не то" })
        val m = AnswerMeta.parse(AnswerMeta.build("understood", "включи мобильный интернет|0.71", emptyList(), 300, "", chips))!!
        assertTrue(AnswerMeta.line(m).startsWith("понял как «включи мобильный интернет»"))
        assertEquals(listOf(ContextGate.hint(empty).isNotBlank()), listOf(true))
        assertEquals("Простой", Modes.lookTitle(Modes.SIMPLE))
    }
}
