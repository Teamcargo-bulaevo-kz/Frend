package com.example.assistant

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

/** 1.61: обстановка, ситуации, наблюдения, отчёт за неделю, резервная копия, самопроверка. */
class ContextAndSituationsTest {

    private fun at(daysBack: Int, hour: Int, minute: Int): Long = Calendar.getInstance().apply {
        set(2026, Calendar.DECEMBER, 15, 12, 0, 0); set(Calendar.MILLISECOND, 0)
        add(Calendar.DAY_OF_YEAR, -daysBack); set(Calendar.HOUR_OF_DAY, hour); set(Calendar.MINUTE, minute)
    }.timeInMillis

    private val now = at(0, 20, 0)

    private fun ep(at: Long, prompt: String, ok: Boolean = true, reward: Double = if (ok) 0.5 else -1.0, route: String = "understood",
                   tools: List<String> = emptyList(), ctx: String = "") =
        Experience.Episode(at, prompt, route, "", tools, ok, reward, 0.0, "", "готово", ctx)

    @Test fun contextTagAndPlace() {
        val car = ContextSense.Snapshot(net = "mobile", bt = "Car Kit", headphones = false, charging = true, app = "Яндекс Карты")
        assertEquals("bt:Car Kit", ContextSense.place(car))
        val tag = ContextSense.tag(car)
        assertEquals("bt:Car Kit;chg;app:Яндекс Карты", tag)
        assertEquals("bt:Car Kit", ContextSense.placeOf(tag))
        assertEquals("Яндекс Карты", ContextSense.appOf(tag))
        val home = ContextSense.Snapshot(net = "wifi", ssid = "Дом", headphones = true)
        assertEquals("wifi:Дом;hp", ContextSense.tag(home))
        assertEquals("", ContextSense.placeOf("hp;chg"))
        assertEquals("Дом", ContextSense.cleanSsid("\"Дом\""))
        assertEquals("", ContextSense.cleanSsid("<unknown ssid>"))
        assertTrue(ContextSense.describe(car).contains("Car Kit"))
        assertNull(ContextSense.hintText(ContextSense.Snapshot()))
        assertTrue(ContextSense.hintText(home)!!.contains("наушники"))
    }

    @Test fun episodeKeepsContextAndLocalValues() {
        val e = ep(now, "погромче", ctx = "bt:Car Kit;chg")
        val back = Experience.parse(JSONObject(Experience.toJson(e).toString()))
        assertEquals("bt:Car Kit;chg", back.ctx)
        // Старые эпизоды без обстановки читаются как раньше
        assertEquals("", Experience.parse(JSONObject("""{"at":1,"p":"x","r":"model","ok":true}""")).ctx)
        val k = Experience.key("погромче", "understood", "громче|0.8")
        assertEquals("$k|@bt:Car Kit", Experience.localKey(k, "bt:Car Kit"))
        assertNull(Experience.localKey(k, ""))
        assertTrue(Experience.isLocal("$k|@wifi"))
        val general = Experience.Value(0.6, 5, now)
        val localNew = Experience.Value(-1.0, 1, now)
        val localOld = Experience.Value(-0.7, 3, now)
        assertEquals(general, Experience.pick(general, localNew))   // одного раза в этом месте мало
        assertEquals(localOld, Experience.pick(general, localOld))  // в машине «погромче» значит своё
        // Вспоминание: опыт из того же места выше
        val here = ep(now - 3_600_000, "сделай погромче", ctx = "bt:Car Kit")
        val there = ep(now - 3_600_000, "сделай погромче", ctx = "wifi:Дом")
        assertTrue(Experience.recallScore(here, "сделай погромче", now, "bt:Car Kit") > Experience.recallScore(there, "сделай погромче", now, "bt:Car Kit"))
    }

    @Test fun situationalHabitFromEventsAndOwnActions() {
        val obs = ArrayList<Observations.Obs>()
        val eps = ArrayList<Experience.Episode>()
        for (d in 1..4) {
            obs += Observations.Obs(at(d, 8, 0), "event", "bt_on:Car Kit")
            if (d != 4) {
                eps += ep(at(d, 8, 3), "включи музыку")
                obs += Observations.Obs(at(d, 8, 5), "app", "Яндекс Навигатор")
            }
        }
        // Шум: музыка через час — не считается
        eps += ep(at(4, 9, 30), "включи музыку")
        val h = Observations.situational(obs, eps, now)
        assertEquals(2, h.size)
        assertTrue(h.any { it.command == "включи музыку" && it.days == 3 && it.eventDays == 4 })
        assertTrue(h.any { it.command == "открой Яндекс Навигатор" })
        assertEquals(0.75, h.first().p, 1e-9)
        // Мало дней — не привычка
        assertTrue(Observations.situational(obs.filter { it.at > at(2, 0, 0) }, eps, now).isEmpty())
        // Наблюдения как эпизоды — для привычек по времени, не для ценностей
        assertEquals("observed", Observations.asEpisodes(obs).first().route)
        assertTrue(Observations.isRepeat(now - 30_000, now)); assertFalse(Observations.isRepeat(now - 300_000, now)); assertFalse(Observations.isRepeat(null, now))
        assertEquals("подключилось Bluetooth-устройство «Car Kit»", Observations.eventWords("bt_on:Car Kit"))
        assertEquals(listOf("Яндекс Навигатор" to 3), Observations.topApps(obs, now - 7 * 86_400_000L))
    }

    @Test fun observedAppsBecomeTimeHabits() {
        val obs = (1..6).map { Observations.Obs(at(it, 21, 5), "app", "YouTube") }
        val h = Experience.habits(Observations.asEpisodes(obs).sortedBy { it.at }, now)
        assertEquals("открой YouTube", h.single().prompt)
    }

    @Test fun situationsDecide() {
        val habit = Observations.SitHabit("bt_on:Car", "открой навигатор", 4, 5, 0.8)
        val weak = Observations.SitHabit("hp_on", "включи музыку", 3, 6, 0.5)
        assertEquals(listOf("открой навигатор" to "suggest"), Situations.decide("bt_on:Car", emptyList(), listOf(habit, weak), emptySet()))
        assertTrue(Situations.decide("hp_on", emptyList(), listOf(habit, weak), emptySet()).isEmpty())  // слабая — не предлагаю
        assertTrue(Situations.decide("bt_on:Car", emptyList(), listOf(habit), setOf("bt_on:Car|открой навигатор")).isEmpty())
        val rule = Situations.Rule("1", "bt_on:Car", "включи радио", "auto")
        assertEquals(listOf("включи радио" to "auto"), Situations.decide("bt_on:Car", listOf(rule), listOf(habit), emptySet()))
        // Выключенное правило на ту же команду — не предлагать её снова
        val off = Situations.Rule("2", "bt_on:Car", "открой навигатор", "off")
        assertTrue(Situations.decide("bt_on:Car", listOf(off), listOf(habit), emptySet()).isEmpty())
        val list = listOf(rule, off)
        assertEquals(list, Situations.parse(Situations.toJson(list)))
    }

    @Test fun actionWatcherDedupe() {
        val opens = listOf(1000L to "a", 2000L to "a", 1_900_000L to "a", 3000L to "b")
        assertEquals(listOf(1000L to "a", 3000L to "b", 1_900_000L to "a"), ActionWatcher.dedupe(opens, emptyMap()))
        assertEquals(listOf(3000L to "b", 1_900_000L to "a"), ActionWatcher.dedupe(opens, mapOf("a" to 500L)))
    }

    @Test fun selfCheckBeforeImportantActions() {
        val msg = JSONObject().put("name", "Мама").put("text", "буду в 8")
        assertFalse(SelfCheck.needsCheck("message_contact", msg, "напиши маме что буду в 8", emptyList()))  // цель названа
        assertTrue(SelfCheck.needsCheck("message_contact", msg, "скажи что опоздаю", emptyList()))          // модель сама решила кому
        assertFalse(SelfCheck.needsCheck("set_alarm", JSONObject(), "что-то", emptyList()))                // не важное
        val wifi = JSONObject().put("setting", "wifi").put("state", "on")
        assertFalse(SelfCheck.needsCheck("quick_setting", wifi, "включи вайфай", emptyList()))
        assertTrue(SelfCheck.needsCheck("quick_setting", wifi, "у меня ничего не грузит", emptyList()))
        // Уже делал так и не ругали — не спрашиваю; за похожее сказали «не то» — спрашиваю
        val okBefore = listOf(ep(now - 86_400_000, "у меня ничего не грузит", tools = listOf("quick_setting"), route = "model"))
        assertFalse(SelfCheck.needsCheck("quick_setting", wifi, "у меня ничего не грузит", okBefore))
        val scolded = listOf(ep(now - 86_400_000, "напиши маме что буду в 8", reward = -1.0, ok = false, tools = listOf("message_contact"), route = "model"))
        assertTrue(SelfCheck.needsCheck("message_contact", msg, "напиши маме что буду в 8", scolded))
        assertFalse(SelfCheck.needsCheck("screen_guide", JSONObject().put("goal", "x"), "покажи как", emptyList()))
        assertTrue(SelfCheck.question("quick_setting", wifi).contains("включить «wifi»"))
        assertTrue(SelfCheck.plan("message_contact", msg).contains("Мама"))
    }

    @Test fun weeklyReport() {
        val eps = (0..6).flatMap { d -> listOf(ep(at(d, 9, 0), "включи музыку"), ep(at(d, 10, 0), "открой почту", ok = d % 2 == 0)) } +
            listOf(ep(at(9, 9, 0), "включи музыку"))
        val obs = listOf(Observations.Obs(at(1, 8, 0), "app", "YouTube"))
        val text = WeeklyReport.build(eps, obs, emptyList(), emptyList(), now)
        assertTrue(text, text.contains("Просьб: 14"))
        assertTrue(text, text.contains("«включи музыку» ×7"))
        assertTrue(text, text.contains("Не выходит"))
        assertTrue(text, text.contains("```visual"))
        assertTrue(WeeklyReport.build(emptyList(), emptyList(), emptyList(), emptyList(), now).contains("не было"))
        assertTrue(WeeklyReport.due(now - 7 * 86_400_000L, now)); assertFalse(WeeklyReport.due(now - 86_400_000L, now))
    }

    @Test fun backupSafety() {
        assertTrue(Backup.skipPref("groq_api_key")); assertTrue(Backup.skipPref("github_token")); assertTrue(Backup.skipPref("watch_last"))
        assertFalse(Backup.skipPref("experience_on"))
        assertEquals("База" to "опыт.jsonl", Backup.safeEntry("База/опыт.jsonl"))
        assertEquals("Сценарии" to "a/b.json", Backup.safeEntry("/Сценарии/a/b.json"))
        assertNull(Backup.safeEntry("База/../../etc/x"))
        assertNull(Backup.safeEntry("Музыка/песня.mp3"))   // чужие папки не трогаем
        assertNull(Backup.safeEntry("База/"))
        val o = Backup.prefsToJson(mapOf("experience_on" to true, "groq_key" to "secret", "n" to 3, "s" to setOf("a")))
        assertFalse(o.has("groq_key")); assertEquals("b", o.getJSONObject("experience_on").getString("t")); assertEquals("set", o.getJSONObject("s").getString("t"))
    }

    @Test fun voiceCommands() {
        assertEquals("weekly_report", FeatureCommands.parse("отчёт за неделю"))
        assertEquals("weekly_report", FeatureCommands.parse("покажи итоги за неделю"))
        assertEquals("backup_now", FeatureCommands.parse("сделай бэкап"))
        assertEquals("context_now", FeatureCommands.parse("что вокруг"))
        assertEquals("situations_list", FeatureCommands.parse("мои ситуации"))
    }
}
