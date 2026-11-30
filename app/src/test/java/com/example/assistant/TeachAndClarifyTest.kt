package com.example.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class TeachAndClarifyTest {

    @Test fun teachesByWords() {
        val (name, steps) = AgentScript.teach("Научись проверять почту: открой хром, открой сайт mail.ru, нажми «Войти», введи Test@Mail.ru, нажми ввод, подожди 3 секунды, листай ленту 5 раз, прочитай, сделай что-нибудь хитрое")!!
        assertEquals("проверять почту", name)
        assertEquals(listOf("open_app", "open_url", "tap", "type", "enter", "wait", "repeat", "read", "task"), steps.map { it.action })
        assertEquals("хром", steps[0].text); assertEquals("mail.ru", steps[1].text); assertEquals("Войти", steps[2].text)
        assertEquals("Test@Mail.ru", steps[3].text) // вводимый текст — как сказан
        assertEquals(3.0, steps[5].sec, 0.0); assertEquals(5, steps[6].times)
        assertEquals("сделай что-нибудь хитрое", steps[8].text)
        // «когда я говорю …» — это другая связка команд, не сценарий
        assertNull(AgentScript.teach("научись когда я говорю спать: выключи свет"))
        assertNull(AgentScript.teach("научись играть в шахматы"))
        val (_, s2) = AgentScript.teach("запомни сценарий утро: открой ютуб и нажми поиск, потом введи новости")!!
        assertEquals(listOf("open_app", "tap", "type"), s2.map { it.action })
        assertEquals("open_url", AgentScript.stepFromWords("открой ya.ru")!!.action)
        assertEquals("back", AgentScript.stepFromWords("вернись назад")!!.action)
        assertEquals("up", AgentScript.stepFromWords("пролистай вверх")!!.dir)
    }

    @Test fun triggersWithPlaces() {
        assertEquals(emptyMap<String, String>(), AgentScript.matchTrigger("листай ленту", "Листай ленту!"))
        assertEquals(mapOf("x" to "смешные котики"), AgentScript.matchTrigger("найди в ютубе {x}", "найди в ютубе смешные котики"))
        assertNull(AgentScript.matchTrigger("найди в ютубе {x}", "найди в гугле котиков"))
        val filled = AgentScript.fill(listOf(AgentScript.Step("open_url", text = "https://www.youtube.com/results?search_query={x}"),
            AgentScript.Step("type", text = "{x}"), AgentScript.Step("repeat", times = 25, steps = listOf(AgentScript.Step("swipe", dir = "up")))),
            mapOf("x" to "смешные котики", "n" to "десять"))
        assertTrue(filled[0].text.endsWith("search_query=" + java.net.URLEncoder.encode("смешные котики", "UTF-8")))
        assertEquals("смешные котики", filled[1].text)
        assertEquals(10, filled[2].times)
    }

    @Test fun builtInScenariosAreValid() {
        val arr = org.json.JSONArray(File("src/main/assets/brain/scenarios.json").readText())
        assertTrue(arr.length() >= 5)
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val steps = AgentScript.parseSteps(o.getJSONArray("steps"), 0)
            assertEquals(o.getString("name"), o.getJSONArray("steps").length(), steps.size)
            assertTrue(o.getJSONArray("triggers").length() > 0)
        }
    }

    @Test fun recordsDemonstration() {
        val d = DemoRecorder()
        var t = 1000L
        fun ev(k: DemoRecorder.Kind, pkg: String, label: String = "", id: String = "", app: String = "", pw: Boolean = false, dy: Int = 0) {
            d.add(DemoRecorder.Event(k, pkg, label, id, app, pw, dy, t)); t += 800
        }
        ev(DemoRecorder.Kind.WINDOW, "com.miui.home")
        ev(DemoRecorder.Kind.CLICK, "com.miui.home", "Chrome")          // нажатие на значок — не шаг
        ev(DemoRecorder.Kind.WINDOW, "com.android.chrome", app = "Chrome") // запуск — шаг open_app
        ev(DemoRecorder.Kind.CLICK, "com.android.chrome", "Поиск или URL", "com.android.chrome:id/search_box_text")
        ev(DemoRecorder.Kind.TEXT, "com.android.chrome", "y", "com.android.chrome:id/url_bar")
        ev(DemoRecorder.Kind.TEXT, "com.android.chrome", "ya.ru", "com.android.chrome:id/url_bar")
        t += 4000                                                       // страница грузилась
        ev(DemoRecorder.Kind.CLICK, "com.android.chrome", "Войти")
        ev(DemoRecorder.Kind.TEXT, "com.android.chrome", "секрет", "id/password", pw = true) // пароль не пишем
        ev(DemoRecorder.Kind.SCROLL, "com.android.chrome", dy = 300)
        ev(DemoRecorder.Kind.SCROLL, "com.android.chrome", dy = 300)  // слишком часто — пропуск
        ev(DemoRecorder.Kind.CLICK, "com.google.android.inputmethod.latin", "Ввод") // клавиатура — пропуск
        val steps = d.finish()
        assertEquals(listOf("open_app", "tap", "open_url", "wait", "tap", "scroll"), steps.map { it.action })
        assertEquals("Chrome", steps[0].text); assertEquals("ya.ru", steps[2].text); assertEquals("Войти", steps[4].text)
        assertTrue(steps.none { it.text.contains("секрет") })
        assertEquals("Chrome", d.firstApp)
    }

    @Test fun clarifyLevels() {
        assertTrue(PromptStore.clarifyNote("often").contains("УТОЧНЯЙ"))
        assertTrue(PromptStore.clarifyNote("never").contains("НЕ ПЕРЕСПРАШИВАЙ"))
        assertTrue(PromptStore.guessThreshold("often", 58) < PromptStore.guessThreshold("normal", 58))
        assertTrue(PromptStore.guessThreshold("never", 58) > 1.0)
        assertEquals("clarify_often", FeatureCommands.parse("Уточняй чаще"))
        assertEquals("clarify_never", FeatureCommands.parse("не переспрашивай"))
    }

    @Test fun featurePhrasesArePretrained() {
        val features = IntentModel.parseTsv(File("src/main/assets/brain/features.tsv").readText())
        val intents = IntentModel.parseTsv(File("src/main/assets/brain/intents.tsv").readText())
        val massive = IntentModel.parseTsv(File("src/main/assets/brain/massive_ru.tsv").readText())
        val canon = features.map { it.first }.distinct()
        assertTrue(canon.all { FeatureCommands.parse(it) != null })
        assertEquals(FeatureCommands.canonicals, canon.toSet())
        val model = IntentModel(intents + massive + features)
        val wrong = features.filter { (c, t) -> t != c && model.predict(t)?.canonical != c }
        assertTrue("ошибок ${wrong.size}: ${wrong.take(12)}", wrong.size.toDouble() / features.size < 0.2)
        // старые команды не перебиты новыми
        val oldWrong = intents.filter { (c, t) -> t != c && model.predict(t)?.canonical != c }
        assertTrue("старые: ${oldWrong.size}", oldWrong.size.toDouble() / intents.size < 0.13)
        assertEquals("включи управление экраном", model.predict("управляй телефоном сам")?.canonical)
        assertNotNull(model.predict("смотри как я делаю"))
    }
}
