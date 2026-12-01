package com.example.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ThoughtfulLearningTest {

    @Test fun questionsDoNotToggle() {
        for (q in listOf("что с интернетом?", "что с интернетом", "а что с вайфаем", "работает ли вайфай", "почему не работает интернет",
                "есть ли интернет", "интернет есть?", "включен ли блютуз", "как там интернет", "вайфай работает")) {
            assertTrue(q, QuestionGuard.isQuestion(q))
        }
        for (c in listOf("включи вайфай", "выключи интернет", "включи интернет?", "дай интернет", "отключи блютуз")) assertFalse(c, QuestionGuard.isQuestion(c))
        assertEquals("network", QuestionGuard.statusTopic("что с интернетом"))
        assertEquals("network", QuestionGuard.statusTopic("работает ли вайфай"))
        assertEquals("toggles", QuestionGuard.statusTopic("включен ли блютуз"))
        assertNull(QuestionGuard.statusTopic("какая погода"))
        assertTrue(QuestionGuard.changingCanonical("включи мобильный интернет"))
        assertTrue(QuestionGuard.changingCanonical("отключи мобильный интернет"))
        assertFalse(QuestionGuard.changingCanonical("что на экране"))
        assertTrue("quick_setting" in QuestionGuard.changing)
        // правила: «что с интернетом» — состояние сети, «включи вайфай» — по-прежнему переключатель
        val st = LocalCommands.parse("что с интернетом")
        assertEquals("device_info", st?.name); assertEquals("network", st?.args?.get("section"))
        assertEquals("quick_setting", LocalCommands.parse("включи вайфай")?.name)
    }

    @Test fun learningGoals() {
        assertEquals("включать мой джем в youtube music", LearningGoals.parseLearn("Научись включать мой джем в YouTube Music"))
        assertEquals("находить мои заказы на озоне", LearningGoals.parseLearn("выучи находить мои заказы на озоне"))
        assertNull(LearningGoals.parseLearn("научись проверять почту: открой хром"))       // это обучение словами
        assertNull(LearningGoals.parseLearn("научись когда я говорю спать делай тихо"))    // это связка команд
        assertNull(LearningGoals.parseLearn("научись пользоваться телеграмом"))            // это изучение приложения
        assertNull(LearningGoals.parseLearn("включи музыку"))
        val r = LearningGoals.parseReflection("""{"achieved":true,"mistakes":"Сначала искал в поиске, а «Мой джем» на главной","rule":"YouTube Music: «Мой джем» — на главной вверху",
            "scenario":{"name":"YouTube Music: мой джем","goal":"включить мой джем","triggers":["Включи мой джем"],"steps":[{"action":"open_app","text":"YouTube Music"},{"action":"tap","text":"Мой джем","alts":["My Jam"]}]}}""")!!
        assertTrue(r.achieved); assertEquals("YouTube Music: мой джем", r.scenario!!.name); assertEquals(listOf("My Jam"), r.scenario!!.steps[1].alts)
        assertEquals(listOf("включи мой джем"), r.scenario!!.phrases)
        assertFalse(LearningGoals.parseReflection("""{"achieved":false,"mistakes":"не нашёл кнопку"}""")!!.achieved)
        assertNull(LearningGoals.parseReflection("нет"))
    }

    @Test fun associations() {
        assertEquals("мой джем" to "включи мой джем в ютуб музыке", Associations.parseVoice("Свяжи «мой джем» с «включи мой джем в ютуб музыке»"))
        assertEquals("я дома" to "включи вайфай", Associations.parseVoice("запомни ассоциацию я дома = включи вайфай"))
        assertEquals("чайник" to "включи чайник в моем приложении", Associations.parseVoice("пусть чайник значит включи чайник в моём приложении"))
        assertNull(Associations.parseVoice("включи музыку"))
        val list = listOf(Associations.Assoc("a1", listOf("мой джем", "включи джем"), "scenario", "YouTube Music: мой джем"),
            Associations.Assoc("a2", listOf("найди песню {x}"), "command", "включи {x}"))
        assertEquals("a1", Associations.matchIn(list, "Мой джем!")!!.first.id)
        val (a, v) = Associations.matchIn(list, "найди песню кукушка")!!
        assertEquals("включи кукушка", Associations.fill(a.value, v))
        assertNull(Associations.matchIn(list, "включи музыку"))
        assertEquals(list, Associations.parseList(Associations.toJson(list)))
        val s = Associations.parseSuggestions("""{"associations":[{"phrase":"Утро","kind":"command","value":"доброе утро","note":"часто"},
            {"phrase":"джем","kind":"scenario","value":"Нет такого"},{"phrase":"x","kind":"answer","value":"коротко"}]}""", listOf("YouTube Music: мой джем"))
        assertEquals(1, s.size); assertEquals("утро", s[0].phrases[0]); assertTrue(s[0].auto)
    }

    @Test fun editorWordsRoundTrip() {
        val steps = listOf(AgentScript.Step("open_app", text = "Chrome"), AgentScript.Step("open_url", text = "mail.ru"), AgentScript.Step("tap", text = "Войти"),
            AgentScript.Step("type", text = "test@mail.ru"), AgentScript.Step("enter"), AgentScript.Step("wait", sec = 3.0), AgentScript.Step("wait_video"),
            AgentScript.Step("scroll", dir = "up"), AgentScript.Step("back"), AgentScript.Step("read"),
            AgentScript.Step("repeat", times = 10, steps = listOf(AgentScript.Step("wait_video"), AgentScript.Step("swipe", dir = "up"))))
        val words = AgentScript.toWords(steps)
        assertEquals("открой Chrome", words[0]); assertEquals("листай ленту 10 раз", words.last())
        val back = AgentScript.fromDescription(words.joinToString(", "))
        assertEquals(steps.map { it.action }, back.map { it.action })
        assertEquals("test@mail.ru", back[3].text); assertEquals(3.0, back[5].sec, 0.0); assertEquals("up", back[7].dir); assertEquals(10, back[10].times)
        assertTrue(AgentScript.actionTitles.keys.containsAll(listOf("tap", "repeat", "if_text", "wait_video", "task")))
    }

    @Test fun thoughtsAreReadable() {
        val run = AgentTrace.Run(1L, "agent", "включи мой джем", listOf(
            AgentTrace.Round("YouTube Music", "Открою приложение и найду «Мой джем» на главной", "Открываю", "[]", listOf("открыл YouTube Music"), null),
            AgentTrace.Round("YouTube Music", "Кнопка называется My Jam", "Нажимаю", "[]", listOf("нажал «My Jam»"), "не нашёл «Мой джем»")),
            "Готово", true, "[]")
        val text = AgentTrace.describe(run)
        assertTrue(text.contains("💭 Открою приложение")); assertTrue(text.contains("✗ не нашёл «Мой джем»")); assertTrue(text.contains("Итог: ✓ Готово"))
        assertEquals(run, AgentTrace.parse(AgentTrace.toJson(run)))
        assertNotNull(FeatureCommands.parse("учись сейчас")); assertEquals("open_associations", FeatureCommands.parse("мои ассоциации"))
    }
}
