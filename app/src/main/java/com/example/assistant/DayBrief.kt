package com.example.assistant

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Сводка дня голосом: утром — погода, дела и напоминания, что пропустил ночью, что дочитать, заряд;
 * вечером — итог дня (сколько сделано, что чаще просил) и что ждёт завтра.
 * Сборка текста — чистая ([morning], [evening]), сбор данных с телефона — в [collect].
 * Утреннюю сводку можно включить по расписанию (Настройки → Главное или «каждое утро в 8 сводка дня»).
 */
object DayBrief {

    data class Facts(
        val hour: Int,
        val date: String,
        val weather: String? = null,
        val events: List<String> = emptyList(),
        val reminders: List<String> = emptyList(),
        val jobs: List<String> = emptyList(),
        val placeReminders: List<String> = emptyList(),
        val missed: String? = null,
        val book: String? = null,
        val battery: Int? = null,
        val charging: Boolean = false,
        val tomorrow: List<String> = emptyList(),
        val doneToday: Int = 0,
        val topToday: List<String> = emptyList(),
        val noCalendar: Boolean = false,
        val noCity: Boolean = false
    )

    const val COMMAND = "сводка дня"

    fun greeting(hour: Int) = when (hour) { in 4..11 -> "Доброе утро!"; in 12..16 -> "Добрый день!"; in 17..22 -> "Добрый вечер!"; else -> "Доброй ночи!" }

    fun isEvening(hour: Int) = hour >= 17 || hour < 4

    private fun list(title: String, items: List<String>, limit: Int = 5): String? =
        if (items.isEmpty()) null else "$title\n" + items.take(limit).joinToString("\n") { "• $it" } + if (items.size > limit) "\n• и ещё ${items.size - limit}" else ""

    fun morning(f: Facts): String {
        val parts = ArrayList<String>()
        parts += "${greeting(f.hour)} Сегодня ${f.date}."
        f.weather?.let { parts += "🌤 ${it.trim()}" }
        val plan = f.events.size + f.reminders.size + f.jobs.size
        parts += if (plan == 0 && !f.noCalendar) "📅 Дел и встреч на сегодня нет." else if (plan == 0) "📅 Календарь не вижу (нужен доступ «Календарь»)." else "📅 Сегодня: " +
            listOfNotNull(f.events.size.takeIf { it > 0 }?.let { "событий $it" }, f.reminders.size.takeIf { it > 0 }?.let { "напоминаний $it" },
                f.jobs.size.takeIf { it > 0 }?.let { "запланировано $it" }).joinToString(", ") + "."
        list("События:", f.events)?.let { parts += it }
        list("Напоминания:", f.reminders)?.let { parts += it }
        list("По расписанию:", f.jobs)?.let { parts += it }
        list("По месту:", f.placeReminders, 3)?.let { parts += it }
        f.missed?.takeIf { it.isNotBlank() }?.let { parts += "📨 $it" }
        f.book?.let { parts += "📖 Можно дочитать: $it" }
        f.battery?.let { b -> if (b < 40 && !f.charging) parts += "🔋 Заряд $b%: лучше подзарядить." }
        if (f.noCity && f.weather == null) parts += "(Чтобы в сводке была погода, скажи «мой город — …».)"
        return parts.joinToString("\n")
    }

    fun evening(f: Facts): String {
        val parts = ArrayList<String>()
        parts += "${greeting(f.hour)} Итоги дня."
        parts += if (f.doneToday == 0) "Сегодня ко мне не обращались." else "Сегодня выполнил просьб: ${f.doneToday}." +
            (if (f.topToday.isNotEmpty()) " Чаще всего: " + f.topToday.take(3).joinToString(", ") { "«$it»" } + "." else "")
        val left = f.reminders + f.jobs
        list("Ещё сегодня:", left)?.let { parts += it }
        parts += if (f.tomorrow.isEmpty()) (if (f.noCalendar) "Календарь не вижу (нужен доступ «Календарь»)." else "📅 На завтра событий нет.") else list("📅 Завтра:", f.tomorrow)!!
        f.missed?.takeIf { it.isNotBlank() }?.let { parts += "📨 $it" }
        f.book?.let { parts += "📖 Перед сном можно почитать: $it" }
        f.battery?.let { b -> if (b < 30 && !f.charging) parts += "🔋 Заряд $b%: поставь на зарядку на ночь." }
        return parts.joinToString("\n")
    }

    /** События из ответа CalendarActions.list: строки после заголовка. */
    fun eventLines(calendarText: String): List<String> {
        if (!calendarText.startsWith("События")) return emptyList()
        return calendarText.lines().drop(1).map { it.trim() }.filter { it.isNotBlank() }
    }

    // ---------------------------------------------------------------- сбор данных (телефон)

    suspend fun make(c: Context, evening: Boolean? = null): String {
        val f = collect(c)
        return if (evening ?: isEvening(f.hour)) evening(f) else morning(f)
    }

    suspend fun collect(c: Context): Facts {
        val app = c.applicationContext
        val now = System.currentTimeMillis()
        val cal = Calendar.getInstance()
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        val date = SimpleDateFormat("EEEE, d MMMM", Locale("ru")).format(Date(now))
        val endOfDay = (cal.clone() as Calendar).apply { set(Calendar.HOUR_OF_DAY, 23); set(Calendar.MINUTE, 59); set(Calendar.SECOND, 59) }.timeInMillis
        val hhmm = SimpleDateFormat("HH:mm", Locale("ru"))

        val calendarOk = AccessCheck.granted(app, "calendar")
        val events = if (calendarOk) try { eventLines(CalendarActions.list(app, null, 1)) } catch (_: Exception) { emptyList() } else emptyList()
        val tomorrowDate = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(now + 24 * 3_600_000L))
        val tomorrow = if (calendarOk) try { eventLines(CalendarActions.list(app, tomorrowDate, 1)) } catch (_: Exception) { emptyList() } else emptyList()
        val reminders = try { ReminderActions.items(app).filter { it.first in now..endOfDay }.map { "${hhmm.format(Date(it.first))} — ${it.second}" } } catch (_: Exception) { emptyList() }
        val jobs = try { ScheduledCommands.jobs(app).filter { it.at in now..endOfDay && it.command != COMMAND }.map { "${hhmm.format(Date(it.at))} — ${it.command}" } } catch (_: Exception) { emptyList() }
        val place = try { Places.reminders(app).map { Places.describe(it) } } catch (_: Exception) { emptyList() }
        val missed = try {
            val since = Missed.since(MissedWatch.mark(app), now)
            val g = Missed.groups(NotificationReader.snapshot(), since)
            if (g.isEmpty()) null else "Пришло: " + Missed.short(g) + ". Подробно — «что я пропустил»."
        } catch (_: Exception) { null }
        val book = try { BookLibrary.last(app)?.takeIf { it.openedAt > 0 && now - it.openedAt < 14 * 24 * 3_600_000L }?.let { "«${it.title}», глава ${it.chapter + 1}" } } catch (_: Exception) { null }
        val (battery, charging) = try { PowerMode.battery(app) } catch (_: Exception) { -1 to false }
        val city = try { UserProfile.city(app) } catch (_: Exception) { null }
        val weather = if (city != null) try { Weather.report(app, "погода сегодня")?.lines()?.firstOrNull { it.isNotBlank() }?.take(220) } catch (_: Exception) { null } else null
        val today = try {
            val start = (cal.clone() as Calendar).apply { set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0) }.timeInMillis
            Experience.episodes(app).filter { it.at >= start && it.ok }
        } catch (_: Exception) { emptyList() }
        val top = today.groupBy { TextMatch.normalize(it.prompt) }.filter { it.key.isNotBlank() && it.key != TextMatch.normalize(COMMAND) }
            .entries.sortedByDescending { it.value.size }.take(3).map { it.key.take(40) }
        return Facts(hour, date, weather, events, reminders, jobs, place, missed, book, battery.takeIf { it >= 0 }, charging, tomorrow,
            today.size, top, noCalendar = !calendarOk, noCity = city == null)
    }

    // ---------------------------------------------------------------- утренняя сводка по расписанию

    private fun prefs(c: Context) = c.getSharedPreferences("assistant_prefs", Context.MODE_PRIVATE)

    /** Время утренней сводки в минутах от полуночи, если включена. */
    fun scheduledAt(c: Context): Int? = ScheduledCommands.jobs(c).firstOrNull { it.daily && it.command == COMMAND }?.let {
        val k = Calendar.getInstance().apply { timeInMillis = it.at }; k.get(Calendar.HOUR_OF_DAY) * 60 + k.get(Calendar.MINUTE)
    }

    /** Включить (на время minuteOfDay) или выключить утреннюю сводку. */
    fun schedule(c: Context, minuteOfDay: Int?): String {
        ScheduledCommands.jobs(c).filter { it.daily && it.command == COMMAND }.forEach { ScheduledCommands.cancelById(c, it.id) }
        if (minuteOfDay == null) { prefs(c).edit().putBoolean("brief_on", false).apply(); return "Утренняя сводка выключена." }
        val k = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, minuteOfDay / 60); set(Calendar.MINUTE, minuteOfDay % 60); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= System.currentTimeMillis()) add(Calendar.DAY_OF_YEAR, 1)
        }
        ScheduledCommands.add(c, COMMAND, k.timeInMillis, true)
        prefs(c).edit().putBoolean("brief_on", true).apply()
        return "Утренняя сводка каждый день в %d:%02d: придёт уведомлением и появится в чате.".format(minuteOfDay / 60, minuteOfDay % 60)
    }
}
