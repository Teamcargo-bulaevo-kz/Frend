package com.example.assistant

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager

/**
 * Учится на твоих действиях без команд: какие приложения ты открываешь и когда (из статистики использования Android).
 * Только названия обычных приложений с ярлыком; банки и чувствительное, сам ассистент и рабочий стол пропускаются.
 * Одно и то же приложение записывается не чаще раза в 30 минут.
 */
object ActionWatcher {

    /** Чистая логика: из пар (время, пакет) оставить открытия не чаще раза в [gapMs] на пакет. */
    fun dedupe(opens: List<Pair<Long, String>>, lastSeen: Map<String, Long>, gapMs: Long = 30 * 60_000L): List<Pair<Long, String>> {
        val seen = HashMap(lastSeen)
        val out = ArrayList<Pair<Long, String>>()
        for ((at, pkg) in opens.sortedBy { it.first }) {
            val prev = seen[pkg]
            if (prev != null && at - prev < gapMs) continue
            seen[pkg] = at; out += at to pkg
        }
        return out
    }

    private val lastSeen = HashMap<String, Long>()
    @Volatile private var home: String? = null
    private val labels = HashMap<String, String>()

    fun homePackage(c: Context): String = home ?: try {
        c.packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), PackageManager.MATCH_DEFAULT_ONLY)
            ?.activityInfo?.packageName.orEmpty()
    } catch (_: Exception) { "" }.also { home = it }

    fun label(c: Context, pkg: String): String = synchronized(labels) {
        labels.getOrPut(pkg) {
            try { c.packageManager.getApplicationLabel(c.packageManager.getApplicationInfo(pkg, 0)).toString() } catch (_: Exception) { pkg }
        }
    }

    private fun launchable(c: Context, pkg: String): Boolean = try { c.packageManager.getLaunchIntentForPackage(pkg) != null } catch (_: Exception) { false }

    /** Просмотреть открытия приложений с прошлого раза (не дальше 6 часов назад). Возвращает, сколько записал. */
    @Synchronized
    fun scan(c: Context): Int {
        val app = c.applicationContext
        if (!Observations.enabled(app)) return 0
        val p = app.getSharedPreferences("assistant_prefs", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val from = maxOf(p.getLong("watch_last", 0L), now - 6 * 3_600_000L)
        val opens = ArrayList<Pair<Long, String>>()
        try {
            val usm = app.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
            val ev = usm.queryEvents(from, now)
            val e = UsageEvents.Event()
            val skip = setOf(app.packageName, "com.android.systemui", homePackage(app))
            while (ev.hasNextEvent()) {
                ev.getNextEvent(e)
                @Suppress("DEPRECATION")
                if (e.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND && e.packageName !in skip) opens += e.timeStamp to e.packageName
            }
        } catch (_: Exception) { return 0 }
        p.edit().putLong("watch_last", now).apply()
        var n = 0
        for ((at, pkg) in dedupe(opens, lastSeen)) {
            lastSeen[pkg] = at
            if (!launchable(app, pkg)) continue
            val l = label(app, pkg)
            if (AppCatalog.isSensitive(app, pkg, l)) continue
            if (Observations.add(app, "app", l, at)) n++
        }
        return n
    }
}
