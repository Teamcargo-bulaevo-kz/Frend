package com.example.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.80: потоковый ответ, быстрый голос, лимит модели, ответы из памяти. */
class BudgetAndVoiceTest {

    private fun chunk(json: String) = "data: $json"

    @Test
    fun streamCollectsTextAndUsage() {
        val a = StreamAssembler()
        assertEquals("При", a.line(chunk("""{"choices":[{"delta":{"role":"assistant","content":"При"}}]}""")))
        assertEquals("вет!", a.line(chunk("""{"choices":[{"delta":{"content":"вет!"}}]}""")))
        assertNull(a.line(""))
        assertNull(a.line(": keep-alive"))
        assertNull(a.line(chunk("""{"choices":[{"delta":{},"finish_reason":"stop"}],"x_groq":{"usage":{"total_tokens":42}}}""")))
        assertNull(a.line("data: [DONE]"))
        assertTrue(a.done)
        assertEquals("Привет!", a.content.toString())
        assertEquals(42, a.usageTokens)
        assertTrue(a.toolCalls().isEmpty())
    }

    @Test
    fun streamAssemblesToolCallsByIndex() {
        val a = StreamAssembler()
        a.line(chunk("""{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"quick_setting","arguments":""}}]}}]}"""))
        a.line(chunk("""{"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"{\"setting\":"}}]}}]}"""))
        a.line(chunk("""{"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\"wifi\",\"state\":\"on\"}"}}]}}]}"""))
        a.line(chunk("""{"choices":[{"delta":{"tool_calls":[{"index":1,"id":"call_2","function":{"name":"device_info","arguments":"{}"}}]}}]}"""))
        val calls = a.toolCalls()
        assertEquals(2, calls.size)
        assertEquals("call_1", calls[0].first)
        assertEquals("quick_setting", calls[0].second)
        assertEquals("on", org.json.JSONObject(calls[0].third).getString("state"))
        val msg = a.assistantMessage()
        assertEquals("assistant", msg.getString("role"))
        assertTrue(msg.isNull("content"))
        assertEquals(2, msg.getJSONArray("tool_calls").length())
        assertEquals("device_info", msg.getJSONArray("tool_calls").getJSONObject(1).getJSONObject("function").getString("name"))
    }

    @Test
    fun streamReportsError() {
        val a = StreamAssembler()
        a.line(chunk("""{"error":{"message":"rate limit"}}"""))
        assertEquals("rate limit", a.error)
    }

    @Test
    fun earlySpeechGivesFirstSentenceOnce() {
        val e = EarlySpeech()
        assertNull(e.feed("Фотосинтез — это процесс, при котором растения"))
        assertNull(e.feed(" получают энергию от света"))
        val first = e.feed(". Он идёт в листьях.")
        assertEquals("Фотосинтез — это процесс, при котором растения получают энергию от света.", first)
        assertNull(e.feed(" Ещё одна фраза. И ещё."))
    }

    @Test
    fun earlySpeechWaitsOnAbbreviationsAndNumbers() {
        assertEquals(-1, EarlySpeech.sentenceEnd("Возьми молоко, хлеб, яйца и т. "))
        assertEquals(-1, EarlySpeech.sentenceEnd("Температура кипения воды равна 100."))   // после точки ещё ничего: может быть 100.5
        assertEquals(-1, EarlySpeech.sentenceEnd("1. Сначала нагрей сковороду до средней "))
        val s = "Короче. Это уже достаточно длинная первая фраза! Дальше"
        assertEquals(s.indexOf('!'), EarlySpeech.sentenceEnd(s))
    }

    @Test
    fun earlySpeechSkipsVisualsAndCode() {
        val e = EarlySpeech()
        assertNull(e.feed("```chart\n{\"type\":\"bar\"}"))
        assertTrue(e.blocked)
        val t = EarlySpeech()
        assertNull(t.feed("| Город | Население |\n|---|---|\n"))
        assertTrue(t.blocked)
    }

    @Test
    fun remainderContinuesOrRestarts() {
        assertEquals("Он идёт в листьях.", EarlySpeech.remainder("Фотосинтез — процесс получения энергии. Он идёт в листьях.", "Фотосинтез — процесс получения энергии."))
        assertEquals("", EarlySpeech.remainder("Готово, включил.", "Готово,  включил."))
        assertNull(EarlySpeech.remainder("Совсем другой ответ.", "Сейчас включу Wi-Fi."))
        assertNull(EarlySpeech.remainder("Что угодно", ""))
    }

    @Test
    fun durationsParse() {
        assertEquals(179_560L, ModelBudget.parseDuration("2m59.56s"))
        assertEquals(7_660L, ModelBudget.parseDuration("7.66s"))
        assertEquals(120L, ModelBudget.parseDuration("120ms"))
        assertEquals(3_720_000L, ModelBudget.parseDuration("1h2m"))
        assertEquals(30_000L, ModelBudget.parseDuration("30"))
        assertNull(ModelBudget.parseDuration(""))
        assertNull(ModelBudget.parseDuration("скоро"))
    }

    @Test
    fun headersAndLevels() {
        val now = 1_000_000_000L
        val h = mapOf(
            "X-RateLimit-Limit-Requests" to "1000", "x-ratelimit-remaining-requests" to "50",
            "x-ratelimit-reset-requests" to "2h", "x-ratelimit-remaining-tokens" to "5000", "content-type" to "application/json"
        )
        val l = ModelBudget.fromHeaders(h, now)!!
        assertEquals(1000L, l.limReq); assertEquals(50L, l.remReq); assertEquals(5000L, l.remTok)
        assertEquals(now + 7_200_000L, l.resetReqAt)
        assertNull(ModelBudget.fromHeaders(mapOf("content-type" to "x"), now))

        var s = ModelBudget.update(ModelBudget.State(), l, 300L, 200, null, now, day = 1)
        assertEquals(ModelBudget.LOW, ModelBudget.level(s, now))          // 50 из 1000 — меньше 10%
        assertEquals(1, s.day.requests); assertEquals(300L, s.day.tokens)
        assertTrue(ModelBudget.describe(s, now).contains("осталось 50 из 1000"))
        assertEquals("50/1000", ModelBudget.short(s, now))

        // Отказ с долгим ожиданием: блок до восстановления
        s = ModelBudget.update(s, null, null, 429, 30 * 60_000L, now, day = 1)
        assertEquals(ModelBudget.OUT, ModelBudget.level(s, now))
        assertEquals(1, s.day.limited)
        assertTrue(ModelBudget.describe(s, now).startsWith("Лимит модели закончился"))
        assertTrue(ModelBudget.short(s, now).startsWith("⛔ 30 мин"))
        // Короткий отказ «в минуту» не блокирует
        val short = ModelBudget.update(ModelBudget.State(), null, null, 429, 8_000L, now, day = 1)
        assertFalse(ModelBudget.level(short, now) == ModelBudget.OUT)
        // Удачный ответ снимает блок; новый день обнуляет счётчик
        val ok = ModelBudget.update(s, ModelBudget.Limits(remReq = 900, limReq = 1000, at = now), null, 200, null, now + 1000, day = 2)
        assertEquals(ModelBudget.OK, ModelBudget.level(ok, now + 1000))
        assertEquals(1, ok.day.requests)
        // Сохранение и чтение
        assertEquals(ok, ModelBudget.fromJson(ModelBudget.toJson(ok)))
        assertEquals(ModelBudget.UNKNOWN, ModelBudget.level(ModelBudget.State(), now))
    }

    @Test
    fun cacheOnlyStableQuestions() {
        listOf("что такое фотосинтез", "Как варить гречку?", "кто написал войну и мир", "почему небо голубое", "сколько планет в солнечной системе")
            .forEach { assertTrue(it, AnswerCache.cacheable(it)) }
        listOf("какая погода сегодня", "что у меня завтра", "как дела", "что это", "почему он так сделал", "сколько сейчас времени",
            "какой курс доллара", "включи вайфай пожалуйста", "расскажи подробнее", "что нового в мире", "как мне доехать до работы",
            "что на экране телефона", "привет как ты")
            .forEach { assertFalse(it, AnswerCache.cacheable(it)) }
    }

    @Test
    fun cacheStoresAndExpires() {
        val now = 10_000_000_000L
        val k = AnswerCache.key("Что такое фотосинтез?")
        assertEquals("что такое фотосинтез", k)
        var list = AnswerCache.put(emptyList(), k, "Процесс получения энергии растениями из света.", now)
        assertNotNull(AnswerCache.lookup(list, k, now + 1000))
        assertNull(AnswerCache.lookup(list, k, now + AnswerCache.TTL_MS + 1))
        list = AnswerCache.put(list, k, "Новый ответ про фотосинтез и хлорофилл.", now + 5)
        assertEquals(1, list.size)
        assertEquals(1, AnswerCache.hit(list, k).first().hits)
        val many = (1..250).fold(emptyList<AnswerCache.Entry>()) { acc, i -> AnswerCache.put(acc, "вопрос номер $i про что-то", "ответ $i достаточно длинный", now + i) }
        assertEquals(AnswerCache.MAX, many.size)
        assertEquals("вопрос номер 250 про что-то", many.last().key)
        assertEquals(list, AnswerCache.parse(AnswerCache.toJson(list)))
        assertFalse(AnswerCache.answerOk("Ошибка: нет связи"))
        assertFalse(AnswerCache.answerOk("Коротко"))
        assertTrue(AnswerCache.answerOk("Фотосинтез — процесс, при котором растения получают энергию."))
        assertEquals("3 ч назад", AnswerCache.ago(now, now + 3 * 3_600_000L))
    }

    @Test
    fun cacheChipAsksAgain() {
        val chips = AnswerMeta.chips("что такое фотосинтез", "cache", emptyList(), "Процесс получения энергии растениями.", false)
        assertEquals("🔄 Свежий ответ", chips.first().first)
        assertEquals(AnswerCache.FRESH_PREFIX + "что такое фотосинтез", chips.first().second)
        assertEquals("из памяти", AnswerMeta.routeLabel("cache"))
    }
}
