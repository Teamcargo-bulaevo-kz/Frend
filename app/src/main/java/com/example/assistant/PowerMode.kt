package com.example.assistant

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.BatteryManager
import java.util.Calendar

/**
 * Три режима энергопотребления — чтобы ассистент не сажал батарею:
 *  • Экономный: слово активации слушает только на зарядке; не смотрит в фоне, какие приложения открываешь
 *    (события вроде «подключилась машина» — да, они бесплатны); тяжёлое (разметка музыки, учёба на экране,
 *    обработка опыта) — только на зарядке.
 *  • Обычный: всё работает; при заряде ниже 20% без зарядки сам переходит на экономный; тяжёлое — на зарядке
 *    или при заряде от 50%; приложения проверяет раз в 20 минут.
 *  • Максимум: всё и всегда, приложения раз в 10 минут; тяжёлое — от 30% заряда.
 * Плюс «время для обработки опыта»: в разрешённые часы (по умолчанию 3:00–6:00) ассистент перебирает опыт и память
 * («сон»), выводит правила, дообучает понималку и (если включено) учится на экране. Вне этого окна — не начинает,
 * а в конце окна останавливается.
 */
object PowerMode {

    const val ECO = "eco"
    const val NORMAL = "normal"
    const val MAX = "max"
    val levels = listOf(ECO, NORMAL, MAX)

    // ---------------------------------------------------------------- чистая логика

    fun title(level: String) = when (level) { ECO -> "Экономный"; MAX -> "Максимум"; else -> "Обычный" }

    fun describe(level: String) = when (level) {
        ECO -> "слово активации — только на зарядке; без фонового наблюдения за приложениями; тяжёлое — только на зарядке"
        MAX -> "всё работает всегда; приложения проверяю раз в 10 минут; тяжёлое — от 30% заряда"
        else -> "всё работает; при заряде ниже 20% — экономный; тяжёлое — на зарядке или от 50%"
    }

    /** Режим с учётом заряда: «Обычный» при низком заряде без зарядки работает как «Экономный». */
    fun effective(chosen: String, battery: Int, charging: Boolean, autoEco: Boolean = true): String = when {
        chosen !in levels -> effective(NORMAL, battery, charging, autoEco)
        chosen == NORMAL && autoEco && !charging && battery in 0..20 -> ECO
        else -> chosen
    }

    fun allowWakeWord(level: String, charging: Boolean): Boolean = level != ECO || charging

    /** Как часто смотреть, какие приложения открывались (минуты); 0 — не смотреть в фоне. */
    fun scanMinutes(level: String): Int = when (level) { ECO -> 0; MAX -> 10; else -> 20 }

    /** Тяжёлая работа: разметка музыки, учёба на экране. */
    fun allowHeavy(level: String, battery: Int, charging: Boolean): Boolean = charging || when (level) {
        ECO -> false; MAX -> battery >= 30; else -> battery >= 50
    }

    /** Обработка опыта в разрешённое окно: то же условие, что и тяжёлая работа. */
    fun allowProcessing(level: String, battery: Int, charging: Boolean) = allowHeavy(level, battery, charging)

    /** Минуты суток в окне [from, to) с переходом через полночь (22:00–6:00). */
    fun inWindow(minute: Int, from: Int, to: Int): Boolean =
        if (from == to) true else if (from < to) minute in from until to else minute >= from || minute < to

    /** Сколько минут осталось до конца окна. */
    fun minutesLeft(minute: Int, from: Int, to: Int): Int =
        if (from == to) 1440 else if (!inWindow(minute, from, to)) 0 else (((to - minute) + 1440) % 1440).let { if (it == 0) 1440 else it }

    fun hhmm(m: Int) = "%d:%02d".format(m / 60, m % 60)

    /** «3:00» → 180; null — не время. */
    fun parseTime(t: String): Int? {
        val m = Regex("^\\s*(\\d{1,2})(?:[:.](\\d{2}))?\\s*$").find(t) ?: return null
        val h = m.groupValues[1].toInt(); val mm = m.groupValues[2].ifBlank { "0" }.toInt()
        return if (h in 0..23 && mm in 0..59) h * 60 + mm else null
    }

    // ---------------------------------------------------------------- телефон

    private fun prefs(c: Context) = c.getSharedPreferences("assistant_prefs", Context.MODE_PRIVATE)

    fun chosen(c: Context): String = prefs(c).getString("power_mode", NORMAL)?.takeIf { it in levels } ?: NORMAL
    fun autoEco(c: Context) = prefs(c).getBoolean("power_auto_eco", true)

    fun battery(c: Context): Pair<Int, Boolean> = try {
        val bm = c.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) to bm.isCharging
    } catch (_: Exception) { 100 to false }

    fun current(c: Context): String { val (b, ch) = battery(c); return effective(chosen(c), b, ch, autoEco(c)) }

    fun wakeWordAllowed(c: Context): Boolean = allowWakeWord(current(c), battery(c).second)
    fun heavyAllowed(c: Context): Boolean { val (b, ch) = battery(c); return allowHeavy(current(c), b, ch) }

    /** Сменить режим и сразу применить. */
    fun set(c: Context, level: String) {
        prefs(c).edit().putString("power_mode", level.takeIf { it in levels } ?: NORMAL).apply()
        apply(c)
        AssistantService.refresh(c)
        try { android.service.quicksettings.TileService.requestListeningState(c, android.content.ComponentName(c, PowerTile::class.java)) } catch (_: Exception) {}
    }

    /** Применить режим: включить или придержать слово активации (настройка пользователя не меняется). */
    fun apply(c: Context) {
        val app = c.applicationContext
        if (!WakeWordService.enabled(app)) return
        if (wakeWordAllowed(app)) WakeWordService.start(app)
        else if (!WakeWordService.dialogActive) app.stopService(Intent(app, WakeWordService::class.java))
    }

    fun status(c: Context): String {
        val (b, ch) = battery(c)
        val ch0 = chosen(c); val eff = current(c)
        val (from, to) = window(c)
        return "Режим: ${title(ch0)}" + (if (eff != ch0) " (сейчас работает как ${title(eff)}: заряд $b%)" else "") + " — ${describe(eff)}.\n" +
            "Заряд: $b%" + (if (ch) ", заряжается" else "") + ". Обработка опыта: " +
            (if (processingOn(c)) "с ${hhmm(from)} до ${hhmm(to)}" else "выключена") + "."
    }

    // ---------------------------------------------------------------- окно для обработки опыта

    fun processingOn(c: Context) = prefs(c).getBoolean("proc_on", true)
    fun window(c: Context): Pair<Int, Int> = prefs(c).getInt("proc_from", 180) to prefs(c).getInt("proc_to", 360)

    fun setWindow(c: Context, from: Int, to: Int) {
        prefs(c).edit().putInt("proc_from", from.coerceIn(0, 1439)).putInt("proc_to", to.coerceIn(0, 1439)).apply()
        schedule(c)
    }

    fun setProcessing(c: Context, on: Boolean) { prefs(c).edit().putBoolean("proc_on", on).apply(); schedule(c) }

    fun nowMinute(): Int { val cal = Calendar.getInstance(); return cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE) }

    fun inWindowNow(c: Context): Boolean { val (f, t) = window(c); return inWindow(nowMinute(), f, t) }

    /** Сегодня (в этом окне) уже обрабатывал. */
    fun doneThisWindow(c: Context): Boolean = System.currentTimeMillis() - prefs(c).getLong("proc_last", 0L) < 12 * 3_600_000L

    fun markDone(c: Context) = prefs(c).edit().putLong("proc_last", System.currentTimeMillis()).apply()

    /** Будильник на начало окна (каждый день). Ночное обучение «с экраном» тоже идёт в это окно. */
    fun schedule(c: Context) {
        val app = c.applicationContext
        val am = app.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = PendingIntent.getBroadcast(app, 7317, Intent(app, NightReceiver::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        am.cancel(pi)
        if (!processingOn(app) && !NightTrainer.auto(app)) return
        val (from, _) = window(app)
        val at = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, from / 60); set(Calendar.MINUTE, from % 60 + 7); set(Calendar.SECOND, 0)
            if (timeInMillis <= System.currentTimeMillis()) add(Calendar.DAY_OF_YEAR, 1)
        }.timeInMillis
        am.setInexactRepeating(AlarmManager.RTC_WAKEUP, at, AlarmManager.INTERVAL_DAY, pi)
    }

    /** Поставили на зарядку внутри окна, а обработки ещё не было — начать. */
    fun onCharging(c: Context) {
        val app = c.applicationContext
        try { AutoBackup.maybeRun(app) } catch (_: Exception) {}
        if ((processingOn(app) || NightTrainer.auto(app)) && inWindowNow(app) && !doneThisWindow(app) && !NightTrainer.running)
            NightTrainer.autoRun(app) {}
    }
}
