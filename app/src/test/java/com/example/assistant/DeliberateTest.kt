package com.example.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.81: обдумывание важных задач и темы. */
class DeliberateTest {

    @Test
    fun simpleCommandsAreNotDeliberated() {
        for (t in listOf("включи музыку", "выключи вайфай", "поставь будильник на 7", "включи вайфай и блютуз", "открой ютуб и включи музыку",
                "какая погода завтра", "позвони маме", "через 5 минут напиши Максиму привет", "напомни завтра в 9 позвонить в банк",
                "что такое план барбаросса", "как составить список дел?", "включи вайфай, открой ютуб и поставь будильник на 7",
                "составь список покупок без плана просто сделай",
                // вопрос, зависимые шаги, свои функции — прежним путём
                "подумай, почему небо синее", "подумай ещё раз", "найди номер склада в Караганде и напиши его Асель в ватсап, пожалуйста, побыстрее",
                "сделай план комнаты на доске", "составь список файлов в загрузках", "создай сценарий доброе утро",
                // короткое и секретное — обычная заметка
                "запомни что я люблю чай", "запомни это место как дом", "запомни пароль от вайфая: qwerty, логин admin, роутер на кухне",
                "запомни факт: код домофона 1234",
                // учёба и сценарии — свои команды
                "запомни: когда я говорю я дома, включи вайфай, блютуз и музыку", "запомни сценарий утро: открой почту, погоду и новости",
                "подумай над опытом", "поспи и подумай"))
            assertNull(t, Deliberate.reason(t))
    }

    @Test
    fun importantTasksAreDeliberated() {
        assertEquals(Deliberate.STRUCTURE, Deliberate.reason("составь список дел по работе на неделю"))
        assertEquals(Deliberate.STRUCTURE, Deliberate.reason("Сделай мне план переезда"))
        assertEquals(Deliberate.STRUCTURE, Deliberate.reason("подготовь чек-лист для поездки в Алматы"))
        assertEquals(Deliberate.STRUCTURE, Deliberate.reason("распиши расписание тренировок"))
        assertEquals(Deliberate.STRUCTURE, Deliberate.reason("структурируй мои задачи по складу"))
        assertEquals(Deliberate.EXPLICIT, Deliberate.reason("подумай, как лучше организовать приёмку на складе"))
        assertEquals(Deliberate.EXPLICIT, Deliberate.reason("спланируй мой день завтра"))
        assertEquals(Deliberate.EXPLICIT, Deliberate.reason("помоги спланировать день рождения сына"))
        assertEquals(Deliberate.MULTI, Deliberate.reason("напомни завтра в 9 позвонить поставщику, напиши Максиму что отчёт будет вечером и запиши что нужно заказать коробки"))
        assertEquals(Deliberate.REMEMBER, Deliberate.reason("Запомни список продуктов: молоко, хлеб, яйца"))
        assertEquals(Deliberate.REMEMBER, Deliberate.reason("запомни список продуктов молоко хлеб яйца сыр"))
        assertEquals(Deliberate.REMEMBER, Deliberate.reason("запомни, купить молоко, батон и сыр"))
        assertTrue(Deliberate.startsWithTime("в 9 утра составь план дня"))
        assertFalse(Deliberate.startsWithTime("составь план на завтра: в 9 встреча"))
    }

    @Test
    fun riskyActionsNeedYes() {
        assertTrue(Deliberate.risky("напиши Максиму, что отчёт готов"))
        assertTrue(Deliberate.risky("Позвони поставщику"))
        assertTrue(Deliberate.risky("переведи 5000 маме"))
        assertTrue(Deliberate.risky("закажи такси"))
        assertFalse(Deliberate.risky("напомни завтра в 9:00 позвонить поставщику"))
        assertFalse(Deliberate.risky("в 18:00 включи режим не беспокоить"))
        assertFalse(Deliberate.risky("переведи на английский привет"))
        assertFalse(Deliberate.risky("поставь будильник на 7:00"))
    }

    @Test
    fun approvalIsNarrow() {
        assertTrue(Deliberate.auto("напомни завтра в 9:00 позвонить поставщику"))
        assertFalse(Deliberate.auto("напиши Максиму привет"))
        assertFalse(Deliberate.auto("отмени все напоминания"))
        assertFalse(Deliberate.auto("сделай что-нибудь странное"))
        assertTrue(Deliberate.approves("напиши Максиму привет", "message_contact"))
        assertFalse(Deliberate.approves("напиши Максиму привет", "call_contact"))
        assertFalse(Deliberate.approves("напиши Максиму привет", "delete_note"))
    }

    @Test
    fun rememberLosesNothing() {
        val p = Deliberate.Plan("Покупки", "Продукты", "", listOf(Deliberate.Section("Молочное", listOf("Молоко 2 литра", "Сыр"))), emptyList(), emptyList())
        val k = Deliberate.keepAll(p, "список продуктов: молока 2 литра, сыра, гречку, яйца 10 штук")
        assertEquals(listOf("Гречку", "Яйца 10 штук"), k.sections.last().items)
        assertEquals("Ещё", k.sections.last().title)
        assertEquals(p, Deliberate.keepAll(p, "молоко 2 литра, сыр"))
        // количество изменилось — это потеря
        assertEquals(listOf("Молоко 3 литра"), Deliberate.keepAll(p, "молоко 3 литра, сыр").sections.last().items)
        val off = Deliberate.offline("запомни список продуктов: молоко, хлеб и сыр")
        assertEquals(listOf("Молоко", "Хлеб", "Сыр"), off.sections.single().items)
    }

    @Test
    fun answersByTopicInPlainWords() {
        val buy = topic("Покупки", "Молочное" to listOf("Молоко", "Сыр"), "Овощи" to listOf("Морковь", "Лук"))
        val work = topic("Работа", "Склад" to listOf("Инвентаризация"))
        val list = listOf(work, buy)
        assertEquals("Покупки", Topics.forQuestion(list, "что мне купить?")?.name)
        assertEquals("Покупки", Topics.forQuestion(list, "какие продукты в списке")?.name)
        assertEquals("Покупки", Topics.forQuestion(list, "а морковь я записал?")?.name)
        assertEquals("Работа", Topics.forQuestion(list, "что мне надо сделать по работе")?.name)
        for (q in listOf("вайфай работает?", "какая погода", "сколько осталось заряда", "что играет", "запомни список")) assertNull(q, Topics.forQuestion(list, q))
        assertEquals("В теме «Покупки» 4 пункта. Молочное: Молоко, Сыр. Овощи: Морковь, Лук.", Topics.answer(buy, "что мне купить?"))
        val part = Topics.mark(buy, "лук", true, 2).first
        assertEquals("В теме «Покупки» осталось 1. Овощи: Морковь.", Topics.answer(part, "какие овощи купить?"))
        // тема названа моделью иначе
        assertEquals("Продукты", Topics.forQuestion(listOf(topic("Продукты", "Хлеб" to listOf("Батон"))), "что купить?")?.name)
        assertEquals("Покупки", Topics.findOrRelated(list, "списке продуктов")?.name)
    }

    @Test
    fun repeatedItemsAndQuantities() {
        val t = Topics.mark(topic("Покупки", "Молочное" to listOf("Молоко 1 л", "Сыр")), "сыр", true, 2).first
        val (m, added) = Topics.merge(t, listOf(Deliberate.Section("Молочное", listOf("Молоко 2 л", "Сыр"))), null, 3, reopen = true)
        assertEquals(2, added)
        assertEquals(listOf("Молоко 1 л", "Сыр", "Молоко 2 л"), m.sections[0].items.map { it.text })
        assertFalse(m.sections[0].items[1].done)
        assertTrue(Topics.merge(t, listOf(Deliberate.Section("Молочное", listOf("Сыр"))), null, 3).first.sections[0].items[1].done)
    }

    @Test
    fun renderIsHonest() {
        val p = Deliberate.Plan("Покупки", "Продукты", "", listOf(Deliberate.Section("Список", listOf("Хлеб"))), emptyList(), emptyList())
        assertTrue(Deliberate.render(p, 1, true, emptyList(), emptyList(), remember = true).startsWith("Запомнил и разложил. Новая тема «Покупки»: 1 пункт, сохранил."))
        val bad = Deliberate.render(p, 0, true, listOf("a" to "Не получилось"), emptyList(), remember = true, saved = false, failed = 1)
        assertTrue(bad, "сохранить не получилось" in bad && "сохранил." !in bad && "Не получилось: 1." in bad && "Выполнил" !in bad)
    }

    @Test
    fun parseModelPlan() {
        val answer = """Вот план:
            ```json
            {"topic":"работа","title":"Дела на неделю","understood":"Нужен список дел по складу на неделю",
             "sections":[{"title":"Склад","items":["1. Провести инвентаризацию","- Заказать коробки","Заказать коробки",""]},
                         {"title":"Клиенты","items":["Позвонить ТОО «Альфа»"]},{"title":"Пусто","items":[]}],
             "actions":["напомни в понедельник в 9:00 начать инвентаризацию"],"notes":["Не знаю точные даты поставок"]}
            ```"""
        val p = Deliberate.parse(answer, "составь список дел по работе")
        assertNotNull(p); p!!
        assertEquals("Работа", p.topic)
        assertEquals(2, p.sections.size)
        assertEquals(listOf("Провести инвентаризацию", "Заказать коробки"), p.sections[0].items)
        assertEquals(3, p.itemCount)
        assertEquals(1, p.actions.size)
        assertEquals(1, p.notes.size)
        assertNull(Deliberate.parse("не знаю", "x"))
        assertNull(Deliberate.parse("{\"topic\":\"x\",\"sections\":[]}", "x"))
        // без названия темы — угадывается по просьбе
        assertEquals("Покупки", Deliberate.parse("{\"sections\":[{\"title\":\"Еда\",\"items\":[\"хлеб\"]}]}", "составь список покупок")!!.topic)
    }

    @Test
    fun offlinePlanFromWords() {
        val p = Deliberate.offline("Пятница, составь список покупок: молоко, хлеб, яйца и сыр")
        assertTrue(p.offline)
        assertEquals("Покупки", p.topic)
        assertEquals(listOf("Молоко", "Хлеб", "Яйца", "Сыр"), p.sections.single().items)
        val w = Deliberate.offline("подумай над делами по складу, напомни завтра в 9 позвонить поставщику")
        assertEquals("Работа", w.topic)
        assertEquals(listOf("напомни завтра в 9 позвонить поставщику"), w.actions)
        assertEquals("Разное", Deliberate.guessTopic("спланируй что-нибудь"))
        assertEquals("Поездка", Deliberate.guessTopic("подготовь список вещей в отпуск"))
    }

    @Test
    fun renderStartsWithSpokenSummary() {
        val p = Deliberate.Plan("Работа", "Дела на неделю", "Нужен список дел", listOf(Deliberate.Section("Склад", listOf("Инвентаризация", "Коробки")),
            Deliberate.Section("Клиенты", listOf("Позвонить"))), listOf("напомни в 9 начать", "напиши Максиму привет"), listOf("Даты не знаю"))
        val t = Deliberate.render(p, 3, true, listOf("напомни в 9 начать" to "Напоминание поставлено на 9:00"), listOf("напиши Максиму привет"))
        assertTrue(t, t.startsWith("Обдумал. Новая тема «Работа»: 3 пункта в 2 разделах, сохранил. Выполнил 1 действие. Ещё 1 действие — после твоего «да»."))
        assertTrue(t, "```visual" in t && "\"tree\"" in t)
        assertTrue(t, "Скажи «да» или «нет»" in t)
        val chips = AnswerMeta.chips("составь список", "plan", emptyList(), t, false)
        assertEquals("да", chips[0].second)
        assertTrue(chips.any { it.second == AnswerMeta.TOPIC_PREFIX + "Работа" })
        val again = Deliberate.render(p, 1, false, emptyList(), emptyList())
        assertTrue(again, again.startsWith("Обдумал. Тема «Работа»: 3 пункта в 2 разделах, новых 1, сохранил."))
    }

    // ---------------------------------------------------------------- темы

    private fun topic(name: String, vararg sections: Pair<String, List<String>>) =
        Topics.Topic(name.lowercase(), name, sections.map { (t, items) -> Topics.Section(t, items.map { Topics.Item(it) }) }, 1, 1)

    @Test
    fun mergeAddsWithoutDuplicatesOrDeleting() {
        val work = topic("Работа", "Склад" to listOf("Провести инвентаризацию", "Заказать коробки"))
        val (t, added) = Topics.merge(work, listOf(
            Deliberate.Section("склад", listOf("заказать коробки", "Починить погрузчик")),
            Deliberate.Section("Клиенты", listOf("Позвонить в «Альфу»", "Провести инвентаризацию"))
        ), "составь список дел", 5)
        assertEquals(2, added)
        assertEquals(listOf("Провести инвентаризацию", "Заказать коробки", "Починить погрузчик"), t.sections[0].items.map { it.text })
        assertEquals(listOf("Позвонить в «Альфу»"), t.sections[1].items.map { it.text })
        assertEquals(listOf("составь список дел"), t.requests)
        assertEquals(5, t.updated)
        // отметки не сбрасываются
        val marked = Topics.mark(t, "инвентаризацию", true, 6).first
        val (again, n) = Topics.merge(marked, listOf(Deliberate.Section("Склад", listOf("Провести инвентаризацию"))), null, 7)
        assertEquals(0, n)
        assertTrue(again.sections[0].items[0].done)
    }

    @Test
    fun findTopicsByCases() {
        val list = listOf(topic("Работа"), topic("Поездка в Алматы"), topic("Дом"))
        assertEquals("Работа", Topics.find(list, "по работе")?.name)
        assertEquals("Работа", Topics.find(list, "работу")?.name)
        assertEquals("Дом", Topics.find(list, "теме дом")?.name)
        assertNull(Topics.find(list, "календаре"))
        val (t, item) = Topics.splitAdd(list, "работу позвонить в банк")!!
        assertEquals("Работа", t.name); assertEquals("позвонить в банк", item)
        assertNull(Topics.splitAdd(list, "плейлист эту песню"))
        assertEquals("Работа", Topics.related(list, "составь список дел по складу")?.name)
        assertEquals("Поездка в Алматы", Topics.related(list, "дополни поездку в алматы")?.name)
    }

    @Test
    fun topicCommands() {
        assertEquals(Topics.Cmd.List, Topics.parse("мои темы"))
        assertEquals(Topics.Cmd.List, Topics.parse("покажи мои списки"))
        assertEquals(Topics.Cmd.Show("работе"), Topics.parse("что у меня по работе"))
        assertEquals(Topics.Cmd.Show("работа"), Topics.parse("покажи список работа"))
        assertEquals(Topics.Cmd.Add("работу позвонить в банк"), Topics.parse("добавь в работу позвонить в банк"))
        assertEquals(Topics.Cmd.AddTo("хлеб", "покупки"), Topics.parse("добавь хлеб в список покупки"))
        assertEquals(Topics.Cmd.Done("позвонить в банк", "работе"), Topics.parse("отметь позвонить в банк в работе"))
        assertEquals(Topics.Cmd.Remove("работа"), Topics.parse("удали тему работа"))
        assertNull(Topics.parse("включи музыку"))
        assertNull(Topics.parse("составь список дел по работе"))
    }

    @Test
    fun itemsAndStorage() {
        val t = topic("Покупки", "Список" to listOf("Молоко"))
        val (t2, ok) = Topics.addItem(t, "хлеб", 2)
        assertTrue(ok)
        assertEquals(listOf("Молоко", "Хлеб"), t2.sections[0].items.map { it.text })
        assertFalse(Topics.addItem(t2, "молоко", 3).second)
        val (t3, hit) = Topics.mark(t2, "хлеб", true, 4)
        assertEquals("Хлеб", hit?.text)
        assertEquals(1, t3.doneCount)
        assertNull(Topics.mark(t3, "колбаса", true, 5).second)
        val back = Topics.parseAll(Topics.toJson(listOf(t3)))
        assertEquals(listOf(t3), back)
        val removed = Topics.removeItem(t3, 0, 0, 6)
        assertEquals(listOf("Хлеб"), removed.sections[0].items.map { it.text })
        assertTrue(Topics.removeItem(Topics.removeItem(t3, 0, 0, 6), 0, 0, 7).sections.isEmpty())
        assertTrue(Topics.outline(t3).contains("[сделано] Хлеб"))
        assertTrue(Topics.shareText(t3).contains("☑ Хлеб"))
        assertTrue(Topics.show(t3).startsWith("В теме «Покупки» осталось 1. Молоко."))
    }
}
