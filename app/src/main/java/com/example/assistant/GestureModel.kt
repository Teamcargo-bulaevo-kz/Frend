package com.example.assistant

import kotlin.math.sqrt

/**
 * Жесты телефоном, чистая логика (есть тесты): встряхнуть (несколько резких рывков за секунду)
 * и положить экраном вниз (ось Z смотрит в пол дольше [holdMs]).
 */
object GestureModel {

    /** Встряхивание: [peaks] рывков сильнее [threshold] (м/с² сверх земного притяжения) за [windowMs]; затем пауза [cooldownMs]. */
    class Shake(private val threshold: Float = 14f, private val peaks: Int = 3, private val windowMs: Long = 1000, private val cooldownMs: Long = 2500) {
        private val times = ArrayDeque<Long>()
        private var lastPeak = 0L
        private var lastFire = 0L

        fun feed(x: Float, y: Float, z: Float, t: Long): Boolean {
            val a = sqrt(x * x + y * y + z * z) - 9.81f
            if (t - lastFire < cooldownMs) return false
            if (a > threshold && t - lastPeak > 120) {
                lastPeak = t
                times.addLast(t)
                while (times.isNotEmpty() && t - times.first() > windowMs) times.removeFirst()
                if (times.size >= peaks) { times.clear(); lastFire = t; return true }
            }
            return false
        }
    }

    /** Экраном вниз: Z < -8 (телефон лежит дисплеем на столе) непрерывно [holdMs]. Срабатывает один раз, пока не перевернут обратно. */
    class Flip(private val holdMs: Long = 900) {
        private var downSince = 0L
        private var fired = false

        fun feed(x: Float, y: Float, z: Float, t: Long): Boolean {
            val flat = z < -8f && kotlin.math.abs(x) < 3f && kotlin.math.abs(y) < 3f
            if (!flat) { downSince = 0; if (z > 0) fired = false; return false }
            if (downSince == 0L) downSince = t
            if (!fired && t - downSince >= holdMs) { fired = true; return true }
            return false
        }
    }
}
