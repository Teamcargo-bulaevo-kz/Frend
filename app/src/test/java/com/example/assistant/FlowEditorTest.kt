package com.example.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.58: визуальный редактор-схема — раскладка, перенос, обёртки, навыки и ассоциации в схеме. */
class FlowEditorTest {

    private fun s(a: String, t: String = "") = FlowStep(a, t)

    private fun overlap(a: FlowLayout.Box, b: FlowLayout.Box) =
        a.x < b.x + b.w && b.x < a.x + a.w && a.y < b.y + b.h && b.y < a.y + a.h

    @Test fun simpleChainIsVerticalWithPluses() {
        val steps = mutableListOf(s("open_app", "YouTube Music"), s("tap", "Мой джем"), s("wait", ""))
        val r = FlowLayout.layout(steps, "Мой джем", "«мой джем»")
        assertEquals(5, r.boxes.size)                 // старт + 3 шага + конец
        assertEquals(4, r.pluses.size)                // до, между, после
        val ys = r.boxes.map { it.y }
        assertEquals(ys.sorted(), ys)                 // сверху вниз
        assertTrue(r.boxes.first().shape == FlowLayout.Shape.START && r.boxes.last().kind == "end")
        assertEquals(0, r.pluses.first().index)
    }

    @Test fun conditionHasTwoBranchesSideBySide() {
        val cond = FlowStep("if_text", "Мой джем", steps = mutableListOf(s("tap", "Мой джем")), otherwise = mutableListOf(s("tap", "Поиск"), s("type", "мой джем")))
        val steps = mutableListOf(s("open_app", "YouTube Music"), cond, s("say", "Включил"))
        val r = FlowLayout.layout(steps, "x", "")
        val diamond = r.boxes.first { it.shape == FlowLayout.Shape.DIAMOND }
        val yes = r.boxes.first { it.step?.text == "Мой джем" && it.kind == "tap" }
        val no = r.boxes.first { it.step?.text == "Поиск" }
        assertTrue(yes.x + yes.w / 2 < diamond.x + diamond.w / 2)
        assertTrue(no.x + no.w / 2 > diamond.x + diamond.w / 2)
        assertTrue(r.arrows.any { it.label == "да" } && r.arrows.any { it.label == "нет" })
        // «Включил» — ниже обеих веток
        val after = r.boxes.first { it.kind == "say" }
        assertTrue(after.y > no.y + no.h && after.y > yes.y + yes.h)
        // В ветках есть «+», чтобы вставлять туда
        assertTrue(r.pluses.any { it.list === cond.steps } && r.pluses.any { it.list === cond.otherwise })
        // Блоки не налезают друг на друга
        for (i in r.boxes.indices) for (j in i + 1 until r.boxes.size) assertFalse("${r.boxes[i].title} / ${r.boxes[j].title}", overlap(r.boxes[i], r.boxes[j]))
    }

    @Test fun loopHasFrameAndBackArrow() {
        val loop = FlowStep("repeat", times = 5, steps = mutableListOf(s("wait_video"), FlowStep("swipe", dir = "up")))
        val inner = FlowStep("if_text", "Реклама", steps = mutableListOf(s("tap", "Пропустить")))
        loop.steps.add(0, inner)
        val r = FlowLayout.layout(mutableListOf(s("open_app", "TikTok"), loop), "Лента", "")
        assertEquals(1, r.frames.size)
        assertTrue(r.arrows.any { it.back && it.label == "×5" })
        val f = r.frames[0]
        r.boxes.filter { it.step != null && it.depth >= 1 }.forEach { b -> assertTrue(b.title, b.x >= f.x && b.x + b.w <= f.x + f.w && b.y >= f.y && b.y + b.h <= f.y + f.h) }
        for (i in r.boxes.indices) for (j in i + 1 until r.boxes.size) assertFalse(overlap(r.boxes[i], r.boxes[j]))
        assertEquals("Повторить ×5", FlowLayout.describe(loop).first)
    }

    @Test fun moveWrapUnwrap() {
        val a = s("open_app", "A"); val b = s("tap", "B"); val c = s("wait")
        val loop = FlowStep("repeat", times = 2, steps = mutableListOf(s("swipe")))
        val root = mutableListOf(a, b, c, loop)
        // Вниз в том же списке: a на место после c
        assertTrue(FlowOps.move(root, root, 0, root, 3))
        assertEquals(listOf(b, c, a, loop), root)
        // На то же место — ничего
        assertFalse(FlowOps.move(root, root, 0, root, 1))
        // Внутрь повтора
        assertTrue(FlowOps.move(root, root, 0, loop.steps, 0))
        assertEquals(b, loop.steps[0]); assertEquals(3, root.size)
        // Повтор внутрь самого себя — нельзя
        assertFalse(FlowOps.move(root, root, 2, loop.steps, 1))
        // Обернуть в «если» и распаковать
        assertTrue(FlowOps.wrapIf(root, root, 0, "Войти"))
        assertEquals("if_text", root[0].action); assertEquals(c, root[0].steps[0])
        assertTrue(FlowOps.unwrap(root, 0)); assertEquals(c, root[0])
        assertTrue(FlowOps.wrapRepeat(root, root, 0, 4)); assertEquals(4, root[0].times)
        // Глубже трёх уровней — нельзя
        var deep = FlowStep("repeat", steps = mutableListOf(s("wait")))
        repeat(2) { deep = FlowStep("repeat", steps = mutableListOf(deep)) }
        val r2 = mutableListOf(deep)
        assertFalse(FlowOps.wrapRepeat(r2, r2, 0, 2))
        assertEquals(3, FlowOps.height(deep))
    }

    @Test fun problemsAndRoundTrip() {
        val steps = mutableListOf(s("tap", ""), FlowStep("repeat", times = 2), s("open_url", "ya.ru"))
        val p = FlowOps.problems(steps)
        assertEquals(2, p.size)
        val original = AgentScript.parseSteps(org.json.JSONArray("""[{"action":"open_app","text":"YouTube"},{"action":"if_text","text":"Мой джем","then":[{"action":"tap","text":"Мой джем","alts":["My Jam"]}],"else":[{"action":"tap","text":"Поиск"}]},{"action":"repeat","times":3,"steps":[{"action":"wait_video"},{"action":"swipe","dir":"up"}]}]"""), 0)
        val back = original.map { FlowStep.from(it) }.map { it.toStep() }
        assertEquals(AgentScript.toJson(original).toString(), AgentScript.toJson(back).toString())
        val copy = FlowStep.copyList(original.map { FlowStep.from(it) })
        copy[1].steps[0].text = "изменено"
        assertEquals("Мой джем", original[1].steps[0].text)
    }

    @Test fun skillsAndAssociationsAsFlow() {
        val skill = Skill("Я дома", listOf("я дома"), listOf("включи вайфай", "запусти сценарий Мой джем"), "С возвращением!")
        val flow = FlowAdapters.fromSkill(skill)
        assertEquals(listOf("say", "command", "scenario"), flow.map { it.action })
        assertEquals("Мой джем", flow[2].text)
        val back = FlowAdapters.toSkill("Я дома", listOf("я дома"), true, flow)
        assertEquals(skill, back)
        val a = Associations.Assoc("a1", listOf("мой джем"), "scenario", "Мой джем", "заметка")
        val af = FlowAdapters.fromAssoc(a)
        assertEquals("scenario", af[0].action)
        val a2 = FlowAdapters.toAssoc("a1", listOf("Мой джем"), "заметка", af)
        assertNotNull(a2); assertEquals("мой джем", a2!!.phrases[0]); assertEquals("scenario", a2.kind)
        assertEquals(null, FlowAdapters.toAssoc("a1", emptyList(), "", af))
        assertEquals("open_flows", FeatureCommands.parse("открой схемы алгоритмов"))
    }
}
