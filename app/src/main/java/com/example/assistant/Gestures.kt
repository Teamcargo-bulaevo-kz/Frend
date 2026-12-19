package com.example.assistant

import android.content.Context
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.PowerManager

/**
 * Жесты телефоном (включаются в «Меню → Жесты», по умолчанию выключены, чтобы не тратить заряд):
 *  - встряхнуть при включённом экране — Frend слушает команду;
 *  - положить экраном вниз — тишина: пауза музыки и книги, Frend замолкает.
 * Датчик слушает фоновая служба быстрого доступа.
 */
object Gestures {

    private const val PREFS = "gestures"
    fun shakeOn(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("shake", false)
    fun flipOn(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("flip", false)
    fun set(c: Context, shake: Boolean, flip: Boolean) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("shake", shake).putBoolean("flip", flip).apply()
        refresh(c)
        if (shake || flip) AssistantService.start(c)
    }

    @Volatile private var listener: SensorEventListener? = null
    @Volatile private var host: Context? = null

    /** Вызывается службой при старте и после смены настроек. */
    @Synchronized fun attach(c: Context) {
        detach()
        val app = c.applicationContext
        val shake = shakeOn(app); val flip = flipOn(app)
        if (!shake && !flip) return
        val sm = app.getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return
        val acc = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
        val shakeDet = GestureModel.Shake()
        val flipDet = GestureModel.Flip()
        val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        val l = object : SensorEventListener {
            override fun onSensorChanged(e: SensorEvent) {
                val t = System.currentTimeMillis()
                val (x, y, z) = Triple(e.values[0], e.values[1], e.values[2])
                if (shake && shakeDet.feed(x, y, z, t) && pm.isInteractive) onShake(app)
                if (flip && flipDet.feed(x, y, z, t)) onFlip(app)
            }
            override fun onAccuracyChanged(s: Sensor?, a: Int) {}
        }
        sm.registerListener(l, acc, if (shake) SensorManager.SENSOR_DELAY_GAME else SensorManager.SENSOR_DELAY_UI)
        listener = l; host = app
    }

    @Synchronized fun detach() {
        val l = listener ?: return
        try { (host?.getSystemService(Context.SENSOR_SERVICE) as? SensorManager)?.unregisterListener(l) } catch (_: Exception) {}
        listener = null; host = null
    }

    private fun refresh(c: Context) { if (listener != null || shakeOn(c) || flipOn(c)) attach(c) }

    private fun onShake(c: Context) {
        // Окно из фона Android 10+ открывает только с доступом «Поверх других окон»; без него слушаем без окна
        if (android.provider.Settings.canDrawOverlays(c))
            try { c.startActivity(Intent(c, VoiceActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return } catch (_: Exception) {}
        WakeWordService.startDialog(c)
    }

    private fun onFlip(c: Context) {
        var any = false
        if (PlayerState.playing) { try { MusicService.instance?.togglePlay(); any = true } catch (_: Exception) {} }
        if (BookReadService.reading) { BookReadService.pause(c); any = true }
        if (Speaker.isSpeaking()) { try { Speaker.stop(); any = true } catch (_: Exception) {} }
        if (any) try {
            val v = c.getSystemService(android.os.Vibrator::class.java)
            v?.vibrate(android.os.VibrationEffect.createOneShot(60, android.os.VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (_: Exception) {}
    }
}
