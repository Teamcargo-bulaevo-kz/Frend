package com.example.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.70: приветствие пустого чата и подсказки из привычек. */
class WelcomeTest {

    @Test fun greeting() {
        assertEquals("Доброе утро!", Welcome.greeting(7))
        assertEquals("Добрый день!", Welcome.greeting(13))
        assertEquals("Добрый вечер!", Welcome.greeting(20))
        assertEquals("Доброй ночи!", Welcome.greeting(2))
        assertEquals("Доброй ночи!", Welcome.greeting(23))
    }

    @Test fun habitsFirstThenFrequentThenDefaults() {
        val habits = listOf("включи мою волну" to 7 * 60 + 10, "выключи вайфай" to 23 * 60)
        val frequent = List(5) { "включи фонарик" } + List(2) { "редкое" }
        val s = Welcome.suggestions(7 * 60, habits, frequent)
        assertEquals("Включи мою волну", s[0])                 // привычка на это время
        assertTrue("выключи вайфай" !in s.map { it.lowercase() })  // привычка на другое время не лезет
        assertEquals("Включи фонарик", s[1])                   // частое
        assertTrue("Редкое" !in s)                             // меньше трёх раз
        assertEquals(5, s.size)                                // 1 привычка + 1 частое + 4 примера минус повтор
        // «Включи мою волну» из примеров не дублируется
        assertEquals(1, s.count { it.lowercase().startsWith("включи мою волну") })
    }

    @Test fun aroundMidnightAndNoData() {
        val s = Welcome.suggestions(10, listOf("включи тихую музыку" to 23 * 60 + 50), emptyList())
        assertEquals("Включи тихую музыку", s[0])
        assertEquals(Welcome.defaults(9), Welcome.suggestions(9 * 60, emptyList(), emptyList()).take(4))
        // Слишком длинные просьбы не показываем
        assertTrue(Welcome.suggestions(600, listOf("а".repeat(60) to 600), emptyList()).none { it.length > 42 })
    }
}
