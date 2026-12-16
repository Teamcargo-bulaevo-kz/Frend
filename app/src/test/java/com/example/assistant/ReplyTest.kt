package com.example.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Ответы на сообщения из уведомлений голосом. */
class ReplyTest {

    private val targets = listOf(
        Reply.Target("w1", "WhatsApp", "Максим", 3_000),
        Reply.Target("t1", "Telegram", "Маша", 2_000),
        Reply.Target("w2", "WhatsApp", "Семья: Мама", 1_000)
    )

    @Test fun parseAndPick() {
        var p = Reply.pick(Reply.parse("ответь Максиму буду через 10 минут")!!, targets)!!
        assertEquals("w1", p.target.key); assertEquals("буду через 10 минут", p.message); assertTrue(p.byName)
        p = Reply.pick(Reply.parse("ответь в телеграме Маше привет")!!, targets)!!
        assertEquals("t1", p.target.key); assertEquals("привет", p.message)
        p = Reply.pick(Reply.parse("Ответь маме: скоро буду")!!, targets)!!
        assertEquals("w2", p.target.key); assertEquals("скоро буду", p.message)
        p = Reply.pick(Reply.parse("ответь ок")!!, targets)!!
        assertEquals("w1", p.target.key); assertEquals("ок", p.message)
        p = Reply.pick(Reply.parse("ответь в телеге что уже еду")!!, targets)!!
        assertEquals("t1", p.target.key); assertEquals("уже еду", p.message)
    }

    @Test fun notReplies() {
        assertNull(Reply.parse("ответь мне на вопрос"))
        assertNull(Reply.parse("ответь на вопрос сколько будет два плюс два"))
        assertNull(Reply.parse("какая погода"))
        assertEquals("", Reply.parse("ответь")!!.rest)
    }
}
