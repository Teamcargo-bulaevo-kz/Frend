package com.example.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.63: три режима энергопотребления и окно для обработки опыта. */
class PowerModeTest {

    @Test fun levelsAndLowBattery() {
        assertEquals(PowerMode.ECO, PowerMode.effective(PowerMode.NORMAL, 15, charging = false))
        assertEquals(PowerMode.NORMAL, PowerMode.effective(PowerMode.NORMAL, 15, charging = true))
        assertEquals(PowerMode.NORMAL, PowerMode.effective(PowerMode.NORMAL, 15, charging = false, autoEco = false))
        assertEquals(PowerMode.MAX, PowerMode.effective(PowerMode.MAX, 10, charging = false))   // выбрал максимум — твоё решение
        assertEquals(PowerMode.NORMAL, PowerMode.effective("что-то", 80, false))
    }

    @Test fun whatEachModeAllows() {
        assertFalse(PowerMode.allowWakeWord(PowerMode.ECO, charging = false))
        assertTrue(PowerMode.allowWakeWord(PowerMode.ECO, charging = true))
        assertTrue(PowerMode.allowWakeWord(PowerMode.NORMAL, charging = false))
        assertEquals(0, PowerMode.scanMinutes(PowerMode.ECO)); assertEquals(20, PowerMode.scanMinutes(PowerMode.NORMAL)); assertEquals(10, PowerMode.scanMinutes(PowerMode.MAX))
        assertFalse(PowerMode.allowHeavy(PowerMode.ECO, 100, false)); assertTrue(PowerMode.allowHeavy(PowerMode.ECO, 5, true))
        assertFalse(PowerMode.allowHeavy(PowerMode.NORMAL, 40, false)); assertTrue(PowerMode.allowHeavy(PowerMode.NORMAL, 60, false))
        assertTrue(PowerMode.allowHeavy(PowerMode.MAX, 35, false)); assertFalse(PowerMode.allowHeavy(PowerMode.MAX, 25, false))
    }

    @Test fun processingWindow() {
        assertTrue(PowerMode.inWindow(200, 180, 360)); assertFalse(PowerMode.inWindow(360, 180, 360)); assertFalse(PowerMode.inWindow(100, 180, 360))
        // Через полночь: 23:00–6:00
        assertTrue(PowerMode.inWindow(23 * 60 + 30, 23 * 60, 360)); assertTrue(PowerMode.inWindow(60, 23 * 60, 360)); assertFalse(PowerMode.inWindow(12 * 60, 23 * 60, 360))
        assertEquals(160, PowerMode.minutesLeft(200, 180, 360))
        assertEquals(390, PowerMode.minutesLeft(23 * 60 + 30, 23 * 60, 360))
        assertEquals(0, PowerMode.minutesLeft(12 * 60, 23 * 60, 360))
        assertEquals(1440, PowerMode.minutesLeft(500, 0, 0))   // окно на весь день
        assertEquals(185, PowerMode.parseTime("3:05")); assertEquals(1380, PowerMode.parseTime("23")); assertNull(PowerMode.parseTime("25:00"))
        assertEquals("3:05", PowerMode.hhmm(185))
    }

    @Test fun voice() {
        assertEquals("power_eco", FeatureCommands.parse("экономный режим ассистента"))
        assertEquals("power_eco", FeatureCommands.parse("включи экономный режим помощника"))
        assertEquals("power_max", FeatureCommands.parse("переключись на полный режим ассистента"))
        assertEquals("power_normal", FeatureCommands.parse("обычный режим ассистента"))
        assertEquals("power_status", FeatureCommands.parse("какой режим питания"))
        assertNull(FeatureCommands.parse("включи экономию заряда"))  // это системная экономия, не режим ассистента
    }
}
