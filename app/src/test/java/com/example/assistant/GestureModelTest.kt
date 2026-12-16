package com.example.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Жесты: встряхнуть и положить экраном вниз. */
class GestureModelTest {

    @Test fun shake() {
        val s = GestureModel.Shake()
        var t = 0L
        // Спокойно лежит и обычная ходьба — не срабатывает
        repeat(100) { assertFalse(s.feed(0f, 0f, 9.8f, t)); t += 20 }
        repeat(50) { i -> assertFalse(s.feed(2f, 3f, if (i % 10 == 0) 16f else 9.8f, t)); t += 20 }
        // Три резких рывка за секунду
        var fired = 0
        repeat(3) { if (s.feed(25f, 5f, 10f, t)) fired++; t += 200; s.feed(0f, 0f, 9.8f, t); t += 50 }
        assertEquals(1, fired)
        // Сразу после — пауза, повтор не срабатывает
        assertFalse(s.feed(30f, 0f, 0f, t + 300))
    }

    @Test fun flip() {
        val f = GestureModel.Flip()
        var t = 0L
        repeat(20) { assertFalse(f.feed(0f, 0f, 9.8f, t)); t += 50 }
        var fired = 0
        repeat(40) { if (f.feed(0.5f, 0.3f, -9.7f, t)) fired++; t += 50 }
        assertEquals(1, fired)
        // Перевернули обратно и снова вниз — опять срабатывает
        f.feed(0f, 0f, 9.8f, t); t += 50
        var again = false
        repeat(30) { if (f.feed(0f, 0f, -9.8f, t)) again = true; t += 50 }
        assertTrue(again)
    }
}
