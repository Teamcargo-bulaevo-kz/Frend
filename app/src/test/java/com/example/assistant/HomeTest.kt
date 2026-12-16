package com.example.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

/** 1.74: домашний экран, обучение по времени запусков и единый поиск. */
class HomeTest {

    private fun at(daysAgo: Int, hour: Int, minute: Int = 0, base: Calendar = monday()): Long =
        (base.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -daysAgo); set(Calendar.HOUR_OF_DAY, hour); set(Calendar.MINUTE, minute) }.timeInMillis

    private fun monday(): Calendar = Calendar.getInstance().apply {
        set(2026, Calendar.DECEMBER, 14, 12, 0, 0); set(Calendar.MILLISECOND, 0)
    }

    @Test fun learnsTimeOfDay() {
        val log = ArrayList<Home.Launch>()
        // Каждое утро новости, каждый вечер кино; почта днём реже
        for (d in 1..14) { log += Home.Launch("news", at(d, 8, 10)); log += Home.Launch("movies", at(d, 21, 30)) }
        for (d in 1..14 step 3) log += Home.Launch("mail", at(d, 13))
        val morning = Home.rank(log, at(0, 8, 0))
        assertEquals("news", morning.first().first)
        val evening = Home.rank(log, at(0, 21, 0))
        assertEquals("movies", evening.first().first)
        assertTrue(Home.rank(log, at(0, 8), exclude = setOf("news")).none { it.first == "news" })
        assertEquals(log.size, Home.fromJson(Home.toJson(log)).size)
    }

    @Test fun recentBeatsOld() {
        val log = listOf(Home.Launch("old", at(60, 9)), Home.Launch("old", at(61, 9)), Home.Launch("new", at(1, 9)))
        assertEquals("new", Home.rank(log, at(0, 9)).first().first)
    }

    @Test fun searchApps() {
        val apps = listOf(Home.App("Telegram", "tg"), Home.App("Камера", "cam"), Home.App("Калькулятор", "calc"), Home.App("YouTube", "yt"), Home.App("Карты", "maps"))
        val r = Home.search("телеграм", apps, emptyList(), emptyMap())
        assertEquals("tg", r.first().key)
        assertEquals("yt", Home.search("ютуб", apps, emptyList(), emptyMap(), { if (it == "YouTube") listOf("ютуб", "youtube") else emptyList() }).first().key)
        // «ка» подходит к нескольким: чаще открываемое выше
        val usage = mapOf("calc" to 5.0, "cam" to 1.0)
        assertEquals("calc", Home.search("ка", apps, emptyList(), usage).first().key)
        // Настройки и вопрос
        assertEquals(Home.Kind.SETTING, Home.search("вайфай", apps, emptyList(), emptyMap()).first().kind)
        assertEquals(Home.Kind.ASK, Home.search("какая завтра погода", apps, emptyList(), emptyMap()).last().kind)
        assertEquals(Home.Kind.BOOK, Home.search("каштанка", apps, listOf("b1" to "Каштанка · Чехов"), emptyMap()).first().kind)
    }
}
