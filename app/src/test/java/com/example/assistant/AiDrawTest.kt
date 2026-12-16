package com.example.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** «Нарисуй кота» на холсте. */
class AiDrawTest {

    @Test fun subjects() {
        assertEquals("кота", AiDraw.subject("Нарисуй кота"))
        assertEquals("домик у реки", AiDraw.subject("нарисуй мне домик у реки!"))
        assertNull(AiDraw.subject("нарисуй схему: вход, выход"))
        assertNull(AiDraw.subject("нарисуй график функции y=x^2"))
        assertNull(AiDraw.subject("нарисуй на доске треугольник"))
        assertNull(AiDraw.subject("включи музыку"))
    }

    @Test fun builtinsAndParse() {
        listOf("кота", "красивый дом", "солнце", "ёлку", "цветок", "сердечко", "смайлик").forEach {
            val d = AiDraw.builtin(it)
            assertNotNull(it, d); assertTrue(it, d!!.items.all { i -> i.points.size >= 2 })
        }
        assertNull(AiDraw.builtin("космический корабль"))
        val d = AiDraw.parse("Вот: {\"bg\":\"white\",\"items\":[{\"t\":\"circle\",\"c\":\"#FF0000\",\"w\":8,\"f\":true,\"p\":[100,100,300,300]},{\"t\":\"pen\",\"c\":\"#00ff00\",\"p\":[1,2,3,4,5,6]},{\"t\":\"star\",\"p\":[1,1,2,2]}]} готово")!!
        assertEquals(2, d.items.size)
        assertEquals(DrawModel.Tool.ELLIPSE, d.items[0].tool)
        assertEquals(0xFFFF0000.toInt(), d.items[0].color)
        assertNull(AiDraw.parse("не умею"))
    }
}
