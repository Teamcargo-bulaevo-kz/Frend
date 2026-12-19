package com.example.assistant

import android.content.Context
import android.os.Build
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Журнал падений: при сбое причина пишется в файл (на телефоне, никуда не отправляется),
 * при следующем запуске чат предлагает скопировать отчёт. Последние 5 падений входят в «Отчёт для разработчика».
 */
object CrashLog {

    private fun unseen(c: Context) = File(c.filesDir, "last_crash.txt")
    private fun history(c: Context) = File(c.filesDir, "crash_history.txt")

    fun install(c: Context) {
        val app = c.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            try { write(app, thread.name, e) } catch (_: Throwable) {}
            previous?.uncaughtException(thread, e)
        }
    }

    private fun write(c: Context, thread: String, e: Throwable) {
        val sw = java.io.StringWriter()
        e.printStackTrace(java.io.PrintWriter(sw))
        val text = buildString {
            append(SimpleDateFormat("dd.MM.yyyy HH:mm:ss", Locale.ROOT).format(Date()))
            append(" · Assistant ").append(BuildConfig.VERSION_NAME)
            append(" · ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append(", Android ").append(Build.VERSION.RELEASE)
            append(" · поток ").append(thread).append('\n')
            append(sw.toString().take(6000))
        }
        unseen(c).writeText(text)
        // История: последние 5 падений
        val old = try { history(c).takeIf { it.exists() }?.readText().orEmpty() } catch (_: Exception) { "" }
        val parts = (listOf(text) + old.split(SEP).filter { it.isNotBlank() }).take(5)
        history(c).writeText(parts.joinToString(SEP))
    }

    private const val SEP = "\n\n=====\n\n"

    /** Падение, о котором ещё не сказали пользователю. */
    fun pending(c: Context): String? = try { unseen(c).takeIf { it.exists() }?.readText()?.takeIf { it.isNotBlank() } } catch (_: Exception) { null }

    fun markSeen(c: Context) { try { unseen(c).delete() } catch (_: Exception) {} }

    fun recent(c: Context): String = try { history(c).takeIf { it.exists() }?.readText().orEmpty() } catch (_: Exception) { "" }

    /** Коротко: первая строка причины («IllegalStateException: …» и где). */
    fun headline(text: String): String {
        val lines = text.lines()
        val cause = lines.drop(1).firstOrNull { it.isNotBlank() }?.trim().orEmpty()
        val at = lines.firstOrNull { it.trim().startsWith("at com.example.assistant") }?.trim()?.removePrefix("at com.example.assistant.").orEmpty()
        return (cause.take(160) + if (at.isNotBlank()) "\n($at)" else "").trim()
    }
}
