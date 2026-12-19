package com.example.assistant

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews

/**
 * Виджет на рабочий стол: «Сказать», «Чат», «Книга» (продолжить вслух с места остановки), «Волна» (Моя волна).
 * Верхняя строка показывает, что играет или читается.
 */
class FrendWidget : AppWidgetProvider() {

    companion object {
        private const val ACTION_BOOK = "com.example.assistant.widget.BOOK"
        private const val ACTION_WAVE = "com.example.assistant.widget.WAVE"

        /** Обновить все виджеты (после смены музыки или книги — по желанию вызывающего). */
        fun refresh(c: Context) {
            try {
                val m = AppWidgetManager.getInstance(c)
                val ids = m.getAppWidgetIds(ComponentName(c, FrendWidget::class.java))
                if (ids.isNotEmpty()) ids.forEach { m.updateAppWidget(it, views(c)) }
            } catch (_: Exception) {}
        }

        private fun views(c: Context): RemoteViews {
            val v = RemoteViews(c.packageName, R.layout.widget_frend)
            fun act(code: Int, cls: Class<*>) = PendingIntent.getActivity(c, code, Intent(c, cls).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            fun brd(code: Int, action: String) = PendingIntent.getBroadcast(c, code, Intent(c, FrendWidget::class.java).setAction(action),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            v.setOnClickPendingIntent(R.id.widget_voice, act(11, VoiceActivity::class.java))
            v.setOnClickPendingIntent(R.id.widget_chat, act(12, MainActivity::class.java))
            // Книг ещё нет: сразу экран книг (из приёмника Android 10+ не даёт открыть окно, кнопка «молчала» бы)
            val noBook = !BookReadService.active && BookLibrary.last(c) == null
            v.setOnClickPendingIntent(R.id.widget_book, if (noBook) act(13, BooksActivity::class.java) else brd(13, ACTION_BOOK))
            v.setOnClickPendingIntent(R.id.widget_wave, brd(14, ACTION_WAVE))
            v.setOnClickPendingIntent(R.id.widget_line, act(15, HomeActivity::class.java))
            val line = when {
                BookReadService.reading -> BookLibrary.entry(c, BookReadService.bookId)?.let { "📖 ${it.title}" }
                PlayerState.playing -> PlayerState.track?.let { "🎵 ${it.title} · ${it.artist}" }
                else -> null
            } ?: BookLibrary.last(c)?.takeIf { it.openedAt > 0 }?.let { "Книга: ${it.title}, глава ${it.chapter + 1}" } ?: "Frend"
            v.setTextViewText(R.id.widget_line, line)
            v.setTextViewText(R.id.widget_book, if (BookReadService.reading) "⏸\nКнига" else "📖\nКнига")
            return v
        }
    }

    override fun onUpdate(c: Context, m: AppWidgetManager, ids: IntArray) {
        ids.forEach { m.updateAppWidget(it, views(c)) }
    }

    override fun onReceive(c: Context, intent: Intent) {
        super.onReceive(c, intent)
        when (intent.action) {
            ACTION_BOOK -> {
                when {
                    BookReadService.reading -> BookReadService.pause(c)
                    BookReadService.active -> BookReadService.resume(c)
                    else -> {
                        val e = BookLibrary.last(c)
                        if (e != null) BookReadService.start(c, e.id)
                        else try { c.startActivity(Intent(c, BooksActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
                    }
                }
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ refresh(c) }, 800)
            }
            ACTION_WAVE -> {
                if (PlayerState.playing) try { MusicService.instance?.togglePlay() } catch (_: Exception) {}
                else AssistantRunner.process(c.applicationContext, "включи мою волну") { }
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ refresh(c) }, 1500)
            }
        }
    }
}
