package com.example.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.69: понятные ошибки телефона и история камеры. */
class AuditTest {

    @Test fun localErrors() {
        assertEquals("Не получилось сохранить: в памяти телефона не хватает места. Освободи немного и повтори.",
            FriendlyError.local(java.io.IOException("write failed: ENOSPC (No space left on device)"), "сохранить"))
        assertTrue(FriendlyError.local(SecurityException("Permission Denial")).startsWith("Не получилось: нет разрешения"))
        assertTrue(FriendlyError.local(java.io.FileNotFoundException("/x: open failed: ENOENT"), "открыть").contains("файл не найден"))
        assertEquals("Не получилось открыть (странное)", FriendlyError.local(IllegalStateException("странное"), "открыть"))
        assertEquals("Не получилось: неизвестная ошибка.", FriendlyError.local(RuntimeException()))
    }

    @Test fun cameraLog() {
        var json: String? = null
        assertTrue(CameraLog.parse(json).isEmpty())
        for (i in 1..45) json = CameraLog.add(json, CameraLog.Entry(i.toLong(), "Что это?", "ответ $i"))
        val list = CameraLog.parse(json)
        assertEquals(CameraLog.MAX, list.size)
        assertEquals(45L, list.first().at)          // новые сверху
        json = CameraLog.remove(json, 45L)
        assertEquals(44L, CameraLog.parse(json).first().at)
        assertTrue(CameraLog.parse("не json").isEmpty())
        // Пустые ответы не храним
        assertTrue(CameraLog.parse(CameraLog.add(null, CameraLog.Entry(1, "q", ""))).isEmpty())
    }
}
