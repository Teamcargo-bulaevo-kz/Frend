package com.example.assistant

import android.app.AlarmManager
import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

/**
 * Проверка и выдача доступов из [Access] на телефоне: выдано ли, какой системный запрос показать
 * или какой экран настроек открыть, и как выдать через Shizuku без нажатий.
 */
object AccessCheck {

    /** Обычные разрешения (системный запрос «Разрешить?») для доступа. */
    fun runtimePerms(id: String): List<String> = when (id) {
        "mic" -> listOf("android.permission.RECORD_AUDIO")
        "notify" -> if (Build.VERSION.SDK_INT >= 33) listOf("android.permission.POST_NOTIFICATIONS") else emptyList()
        "contacts" -> listOf("android.permission.READ_CONTACTS")
        "phone" -> listOf("android.permission.CALL_PHONE", "android.permission.READ_PHONE_STATE")
        "sms" -> listOf("android.permission.SEND_SMS")
        "media" -> if (Build.VERSION.SDK_INT >= 33)
            listOf("android.permission.READ_MEDIA_AUDIO", "android.permission.READ_MEDIA_IMAGES", "android.permission.READ_MEDIA_VIDEO")
        else listOf("android.permission.READ_EXTERNAL_STORAGE")
        "camera" -> listOf("android.permission.CAMERA")
        "calendar" -> listOf("android.permission.READ_CALENDAR", "android.permission.WRITE_CALENDAR")
        "bluetooth" -> if (Build.VERSION.SDK_INT >= 31) listOf("android.permission.BLUETOOTH_CONNECT") else emptyList()
        "location" -> listOf("android.permission.ACCESS_FINE_LOCATION", "android.permission.ACCESS_COARSE_LOCATION")
        "location_bg" -> if (Build.VERSION.SDK_INT >= 29) listOf("android.permission.ACCESS_BACKGROUND_LOCATION") else emptyList()
        "files" -> if (Build.VERSION.SDK_INT < 30) listOf("android.permission.READ_EXTERNAL_STORAGE") else emptyList()
        else -> emptyList()
    }

    private fun has(c: Context, perm: String) = ContextCompat.checkSelfPermission(c, perm) == PackageManager.PERMISSION_GRANTED

    private fun appOpAllowed(c: Context, op: String): Boolean = try {
        val ops = c.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        @Suppress("DEPRECATION")
        val mode = if (Build.VERSION.SDK_INT >= 29) ops.unsafeCheckOpNoThrow(op, Process.myUid(), c.packageName)
        else ops.checkOpNoThrow(op, Process.myUid(), c.packageName)
        mode == AppOpsManager.MODE_ALLOWED
    } catch (_: Exception) { false }

    private fun accessibilityOn(c: Context): Boolean {
        if (AssistantAccessibilityService.instance != null) return true
        val flat = Settings.Secure.getString(c.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
        return flat.split(':').any { it.startsWith(c.packageName + "/", ignoreCase = true) }
    }

    fun granted(c: Context, id: String): Boolean = try {
        when (id) {
            "accessibility" -> accessibilityOn(c)
            "notif_read" -> NotificationReader.enabled(c)
            "notify" -> NotificationManagerCompat.from(c).areNotificationsEnabled() && runtimePerms(id).all { has(c, it) }
            "files" -> if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager() else runtimePerms(id).all { has(c, it) }
            "usage" -> appOpAllowed(c, AppOpsManager.OPSTR_GET_USAGE_STATS)
            "overlay" -> Settings.canDrawOverlays(c)
            "write_settings" -> Settings.System.canWrite(c)
            "alarms" -> Build.VERSION.SDK_INT < 31 || (c.getSystemService(Context.ALARM_SERVICE) as AlarmManager).canScheduleExactAlarms()
            "battery" -> (c.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(c.packageName)
            "secure" -> has(c, "android.permission.WRITE_SECURE_SETTINGS")
            // В фоне имеет смысл только вместе с обычной геопозицией
            "location_bg" -> granted(c, "location") && runtimePerms(id).all { has(c, it) }
            else -> runtimePerms(id).all { has(c, it) }
        }
    } catch (_: Exception) { false }

    /** Ид всех выданных доступов. */
    fun grantedSet(c: Context): Set<String> = Access.items.map { it.id }.filter { granted(c, it) }.toSet()

    /** Доступ выдаётся экраном настроек (а не системным окошком «Разрешить?»). */
    fun bySettings(id: String): Boolean = id in setOf("accessibility", "notif_read", "usage", "overlay", "write_settings", "alarms", "battery") ||
        (id == "files" && Build.VERSION.SDK_INT >= 30) ||
        // Android 11+: «Разрешить всегда» выбирается только на странице разрешения приложения
        (id == "location_bg" && Build.VERSION.SDK_INT >= 30)

    /** Экран настроек, где пользователь включает доступ сам. */
    fun settingsIntent(c: Context, id: String): Intent {
        val pkg = Uri.parse("package:${c.packageName}")
        val i = when (id) {
            "accessibility" -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            "notif_read" -> Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            "usage" -> Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
            "overlay" -> Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, pkg)
            "write_settings" -> Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, pkg)
            "files" -> if (Build.VERSION.SDK_INT >= 30) Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, pkg) else appDetails(pkg)
            "alarms" -> if (Build.VERSION.SDK_INT >= 31) Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, pkg) else appDetails(pkg)
            "battery" -> Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            "notify" -> if (Build.VERSION.SDK_INT >= 26) Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, c.packageName) else appDetails(pkg)
            else -> appDetails(pkg)
        }
        // Экран может отсутствовать на прошивке: тогда — страница приложения
        return if (i.resolveActivity(c.packageManager) != null) i else appDetails(pkg)
    }

    private fun appDetails(pkg: Uri) = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg)

    /** Команды Shizuku для доступа (все из белого списка [ShellPolicy]). */
    fun shizukuCommands(c: Context, id: String): List<String> {
        val p = c.packageName
        fun op(name: String) = listOf("appops set $p $name allow")
        return when (id) {
            "files" -> if (Build.VERSION.SDK_INT >= 30) op("MANAGE_EXTERNAL_STORAGE") else runtimePerms(id).map { "pm grant $p $it" }
            "usage" -> op("GET_USAGE_STATS")
            "overlay" -> op("SYSTEM_ALERT_WINDOW")
            "write_settings" -> op("WRITE_SETTINGS")
            "alarms" -> if (Build.VERSION.SDK_INT >= 31) op("SCHEDULE_EXACT_ALARM") else emptyList()
            "battery" -> listOf("cmd deviceidle whitelist +$p")
            "notif_read" -> listOf("cmd notification allow_listener $p/${NotificationReader::class.java.name}")
            "secure" -> listOf("pm grant $p android.permission.WRITE_SECURE_SETTINGS")
            "location_bg" -> (runtimePerms("location") + runtimePerms(id)).map { "pm grant $p $it" }
            else -> runtimePerms(id).map { "pm grant $p $it" }
        }
    }

    fun shizukuReady(c: Context) = try { ShizukuShell.state(c) == ShizukuState.READY } catch (_: Throwable) { false }

    /** Выдать через Shizuku. Блокирующий: вызывать не с главного потока. */
    fun grantByShizuku(c: Context, id: String): Boolean {
        val app = c.applicationContext
        if (!Shell.available(app)) return false
        if (id == "accessibility") return ShizukuPower.enableAccessibility(app).ok || granted(app, id)
        shizukuCommands(app, id).forEach { cmd -> try { Shell.control(app, cmd) } catch (_: Exception) {} }
        return granted(app, id)
    }
}
