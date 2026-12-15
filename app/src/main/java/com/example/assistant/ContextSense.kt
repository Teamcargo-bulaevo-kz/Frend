package com.example.assistant

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.BatteryManager

/**
 * Где я и что вокруг: сеть (домашний Wi-Fi по имени), Bluetooth-устройство (машина, колонка), наушники,
 * зарядка и приложение, открытое перед ассистентом. Нужно, чтобы понимать просьбу по обстановке
 * («сделай погромче» в машине и дома — разное) и учиться ситуационным привычкам.
 * Всё остаётся на телефоне. Имя Wi-Fi Android отдаёт только с разрешением на местоположение.
 */
object ContextSense {

    data class Snapshot(
        val net: String = "",          // wifi | mobile | offline
        val ssid: String = "",
        val bt: String = "",           // имя Bluetooth-устройства вывода звука
        val headphones: Boolean = false,
        val charging: Boolean = false,
        val app: String = ""           // приложение, открытое перед ассистентом
    )

    // ---------------------------------------------------------------- чистая логика

    /** Место: Bluetooth-устройство (машина) важнее сети, домашний Wi-Fi по имени важнее «просто Wi-Fi». */
    fun place(s: Snapshot): String = when {
        s.bt.isNotBlank() -> "bt:${s.bt}"
        s.ssid.isNotBlank() -> "wifi:${s.ssid}"
        else -> s.net
    }

    /** Короткая метка обстановки для эпизода опыта: «wifi:Дом;hp;chg;app:YouTube». Первая часть — место. */
    fun tag(s: Snapshot): String = listOfNotNull(
        place(s).ifBlank { null },
        if (s.headphones) "hp" else null,
        if (s.charging) "chg" else null,
        s.app.takeIf { it.isNotBlank() }?.let { "app:${it.take(30)}" }
    ).joinToString(";")

    fun placeOf(tag: String): String = tag.substringBefore(';').takeIf { !it.startsWith("app:") && it != "hp" && it != "chg" }.orEmpty()

    fun appOf(tag: String): String = tag.split(';').firstOrNull { it.startsWith("app:") }?.removePrefix("app:").orEmpty()

    /** «в машине (Bluetooth «Car Kit»)», «дома в Wi-Fi «Дом»», … */
    fun placeWords(place: String): String = when {
        place.startsWith("bt:") -> "подключено Bluetooth-устройство «${place.removePrefix("bt:")}»"
        place.startsWith("wifi:") -> "в сети Wi-Fi «${place.removePrefix("wifi:")}»"
        place == "wifi" -> "в сети Wi-Fi"
        place == "mobile" -> "на мобильном интернете"
        place == "offline" -> "без интернета"
        else -> ""
    }

    /** Обстановка словами — для модели и экрана «Опыт». */
    fun describe(s: Snapshot): String = listOfNotNull(
        placeWords(place(s)).ifBlank { null },
        if (s.bt.isNotBlank() && s.ssid.isNotBlank()) "Wi-Fi «${s.ssid}»" else null,
        if (s.headphones) "наушники подключены" else null,
        if (s.charging) "телефон на зарядке" else null,
        s.app.takeIf { it.isNotBlank() }?.let { "перед ассистентом было открыто «$it»" }
    ).joinToString(", ")

    /** Подсказка модели: что сейчас вокруг, чтобы «это», «погромче», «закрой» понимать по обстановке. */
    fun hintText(s: Snapshot): String? {
        val d = describe(s)
        if (d.isBlank()) return null
        return "СЕЙЧАС: $d. Учитывай обстановку: «это», «его», «закрой», «погромче» обычно относятся к открытому приложению " +
            "или подключённому устройству. Не меняй сеть и Bluetooth без прямой просьбы."
    }

    fun cleanSsid(raw: String?): String {
        val s = raw.orEmpty().trim().removeSurrounding("\"")
        return if (s.isBlank() || s.equals("<unknown ssid>", true) || s == "0x") "" else s.take(40)
    }

    // ---------------------------------------------------------------- телефон

    @Volatile private var cached: Pair<Long, Snapshot>? = null

    /** Снимок обстановки (кэш 20 секунд: дёшево вызывать на каждую просьбу). */
    fun current(c: Context): Snapshot {
        cached?.let { if (System.currentTimeMillis() - it.first < 20_000) return it.second }
        val s = try { read(c.applicationContext) } catch (_: Exception) { Snapshot() }
        cached = System.currentTimeMillis() to s
        return s
    }

    fun invalidate() { cached = null }

    private fun read(c: Context): Snapshot {
        var net = "offline"; var ssid = ""
        try {
            val cm = c.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)
            if (caps != null) net = when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile"
                else -> "other"
            }
            if (net == "wifi") {
                val wm = c.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                @Suppress("DEPRECATION")
                ssid = cleanSsid(wm.connectionInfo?.ssid)
            }
        } catch (_: Exception) {}
        var bt = ""; var hp = false
        try {
            val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            for (d in am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                when (d.type) {
                    AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET -> hp = true
                    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> if (bt.isBlank()) bt = d.productName?.toString().orEmpty().trim().take(40)
                }
            }
        } catch (_: Exception) {}
        val charging = try {
            (c.getSystemService(Context.BATTERY_SERVICE) as BatteryManager).isCharging
        } catch (_: Exception) {
            try {
                val i = c.registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                (i?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
            } catch (_: Exception) { false }
        }
        return Snapshot(net, ssid, bt, hp, charging, lastApp(c))
    }

    /** Последнее приложение, открытое до ассистента (за 15 минут), если дан доступ к статистике использования. */
    private fun lastApp(c: Context): String {
        return try {
            val usm = c.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
            val now = System.currentTimeMillis()
            val ev = usm.queryEvents(now - 15 * 60_000L, now)
            val e = UsageEvents.Event()
            var pkg = ""
            val skip = setOf(c.packageName, "com.android.systemui", ActionWatcher.homePackage(c))
            while (ev.hasNextEvent()) {
                ev.getNextEvent(e)
                @Suppress("DEPRECATION")
                if (e.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND && e.packageName !in skip) pkg = e.packageName
            }
            if (pkg.isBlank()) "" else ActionWatcher.label(c, pkg)
        } catch (_: Exception) { "" }
    }
}
