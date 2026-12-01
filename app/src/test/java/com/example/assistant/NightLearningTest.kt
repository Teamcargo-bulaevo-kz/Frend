package com.example.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class NightLearningTest {

    @Test fun retryRepeatsPreviousRequest() {
        assertTrue(Lessons.isRetry("Ещё раз")); assertTrue(Lessons.isRetry("попробуй снова")); assertTrue(Lessons.isRetry("еще"))
        assertFalse(Lessons.isRetry("еще раз эту песню")); assertFalse(Lessons.isRetry("включи музыку"))
        val h = listOf(ChatMessage("user", "напиши Максиму привет", 1), ChatMessage("assistant", "Не получилось открыть WhatsApp", 2),
            ChatMessage("user", "еще раз", 3))
        assertEquals("напиши Максиму привет", Lessons.previousRequest(h))
        val h2 = h + listOf(ChatMessage("assistant", "…", 4), ChatMessage("user", "ещё раз", 5))
        assertEquals("напиши Максиму привет", Lessons.previousRequest(h2)) // «ещё раз» подряд — всё та же просьба
        assertNull(Lessons.previousRequest(listOf(ChatMessage("user", "еще раз", 1))))
    }

    @Test fun recognizesCorrectionsAndFailures() {
        assertTrue(Lessons.isNegative("не то")); assertTrue(Lessons.isNegative("ты не понял")); assertTrue(Lessons.isNegative("нет, неправильно"))
        assertTrue(Lessons.isNegative("не отправил"))
        assertFalse(Lessons.isNegative("нет")); assertFalse(Lessons.isNegative("включи то что играло вчера"))
        assertTrue(Lessons.looksFailed("Не понял команду")); assertTrue(Lessons.looksFailed("Не получилось отправить"))
        assertFalse(Lessons.looksFailed("Включаю музыку"))
    }

    @Test fun voiceGateSeparatesTvFromVoice() {
        VoiceGate.reset()
        // Телевизор: ровный фон около -35 дБ несколько секунд
        repeat(300) { VoiceGate.frame(-35.0 + (it % 5)) }
        repeat(15) { VoiceGate.frame(-31.0) }
        VoiceGate.endUtterance()
        assertTrue("ТВ: запас ${VoiceGate.lastMarginDb}", VoiceGate.lastMarginDb < 9.0)
        assertFalse(VoiceGate.passes("normal"))
        assertTrue(VoiceGate.noisy())
        // Голос рядом с телефоном: громче фона на 15+ дБ
        repeat(15) { VoiceGate.frame(-16.0) }
        VoiceGate.endUtterance()
        assertTrue(VoiceGate.passes("normal")); assertTrue(VoiceGate.passes("strong"))
        assertTrue(VoiceGate.passes("off", -50.0))
        assertTrue(VoiceGate.db(ShortArray(100) { 16384 }, 100) > -7.0)
    }

    @Test fun nightTestsOnlySafeScenarios() {
        assertTrue(AgentScript.safeToTest(listOf(AgentScript.Step("open_app", text = "YouTube"), AgentScript.Step("tap", text = "Подписки"), AgentScript.Step("wait_video"), AgentScript.Step("read"))))
        assertFalse(AgentScript.safeToTest(listOf(AgentScript.Step("open_app", text = "WhatsApp"), AgentScript.Step("type", text = "привет"), AgentScript.Step("send"))))
        assertFalse(AgentScript.safeToTest(listOf(AgentScript.Step("tap", text = "Аудиозвонок"))))
        assertFalse(AgentScript.safeToTest(listOf(AgentScript.Step("open_url", text = "https://youtube.com/results?search_query={x}"))))
        assertFalse(AgentScript.safeToTest(listOf(AgentScript.Step("task", text = "напиши маме"))))
        assertFalse(AgentScript.safeToTest(listOf(AgentScript.Step("repeat", times = 25, steps = listOf(AgentScript.Step("wait_video"), AgentScript.Step("swipe", dir = "up"))))))
        assertTrue(AgentScript.safeToTest(listOf(AgentScript.Step("repeat", times = 2, steps = listOf(AgentScript.Step("swipe", dir = "up"))))))
    }

    @Test fun parsesNightReflection() {
        val f = NightTrainer.parseFixes("""Итог: {"insights":[
            {"lesson":"«ещё раз» — это повтор прошлой просьбы","fix":"rule","rule":"На «ещё раз» повторяй прошлую просьбу"},
            {"lesson":"«вырубай звук» — это без звука","fix":"example","phrase":"Вырубай звук","canonical":"выключи звук"},
            {"lesson":"нужен сценарий","fix":"scenario","scenario":{"name":"YouTube: подписки","goal":"открыть подписки","triggers":["Мои подписки на ютубе"],"steps":[{"action":"open_app","text":"YouTube"},{"action":"tap","text":"Подписки"}]}},
            {"lesson":"сбой сети","fix":"none"}]}""")
        assertEquals(4, f.size)
        assertEquals("rule", f[0].kind); assertEquals("На «ещё раз» повторяй прошлую просьбу", f[0].rule)
        assertEquals("вырубай звук", f[1].phrase); assertEquals("выключи звук", f[1].canonical)
        assertEquals("YouTube: подписки", f[2].scenario!!.name); assertEquals(listOf("мои подписки на ютубе"), f[2].scenario!!.phrases)
        assertTrue(NightTrainer.parseFixes("ничего").isEmpty())
    }

    @Test fun feedsWatchVideosToTheEnd() {
        val r = AgentScript.fromDescription("листай ленту 10 раз")
        assertEquals("wait_video", r[0].steps[0].action); assertEquals(10, r[0].times)
        assertEquals("wait_video", AgentScript.stepFromWords("досмотри ролик")!!.action)
        assertEquals("wait_video", AgentScript.parseSteps(org.json.JSONArray("""[{"action":"watch"}]"""), 0)[0].action)
        val text = File("src/main/assets/brain/scenarios.json").readText()
        assertTrue(text.contains("wait_video")); assertFalse(text.contains("\"sec\": 7"))
        assertEquals("night_start", FeatureCommands.parse("начни ночное обучение"))
    }
}
