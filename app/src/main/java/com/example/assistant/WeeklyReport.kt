package com.example.assistant

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Отчёт за неделю: сколько просьб и насколько удачно (с графиком по дням), что чаще всего просил,
 * чему научился, что не выходит, привычки, ситуации и любимые приложения. Раз в неделю ночью приходит
 * уведомлением и появляется в чате; по запросу — «отчёт за неделю».
 */
object WeeklyReport {

    private fun norm(t: String) = TextMatch.normalize(t).replace('ё', 'е')
    private val passive = setOf("guess", "explain", "feedback", "observed")
    private const val WEEK = 7 * 86_400_000L

    /** Чистая логика: текст отчёта с наглядными блоками. */
    fun build(
        eps: List<Experience.Episode>, obs: List<Observations.Obs>, habits: List<Experience.Habit>,
        sits: List<Observations.SitHabit>, now: Long
    ): String {
        val week = eps.filter { now - it.at in 0 until WEEK && it.route !in passive }
        val prevWeek = eps.filter { now - it.at in WEEK until 2 * WEEK && it.route !in passive }
        fun rate(l: List<Experience.Episode>) = if (l.isEmpty()) null else l.count { it.ok && it.reward >= 0 } * 100 / l.size
        val df = SimpleDateFormat("d MMM", Locale("ru"))
        val sb = StringBuilder("📅 Отчёт за неделю (${df.format(now - WEEK + 86_400_000L)} — ${df.format(now)})\n")
        if (week.isEmpty()) {
            sb.append("Просьб на этой неделе не было — учиться было не на чем.")
        } else {
            val r = rate(week); val pr = rate(prevWeek)
            sb.append("Просьб: ${week.size}, удачных $r%").append(pr?.let { " (неделей раньше $it%" + (if (r != null && r > it) ", стало лучше)" else if (r != null && r < it) ", стало хуже)" else ")") } ?: "").append('\n')
            val praised = week.count { it.reward >= 0.9 }; val scolded = week.count { it.reward <= -0.9 }
            if (praised + scolded > 0) sb.append("Похвал: $praised, «не то»: $scolded\n")
            val top = week.groupBy { norm(it.prompt) }.entries.sortedByDescending { it.value.size }.take(3)
            if (top.isNotEmpty()) sb.append("Чаще всего просил: " + top.joinToString(", ") { "«${it.value.last().prompt.take(40)}» ×${it.value.size}" } + "\n")
            // Новое: связки «фраза → понял как», которых раньше не было
            val before = eps.filter { now - it.at >= WEEK }.map { norm(it.prompt) + "|" + it.route }.toSet()
            val learned = week.filter { it.ok && it.reward >= 0 && it.route in setOf("understood", "assoc", "learned", "skill", "scenario") && (norm(it.prompt) + "|" + it.route) !in before }
                .distinctBy { norm(it.prompt) }.take(4)
            if (learned.isNotEmpty()) sb.append("Новое, что понял сам: " + learned.joinToString(", ") { "«${it.prompt.take(40)}»" } + "\n")
            val failing = week.filter { !it.ok || it.reward < 0 }.groupBy { norm(it.prompt) }.filter { it.value.size >= 2 }.entries
                .sortedByDescending { it.value.size }.take(3)
            if (failing.isNotEmpty()) sb.append("Не выходит (учусь): " + failing.joinToString(", ") { "«${it.value.last().prompt.take(40)}»" } + "\n")
        }
        if (habits.isNotEmpty()) sb.append("Привычки по времени: " + habits.take(3).joinToString("; ") { "«${it.prompt}» около ${Experience.hhmm(it.minuteOfDay)}" } + "\n")
        if (sits.isNotEmpty()) sb.append("Привычки по ситуации: " + sits.take(3).joinToString("; ") { "когда ${Observations.eventWords(it.event)} — «${it.command}»" } + "\n")
        val apps = Observations.topApps(obs, now - WEEK)
        // Наглядно: удачные просьбы по дням и любимые приложения
        val days = Experience.curve(eps.filter { it.route !in passive }, now, 7)
        if (days.any { it.total > 0 }) sb.append(VisualSpec.block(VisualSpec.barJson("Удачные просьбы по дням",
            days.map { it.label to it.ok.toDouble() }, "", horizontal = false)))
        if (apps.isNotEmpty()) sb.append(VisualSpec.block(VisualSpec.barJson("Чаще открывал (без команд)", apps.map { it.first to it.second.toDouble() }, "раз")))
        return sb.toString().trimEnd()
    }

    /** Пора ли слать еженедельный отчёт (раз в 6+ дней). */
    fun due(lastAt: Long, now: Long): Boolean = now - lastAt >= 6 * 86_400_000L

    fun make(c: Context): String {
        val now = System.currentTimeMillis()
        return build(Experience.episodes(c), Observations.all(c), Experience.savedHabits(c),
            try { Observations.habits(c) } catch (_: Exception) { emptyList() }, now)
    }

    /** Ночью: если прошла неделя — уведомление и сообщение в чат. Возвращает строку для ночного отчёта или null. */
    fun maybeSend(c: Context): String? {
        val p = c.getSharedPreferences("assistant_prefs", Context.MODE_PRIVATE)
        if (!p.getBoolean("weekly_report", true)) return null
        val now = System.currentTimeMillis()
        val last = p.getLong("weekly_at", 0L)
        if (last == 0L) { p.edit().putLong("weekly_at", now).apply(); return null } // первая неделя копит данные
        if (!due(last, now)) return null
        val text = make(c)
        p.edit().putLong("weekly_at", now).apply()
        try { ChatHistory.append(c, "assistant", text); android.os.Handler(android.os.Looper.getMainLooper()).post { ChatHistory.onChanged?.invoke() } } catch (_: Exception) {}
        try { ReminderReceiver.notify(c, VisualSpec.plain(text).take(600), "Отчёт за неделю") } catch (_: Exception) {}
        return "Отправил отчёт за неделю."
    }
}
