package com.example.assistant

import android.content.Intent
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Что показать при открытии чата (по порядку, не больше одного за раз):
 * 1) Frend упал в прошлый раз — отчёт; 2) первая настройка (один раз); 3) проверка после обновления.
 * Вынесено из MainActivity, чтобы тот был короче.
 */
object ChatStartup {

    private fun prefs(a: AppCompatActivity) = a.getSharedPreferences("assistant_prefs", AppCompatActivity.MODE_PRIVATE)

    fun run(a: AppCompatActivity, scope: CoroutineScope) {
        if (crash(a)) return
        if (!SetupActivity.done(a) && !prefs(a).getBoolean("setup_shown", false)) {
            prefs(a).edit().putBoolean("setup_shown", true).apply()
            a.startActivity(Intent(a, SetupActivity::class.java))
            return
        }
        afterUpdate(a, scope)
    }

    /** Падение в прошлый раз: показать и предложить отчёт. true — показали. */
    private fun crash(a: AppCompatActivity): Boolean {
        val text = CrashLog.pending(a) ?: return false
        CrashLog.markSeen(a)
        AlertDialog.Builder(a).setTitle("Frend упал в прошлый раз")
            .setMessage(CrashLog.headline(text) + "\n\nЧтобы это исправить, отправь отчёт разработчику: он копируется целиком, переписки и контакты туда не входят.")
            .setPositiveButton("Скопировать отчёт") { _, _ ->
                // Сбор отчёта опрашивает Shizuku и службы: не в главном потоке
                Toast.makeText(a, "Собираю отчёт…", Toast.LENGTH_SHORT).show()
                Thread { try { DevReport.share(a.applicationContext) } catch (_: Exception) {} }.start()
            }
            .setNegativeButton("Закрыть", null).show()
        return true
    }

    /** После обновления: проверить всё сам и сказать, если что-то не так. */
    private fun afterUpdate(a: AppCompatActivity, scope: CoroutineScope) {
        val v = BuildConfig.VERSION_CODE
        if (prefs(a).getInt("health_version", 0) == v) return
        prefs(a).edit().putInt("health_version", v).apply()
        val app = a.applicationContext
        scope.launch {
            val list = withContext(Dispatchers.IO) { try { HealthCheck.run(app, pingModel = true) } catch (_: Exception) { null } } ?: return@launch
            HealthCheck.save(app, list)
            if (a.isFinishing || a.isDestroyed) return@launch
            val bad = HealthCheck.sorted(list).filter { it.level == HealthCheck.FAIL }
            if (bad.isEmpty()) {
                Toast.makeText(a, "Frend ${BuildConfig.VERSION_NAME}: проверка после обновления пройдена", Toast.LENGTH_SHORT).show()
                return@launch
            }
            AlertDialog.Builder(a).setTitle("После обновления до ${BuildConfig.VERSION_NAME}")
                .setMessage("Проверил себя. Не работает:\n" + bad.joinToString("\n") { "• ${it.title}: ${it.detail}" })
                .setPositiveButton("Исправить") { _, _ -> a.startActivity(Intent(a, HealthActivity::class.java)) }
                .setNegativeButton("Позже", null).show()
        }
    }
}
