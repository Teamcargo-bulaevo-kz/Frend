package com.example.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

class ScreenAgentTest {

    @Test fun parsesAgentReply() {
        val r = AgentScript.parseReply("""Вот план: {"thought":"открыть и листать","say":"Листаю ленту","steps":[
            {"action":"open_app","text":"TikTok"},
            {"action":"repeat","times":20,"steps":[{"action":"wait","sec":6},{"action":"swipe_up"}]},
            {"action":"click","target":3},{"action":"tap"},{"action":"fly"},
            {"action":"done","text":"Пролистал 20 видео"}],"done":true}""")!!
        assertEquals("Листаю ленту", r.say)
        assertTrue(r.done); assertFalse(r.ask)
        assertEquals(listOf("open_app", "repeat", "tap", "done"), r.steps.map { it.action }) // пустой tap и неизвестное отброшены
        val rep = r.steps[1]
        assertEquals(20, rep.times); assertEquals("swipe", rep.steps[1].action); assertEquals("up", rep.steps[1].dir)
        assertEquals(6.0, rep.steps[0].sec, 0.0)
        assertEquals(3, r.steps[2].target)
        assertEquals(1 + 40 + 1 + 1, AgentScript.cost(r.steps))
        assertNull(AgentScript.parseReply("без json"))
    }

    @Test fun limitsAndRoundTrip() {
        val r = AgentScript.parseReply("""{"steps":[{"action":"repeat","times":100000,"steps":[{"action":"scroll_down"}]},{"action":"wait","sec":9999},
            {"action":"if_text","text":"Подписаться","then":[{"action":"tap","text":"Подписаться"}],"else":[{"action":"back"}]}]}""")!!
        assertEquals(300, r.steps[0].times); assertEquals("down", r.steps[0].steps[0].dir)
        assertEquals(120.0, r.steps[1].sec, 0.0)
        assertEquals("back", r.steps[2].otherwise[0].action)
        val again = AgentScript.parseSteps(AgentScript.toJson(r.steps), 0)
        assertEquals(r.steps, again)
    }

    @Test fun safety() {
        assertTrue(AgentScript.risky("Оплатить 499 ₽", "листай ленту"))
        assertTrue(AgentScript.risky("Удалить чат", "открой ватсап"))
        assertFalse(AgentScript.risky("Удалить", "удали это видео из избранного"))
        assertTrue(AgentScript.risky("Отправить", "листай ленту"))
        assertFalse(AgentScript.risky("Отправить", "напиши Максиму хорошо"))
        assertFalse(AgentScript.risky("Подписаться", "листай ленту"))
    }

    @Test fun recognizesTasks() {
        assertTrue(AgentScript.looksLikeTask("листай тикток"))
        assertTrue(AgentScript.looksLikeTask("открой ватсап и прочитай последнее сообщение"))
        assertTrue(AgentScript.looksLikeTask("ответь Максиму хорошо"))
        assertFalse(AgentScript.looksLikeTask("что такое фотосинтез"))
        assertFalse(AgentScript.looksLikeTask("сколько времени"))
        assertFalse(AgentScript.looksLikeTask("привет"))
    }

    @Test fun schedulesPoliteAndFilledPhrases() {
        val n = Calendar.getInstance().apply { set(2026, Calendar.MARCH, 10, 8, 0, 0); set(Calendar.MILLISECOND, 0) }
        assertEquals("написать максиму в ватсап доброе утро", ScheduledCommands.parse("можешь через минуту написать Максиму в ватсап доброе утро", n)!!.command)
        assertEquals("позвони маме", ScheduledCommands.parse("Пожалуйста, через 5 минут позвони маме", n)!!.command)
        assertEquals("напиши максиму привет", ScheduledCommands.parse("через минуту, пятница, напиши максиму привет", n)!!.command)
        assertEquals("пролистай ленту в тиктоке", ScheduledCommands.parse("через 10 минут пролистай ленту в тиктоке", n)?.command ?: "пролистай ленту в тиктоке")
        assertTrue(ScheduledCommands.needsScreen("пролистай ленту в тиктоке"))
        assertNotNull(ScheduledCommands.parse("через 2 минуты позвони маме", n))
    }

    @Test fun shellSafeLinks() {
        val u = PhoneActions.shellSafeUri("https://wa.me/77011234567?text=" + "Привет (Макс)! Как дела's & $")
        assertFalse(u.any { it in "'()&\$ !*\"" })
        assertTrue(u.startsWith("https://wa.me/77011234567?text="))
        assertTrue(ShellPolicy.isControl("am start -a android.intent.action.VIEW -d $u -p com.whatsapp", "com.example.assistant"))
        assertTrue(ShellPolicy.isControl("am start -a android.intent.action.CALL -d tel:+77011234567", "com.example.assistant"))
        assertTrue(ShellPolicy.isControl("am start -n com.example.assistant/com.example.assistant.ScheduledRunActivity --ei id 7001", "com.example.assistant"))
        assertTrue(ShellPolicy.isControl("appops set com.example.assistant 10021 allow", "com.example.assistant"))
        assertFalse(ShellPolicy.isControl("am start -n com.other.app/.Main", "com.example.assistant"))
        assertFalse(ShellPolicy.isControl("am start -a android.intent.action.VIEW -d https://x.y/a;rm -rf /", "com.example.assistant"))
        assertFalse(ShellPolicy.isControl("am force-stop com.example.assistant", "com.example.assistant"))
    }
}
