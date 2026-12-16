package com.example.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.72: «ё», ударения, сокращения и паузы для голоса. */
class ProsodyTest {
    private val a = "́"

    @Test fun yo() {
        assertEquals("Ещё немного, её нет дома.", Prosody.yo("Еще немного, ее нет дома."))
        assertEquals("Всё готово! Это всё?", Prosody.yo("Все готово! Это все?"))
        assertEquals("Все люди пришли.", Prosody.yo("Все люди пришли."))          // множественное не трогаем
        assertEquals("всё равно", Prosody.yo("все равно"))
        assertEquals("Всем привет", Prosody.yo("Всем привет"))
        assertEquals("Пётр нашёл зелёный самолёт", Prosody.yo("Петр нашел зеленый самолет"))
        assertEquals("ЕЩЁ", Prosody.yo("ЕЩЕ"))
        assertEquals("звезда", Prosody.yo("звезда"))
        assertEquals("у жены", Prosody.yo("у жены"))                     // неоднозначное не трогаем
    }

    @Test fun stress() {
        assertEquals("Мама звони${a}т", Prosody.stress("Мама звонит"))
        assertEquals("Включи${a}шь музыку?", Prosody.stress("Включишь музыку?"))
        assertEquals("звонок", Prosody.stress("звонок").replace(a, ""))
        assertEquals("красный", Prosody.stress("красный"))
    }

    @Test fun tidy() {
        assertEquals("Стоит 1500 рублей, то есть недорого.", Prosody.tidy("Стоит 1500 руб., т. е. недорого."))
        assertEquals("Ветер 5 метров в секунду, жара 30 градусов.", Prosody.tidy("Ветер 5 м/с, жара 30 °C."))
        assertEquals("Вес 1,5 кг", Prosody.tidy("Вес 1.5 кг"))
        assertEquals("Завтра, если не будет дождя, гуляем.", Prosody.tidy("Завтра (если не будет дождя) гуляем."))
        assertEquals("Да, это так", Prosody.tidy("Да — это так"))
        assertEquals("да или нет", Prosody.tidy("да/нет"))
        assertEquals("Это 3 миллионов", Prosody.tidy("Это 3 млн"))
    }

    @Test fun prepare() {
        val p = Prosody.prepare("Все готово: еще звонит мама (на WhatsApp).")
        assertTrue(p, p.startsWith("Всё готово: ещё звони${a}т мама, на WhatsApp"))
        assertEquals("Ещё звонит", Prosody.prepare("Еще звонит", stressMarks = false))
    }
}
