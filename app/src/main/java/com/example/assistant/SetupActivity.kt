package com.example.assistant

import android.content.Context
import android.content.Intent
import android.speech.RecognizerIntent
import android.view.Gravity
import android.widget.LinearLayout
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.material.switchmaterial.SwitchMaterial
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Первая настройка по шагам: знакомство → Shizuku → основные доступы → голос → полезное (сводка, пропущенное, автокопия) → проверка.
 * Показывается один раз (после установки или обновления до 1.80), потом — из меню «Настройки → Первая настройка».
 * Каждый шаг можно пропустить.
 */
class SetupActivity : KitActivity() {

    override val screenTitle = "Первая настройка"

    companion object {
        private const val REQ = 4802
        const val STEPS = 5
        fun done(c: Context) = c.getSharedPreferences("assistant_prefs", Context.MODE_PRIVATE).getBoolean("setup_done", false)
        fun markDone(c: Context) = c.getSharedPreferences("assistant_prefs", Context.MODE_PRIVATE).edit().putBoolean("setup_done", true).apply()
    }

    private var step = 0
    private var busy = false
    private var built = false
    private var heard: String? = null

    private val listen = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        heard = r.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull() ?: "ничего не услышал"
        rebuild()
    }

    override fun build() {
        built = true
        setScreenTitle("Первая настройка · ${step + 1} из $STEPS")
        content.addView(dots())
        when (step) {
            0 -> hello()
            1 -> shizuku()
            2 -> access()
            3 -> voice()
            else -> extras()
        }
    }

    override fun onBack() { if (step > 0) { step--; rebuild() } else finish() }

    override fun onResume() {
        super.onResume()
        if (built) rebuild()
    }

    private fun dots(): LinearLayout {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; setPadding(0, dp(4), 0, dp(8)) }
        for (i in 0 until STEPS) row.addView(android.view.View(this).apply {
            setBackgroundColor(color(if (i <= step) R.color.chat_accent else R.color.chat_stroke))
        }, LinearLayout.LayoutParams(0, dp(5), 1f).apply { marginStart = dp(3); marginEnd = dp(3) })
        return row
    }

    private fun nav(next: String = "Дальше ›", skip: Boolean = true, onNext: () -> Unit = { step++; rebuild() }) {
        button(next, outlined = false) { onNext() }
        if (skip) button("Пропустить этот шаг") { step++; rebuild() }
    }

    // ---------------------------------------------------------------- шаги

    private fun hello() {
        val c = card()
        c.addView(label("Привет! Я Frend, твой помощник на телефоне.", 18f, bold = true))
        c.addView(label("Понимаю голос и текст, звоню и пишу, управляю телефоном и экраном, включаю музыку, читаю книги, " +
            "напоминаю, в том числе по месту, и учусь на твоих привычках.\n\nЗа пару минут настроим главное. Любой шаг можно пропустить и вернуться позже: " +
            "меню → Настройки → «Первая настройка».", 14f).apply { setPadding(0, dp(6), 0, 0) })
        nav("Начнём ›", skip = false)
        button("Пропустить настройку") { finishSetup(false) }
    }

    private fun shizuku() {
        section("Shizuku: всё одним нажатием", "Shizuku позволяет выдавать доступы и переключать Wi-Fi, геолокацию и другое без экранов настроек. Это по желанию.")
        val state = try { ShizukuShell.state(this) } catch (_: Throwable) { ShizukuState.NOT_INSTALLED }
        val c = card()
        c.addView(label(if (state == ShizukuState.READY) "✅ Shizuku работает" else "Сейчас: ${state.text.lowercase()}", 15f, bold = true))
        when (state) {
            ShizukuState.READY -> c.addView(label("Отлично: на следующем шаге выдам все доступы одной кнопкой.", 13.5f, dim = true))
            ShizukuState.OFF -> button("Включить Shizuku в Frend", c, outlined = false) { ShizukuShell.setEnabled(this, true); rebuild() }
            ShizukuState.NOT_INSTALLED -> c.addView(label("Shizuku не установлен. Его можно поставить позже, Frend работает и без него: доступы включаются в настройках Android, я подскажу где.", 13.5f, dim = true))
            ShizukuState.NOT_RUNNING -> button("Открыть Shizuku и запустить", c, outlined = false) {
                packageManager.getLaunchIntentForPackage(ShizukuShell.PACKAGE)?.let { startActivity(it) } ?: toast("Shizuku не установлен")
            }
            ShizukuState.NO_PERMISSION -> button("Разрешить Frend пользоваться Shizuku", c, outlined = false) {
                if (!ShizukuShell.requestPermission(this)) toast("Открой Shizuku и выдай доступ Assistant")
            }
            else -> {}
        }
        nav(skip = state != ShizukuState.READY)
    }

    private fun access() {
        val main = Access.items.filter { it.main }
        val missing = main.filter { !AccessCheck.granted(this, it.id) }
        section("Основные доступы", if (missing.isEmpty()) "Всё основное выдано." else "Без них не будут работать голос, экран, звонки и сообщения.")
        val c = card()
        main.forEach { a ->
            val ok = a !in missing
            c.addView(label("${if (ok) "✅" else "▫️"} ${a.icon} ${a.title}: ${a.why}", 14f).apply { setPadding(0, dp(3), 0, dp(3)) })
        }
        if (missing.isNotEmpty()) {
            val shizuku = AccessCheck.shizukuReady(this)
            button(if (busy) "Выдаю…" else if (shizuku) "⚡ Выдать всё через Shizuku" else "Разрешить", c, outlined = false) { if (!busy) grantMain(shizuku) }
            // Специальные доступы — только через экран настроек
            missing.filter { AccessCheck.bySettings(it.id) }.forEach { a ->
                button("Открыть настройки: ${a.title}", c) { try { startActivity(AccessCheck.settingsIntent(this, a.id)) } catch (_: Exception) {} }
            }
            c.addView(label("Остальные доступы (камера, календарь, геопозиция…) — в «Доступы и разрешения», когда понадобятся.", 12.5f, dim = true).apply { setPadding(0, dp(6), 0, 0) })
        }
        nav(skip = missing.isNotEmpty())
    }

    private fun grantMain(shizuku: Boolean) {
        val missing = Access.items.filter { it.main && !AccessCheck.granted(this, it.id) }
        if (shizuku) {
            busy = true; rebuild()
            ui.launch {
                withContext(Dispatchers.IO) { try { ShizukuPower.grantAll(this@SetupActivity) } catch (_: Exception) {} }
                busy = false; rebuild()
            }
            return
        }
        val perms = missing.filter { !AccessCheck.bySettings(it.id) }.flatMap { AccessCheck.runtimePerms(it.id) }.distinct()
        if (perms.isNotEmpty()) requestPermissions(perms.toTypedArray(), REQ)
        else missing.firstOrNull()?.let { try { startActivity(AccessCheck.settingsIntent(this, it.id)) } catch (_: Exception) {} }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ) rebuild()
    }

    private fun voice() {
        section("Голос", "Как я звучу и слышу ли тебя.")
        val c = card()
        button("🔊 Послушать мой голос", c, outlined = false) { Speaker.sample(this) }
        button("🎙 Проверить микрофон: скажи что-нибудь", c) {
            if (!AccessCheck.granted(this, "mic")) { requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), REQ); return@button }
            try {
                listen.launch(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ru-RU"))
            } catch (_: Exception) { toast("На телефоне нет распознавания речи (обычно это приложение Google)") }
        }
        heard?.let { c.addView(label("Услышал: «$it»", 14f, bold = true).apply { setPadding(0, dp(6), 0, 0) }) }
        c.addView(switch("Озвучивать ответы в чате", Speaker.enabled(this)) { Speaker.setEnabled(this, it) })
        c.addView(switch("Быстрый голос: первая фраза звучит сразу", Speaker.fast(this)) { Speaker.setFast(this, it) })
        c.addView(label("Голос, скорость и тон — в Настройках → «Голос».", 12.5f, dim = true).apply { setPadding(0, dp(6), 0, 0) })
        nav(skip = false)
    }

    private fun extras() {
        section("Полезное", "Включи то, что пригодится. Всё меняется потом в настройках.")
        val c = card()
        val briefAt = DayBrief.scheduledAt(this)
        c.addView(switch("🌅 Утренняя сводка в 8:00: погода, дела, что пропустил", briefAt != null) { on ->
            DayBrief.schedule(this, if (on) (briefAt ?: 8 * 60) else null)
        })
        c.addView(switch("📨 «Пока тебя не было»: после перерыва скажу, кто писал", MissedWatch.on(this)) { MissedWatch.setOn(this, it) })
        c.addView(switch("💾 Автокопия выученного раз в неделю", AutoBackup.on(this)) { AutoBackup.setOn(this, it) })
        c.addView(switch("🧠 Отвечать на повторные вопросы из памяти (экономит лимит)", AnswerCache.on(this)) { AnswerCache.setOn(this, it) })
        c.addView(label("Места («когда приду домой, напомни …») настраиваются голосом или в меню → «Места».", 12.5f, dim = true).apply { setPadding(0, dp(6), 0, 0) })
        nav("✓ Готово, проверить всё", skip = false) { finishSetup(true) }
    }

    private fun switch(text: String, on: Boolean, change: (Boolean) -> Unit) = SwitchMaterial(this).apply {
        this.text = text; textSize = 14.5f; setTextColor(color(R.color.chat_text)); isChecked = on
        setPadding(0, dp(4), 0, dp(4))
        setOnCheckedChangeListener { _, v -> change(v) }
    }

    private fun finishSetup(check: Boolean) {
        markDone(this)
        // Проверка после обновления уже не нужна: сейчас проверим здесь
        getSharedPreferences("assistant_prefs", MODE_PRIVATE).edit().putInt("health_version", BuildConfig.VERSION_CODE).apply()
        if (check) startActivity(Intent(this, HealthActivity::class.java))
        finish()
    }
}
