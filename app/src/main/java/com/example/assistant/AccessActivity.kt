package com.example.assistant

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * «Доступы и разрешения»: что выдано, чего не хватает и что каждое разрешение даёт.
 * Сверху «Выдать всё через Shizuku», ниже — карточки: сначала нужное для основного, потом остальное,
 * в конце — что работает без разрешений. Нажатие «Разрешить»: через Shizuku без вопросов,
 * иначе системный запрос или нужный экран настроек.
 */
class AccessActivity : KitActivity() {

    override val screenTitle = "Доступы и разрешения"

    companion object {
        /** Сразу запросить этот доступ (из меню: «Для камеры нужен доступ — Разрешить»). */
        const val EXTRA_FOCUS = "focus"
        private const val REQ = 4801

        fun intent(c: Context, focus: String? = null): Intent =
            Intent(c, AccessActivity::class.java).apply { focus?.let { putExtra(EXTRA_FOCUS, it) } }
    }

    /** Доступ, который запрашивали последним: после возврата скажем, получилось ли. */
    private var asked: String? = null
    private var busy = false
    private var built = false

    override fun build() {
        built = true
        val granted = AccessCheck.grantedSet(this)
        val shizuku = AccessCheck.shizukuReady(this)

        // Итог и Shizuku
        val top = card()
        top.addView(label(Access.summary(granted), 16f, bold = true))
        top.addView(progress(granted.size, Access.items.size))
        val state = try { ShizukuShell.state(this) } catch (_: Throwable) { ShizukuState.NOT_INSTALLED }
        top.addView(label(if (shizuku) "Shizuku работает: любой доступ выдаётся одним нажатием, без экранов настроек."
            else "Shizuku: ${state.text.lowercase()}. Без него каждый доступ включается в настройках Android, я открою нужный экран.", 13f, dim = true)
            .apply { setPadding(0, dp(6), 0, 0) })
        if (shizuku) {
            if (granted.size < Access.items.size) button("⚡ Выдать всё через Shizuku", top, outlined = false) { grantAll() }
        } else when (state) {
            ShizukuState.NO_PERMISSION -> button("Разрешить Frend пользоваться Shizuku", top) {
                if (!ShizukuShell.requestPermission(this)) toast("Открой Shizuku и выдай доступ Assistant")
            }
            ShizukuState.NOT_RUNNING -> button("Открыть Shizuku и запустить", top) { openShizuku() }
            ShizukuState.OFF -> button("Включить Shizuku в Frend", top) { ShizukuShell.setEnabled(this, true); rebuild() }
            else -> {}
        }

        val (missing, have) = Access.split(granted)
        if (missing.isNotEmpty()) {
            val mainMissing = missing.filter { it.main }
            if (mainMissing.isNotEmpty()) {
                section("Нужно для основного", "Без этого не будут работать голос, экран, звонки или сообщения.")
                mainMissing.forEach { item(it, false, shizuku) }
            }
            val extra = missing.filter { !it.main }
            if (extra.isNotEmpty()) {
                section("Дополнительно", "По желанию: каждое включает свои функции.")
                extra.forEach { item(it, false, shizuku) }
            }
        }
        if (have.isNotEmpty()) {
            section("Уже есть", "Работает. Забрать доступ можно в настройках Android: нажми на карточку.")
            have.forEach { item(it, true, shizuku) }
        }

        section("Работает без разрешений")
        val free = card()
        Access.free.forEach { free.addView(label("• $it", 14f)) }

        // Пришли из меню с конкретной функцией: сразу просим её доступ
        intent.getStringExtra(EXTRA_FOCUS)?.let { id ->
            intent.removeExtra(EXTRA_FOCUS)
            if (id !in granted) content.post { request(id) }
        }
    }

    private fun progress(have: Int, total: Int): LinearLayout {
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(8), 0, 0) }
        val on = android.view.View(this).apply { setBackgroundColor(color(R.color.chat_accent)) }
        val off = android.view.View(this).apply { setBackgroundColor(color(R.color.chat_stroke)) }
        bar.addView(on, LinearLayout.LayoutParams(0, dp(6), have.toFloat().coerceAtLeast(0.01f)))
        bar.addView(off, LinearLayout.LayoutParams(0, dp(6), (total - have).toFloat().coerceAtLeast(0.01f)))
        return bar
    }

    private fun item(a: Access.Item, ok: Boolean, shizuku: Boolean) {
        val box = card()
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(label(a.icon, 22f).apply { setPadding(0, 0, dp(10), 0) })
        head.addView(label(a.title, 15.5f, bold = true), LinearLayout.LayoutParams(0, -2, 1f))
        head.addView(TextView(this).apply {
            text = if (ok) "✓ есть" else "нет"
            textSize = 12.5f; setTypeface(typeface, Typeface.BOLD)
            setTextColor(color(if (ok) R.color.chat_accent else R.color.chat_text_dim))
        })
        box.addView(head)
        box.addView(label(a.why, 13f, dim = true).apply { setPadding(0, dp(4), 0, dp(2)) })
        box.addView(label(a.features.joinToString("\n") { "• $it" }, 13.5f))
        val card = box.parent as android.view.View
        if (ok) {
            card.setOnClickListener { openSettings(a.id) }
            return
        }
        val how = when {
            shizuku -> "Разрешить"
            a.shizukuOnly -> "Как выдать"
            AccessCheck.bySettings(a.id) -> "Открыть настройки"
            else -> "Разрешить"
        }
        button(how, box, outlined = false) { request(a.id) }
    }

    /** Выдать доступ: Shizuku, системный запрос или экран настроек. */
    private fun request(id: String) {
        if (busy) return
        val a = Access.byId(id) ?: return
        if (AccessCheck.shizukuReady(this)) {
            busy = true
            ui.launch {
                val ok = withContext(Dispatchers.IO) { try { AccessCheck.grantByShizuku(this@AccessActivity, id) } catch (_: Exception) { false } }
                busy = false
                if (ok) { toast("«${a.title}»: выдано"); rebuild() }
                else fallback(a)
            }
            return
        }
        fallback(a)
    }

    private fun fallback(a: Access.Item) {
        asked = a.id
        when {
            a.shizukuOnly -> AlertDialog.Builder(this).setTitle(a.title)
                .setMessage("Этот доступ Android выдаёт только через Shizuku или компьютер (ADB). Запусти Shizuku и выдай Frend доступ к нему, потом нажми «Выдать всё через Shizuku».\n\nБез него всё основное работает: переключения просто идут через шторку.")
                .setPositiveButton("Понятно", null).show()
            AccessCheck.bySettings(a.id) -> {
                toast(hintFor(a))
                openSettings(a.id)
            }
            else -> {
                val perms = AccessCheck.runtimePerms(a.id)
                if (perms.isEmpty()) openSettings(a.id) else requestPermissions(perms.toTypedArray(), REQ)
            }
        }
    }

    private fun hintFor(a: Access.Item): String = when (a.id) {
        "accessibility" -> "Найди «Assistant» в списке (иногда в «Скачанные приложения») и включи"
        "notif_read" -> "Включи «Assistant» в списке"
        "usage", "overlay", "write_settings", "files", "alarms" -> "Включи переключатель для «Assistant»"
        "battery" -> "Выбери «Все приложения» → «Assistant» → «Не экономить»"
        else -> "Включи для «Assistant»"
    }

    private fun openSettings(id: String) {
        try { startActivity(AccessCheck.settingsIntent(this, id)) } catch (_: Exception) { toast("Не открылось: найди «Assistant» в настройках Android") }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ) return
        val id = asked ?: return
        if (AccessCheck.granted(this, id)) { asked = null; rebuild(); return }
        // Системное окно больше не показывается (дважды «Запретить»): только через настройки
        val blocked = permissions.any { !shouldShowRequestPermissionRationale(it) }
        val a = Access.byId(id)
        if (blocked && a != null) AlertDialog.Builder(this).setTitle(a.title)
            .setMessage("Android больше не спрашивает это разрешение. Открой «Разрешения» в настройках приложения и включи «${a.title}».")
            .setPositiveButton("Открыть") { _, _ -> openSettings("app") }.setNegativeButton("Не сейчас", null).show()
        asked = null
        rebuild()
    }

    override fun onResume() {
        super.onResume()
        // Вернулись из настроек: обновить и сказать, что получилось
        asked?.let { id ->
            asked = null
            val a = Access.byId(id)
            if (a != null && AccessCheck.granted(this, id)) toast("«${a.title}»: выдано")
        }
        if (built) rebuild()
    }

    private fun grantAll() {
        if (busy) return
        busy = true
        toast("Выдаю через Shizuku…")
        ui.launch {
            val report = withContext(Dispatchers.IO) { try { ShizukuPower.report(ShizukuPower.grantAll(this@AccessActivity)) } catch (e: Exception) { "Ошибка: ${e.message}" } }
            busy = false
            rebuild()
            val left = Access.items.filter { !AccessCheck.granted(this@AccessActivity, it.id) }
            val tail = if (left.isEmpty()) "\n\nВсё выдано." else "\n\nНе получилось: " + left.joinToString(", ") { it.title } +
                ". Их можно включить вручную кнопками ниже."
            AlertDialog.Builder(this@AccessActivity).setTitle("Выдача через Shizuku").setMessage(report + tail).setPositiveButton("OK", null).show()
        }
    }

    private fun openShizuku() {
        val i = packageManager.getLaunchIntentForPackage(ShizukuShell.PACKAGE)
        if (i != null) startActivity(i) else toast("Shizuku не установлен")
    }
}
