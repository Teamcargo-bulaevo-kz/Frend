package com.example.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Каталог доступов: понятные подписи, ничего не потеряно между каталогом, проверкой и меню. */
class AccessTest {

    private fun src(name: String): String {
        val rel = "src/main/java/com/example/assistant/$name"
        return listOf(File(rel), File("app/$rel")).first { it.exists() }.readText()
    }

    @Test fun catalog() {
        val ids = Access.items.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        Access.items.forEach { a ->
            assertTrue(a.id, a.title.isNotBlank() && a.why.endsWith(".") && a.features.isNotEmpty())
        }
        assertTrue(Access.items.count { it.main } in 4..9)
        assertTrue(Access.free.isNotEmpty())
    }

    @Test fun everyAccessIsCheckedAndHubNeedsExist() {
        val check = src("AccessCheck.kt")
        Access.items.forEach { assertTrue("AccessCheck не знает «${it.id}»", check.contains("\"${it.id}\"")) }
        val hub = src("HubActivity.kt")
        val needs = Regex("needs = \"([a-z_]+)\"").findAll(hub).map { it.groupValues[1] }.toList()
        assertTrue(needs.size >= 8)
        needs.forEach { assertTrue("в меню неизвестный доступ «$it»", Access.byId(it) != null) }
    }

    @Test fun summaryAndOrder() {
        val all = Access.items.map { it.id }.toSet()
        assertTrue(Access.summary(all).endsWith("Всё готово."))
        val mainOnly = Access.items.filter { it.main }.map { it.id }.toSet()
        assertTrue(Access.summary(mainOnly).contains("Основное работает"))
        assertTrue(Access.summary(emptySet()).contains("не хватает: ${Access.items.count { it.main }}"))
        val (missing, have) = Access.split(setOf("camera"))
        assertEquals(listOf("camera"), have.map { it.id })
        assertTrue(missing.first().main && !missing.last().main)
        assertEquals("Нужен доступ «Камера»: смотреть через камеру.", Access.need("camera"))
    }

    @Test fun buttonUnderPermissionErrors() {
        assertEquals("contacts", Access.idForMessage("Нужен доступ к контактам. Открой приложение и разреши его"))
        assertEquals("accessibility", Access.idForMessage("Нужна служба специальных возможностей «Assistant»"))
        assertEquals("files", Access.idForMessage("Нет доступа ко всем файлам, поэтому некуда сохранить."))
        assertEquals("notif_read", Access.idForMessage("Чтобы отвечать на сообщения, нужен доступ к уведомлениям: открыл настройки."))
        assertEquals("media", Access.idForMessage("Не вижу музыку на телефоне. Разреши доступ к аудио."))
        // Обычные ответы кнопку не получают
        assertEquals(null, Access.idForMessage("Включил микрофон в приложении записи"))
        assertEquals(null, Access.idForMessage("Позвонил маме"))
        val chips = AnswerMeta.chips("позвони маме", "rules", emptyList(), "Нужен доступ к контактам. Разреши его", true)
        assertEquals("🔐 Выдать «Контакты»" to "access:contacts", chips.first())
    }
}
