package com.example.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import kotlin.math.abs

/** 1.59: самообучение на опыте — награда и ошибка предсказания, избегание, вспоминание, привычки, сон, выводы. */
class ExperienceTest {

    private fun ep(at: Long, prompt: String, ok: Boolean = true, reward: Double = if (ok) 0.5 else -1.0, route: String = "understood",
                   detail: String = "", surprise: Double = 0.0, answer: String = "готово") =
        Experience.Episode(at, prompt, route, detail, emptyList(), ok, reward, surprise, "", answer)

    private fun at(daysBack: Int, hour: Int, minute: Int): Long = Calendar.getInstance().apply {
        set(2026, Calendar.DECEMBER, 15, 12, 0, 0); set(Calendar.MILLISECOND, 0)
        add(Calendar.DAY_OF_YEAR, -daysBack); set(Calendar.HOUR_OF_DAY, hour); set(Calendar.MINUTE, minute)
    }.timeInMillis

    private val now = at(0, 12, 0)

    @Test fun rewardPredictionErrorAndPunishment() {
        val (v1, rpe1) = Experience.learn(null, 1.0, now)
        assertEquals(1.0, v1.q, 1e-9); assertEquals(1.0, rpe1, 1e-9)
        // Неожиданное «не то» после привычного успеха — большая ошибка предсказания
        val (v2, rpe2) = Experience.learn(v1, -1.0, now)
        assertEquals(-2.0, rpe2, 1e-9); assertTrue(v2.q < 0.5)
        // Дважды «не то» с нуля — связка наказана
        val bad = Experience.learn(Experience.learn(null, -1.0, now).first, -1.0, now).first
        assertTrue(Experience.punished(bad))
        assertFalse(Experience.punished(Experience.learn(null, -1.0, now).first)) // одного раза мало
        assertEquals(Experience.key("Вырубай инет", "understood", "отключи мобильный интернет|0.81"),
            Experience.key("вырубай инет", "understood", "отключи мобильный интернет|0.66"))
    }

    @Test fun praiseDetection() {
        listOf("спасибо", "Спасибо большое!", "молодец", "то что надо", "отлично").forEach { assertTrue(it, Experience.isPraise(it)) }
        listOf("неправильно", "хорошо", "спасибо что напомнил про встречу завтра в десять", "включи отличную музыку").forEach { assertFalse(it, Experience.isPraise(it)) }
    }

    @Test fun recallsSimilarExperienceForModel() {
        val eps = listOf(
            ep(at(2, 9, 0), "включи мой джем", ok = false, route = "agent", answer = "Не нашёл кнопку Мой джем"),
            ep(at(1, 9, 0), "включи мой джем", route = "scenario", answer = "Сценарий «Мой джем» выполнен", reward = 1.0),
            ep(at(1, 10, 0), "какая погода", route = "model", answer = "Солнечно")
        )
        val text = Experience.recallText(eps, "включи мой джем пожалуйста", now)
        assertNotNull(text)
        assertTrue(text!!, text.contains("✗") && text.contains("✓") && text.contains("Не нашёл кнопку"))
        assertFalse(text.contains("погода"))
        assertNull(Experience.recallText(eps, "сколько стоит биткоин", now))
    }

    @Test fun findsHabitsAndPredictsNext() {
        val eps = ArrayList<Experience.Episode>()
        for (d in 6 downTo 1) {
            eps += ep(at(d, 7, 50 + d), "доброе утро", route = "skill")
            eps += ep(at(d, 7, 53 + d), "включи мою волну", route = "rules")
            eps += ep(at(d, 13 + d % 3, 10), "какая погода", route = "model")
        }
        val habits = Experience.habits(eps, now)
        val morning = habits.firstOrNull { it.prompt == "доброе утро" }
        assertNotNull(morning)
        assertTrue(abs(morning!!.minuteOfDay - (7 * 60 + 53)) <= 10)
        assertEquals(6, morning.days)
        val next = Experience.predictNext(eps, "Доброе утро")
        assertNotNull(next); assertEquals("включи мою волну", next!!.prompt); assertEquals(6, next.support)
        assertNull(Experience.predictNext(eps.takeLast(6), "доброе утро")) // два раза — ещё не привычка
    }

    @Test fun sleepPrioritizesSurpriseAndDownscales() {
        val eps = listOf(ep(at(0, 1, 0), "а", surprise = 0.1), ep(at(0, 2, 0), "б", ok = false, surprise = -1.5), ep(at(0, 3, 0), "в", surprise = 0.6))
        assertEquals(listOf("б", "в", "а"), Experience.prioritized(eps, 0, 3).map { it.prompt })
        val vals = mapOf("x" to Experience.Value(1.0, 5, now), "old" to Experience.Value(0.1, 1, now - 200 * 86_400_000L))
        val d = Experience.downscale(vals, now)
        assertEquals(0.93, d["x"]!!.q, 1e-9); assertFalse(d.containsKey("old"))
        val curve = Experience.curve(eps + ep(at(1, 9, 0), "г"), now, 3)
        assertEquals(3, curve.size); assertEquals(3, curve.last().total); assertEquals(2, curve.last().ok)
    }

    @Test fun insightsVoting() {
        val rules = listOf("Мой джем — во вкладке Главная YouTube Music" to 2, "Перед вводом текста нажимай на поле поиска" to 1)
        val ops = Insights.parseOps("""ok {"ops":[{"op":"upvote","n":1},{"op":"downvote","n":2},{"op":"add","text":"WhatsApp: чат ищи через значок лупы"},
            {"op":"add","text":"мой джем — во вкладке главная youtube music"},{"op":"edit","n":1,"text":"Мой джем — первая карточка на Главной YouTube Music"},{"op":"zap"}]}""")
        assertEquals(5, ops.size)
        val r = Insights.apply(rules, ops)
        assertEquals("Мой джем — первая карточка на Главной YouTube Music", r[0].first); assertEquals(3, r[0].second)
        assertTrue(r.none { it.first.startsWith("Перед вводом") })        // ослаб до нуля — забыт
        assertTrue(r.any { it.first.startsWith("WhatsApp") && it.second == Insights.START_VOTES })
        assertEquals(2, r.size)                                           // дубль не добавлен
    }

    @Test fun reviewFixes160() {
        // Оценка 👍/👎 находит эпизод своего ответа
        val list = listOf(ep(now - 600_000, "а"), ep(now - 5_000, "б"), ep(now + 60_000, "в"))
        assertEquals("б", Experience.episodeFor(list, now)?.prompt)
        assertNull(Experience.episodeFor(list, now - 3_600_000))
        // Метапознание: одно «не то» — сомнение (переспросить), два — наказание (не делать)
        val once = Experience.learn(Experience.learn(null, 0.5, now).first, -1.0, now).first
        assertTrue(Experience.doubtful(once)); assertFalse(Experience.punished(once))
        val twice = Experience.learn(Experience.learn(null, -1.0, now).first, -1.0, now).first
        assertFalse(Experience.doubtful(twice)); assertTrue(Experience.punished(twice))
        assertFalse(Experience.doubtful(Experience.learn(null, 0.5, now).first))
        // Обычная болтовня с моделью не засоряет подсказку опыта
        val chat = listOf(ep(now - 60_000, "привет", route = "model", answer = "Привет!"), ep(now - 30_000, "привет как дела", route = "model", answer = "Хорошо"))
        assertNull(Experience.recallText(chat, "привет", now))
        assertNotNull(Experience.recallText(chat + ep(now - 10_000, "привет", ok = false, route = "model", answer = "Ошибка сети"), "привет", now))
        // Схема навыка переживает поворот экрана (действия навыка не теряются)
        val flow = mutableListOf(FlowStep("say", "Привет"), FlowStep("command", "включи вайфай"),
            FlowStep("if_text", "Мой джем", steps = mutableListOf(FlowStep("tap", "Мой джем", alts = mutableListOf("My Jam"))), otherwise = mutableListOf(FlowStep("swipe", dir = "up"))))
        val back = FlowStep.fromJson(FlowStep.toJson(flow))
        assertEquals(FlowStep.toJson(flow).toString(), FlowStep.toJson(back).toString())
        assertEquals("command", back[1].action); assertEquals("My Jam", back[2].steps[0].alts[0])
    }

    @Test fun selfIntegrationParsing() {
        assertEquals("нирвану" to "spotify", PhoneCapabilities.parsePlay("Включи Нирвану в Spotify"))
        assertNull(PhoneCapabilities.parsePlay("включи вайфай"))
        val apps = listOf(PhoneCapabilities.App("YouTube Music", "com.google.android.apps.youtube.music"), PhoneCapabilities.App("Spotify", "com.spotify.music"))
        assertEquals("com.spotify.music", PhoneCapabilities.mentioned(apps, "spotify")?.pkg)
        assertEquals("com.google.android.apps.youtube.music", PhoneCapabilities.mentioned(apps, "включи мой джем в youtube music")?.pkg)
        assertNull(PhoneCapabilities.mentioned(apps, "в спальне"))
        val caps = listOf(PhoneCapabilities.Cap("music_search", "Включить музыку по запросу", apps))
        assertEquals(caps, PhoneCapabilities.parse(PhoneCapabilities.toJson(caps).toString()))
        val e = ep(now, "тест", detail = "x|y")
        assertEquals(e, Experience.parse(Experience.toJson(e)))
        assertEquals(listOf("open_experience", "habits_list", "sleep_now"), listOf("покажи свой опыт", "мои привычки", "перебери опыт").map { FeatureCommands.parse(it) })
    }
}
