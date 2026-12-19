package com.example.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.80: места, «что я пропустил», сводка дня, место на телефоне, автокопия, проверка. */
class DailyHelpersTest {

    // ---------------------------------------------------------------- места

    @Test
    fun placeNamesFromCases() {
        assertEquals("дом", Places.canonName("домой"))
        assertEquals("дом", Places.canonName("дома"))
        assertEquals("работа", Places.canonName("на работу"))
        assertEquals("работа", Places.canonName("с работы"))
        assertEquals("магазин", Places.canonName("в магазине"))
        assertEquals("дача", Places.canonName("на дачу"))
        assertEquals("спортзал", Places.canonName("в зал"))
        assertEquals("", Places.canonName("на"))
    }

    @Test
    fun parsePlacePhrases() {
        assertEquals(Places.Cmd.Save("дом"), Places.parse("Запомни это место как дом"))
        assertEquals(Places.Cmd.Save("работа"), Places.parse("сохрани место работа"))
        assertEquals(Places.Cmd.Remind("дом", "купить хлеб", true), Places.parse("Когда приду домой, напомни купить хлеб"))
        assertEquals(Places.Cmd.Remind("работа", "позвонить маме", false), Places.parse("когда уйду с работы напомни позвонить маме"))
        assertEquals(Places.Cmd.Remind("магазин", "купить молоко", true), Places.parse("когда я буду в магазине напомни мне купить молоко"))
        assertEquals(Places.Cmd.Remind("дом", "выключить утюг", false), Places.parse("напомни выключить утюг когда уйду из дома"))
        assertEquals(Places.Cmd.Rule("работа", "включи беззвучный", true), Places.parse("когда приду на работу включи беззвучный"))
        assertEquals(Places.Cmd.Rule("дом", "включи вайфай", true), Places.parse("когда приду домой, включи вайфай"))
        assertEquals(Places.Cmd.Forget("дача"), Places.parse("забудь место дача"))
        assertEquals(Places.Cmd.Open, Places.parse("мои места"))
    }

    @Test
    fun messageToSomeoneIsRuleNotReminder() {
        // «напиши маме» — действие при приходе, а не напоминание себе
        val c = Places.parse("когда приду домой напиши маме что я дома")
        assertTrue(c.toString(), c is Places.Cmd.Rule)
        assertEquals(Places.Cmd.Remind("дом", "полить цветы", true), Places.parse("когда приду домой напиши мне полить цветы"))
    }

    @Test
    fun notAboutPlaces() {
        for (t in listOf("включи вайфай", "напомни через 5 минут позвонить", "который час", "как дела дома", "когда приходит поезд",
                "напомни купить хлеб", "что такое место", "запомни что я люблю чай", "где я"))
            assertNull(t, Places.parse(t))
    }

    private val home = Places.Place("h", "дом", 55.7558, 37.6173, 150, listOf("MyHome"))
    private val work = Places.Place("w", "работа", 55.7700, 37.6400, 200)

    @Test
    fun distanceIsSane() {
        val d = Places.distanceM(55.7558, 37.6173, 55.7558, 37.6173 + 0.01)
        assertTrue(d.toString(), d in 600.0..650.0) // ~627 м на широте Москвы
        assertEquals(0.0, Places.distanceM(1.0, 2.0, 1.0, 2.0), 1e-6)
    }

    @Test
    fun arriveAndLeaveWithHysteresis() {
        val places = listOf(home, work)
        // пришёл домой
        val (in1, ev1) = Places.transitions(places, emptySet(), 55.7559, 37.6174, 20f)
        assertEquals(setOf("h"), in1)
        assertEquals(listOf("дом" to true), ev1)
        // 200 м от дома: за радиусом, но в запасе — ещё дома
        val lon200 = 37.6173 + 200.0 / 62_700.0
        val (in2, ev2) = Places.transitions(places, in1, 55.7558, lon200, 20f)
        assertEquals(setOf("h"), in2)
        assertTrue(ev2.isEmpty())
        // 400 м: ушёл
        val lon400 = 37.6173 + 400.0 / 62_700.0
        val (in3, ev3) = Places.transitions(places, in2, 55.7558, lon400, 20f)
        assertTrue(in3.isEmpty())
        assertEquals(listOf("дом" to false), ev3)
        // неточная точка ничего не меняет
        val (in4, ev4) = Places.transitions(places, setOf("h"), 0.0, 0.0, 900f)
        assertEquals(setOf("h"), in4)
        assertTrue(ev4.isEmpty())
        // удалённое место не остаётся «внутри»
        val (in5, _) = Places.transitions(listOf(work), setOf("h"), 0.0, 0.0, 10f)
        assertFalse("h" in in5)
    }

    @Test
    fun wifiAndDueReminders() {
        assertEquals(listOf(home), Places.wifiArrivals(listOf(home, work), emptySet(), "myhome"))
        assertTrue(Places.wifiArrivals(listOf(home, work), setOf("h"), "MyHome").isEmpty())
        assertTrue(Places.wifiArrivals(listOf(home), emptySet(), "").isEmpty())
        val r1 = Places.Reminder("1", "домой", "хлеб", true, 0)
        val r2 = Places.Reminder("2", "дом", "утюг", false, 0)
        val r3 = Places.Reminder("3", "работа", "отчёт", true, 0)
        val r4 = Places.Reminder("4", "дача", "полить", true, 0)
        val due = Places.due(listOf(r1, r2, r3, r4), listOf(home, work), listOf("дом" to true))
        assertEquals(listOf("1"), due.map { it.id })
        assertEquals("place_in:дом", Places.event("дом", true))
        assertEquals("place_out:работа", Places.event("работа", false))
        assertEquals(home, Places.find(listOf(home, work), "домой"))
        assertEquals(work, Places.find(listOf(home, work), "с работы"))
        assertNull(Places.find(listOf(home, work), "дача"))
    }

    @Test
    fun placesStoreRoundTrip() {
        val back = Places.parsePlaces(Places.placesJson(listOf(home, work)))
        assertEquals(listOf(home, work), back)
        val r = Places.Reminder("1", "дом", "хлеб", true, 5)
        assertEquals(listOf(r), Places.parseReminders(Places.remindersJson(listOf(r))))
    }

    // ---------------------------------------------------------------- что я пропустил

    private fun n(pkg: String, app: String, title: String, text: String, at: Long) = NoticeItem("$pkg|$title|$at", app, pkg, title, text, at)

    @Test
    fun missedGroupsMessengersFirst() {
        val items = listOf(
            n("org.telegram.messenger", "Telegram", "Мама", "Позвони, как сможешь", 1000),
            n("org.telegram.messenger", "Telegram", "Мама (2 сообщения)", "Ты где?", 1200),
            n("org.telegram.messenger", "Telegram", "Работа", "Отчёт готов", 1100),
            n("com.whatsapp", "WhatsApp", "Максим", "Привет", 1050),
            n("com.android.vending", "Play Маркет", "Обновлено", "3 приложения", 1300),
            n("com.android.providers.downloads", "Загрузки", "Загрузка завершена", "file.zip", 1300),
            n("ru.news", "Новости", "Главное", "Курс валют", 1400),
            n("org.telegram.messenger", "Telegram", "Старое", "до перерыва", 10)
        )
        val g = Missed.groups(items, since = 500)
        assertEquals(listOf("Telegram", "WhatsApp", "Новости"), g.map { it.app })
        assertEquals(3, g[0].count)
        assertEquals("Мама", g[0].chats[0].title)
        assertEquals(2, g[0].chats[0].count)
        assertEquals("Ты где?", g[0].chats[0].last)
        assertTrue(Missed.worthNotifying(g))
        val short = Missed.short(g)
        assertTrue(short, short.startsWith("Telegram 3 (Мама, Работа)"))
        val s = Missed.summary(g, 45 * 60_000L)
        assertTrue(s, s.startsWith("Пока тебя не было (45 мин): 5 уведомлений."))
        assertTrue(s, "Мама (2) — «Ты где?»" in s)
        assertTrue(s, "Новости" in s)
    }

    @Test
    fun missedQuietAndTimes() {
        assertEquals("За это время ничего важного не пришло.", Missed.summary(emptyList(), null))
        assertFalse(Missed.worthNotifying(Missed.groups(listOf(n("ru.news", "Новости", "Курс", "x", 10)), 0)))
        assertEquals("1 ч 5 мин", Missed.duration(65 * 60_000L))
        assertEquals("2 ч", Missed.duration(120 * 60_000L))
        val now = 100L * 3_600_000L
        assertEquals(now - 3_600_000L, Missed.since(now - 3_600_000L, now))
        assertEquals(now - 3 * 3_600_000L, Missed.since(0L, now))
        assertEquals(now - 3 * 3_600_000L, Missed.since(now - 30 * 3_600_000L, now))
        // служебное у мессенджера («Telegram работает в фоне») — не считается
        assertFalse(Missed.useful(n("org.telegram.messenger", "Telegram", "Telegram работает в фоне", "", 1)))
        assertTrue(Missed.useful(n("org.telegram.messenger", "Telegram", "Мама", "скачивание фото", 1)))
    }

    // ---------------------------------------------------------------- сводка дня

    @Test
    fun morningBrief() {
        val f = DayBrief.Facts(hour = 8, date = "пятница, 19 декабря", weather = "Москва: −5°, снег",
            events = listOf("10:00 Встреча"), reminders = listOf("13:00 таблетки"), jobs = listOf("19:00 включи мою волну"),
            placeReminders = listOf("когда придёшь (дом): хлеб"), missed = "Telegram 2 (Мама)", book = "«Мастер и Маргарита», 40%",
            battery = 30)
        val t = DayBrief.morning(f)
        assertTrue(t, t.startsWith("Доброе утро! Сегодня пятница, 19 декабря."))
        assertTrue(t, "событий 1, напоминаний 1, запланировано 1" in t)
        assertTrue(t, "• 10:00 Встреча" in t)
        assertTrue(t, "По месту:" in t)
        assertTrue(t, "🔋 Заряд 30%" in t)
        val empty = DayBrief.morning(DayBrief.Facts(hour = 8, date = "суббота", noCity = true))
        assertTrue(empty, "Дел и встреч на сегодня нет" in empty)
        assertTrue(empty, "мой город" in empty)
        val noCal = DayBrief.morning(DayBrief.Facts(hour = 8, date = "суббота", noCalendar = true))
        assertTrue(noCal, "Календарь не вижу" in noCal)
    }

    @Test
    fun eveningBrief() {
        val t = DayBrief.evening(DayBrief.Facts(hour = 21, date = "", doneToday = 12, topToday = listOf("включи музыку", "погода"),
            tomorrow = listOf("09:00 Врач"), battery = 20))
        assertTrue(t, t.startsWith("Добрый вечер! Итоги дня."))
        assertTrue(t, "выполнил просьб: 12" in t)
        assertTrue(t, "«включи музыку»" in t)
        assertTrue(t, "• 09:00 Врач" in t)
        assertTrue(t, "на зарядку" in t)
        assertTrue(DayBrief.isEvening(18))
        assertTrue(DayBrief.isEvening(2))
        assertFalse(DayBrief.isEvening(9))
        assertEquals(listOf("10:00 Встреча", "12:00 Обед"), DayBrief.eventLines("События на сегодня:\n10:00 Встреча\n\n12:00 Обед"))
        assertTrue(DayBrief.eventLines("Нет событий").isEmpty())
    }

    // ---------------------------------------------------------------- место, автокопия, проверка

    @Test
    fun storageText() {
        assertEquals("512 Б", Storage.size(512))
        assertEquals("2 КБ", Storage.size(2048))
        assertEquals("1,5 МБ", Storage.size(1024L * 1024 * 3 / 2))
        val r = Storage.Report(listOf(
            Storage.Item("cache", "🧹", "Кэш", 50L * 1024 * 1024, true, ""),
            Storage.Item("books", "📚", "Книги", 10L * 1024 * 1024, false, "")
        ), freeBytes = 500L * 1024 * 1024, totalBytes = 64L * 1024 * 1024 * 1024)
        assertTrue(Storage.lowSpace(r))
        val s = Storage.summary(r)
        assertTrue(s, s.startsWith("Frend занимает 60,0 МБ (кэш 50,0 МБ, книги 10,0 МБ)"))
        assertTrue(s, "мало" in s)
        assertTrue(s, "очисти кэш френда" in s)
    }

    @Test
    fun autoBackupRules() {
        val week = AutoBackup.WEEK_MS
        assertTrue(AutoBackup.due(true, 0, week + 1, charging = false, battery = 80))
        assertFalse(AutoBackup.due(false, 0, week + 1, charging = true, battery = 80))
        assertFalse(AutoBackup.due(true, 10, week, charging = true, battery = 80))
        assertFalse(AutoBackup.due(true, 0, week + 1, charging = false, battery = 30))
        assertTrue(AutoBackup.due(true, 0, week + 1, charging = true, battery = 10))
        val names = listOf("frend-2026-12-01.zip", "frend-auto-2026-11-01.zip", "frend-auto-2026-11-08.zip", "frend-auto-2026-11-15.zip", "frend-auto-2026-11-22.zip")
        // по умолчанию ничего не удаляется
        assertTrue(AutoBackup.toPrune(names, 0).isEmpty())
        assertEquals(listOf("frend-auto-2026-11-01.zip"), AutoBackup.toPrune(names, 3))
        assertTrue(AutoBackup.toPrune(names, 5).isEmpty())
        // ручные копии не трогаются никогда
        assertFalse(AutoBackup.toPrune(names, 1).contains("frend-2026-12-01.zip"))
        assertEquals("все", AutoBackup.keepTitle(0))
    }

    @Test
    fun healthHeadlineAndStore() {
        val ok = HealthCheck.Item("net", "🌐", "Сеть", HealthCheck.OK, "есть")
        val warn = HealthCheck.Item("shizuku", "🧰", "Shizuku", HealthCheck.WARN, "не запущен", "shizuku")
        val fail = HealthCheck.Item("access", "🔐", "Доступы", HealthCheck.FAIL, "не хватает: микрофон", "access:mic")
        assertEquals("Всё работает: 1 проверок пройдено.", HealthCheck.headline(listOf(ok)))
        assertEquals("Работает, есть 1 замечание.", HealthCheck.headline(listOf(ok, warn)))
        assertEquals("Не работает: 1, замечаний: 1.", HealthCheck.headline(listOf(ok, warn, fail)))
        assertEquals(listOf("access", "shizuku", "net"), HealthCheck.sorted(listOf(ok, warn, fail)).map { it.id })
        val back = HealthCheck.parse(HealthCheck.toJson(listOf(ok, warn, fail)))
        assertEquals(listOf(ok, warn, fail), back)
        assertNull(back[0].fix)
        assertNotNull(back[2].fix)
        assertTrue(HealthCheck.text(listOf(ok, fail)).contains("❌ Доступы"))
    }

    // ---------------------------------------------------------------- команды

    @Test
    fun newFeatureCommands() {
        val cases = mapOf(
            "что я пропустил" to "missed", "что я пропустила" to "missed",
            "сводка дня" to "brief_day", "дай утреннюю сводку" to "brief_day", "итоги дня" to "brief_evening",
            "сколько осталось лимита" to "limit_status", "проверь все ли работает" to "health_check",
            "очисти кэш френда" to "storage_clean", "включи утреннюю сводку" to "brief_on", "выключи автокопию" to "autobackup_off"
        )
        for ((phrase, key) in cases) assertEquals(phrase, key, FeatureCommands.parse(phrase))
    }
}
