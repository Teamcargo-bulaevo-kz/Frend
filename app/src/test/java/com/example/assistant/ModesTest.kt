package com.example.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Быстрый выбор режимов и порядок экрана настроек. */
class ModesTest {

    @Test fun depthToModel() {
        assertEquals("low", Modes.effort(Modes.FAST, false))
        assertEquals("medium", Modes.effort(Modes.NORMAL, false))
        assertEquals("high", Modes.effort(Modes.DEEP, false))
        // Команды всегда быстрые, на «Глубоко» чуть вдумчивее
        assertEquals("low", Modes.effort(Modes.NORMAL, true))
        assertEquals("medium", Modes.effort(Modes.DEEP, true))
        assertEquals(2048, Modes.maxTokens(Modes.NORMAL, false, false))
        assertEquals(5000, Modes.maxTokens(Modes.FAST, false, true))
        assertTrue(Modes.maxTokens(Modes.DEEP, false, false) > Modes.maxTokens(Modes.FAST, false, false))
    }

    @Test fun pill() {
        assertEquals("⚡ Обычный · 🧠 Авто · 💭 Обычно ▾", Modes.pill("normal", "normal", "auto", "normal"))
        assertEquals("⚡ Обычный→эконом · 🧠 Офлайн · 💭 Глубоко ▾", Modes.pill("normal", "eco", "offline", "deep"))
    }

    @Test fun everySettingsSectionHasGroup() {
        val rel = "src/main/java/com/example/assistant/SettingsActivity.kt"
        val src = listOf(File(rel), File("app/$rel")).first { it.exists() }.readText()
        val titles = Regex("section\\(\"([^\"]+)\"").findAll(src).map { it.groupValues[1] }.toList()
        assertTrue("разделов: ${titles.size}", titles.size >= 15)
        val arranged = SettingsGroups.arrange(titles)
        assertEquals("без группы: " + arranged.filter { it.first == "Другое" }, 0, arranged.count { it.first == "Другое" })
        assertEquals(titles.toSet(), arranged.flatMap { it.second }.toSet())
        assertEquals("Главное", arranged.first().second.first())
        assertEquals(titles.size, titles.distinct().size)
    }
}
