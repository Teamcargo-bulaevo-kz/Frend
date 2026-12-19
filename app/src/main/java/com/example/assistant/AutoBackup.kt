package com.example.assistant

import android.content.Context
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.concurrent.thread

/**
 * Автокопия выученного раз в неделю: когда телефон на зарядке (или заряд от 50%), в фоне, в папку «Резерв».
 * Старые копии не удаляются, если в настройках не выбрано «хранить последние 3/5» (тогда убираются только автокопии,
 * сделанные вручную копии не трогаются никогда). Чистая часть ([due], [toPrune]) проверяется тестами.
 */
object AutoBackup {

    const val PREFIX = "frend-auto-"
    const val WEEK_MS = 7 * 24 * 3_600_000L
    /** Варианты «сколько хранить»: 0 — все. */
    val keepOptions = listOf(0, 3, 5, 10)

    // ---------------------------------------------------------------- чистая логика

    fun due(on: Boolean, last: Long, now: Long, charging: Boolean, battery: Int): Boolean =
        on && now - last >= WEEK_MS && (charging || battery >= 50)

    /** Какие автокопии лишние при «хранить последние keep» (0 — ничего не удалять). Ручные копии не входят. */
    fun toPrune(names: List<String>, keep: Int): List<String> {
        if (keep <= 0) return emptyList()
        val auto = names.filter { it.startsWith(PREFIX) && it.endsWith(".zip") }.sorted()
        return if (auto.size <= keep) emptyList() else auto.dropLast(keep)
    }

    fun keepTitle(k: Int) = if (k == 0) "все" else "последние $k"

    // ---------------------------------------------------------------- телефон

    private fun prefs(c: Context) = c.getSharedPreferences("assistant_prefs", Context.MODE_PRIVATE)
    fun on(c: Context) = prefs(c).getBoolean("autobackup_on", false)
    fun setOn(c: Context, v: Boolean) { prefs(c).edit().putBoolean("autobackup_on", v).apply(); if (v) maybeRun(c) }
    fun keep(c: Context) = prefs(c).getInt("autobackup_keep", 0).takeIf { it in keepOptions } ?: 0
    fun setKeep(c: Context, k: Int) = prefs(c).edit().putInt("autobackup_keep", k).apply()
    fun last(c: Context) = prefs(c).getLong("autobackup_last", 0L)
    fun where(c: Context): String = try { Backup.outDir(c).let { it.parentFile?.name + "/" + it.name } } catch (_: Exception) { "Резерв" }

    fun copies(c: Context): List<File> = try {
        Backup.outDir(c).listFiles()?.filter { it.isFile && it.name.endsWith(".zip") }?.sortedByDescending { it.lastModified() } ?: emptyList()
    } catch (_: Exception) { emptyList() }

    @Volatile private var running = false

    /** Пора — сделать копию в фоне. Вызывается при старте приложения и при подключении зарядки. */
    fun maybeRun(c: Context) {
        val app = c.applicationContext
        val (battery, charging) = try { PowerMode.battery(app) } catch (_: Exception) { 0 to false }
        if (running || !due(on(app), last(app), System.currentTimeMillis(), charging, battery)) return
        running = true
        thread(name = "autobackup") {
            try {
                runBlocking { Backup.export(app, PREFIX) }
                prefs(app).edit().putLong("autobackup_last", System.currentTimeMillis()).apply()
                val dir = Backup.outDir(app)
                toPrune(dir.list()?.toList() ?: emptyList(), keep(app)).forEach { File(dir, it).delete() }
            } catch (_: Exception) {
            } finally { running = false }
        }
    }
}
