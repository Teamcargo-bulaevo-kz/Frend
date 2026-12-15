package com.example.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.67: разметка ответов, правка сообщений, «как понял», подсказки-продолжения, ряды ленты. */
class ChatUxTest {

    @Test fun markdown() {
        val s = MessageParser.styled("# Итог\n- **раз** и *два*\n2) три\n> цитата\n---\nсм. [сайт](https://example.com) ~~старое~~")
        val lines = s.text.split('\n')
        assertEquals("Итог", lines[0])
        assertEquals("•  раз и два", lines[1])
        assertEquals("2. три", lines[2])
        assertEquals("цитата", lines[3])
        assertTrue(lines[4].startsWith("─"))
        assertEquals("см. сайт старое", lines[5])
        assertEquals(1, s.headings.single().second)
        assertEquals("раз", s.text.substring(s.bold.single()))
        assertEquals("два", s.text.substring(s.italic.single()))
        assertEquals("старое", s.text.substring(s.strike.single()))
        assertEquals("https://example.com" to "сайт", s.links.single().let { it.second to s.text.substring(it.first) })
        assertEquals(2, s.items.size); assertEquals(1, s.quotes.size)
        // Умножение и имена файлов — не курсив
        assertTrue(MessageParser.styled("2*3*4 и my_file_name").italic.isEmpty())
        // Старое поведение
        val o = MessageParser.styled("Это **важно** и `код`")
        assertEquals("Это важно и код", o.text); assertEquals(listOf(4..8), o.bold); assertEquals(listOf(12..14), o.mono)
    }

    private val chat = listOf(
        ChatMessage("user", "включи вайфай", 1), ChatMessage("assistant", "Включил", 2),
        ChatMessage("user", "какая погода", 3), ChatMessage("assistant", "+5", 4), ChatMessage("user", "спасибо", 5)
    )

    @Test fun editing() {
        val e = ChatHistory.editedList(chat, 3, "какая погода завтра")!!
        assertEquals(3, e.size)
        assertEquals("какая погода завтра", e.last().text); assertTrue(e.last().edited)
        assertNull(ChatHistory.editedList(chat, 4, "x"))  // ответ ассистента не правим
        assertNull(ChatHistory.editedList(chat, 99, "x"))
        val (kept, q) = ChatHistory.beforeAnswer(chat, 4)!!
        assertEquals(listOf(1L, 2L, 3L), kept.map { it.timestamp }); assertEquals("какая погода", q.text)
        assertNull(ChatHistory.beforeAnswer(chat, 3))
        assertEquals(1, ChatHistory.countAfter(chat, 4)); assertEquals(0, ChatHistory.countAfter(chat, 5))
    }

    @Test fun meta() {
        val calls = listOf(FollowUp.Call("quick_setting", mapOf("setting" to "вайфай", "state" to "on")))
        val chips = AnswerMeta.chips("включи вайфай", "rules", calls, "Включил", false)
        assertEquals("Выключить обратно" to "выключи вайфай", chips.first())
        val json = AnswerMeta.build("rules", "quick_setting", calls, 420, "", chips)
        val m = AnswerMeta.parse(json)!!
        assertEquals("правило · вайфай: вкл · 0,4 с", AnswerMeta.line(m))
        assertEquals(chips, m.chips)
        assertTrue(AnswerMeta.details(m).contains("встроенное правило"))
        assertNull(AnswerMeta.parse(""))
        assertNull(AnswerMeta.parse("не json"))
        // Громче → «Ещё» и «Тише»
        val v = AnswerMeta.chips("громче", "rules", emptyList(), "Громкость 60%", false)
        assertEquals(listOf("Ещё" to "громче", "Тише" to "тише"), v)
        assertTrue(AnswerMeta.chips("какая погода в москве", "model", emptyList(), "Сейчас +5, облачно, ветер слабый и без осадков.", false).contains("А завтра?" to "а завтра?"))
        assertEquals("Ещё раз" to "ещё раз", AnswerMeta.chips("включи вайфай", "rules", calls, "Не получилось", true).first())
        assertEquals("звонок: мама", AnswerMeta.callLabel(FollowUp.Call("call_contact", mapOf("name" to "мама"))))
        assertNull(AnswerMeta.callLabel(FollowUp.Call("update_plan", emptyMap())))
        val cont = AnswerMeta.parse(AnswerMeta.build("rules", "", calls, 0, "выключи вайфай", emptyList()))!!
        assertTrue(AnswerMeta.line(cont).startsWith("продолжение · правило"))
    }

    @Test fun rows() {
        val day = 24 * 3600_000L
        val now = java.util.Calendar.getInstance().apply { set(2026, 11, 15, 12, 0) }.timeInMillis
        val msgs = listOf(ChatMessage("user", "a", now - 2 * day), ChatMessage("assistant", "b", now - 2 * day + 1000),
            ChatMessage("user", "c", now - day), ChatMessage("user", "d", now))
        val r = ChatRows.rows(msgs, now)
        assertEquals(7, r.size)
        assertEquals(ChatRows.Row.Day("13 декабря"), r[0])
        assertEquals(ChatRows.Row.Day("Вчера"), r[3])
        assertEquals(ChatRows.Row.Day("Сегодня"), r[5])
        assertEquals(listOf(0..1, 9..10), ChatRows.matches("Вайфай и ВАйфай", "ва").let { listOf(it[0], it[1]) })
        assertTrue(ChatRows.matches("abc", "").isEmpty())
        assertNotNull(ChatRows.dayLabel(now - 400 * day, now).takeIf { it.endsWith("2025") })
    }
}
