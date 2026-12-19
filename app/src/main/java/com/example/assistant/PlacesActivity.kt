package com.example.assistant

import androidx.appcompat.app.AlertDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * «Места»: дом, работа и свои места; напоминания и действия при приходе и уходе.
 * Добавить место — «📍 Запомнить, где я сейчас» (или голосом: «запомни это место как дом»).
 */
class PlacesActivity : KitActivity() {

    override val screenTitle = "Места"
    private var busy = false
    private var built = false

    override fun build() {
        built = true
        val hasLoc = Places.hasLocation(this)
        val bg = Places.hasBackground(this)
        if (!hasLoc || !bg) {
            val warn = card()
            warn.addView(label(if (!hasLoc) "Нужен доступ к геопозиции: без него я не узнаю, где ты." else
                "Чтобы приход и уход замечались, когда Frend свёрнут, выдай «Геопозиция в фоне» (в настройках: «Разрешить всегда»).", 14f))
            button("🔐 Выдать доступ", warn, outlined = false) { startActivity(AccessActivity.intent(this, if (!hasLoc) "location" else "location_bg")) }
        }
        if (!AssistantService.isRunning) content.addView(label("Фоновая служба не запущена: включи «Кнопка ассистента в шторке» в настройках, иначе приход и уход не замечаются.", 12.5f, dim = true)
            .apply { setPadding(dp(4), dp(4), dp(4), dp(4)) })

        val places = Places.places(this)
        val inside = Places.inside(this)
        section("Мои места", "Определяю по геопозиции раз в 10 минут (в экономном режиме реже) и сразу — по Wi-Fi места.")
        if (places.isEmpty()) content.addView(label("Пока ни одного. Будь в нужном месте и нажми кнопку ниже или скажи «запомни это место как дом».", 13.5f, dim = true)
            .apply { setPadding(dp(4), 0, dp(4), dp(6)) })
        places.forEach { p ->
            val here = p.id in inside
            row(if (here) "📍" else "🏠", p.name + if (here) " · ты здесь" else "",
                "Радиус ${p.radius} м" + (if (p.wifi.isNotEmpty()) " · Wi-Fi: ${p.wifi.joinToString(", ")}" else "") + ". Нажми, чтобы изменить", onClick = { placeMenu(p) })
        }
        button(if (busy) "Определяю, где ты…" else "📍 Запомнить, где я сейчас", outlined = false) { if (!busy) addHere() }

        val reminders = Places.reminders(this)
        section("Напоминания по месту", "Скажи: «когда приду домой, напомни купить хлеб», «когда уйду с работы, напомни позвонить маме». Срабатывают один раз.")
        if (reminders.isEmpty()) content.addView(label("Напоминаний нет.", 13.5f, dim = true).apply { setPadding(dp(4), 0, dp(4), dp(6)) })
        reminders.forEach { r ->
            val known = Places.find(places, r.place) != null
            row("🔔", r.text, (if (r.arrive) "Когда придёшь" else "Когда уйдёшь") + " · ${r.place}" + if (!known) " · место ещё не запомнено" else "", onClick = {
                confirm("Удалить напоминание «${r.text}»?") { Places.removeReminder(this, r.id); rebuild() }
            })
        }

        val rules = Situations.rules(this).filter { it.event.startsWith("place_") }
        section("Действия по месту", "Скажи: «когда приду на работу, включи беззвучный», «когда уйду из дома, выключи вайфай».")
        if (rules.isEmpty()) content.addView(label("Действий нет.", 13.5f, dim = true).apply { setPadding(dp(4), 0, dp(4), dp(6)) })
        rules.forEach { r ->
            val name = r.event.substringAfter(':')
            row("⚙️", r.command, (if (r.event.startsWith("place_in")) "Когда придёшь" else "Когда уйдёшь") + " · $name · " +
                when (r.mode) { "auto" -> "делаю сам"; "ask" -> "спрашиваю"; else -> "выключено" }, onClick = {
                AlertDialog.Builder(this).setTitle(r.command)
                    .setItems(arrayOf("Делать сам", "Спрашивать", "Выключить", "Удалить")) { _, i ->
                        when (i) {
                            0 -> Situations.setMode(this, r.id, "auto")
                            1 -> Situations.setMode(this, r.id, "ask")
                            2 -> Situations.setMode(this, r.id, "off")
                            3 -> Situations.remove(this, r.id)
                        }
                        rebuild()
                    }.show()
            })
        }
        content.addView(label("Координаты хранятся только на телефоне и никуда не отправляются.", 12f, dim = true).apply { setPadding(dp(4), dp(14), dp(4), dp(4)) })
    }

    private fun placeMenu(p: Places.Place) {
        AlertDialog.Builder(this).setTitle(p.name)
            .setItems(arrayOf("Уточнить: я сейчас здесь", "Радиус: ${p.radius} м", "Удалить место")) { _, i ->
                when (i) {
                    0 -> saveHere(p.name)
                    1 -> AlertDialog.Builder(this).setTitle("Радиус места")
                        .setSingleChoiceItems(Places.radii.map { "$it м" }.toTypedArray(), Places.radii.indexOf(p.radius)) { d, k ->
                            Places.setRadius(this, p.id, Places.radii[k]); d.dismiss(); rebuild()
                        }.setNegativeButton("Отмена", null).show()
                    2 -> confirm("Удалить место «${p.name}»? Напоминания для него останутся и сработают, если запомнишь место снова.") { Places.removePlace(this, p.id); rebuild() }
                }
            }.show()
    }

    private fun addHere() {
        val f = field("Название: дом, работа, дача…")
        formDialog("Запомнить это место", listOf(f), positive = "Запомнить") { v ->
            val name = Places.canonName(v.firstOrNull().orEmpty())
            if (name.isBlank()) toast("Напиши название") else saveHere(name)
        }
    }

    private fun saveHere(name: String) {
        busy = true
        rebuild()
        ui.launch {
            val msg = withContext(Dispatchers.IO) { try { Places.run(this@PlacesActivity, Places.Cmd.Save(name)) } catch (e: Exception) { "Не получилось: ${e.message}" } }
            busy = false
            rebuild()
            AlertDialog.Builder(this@PlacesActivity).setMessage(msg).setPositiveButton("OK", null).show()
        }
    }

    override fun onResume() {
        super.onResume()
        if (built) rebuild()
    }
}
