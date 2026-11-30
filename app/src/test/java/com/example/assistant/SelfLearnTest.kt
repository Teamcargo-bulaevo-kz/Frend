package com.example.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SelfLearnTest {

    private val steps = listOf(
        AgentScript.Step("open_app", text = "YouTube Music"),
        AgentScript.Step("tap", text = "Мой джем"),
        AgentScript.Step("repeat", times = 2, steps = listOf(AgentScript.Step("tap", text = "Далее")))
    )

    @Test fun parsesModelIdeas() {
        val ex = AgentScript.parseExpansion("""Вот: {"phrases":["поставь мой микс","врубай мой джем","поставь мой микс","{x} плохо",""],
            "labels":{"Мой джем":["My Jam","Мой микс"],"Далее":["Next"]},
            "similar":[{"name":"Супермикс","goal":"включить супермикс","phrases":["включи супермикс"],"steps":[{"action":"open_app","text":"YouTube Music"},{"action":"tap","text":"Супермикс"}]},
                       {"name":"Пусто","steps":[]}]}""")!!
        assertEquals(listOf("поставь мой микс", "врубай мой джем"), ex.phrases) // повторы, пустое и с {} отброшены
        assertEquals(listOf("My Jam", "Мой микс"), ex.labels["Мой джем"])
        assertEquals(1, ex.similar.size); assertEquals("Супермикс", ex.similar[0].name); assertEquals(2, ex.similar[0].steps.size)
        assertNull(AgentScript.parseExpansion("нет json"))
    }

    @Test fun addsAlternateLabels() {
        val withAlts = AgentScript.applyAlts(steps, mapOf("мой джем" to listOf("My Jam", "Мой джем"), "Далее" to listOf("Next")))
        assertEquals(listOf("My Jam"), withAlts[1].alts) // совпадение без регистра, сама надпись не дублируется
        assertEquals(listOf("Next"), withAlts[2].steps[0].alts)
        assertTrue(withAlts[0].alts.isEmpty())
        assertEquals(listOf("Мой джем", "Далее"), AgentScript.labelsOf(steps))
        // запасные надписи сохраняются в файле сценария
        val again = AgentScript.parseSteps(AgentScript.toJson(withAlts), 0)
        assertEquals(withAlts, again)
    }
}
