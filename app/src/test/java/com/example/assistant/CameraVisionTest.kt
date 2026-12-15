package com.example.assistant

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Умная камера: подписи по-русски, что озвучивать, рамки на экране. */
class CameraVisionTest {

    @Test fun russianLabels() {
        assertEquals("кружка", VisionLabels.ru("Mug"))
        assertEquals("вещь для дома", VisionLabels.ru("Home good"))
        assertEquals("Spatula", VisionLabels.ru("Spatula"))   // неизвестное — как есть
        assertTrue(VisionLabels.hint(listOf("кружка", "стол")).contains("кружка, стол"))
        assertEquals("", VisionLabels.hint(emptyList()))
    }

    @Test fun narrationOnlyNewAndConfident() {
        val now = 100_000L
        val labels = listOf("Cup" to 0.9f, "Table" to 0.8f, "Hand" to 0.5f)
        assertEquals(listOf("чашка", "стол"), VisionLabels.toAnnounce(labels, emptyMap(), now))
        assertEquals(listOf("стол"), VisionLabels.toAnnounce(labels, mapOf("чашка" to now - 5_000), now))
        assertEquals(listOf("чашка", "стол"), VisionLabels.toAnnounce(labels, mapOf("чашка" to now - 40_000), now))
    }

    @Test fun boxMapping() {
        // Кадр 480x640 на экран 1080x1920: масштаб 3 по ширине (1440x1920 — нет; 2.25 и 3 → берём 3), по центру
        val r = VisionLabels.mapBox(0f, 0f, 480f, 640f, 480, 640, 1080, 1920, false)
        assertArrayEquals(floatArrayOf(-180f, 0f, 1260f, 1920f), r, 0.01f)
        val b = VisionLabels.mapBox(100f, 100f, 200f, 200f, 480, 640, 1080, 1920, false)
        assertArrayEquals(floatArrayOf(120f, 300f, 420f, 600f), b, 0.01f)
        // Фронтальная камера — зеркально
        val m = VisionLabels.mapBox(100f, 100f, 200f, 200f, 480, 640, 1080, 1920, true)
        assertArrayEquals(floatArrayOf(660f, 300f, 960f, 600f), m, 0.01f)
    }

    @Test fun voice() {
        assertEquals("camera_live", FeatureCommands.parse("включи умную камеру"))
        assertEquals("camera_describe", FeatureCommands.parse("что ты видишь через камеру"))
        assertEquals("camera_read", FeatureCommands.parse("прочитай через камеру"))
    }
}
