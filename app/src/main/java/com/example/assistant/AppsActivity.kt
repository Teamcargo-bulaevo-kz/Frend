package com.example.assistant

import android.content.Intent
import androidx.appcompat.app.AlertDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * «Приложения»: все приложения телефона и что ассистент о них знает — встроенные знания, изученное им самим,
 * твои приложения с GitHub, команды Frend Connect. Кнопки: изучить все, изучить одно, мои приложения с GitHub,
 * защитить или разрешить. Защищённые (банки, кошельки, пароли, госуслуги) ассистент не трогает.
 */
class AppsActivity : KitActivity() {

    override val screenTitle = "Приложения"

    override fun build() {
        section("Учиться самому", "Ассистент открывает приложение, смотрит вкладки и разделы (ничего не отправляет и не удаляет), составляет карту и делает себе сценарии. Потом просто проси.")
        button("🧠 Изучить самые нужные приложения (до 8)", outlined = false) { runInChat("изучи все приложения") }
        button("🐙 Мои приложения с GitHub") { github() }
        section("Все приложения", "📘 знаю · 🧠 изучено · 🐙 моё с GitHub · 🔌 команды Frend Connect · 🔒 защищено")
        val search = field("Найти приложение", query)
        content.addView(search)
        val filters = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.HORIZONTAL }
        content.addView(android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(filters) })
        val list = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.VERTICAL }
        content.addView(list)
        list.addView(label("Загружаю список…", 13f, dim = true))
        ui.launch {
            val apps = withContext(Dispatchers.IO) { AppCatalog.installed(applicationContext) }
            fun fill() {
                list.removeAllViews()
                val q = query.trim().lowercase()
                val shown = apps.filter { a ->
                    (q.isEmpty() || a.label.lowercase().contains(q) || a.pkg.lowercase().contains(q)) && when (filter) {
                        1 -> a.learned || a.known != null
                        2 -> a.sensitive
                        3 -> a.github != null || a.commands > 0
                        else -> true
                    }
                }
                if (shown.isEmpty()) list.addView(label(if (q.isNotEmpty()) "Не нашёл «$query»." else "Здесь пока пусто.", 14f, dim = true).apply { setPadding(dp(8), dp(20), dp(8), 0) })
                shown.forEach { a -> appRow(a, list) }
            }
            FILTERS.forEachIndexed { i, t ->
                filters.addView(com.google.android.material.button.MaterialButton(this@AppsActivity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                    text = t; isAllCaps = false; textSize = 13f; isCheckable = true; isChecked = i == filter
                    setOnClickListener { filter = i; for (k in 0 until filters.childCount) (filters.getChildAt(k) as com.google.android.material.button.MaterialButton).isChecked = k == i; fill() }
                }, android.widget.LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) })
            }
            search.addTextChangedListener(object : android.text.TextWatcher {
                override fun afterTextChanged(s: android.text.Editable?) { query = s?.toString().orEmpty(); fill() }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
            fill()
        }
    }

    private var query = ""
    private var filter = 0

    private fun appRow(a: AppCatalog.App, parent: android.widget.LinearLayout) {
        val marks = buildString {
            if (a.sensitive) append("🔒 ")
            if (a.known != null) append("📘 ")
            if (a.learned) append("🧠 ")
            if (a.github != null) append("🐙 ")
            if (a.commands > 0) append("🔌${a.commands} ")
        }
        val sub = when {
            a.sensitive -> "Защищено: не управляю, не записываю, не изучаю"
            else -> (a.known?.about ?: a.github ?: if (a.learned) "Изучено" else "Пока не изучено").take(110)
        }
        row("", "${marks}${a.label}".trim(), sub, parent) { menu(a) }
    }

    private fun menu(a: AppCatalog.App) {
        val items = if (a.sensitive) arrayOf("Что знаю", "Разрешить управлять (снять защиту)")
            else arrayOf("Изучить сейчас", "Что умеет", "Сценарии", "Защитить (не трогать)")
        AlertDialog.Builder(this).setTitle(a.label).setItems(items) { _, i ->
            when (items[i]) {
                "Изучить сейчас" -> runInChat("изучи приложение ${a.label}")
                "Что умеет", "Что знаю" -> AlertDialog.Builder(this).setTitle(a.label)
                    .setMessage(AppCatalog.describe(this, a.pkg, a.label) ?: "Пока ничего не знаю. «Изучить сейчас» — посмотрю сам.")
                    .setPositiveButton("OK", null).show()
                "Сценарии" -> startActivity(Intent(this, PromptSkillsActivity::class.java).putExtra("tab", 2))
                "Защитить (не трогать)" -> { AppCatalog.setProtected(this, a.pkg, true); rebuild() }
                "Разрешить управлять (снять защиту)" -> confirm("Снять защиту с «${a.label}»? Ассистент сможет нажимать в нём кнопки по твоим просьбам.", "Снять") {
                    AppCatalog.setProtected(this, a.pkg, false); rebuild()
                }
            }
        }.show()
    }

    private fun github() {
        val owner = field("Имя на GitHub (пользователь или организация)", GitHubApps.owner(this))
        val token = field("Токен (необязательно — для приватных репозиториев)", GitHubApps.token(this))
        formDialog("Мои приложения с GitHub", listOf(owner, token), "Изучить") { (o, t) ->
            if (o.isBlank()) { toast("Укажи имя на GitHub"); return@formDialog }
            GitHubApps.setAccount(this, o, t)
            runInChat("изучи мои приложения с гитхаба")
        }
    }

    private fun runInChat(command: String) {
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP).putExtra(MainActivity.EXTRA_RUN, command))
        finish()
    }

    companion object { private val FILTERS = listOf("Все", "Знаю", "Защищённые", "Мои") }
}
