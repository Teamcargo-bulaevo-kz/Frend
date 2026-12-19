package com.example.assistant

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.Icon
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.concurrent.thread

/**
 * Ситуации: «когда подключается машина — включи навигатор», «пришёл домой — включи музыку на колонке».
 * Правило — событие + команда + режим: auto (делаю сам), ask (спрашиваю уведомлением), off.
 * Правила задаёшь ты (экран «Опыт» или голосом) или я предлагаю их сам, когда вижу привычку:
 * уведомление «Обычно после … ты просишь …. Сделать?» с кнопками «Сделать», «Всегда сам», «Не предлагать».
 */
object Situations {

    data class Rule(val id: String, val event: String, val command: String, val mode: String)

    const val ACTION_DO = "com.example.assistant.situation.DO"
    const val ACTION_ALWAYS = "com.example.assistant.situation.ALWAYS"
    const val ACTION_NEVER = "com.example.assistant.situation.NEVER"
    private const val CHANNEL = "situations"

    // ---------------------------------------------------------------- чистая логика

    /** Что делать при событии: правила пользователя важнее; привычку предлагаем, если её не отклоняли и правила нет. */
    fun decide(event: String, rules: List<Rule>, habits: List<Observations.SitHabit>, declined: Set<String>, minP: Double = 0.6): List<Pair<String, String>> {
        val own = rules.filter { it.event == event && it.mode != "off" }
        if (own.isNotEmpty()) return own.map { it.command to it.mode }
        val covered = rules.filter { it.event == event }.map { TextMatch.normalize(it.command) }.toSet()
        return habits.filter { it.event == event && it.p >= minP && "${it.event}|${TextMatch.normalize(it.command)}" !in declined && TextMatch.normalize(it.command) !in covered }
            .take(1).map { it.command to "suggest" }
    }

    fun toJson(list: List<Rule>) = JSONArray().apply { list.forEach { put(JSONObject().put("id", it.id).put("e", it.event).put("c", it.command).put("m", it.mode)) } }
    fun parse(a: JSONArray) = (0 until a.length()).map { a.getJSONObject(it) }.map { Rule(it.optString("id"), it.optString("e"), it.optString("c"), it.optString("m", "ask")) }

    // ---------------------------------------------------------------- хранение

    private fun file(c: Context) = File(OfflineBrain.dataDir(c), "ситуации.json")
    private fun prefs(c: Context) = c.getSharedPreferences("assistant_prefs", Context.MODE_PRIVATE)

    @Synchronized
    fun rules(c: Context): List<Rule> = try { parse(JSONArray(file(c).readText())) } catch (_: Exception) { emptyList() }

    @Synchronized
    fun save(c: Context, list: List<Rule>) { try { file(c).writeText(toJson(list).toString(1)) } catch (_: Exception) {} }

    fun add(c: Context, event: String, command: String, mode: String) {
        val list = rules(c).filterNot { it.event == event && TextMatch.normalize(it.command) == TextMatch.normalize(command) }
        save(c, list + Rule(System.currentTimeMillis().toString(36), event, command.trim(), mode))
    }

    fun setMode(c: Context, id: String, mode: String) = save(c, rules(c).map { if (it.id == id) it.copy(mode = mode) else it })
    fun remove(c: Context, id: String) = save(c, rules(c).filterNot { it.id == id })

    fun declined(c: Context): Set<String> = prefs(c).getStringSet("sit_declined", emptySet()).orEmpty()
    fun decline(c: Context, event: String, command: String) {
        prefs(c).edit().putStringSet("sit_declined", declined(c) + "$event|${TextMatch.normalize(command)}").apply()
    }

    fun on(c: Context) = prefs(c).getBoolean("situations_on", true)

    // ---------------------------------------------------------------- событие

    /** Событие произошло: записать, посмотреть, что ты делал раньше, и сделать/спросить. */
    fun onEvent(c: Context, event: String) {
        val app = c.applicationContext
        ContextSense.invalidate()
        if (!Observations.add(app, "event", event)) return
        try { ActionWatcher.scan(app) } catch (_: Exception) {}
        if (!on(app)) return
        val todo = decide(event, rules(app), try { Observations.habits(app) } catch (_: Exception) { emptyList() }, declined(app))
        for ((command, mode) in todo) when (mode) {
            "auto" -> Handler(Looper.getMainLooper()).post { AssistantRunner.process(app, command) {} }
            "ask" -> notify(app, event, command, "${Observations.eventWords(event).replaceFirstChar { it.uppercase() }}. Сделать «$command»?", false)
            "suggest" -> notify(app, event, command, "Обычно, когда ${Observations.eventWords(event)}, ты просишь «$command». Сделать?", true)
        }
    }

    private fun notify(c: Context, event: String, command: String, text: String, offerRule: Boolean) {
        val nm = c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Ситуации и привычки", NotificationManager.IMPORTANCE_DEFAULT))
        val id = (event + command).hashCode() and 0xffff
        fun pi(action: String, code: Int) = PendingIntent.getBroadcast(c, id * 4 + code,
            Intent(c, SituationReceiver::class.java).setAction(action).putExtra("event", event).putExtra("command", command).putExtra("nid", 5000 + id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        fun act(title: String, p: PendingIntent) = Notification.Action.Builder(Icon.createWithResource(c, android.R.drawable.ic_menu_send), title, p).build()
        val b = Notification.Builder(c, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle("Ситуация")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .addAction(act("Сделать", pi(ACTION_DO, 0)))
        if (offerRule) b.addAction(act("Всегда сам", pi(ACTION_ALWAYS, 1))).addAction(act("Не предлагать", pi(ACTION_NEVER, 2)))
        try { nm.notify(5000 + id, b.build()) } catch (_: Exception) {}
    }
}

/** Кнопки уведомления ситуации. */
class SituationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val event = intent.getStringExtra("event").orEmpty()
        val command = intent.getStringExtra("command").orEmpty()
        (app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(intent.getIntExtra("nid", 0))
        if (command.isBlank()) return
        when (intent.action) {
            Situations.ACTION_DO -> AssistantRunner.process(app, command) {}
            Situations.ACTION_ALWAYS -> { Situations.add(app, event, command, "auto"); AssistantRunner.process(app, command) {} }
            Situations.ACTION_NEVER -> Situations.decline(app, event, command)
        }
    }
}

/**
 * Слушает события телефона, пока работает фоновая служба: Bluetooth, наушники, зарядка, Wi-Fi, будильник.
 * Раз в 10 минут смотрит, какие приложения ты открывал (статистика использования).
 */
class ContextMonitor : BroadcastReceiver() {

    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var wifi: String? = null
    private lateinit var appCtx: Context

    private var lastScan = 0L

    /** Раз в 10 минут проверяю, пора ли смотреть приложения: по режиму питания раз в 10/20 минут или не смотреть вовсе. */
    private val tick = object : Runnable {
        override fun run() {
            val every = PowerMode.scanMinutes(PowerMode.current(appCtx))
            if (every > 0 && System.currentTimeMillis() - lastScan >= every * 60_000L - 30_000L) {
                lastScan = System.currentTimeMillis()
                thread { try { ActionWatcher.scan(appCtx) } catch (_: Exception) {} }
            }
            // Места: пришёл или ушёл (сам решает, как часто смотреть геопозицию)
            thread { try { Places.tick(appCtx) } catch (_: Exception) {} }
            handler.postDelayed(this, 10 * 60_000L)
        }
    }

    fun register(c: Context) {
        appCtx = c.applicationContext
        val f = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED); addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(Intent.ACTION_HEADSET_PLUG)
            addAction(Intent.ACTION_POWER_CONNECTED); addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION)
            addAction(android.app.AlarmManager.ACTION_NEXT_ALARM_CLOCK_CHANGED)
            addAction(Intent.ACTION_BATTERY_LOW); addAction(Intent.ACTION_BATTERY_OKAY)
            // Перерыв: экран выключен → разблокирован («что я пропустил»)
            addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_USER_PRESENT)
        }
        if (Build.VERSION.SDK_INT >= 33) c.registerReceiver(this, f, Context.RECEIVER_NOT_EXPORTED) else c.registerReceiver(this, f)
        wifi = wifiName(appCtx)
        handler.postDelayed(tick, 60_000L)
    }

    fun unregister(c: Context) {
        handler.removeCallbacks(tick)
        try { c.unregisterReceiver(this) } catch (_: Exception) {}
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (isInitialStickyBroadcast) return
        val app = context.applicationContext
        val pending = goAsync()
        thread {
            try { handle(app, intent) } catch (_: Exception) {} finally { pending.finish() }
        }
    }

    /** Имя сети; без разрешения на местоположение Android его не даёт — тогда просто «Wi-Fi». */
    private fun wifiName(c: Context): String = ContextSense.current(c).let { if (it.ssid.isNotBlank()) it.ssid else if (it.net == "wifi") "Wi-Fi" else "" }

    private fun handle(app: Context, intent: Intent) {
        when (intent.action) {
            BluetoothDevice.ACTION_ACL_CONNECTED, BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                val name = try {
                    @Suppress("DEPRECATION") val d: BluetoothDevice? = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                    d?.name
                } catch (_: SecurityException) { null }.orEmpty().ifBlank { "устройство" }
                Situations.onEvent(app, (if (intent.action == BluetoothDevice.ACTION_ACL_CONNECTED) "bt_on:" else "bt_off:") + name.take(40))
            }
            Intent.ACTION_HEADSET_PLUG -> Situations.onEvent(app, if (intent.getIntExtra("state", 0) == 1) "hp_on" else "hp_off")
            Intent.ACTION_POWER_CONNECTED -> {
                Situations.onEvent(app, "charge_on")
                Thread.sleep(2000) // статус зарядки обновляется не сразу
                handler.post { PowerMode.apply(app); PowerMode.onCharging(app) }
            }
            Intent.ACTION_POWER_DISCONNECTED -> { Situations.onEvent(app, "charge_off"); Thread.sleep(2000); handler.post { PowerMode.apply(app) } }
            Intent.ACTION_BATTERY_LOW, Intent.ACTION_BATTERY_OKAY -> handler.post { PowerMode.apply(app) }
            Intent.ACTION_SCREEN_OFF -> MissedWatch.onScreenOff(app)
            Intent.ACTION_USER_PRESENT -> MissedWatch.onUserPresent(app)
            WifiManager.NETWORK_STATE_CHANGED_ACTION -> {
                Thread.sleep(1500) // имя сети появляется не сразу
                ContextSense.invalidate()
                val now = wifiName(app)
                val before = wifi
                if (now == before) return
                wifi = now
                if (now.isNotBlank()) { Situations.onEvent(app, "wifi_on:$now"); try { Places.onWifi(app, now) } catch (_: Exception) {} }
                else if (!before.isNullOrBlank()) { Situations.onEvent(app, "wifi_off:$before"); try { Places.tick(app, force = true) } catch (_: Exception) {} }
            }
            android.app.AlarmManager.ACTION_NEXT_ALARM_CLOCK_CHANGED -> {
                val next = (app.getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager).nextAlarmClock ?: return
                val cal = java.util.Calendar.getInstance().apply { timeInMillis = next.triggerTime }
                Observations.add(app, "alarm", "%d:%02d".format(cal.get(java.util.Calendar.HOUR_OF_DAY), cal.get(java.util.Calendar.MINUTE)))
            }
        }
    }
}
