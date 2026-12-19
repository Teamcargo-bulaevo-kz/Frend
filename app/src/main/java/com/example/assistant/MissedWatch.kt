package com.example.assistant

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon

/**
 * Следит за перерывами: экран выключен → отметка; разблокировал после перерыва (по умолчанию от 30 минут) →
 * если пришло что-то важное, одно уведомление «Пока тебя не было: Telegram 4 (Мама, Работа)…» с кнопкой «Пересказать».
 * Работает, пока запущена фоновая служба (ContextMonitor). Тексты уведомлений берутся из памяти NotificationReader, на диск не пишутся.
 */
object MissedWatch {

    private const val CHANNEL = "missed"
    private const val NID = 7300
    const val ACTION_TELL = "com.example.assistant.missed.TELL"

    private fun prefs(c: Context) = c.getSharedPreferences("assistant_prefs", Context.MODE_PRIVATE)

    fun on(c: Context) = prefs(c).getBoolean("missed_on", true)
    fun setOn(c: Context, v: Boolean) = prefs(c).edit().putBoolean("missed_on", v).apply()
    fun minIdleMinutes(c: Context) = prefs(c).getInt("missed_idle_min", 30).coerceIn(5, 240)
    fun setMinIdle(c: Context, m: Int) = prefs(c).edit().putInt("missed_idle_min", m.coerceIn(5, 240)).apply()

    /** С какого времени был последний перерыв (0 — не было). */
    fun mark(c: Context) = prefs(c).getLong("missed_since", 0L)

    fun onScreenOff(c: Context) { prefs(c).edit().putLong("idle_from", System.currentTimeMillis()).apply() }

    fun onUserPresent(c: Context) {
        val app = c.applicationContext
        val p = prefs(app)
        val from = p.getLong("idle_from", 0L)
        if (from == 0L) return
        val now = System.currentTimeMillis()
        val idle = now - from
        p.edit().remove("idle_from").apply()
        if (idle < minIdleMinutes(app) * 60_000L) return
        p.edit().putLong("missed_since", from).putLong("missed_idle_ms", idle).apply()
        if (!on(app) || !NotificationReader.enabled(app)) return
        val groups = Missed.groups(NotificationReader.snapshot(), from)
        if (!Missed.worthNotifying(groups)) return
        notify(app, "Пока тебя не было ${Missed.duration(idle)}", Missed.short(groups))
    }

    /** Ответ на «что я пропустил». */
    fun summary(c: Context): String {
        val app = c.applicationContext
        if (!NotificationReader.enabled(app)) return "Чтобы пересказывать пропущенное, нужен доступ «Чтение уведомлений». Скажи «покажи разрешения»."
        val now = System.currentTimeMillis()
        val mark = mark(app)
        val since = Missed.since(mark, now)
        val idle = if (since == mark) prefs(app).getLong("missed_idle_ms", 0L).takeIf { it > 0 } else null
        try { (app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(NID) } catch (_: Exception) {}
        val text = Missed.summary(Missed.groups(NotificationReader.snapshot(), since), idle)
        return if (idle == null && mark == 0L) "$text\n(Считаю за последние 3 часа.)" else text
    }

    private fun notify(c: Context, title: String, text: String) {
        val nm = c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Что я пропустил", NotificationManager.IMPORTANCE_DEFAULT))
        val tell = PendingIntent.getBroadcast(c, NID, Intent(c, MissedReceiver::class.java).setAction(ACTION_TELL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val open = PendingIntent.getActivity(c, NID + 1, Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = Notification.Builder(c, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_email)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .addAction(Notification.Action.Builder(Icon.createWithResource(c, android.R.drawable.ic_lock_silent_mode_off), "🔊 Пересказать", tell).build())
            .build()
        try { nm.notify(NID, n) } catch (_: Exception) {}
    }
}

/** Кнопка «Пересказать» в уведомлении: ответ голосом и в чате. */
class MissedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != MissedWatch.ACTION_TELL) return
        AssistantRunner.process(context.applicationContext, "что я пропустил") {}
    }
}
