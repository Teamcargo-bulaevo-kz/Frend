package com.example.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FlowAndMindTest {

    @Test fun parsesFlowchart() {
        val f = VisualSpec.parse("""{"type":"flow","title":"Нет интернета","nodes":[
            {"id":"a","text":"Начало","kind":"start"},{"id":"b","text":"Wi-Fi включён?","kind":"decision"},
            {"id":"c","text":"Включи Wi-Fi"},{"id":"d","text":"Перезагрузи роутер"},{"id":"e","text":"Готово","kind":"конец"}],
            "edges":[["a","b"],["b","c","нет"],{"from":"b","to":"d","label":"да"},"c->e","d>e:потом","e->a","x->a"]}""") as Visual.Flow
        assertEquals(5, f.nodes.size)
        assertEquals("decision", f.nodes[1].kind); assertEquals("end", f.nodes[4].kind); assertEquals("step", f.nodes[2].kind)
        assertEquals(6, f.edges.size) // связь с несуществующим узлом x отброшена
        assertEquals("нет", f.edges[1].label); assertEquals("потом", f.edges[4].label)
        val levels = VisualSpec.flowLevels(f)
        assertEquals(0, levels["a"]); assertEquals(1, levels["b"]); assertEquals(2, levels["c"]); assertEquals(2, levels["d"]); assertEquals(3, levels["e"])
    }

    @Test fun flowFromPlainSteps() {
        val f = VisualSpec.parse("""{"type":"process","steps":["Собрать данные","Проверить","Отправить"]}""") as Visual.Flow
        assertEquals(3, f.nodes.size); assertEquals(2, f.edges.size)
        assertEquals(mapOf("n0" to 0, "n1" to 1, "n2" to 2), VisualSpec.flowLevels(f))
        // узлы без связей соединяются по порядку
        val g = VisualSpec.parse("""{"nodes":[{"id":"x","text":"Один"},{"id":"y","text":"Два"}],"edges":[]}""") as Visual.Flow
        assertEquals(1, g.edges.size)
    }

    @Test fun parsesMindMap() {
        val m = VisualSpec.parse("""{"type":"mind","root":{"text":"Отпуск","children":[{"text":"Билеты","children":["Поезд","Самолёт"]},"Жильё","Деньги"]}}""") as Visual.Mind
        assertEquals("Отпуск", m.root.text); assertEquals(3, m.root.children.size); assertEquals(2, m.root.children[0].children.size)
        // несколько корней — тема берётся из заголовка
        val m2 = VisualSpec.parse("""{"type":"mindmap","title":"Идеи","root":["А","Б"]}""") as Visual.Mind
        assertEquals("Идеи", m2.root.text); assertEquals(2, m2.root.children.size)
        // дерево по-прежнему дерево
        assertTrue(VisualSpec.parse("""{"type":"tree","root":{"text":"a","children":["b"]}}""") is Visual.Tree)
    }

    @Test fun visualFrequency() {
        assertTrue(PromptStore.wantVisualNote("often", commandMode = true, asked = false, groups = setOf("device")))
        assertFalse(PromptStore.wantVisualNote("often", commandMode = true, asked = false, groups = setOf("system")))
        assertTrue(PromptStore.wantVisualNote("often", commandMode = false, asked = false, groups = emptySet()))
        assertFalse(PromptStore.wantVisualNote("normal", commandMode = true, asked = false, groups = setOf("device")))
        assertTrue(PromptStore.wantVisualNote("normal", commandMode = false, asked = false, groups = emptySet()))
        assertFalse(PromptStore.wantVisualNote("rare", commandMode = false, asked = false, groups = emptySet()))
        assertTrue(PromptStore.wantVisualNote("rare", commandMode = true, asked = true, groups = emptySet()))
        assertTrue(AssistantPrompt.wantsVisual("покажи блок-схемой как работает автополив"))
        assertTrue(AssistantPrompt.wantsVisual("сделай карту мыслей по теме экология"))
    }
}
