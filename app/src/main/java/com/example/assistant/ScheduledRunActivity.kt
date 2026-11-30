package com.example.assistant

import android.app.KeyguardManager
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * «⏰ Пора: напиши Максиму…» — окно поверх экрана блокировки. Включает экран, просит разблокировать
 * (пароль вводит хозяин — обойти его нельзя и не нужно) и сразу выполняет. В режиме «спрашивать» —
 * кнопки «Выполнить» и «Отмена». Окно на переднем плане, поэтому WhatsApp и звонок открываются без запретов.
 */
class ScheduledRunActivity : AppCompatActivity() {

    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(AppSettings.wrap(newBase))
    }

    private var started = false
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(true); setTurnScreenOn(true) }
        else @Suppress("DEPRECATION") window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val id = intent.getIntExtra("id", -1)
        val job = ScheduledCommands.waiting(this).firstOrNull { it.id == id }
        if (job == null) { finish(); return }
        val ask = Prefs.scheduledConfirm(this) == "ask" && !intent.getBooleanExtra("go", false)
        fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            setPadding(dp(28), dp(28), dp(28), dp(28))
            setBackgroundColor(ContextCompat.getColor(context, R.color.chat_bg))
        }
        box.addView(TextView(this).apply { text = "⏰"; textSize = 52f; gravity = Gravity.CENTER })
        box.addView(TextView(this).apply {
            text = "Пора: ${job.command}"; textSize = 22f; gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(context, R.color.chat_text)); setPadding(0, dp(12), 0, dp(8))
        })
        status = TextView(this).apply {
            textSize = 15f; gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(context, R.color.chat_text_dim)); setPadding(0, 0, 0, dp(20))
        }
        box.addView(status)
        val go = MaterialButton(this).apply { text = "Выполнить"; textSize = 17f; isAllCaps = false; setOnClickListener { unlockAndRun(id) } }
        val cancel = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "Отмена"; textSize = 16f; isAllCaps = false
            setOnClickListener { ScheduledCommands.takeWaiting(this@ScheduledRunActivity, id); finish() }
        }
        box.addView(go, LinearLayout.LayoutParams(-1, dp(56)))
        box.addView(cancel, LinearLayout.LayoutParams(-1, dp(52)).apply { topMargin = dp(8) })
        setContentView(box)
        if (ask) status.text = "Выполнить сейчас?"
        else unlockAndRun(id)
    }

    /** Просим снять блокировку (если она есть) и выполняем. */
    private fun unlockAndRun(id: Int) {
        if (started) return
        val km = getSystemService(KEYGUARD_SERVICE) as KeyguardManager
        if (km.isKeyguardLocked && Build.VERSION.SDK_INT >= 26) {
            status.text = "Разблокируй телефон — сделаю сразу"
            km.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() { perform(id) }
                override fun onDismissCancelled() { status.text = "Нажми «Выполнить», когда будешь готов" }
                override fun onDismissError() { status.text = "Разблокируй телефон и нажми «Выполнить»" }
            })
        } else perform(id)
    }

    private fun perform(id: Int) {
        if (started) return
        val job = ScheduledCommands.takeWaiting(this, id).firstOrNull() ?: run { finish(); return }
        started = true
        status.text = "Выполняю…"
        lifecycleScope.launch {
            ScheduledCommands.execute(applicationContext, job.command, job.id)
            delay(600)
            finish()
        }
    }
}
