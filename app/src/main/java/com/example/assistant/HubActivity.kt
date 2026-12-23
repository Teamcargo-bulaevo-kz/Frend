package com.example.assistant

import android.content.Intent
import android.view.Gravity
import android.widget.LinearLayout
import com.google.android.material.card.MaterialCardView

/**
 * Меню возможностей: всё, что умеет ассистент, — кнопками по разделам. Одни открывают свои экраны
 * (заметки, проводник, промпт и навыки, мини-приложения, музыку), другие сразу выполняют команду в чате
 * («что тратит заряд»), третьи вставляют начало просьбы («Объясни на доске: …»), чтобы дописать своё.
 * Сверху поиск по названиям и ключевым словам и «Недавние» (последние открытые плитки).
 */
class HubActivity : KitActivity() {

    override val screenTitle = "Меню"

    companion object { const val EXTRA_SCHEDULED = "scheduled" }

    /** needs — доступ из [Access], без которого функция не работает: плитка помечается, нажатие предлагает выдать. */
    private class Tile(val icon: String, val title: String, val keys: String = "", val needs: String? = null, val action: () -> Unit)

    private var query = ""
    private lateinit var groupsBox: LinearLayout
    private val prefs by lazy { getSharedPreferences("assistant_prefs", MODE_PRIVATE) }

    private fun groups(): List<Pair<String, List<Tile>>> = listOf(
        "Главное" to listOfNotNull(
            mainMissing().takeIf { it > 0 }?.let { n -> Tile("🔐", "Доступы: не хватает $n", "разрешения доступ shizuku") { startActivity(AccessActivity.intent(this)) } },
            healthProblems().takeIf { it > 0 }?.let { n -> Tile("🩺", "Проверка: проблем $n", "диагностика исправить ошибки") { open(HealthActivity::class.java) } },
            Tile("☀️", if (DayBrief.isEvening(java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY))) "Итоги дня" else "Сводка дня", "утро вечер брифинг планы погода") { run(DayBrief.COMMAND) },
            Tile("📬", "Что я пропустил", "уведомления сообщения пропущенные") { run("что я пропустил") },
            Tile("⚡", "Режимы: ${Modes.powerShort(PowerMode.chosen(this))}", "питание энергия эконом максимум мозг офлайн онлайн глубина ответа быстро глубоко") { ModePicker.show(this) { rebuild() } },
            Tile("🗣", "Разговор голосом", "диалог микрофон", needs = "mic") { WakeWordService.startDialog(this); finish() },
            Tile("🤖", "Модели ИИ", "ключ api gemini groq openrouter лимит нейросеть умнее") { open(ModelsActivity::class.java) },
            Tile("🧠", "Темы и планы", "обдумать список план работа проект задачи спланируй составь") { open(TopicsActivity::class.java) },
            Tile("📝", "Заметки и память", "запиши факт база знаний") { open(NotesActivity::class.java) },
            Tile("⏰", "Запланировано", "напоминание будильник расписание позже") { scheduled() },
            Tile("📷", "Умная камера", "распознать прочитать перевести фото снимок", needs = "camera") { startActivity(CameraActivity.intent(this)) },
            Tile("📂", "Проводник", "файлы папки загрузки", needs = "files") { open(ExplorerActivity::class.java) }
        ),
        "Экран" to listOf(
            Tile("👁", "Что на экране", "посмотри", needs = "accessibility") { finish(); ScreenQuick.ask(this, 900L) },
            Tile("Aあ", "Перевести экран", "перевод язык", needs = "accessibility") { finish(); ScreenQuick.translate(this, 900L) },
            Tile("📡", "Живой экран", "следить", needs = "accessibility") { ScreenQuick.toggleLive(this) },
            Tile("🤖", if (ScreenAgent.mode(this)) "Управление экраном: вкл" else "Управление экраном", "агент нажимать", needs = "accessibility") { val on = ScreenAgent.toggle(this); toast(if (on) "Говори, что сделать на экране" else "Выключено"); rebuild() },
            Tile("🖐", "Сделай за меня", "нажми открой", needs = "accessibility") { prefill("На экране ") }
        ),
        "Телефон" to listOf(
            Tile("📱", "Сводка телефона", "состояние память батарея") { run("состояние телефона") },
            Tile("🔋", "Кто тратит заряд", "батарея аккумулятор") { run("какие приложения тратят заряд") },
            Tile("💾", "Что занимает место", "память хранилище", needs = "files") { run("что занимает место") },
            Tile("🗂", "Разложить загрузки", "сортировать файлы", needs = "files") { run("разложи загрузки по папкам") },
            Tile("🔔", "Уведомления", "прочитай ответь", needs = "notif_read") { run("прочитай уведомления") },
            Tile("🎛", "Переключатели", "вайфай блютуз фонарик") { prefill("Выключи ") },
            Tile("📲", "Приложения и интеграции", "frend connect github") { open(AppsActivity::class.java) }
        ),
        "Музыка и книги" to listOf(
            Tile("🎵", "Плеер", "песни треки", needs = "media") { open(MusicActivity::class.java) },
            Tile("🌊", "Моя волна", "рекомендации", needs = "media") { run("включи мою волну") },
            Tile("✨", "Под настроение", "музыка", needs = "media") { prefill("Включи музыку под настроение: ") },
            Tile("📚", "Книги", "читать вслух fb2 epub txt библиотека") { open(BooksActivity::class.java) },
            Tile("📖", "Продолжить книгу", "читать вслух дальше") { run("продолжи читать книгу") }
        ),
        "Рисовать и объяснять" to listOf(
            Tile("🎨", "Рисовать", "рисовалка холст кисть набросок") { startActivity(DrawActivity.intent(this)) },
            Tile("🐱", "Нарисуй картинку", "нарисуй кота рисунок") { prefill("Нарисуй ") },
            Tile("🧑‍🏫", "Объясни на доске", "урок шаги") { prefill("Объясни на доске по шагам: ") },
            Tile("📈", "График функции", "математика") { prefill("Построй на доске график функции y = ") },
            Tile("🔺", "Задача по геометрии", "треугольник математика") { prefill("Реши задачу по геометрии с чертежом на доске: ") },
            Tile("📐", "Начерти чертёж", "размеры") { prefill("Начерти чертёж с размерами: ") },
            Tile("🔀", "Блок-схема", "алгоритм") { prefill("Покажи блок-схемой: ") },
            Tile("🧭", "Карта мыслей", "идеи") { prefill("Сделай карту мыслей: ") },
            Tile("📊", "Диаграмма", "проценты") { prefill("Покажи диаграммой: ") },
            Tile("📋", "Таблица / сравнение", "сравни") { prefill("Сравни таблицей: ") },
            Tile("🗺", "Схема / план", "план комнаты") { prefill("Нарисуй схему: ") }
        ),
        "Игры и характеры" to listOf(
            Tile("🎶", "Угадай мелодию", "игра песня музыка") { run("угадай мелодию") },
            Tile("❓", "Викторина", "игра вопросы") { prefill("Викторина про ") },
            Tile("🏙", "Города", "игра") { run("давай сыграем в города") },
            Tile("🧩", "Загадки", "игра") { run("загадай загадку") },
            Tile("🎭", "Характеры", "пират кот дворецкий робот голос стиль") { run("какие есть характеры") },
            Tile("🧮", "Мини-приложения", "песочница игра калькулятор") { startActivity(Intent(this, SandboxActivity::class.java).putExtra(SandboxActivity.EXTRA_LIST, true)) }
        ),
        "Навыки и обучение" to listOf(
            Tile("🛠", "Мои навыки", "умения") { run("мои навыки") },
            Tile("📜", "Промпт и навыки", "характер личность инструкция") { open(PromptSkillsActivity::class.java) },
            Tile("🪄", "Сценарии и схемы алгоритмов", "редактор шаги") { startActivity(Intent(this, PromptSkillsActivity::class.java).putExtra("tab", 2)) },
            Tile("⏺", "Записать показом", "запись сценария", needs = "accessibility") { run("запиши сценарий") },
            Tile("🎓", "Задачи, ассоциации, мысли", "научись обучение") { open(LearningActivity::class.java) },
            Tile("🔁", "Опыт и привычки", "награды эпизоды") { startActivity(Intent(this, LearningActivity::class.java).putExtra("tab", 3)) },
            Tile("🧾", "Что ты выучил", "выученное") { run("чему ты научился") },
            Tile("🌙", "Ночное обучение", "сон ночь") { run("начни ночное обучение") }
        ),
        "Настройки" to listOf(
            Tile("🔐", "Доступы и разрешения", "разрешения доступ shizuku шизуку права микрофон камера") { startActivity(AccessActivity.intent(this)) },
            Tile("⚙️", "Все настройки", "параметры голос энергия разрешения") { open(SettingsActivity::class.java) },
            Tile("🏠", "Домашний экран Frend", "рабочий стол лаунчер вторая ос приложения") { open(HomeActivity::class.java) },
            Tile("👋", "Жесты и виджет", "встряхнуть перевернуть экраном вниз виджет") { gestures() },
            Tile("📍", "Места", "дом работа геопозиция напомни когда приду", needs = "location") { open(PlacesActivity::class.java) },
            Tile("🩺", "Проверка: всё ли работает", "диагностика здоровье ошибки") { open(HealthActivity::class.java) },
            Tile("💾", "Место и автокопия", "кэш очистить резервная копия бэкап хранилище") { open(StorageActivity::class.java) },
            Tile("🚀", "Первая настройка", "мастер онбординг начать") { open(SetupActivity::class.java) }
        )
    )

    override fun build() {
        val search = field("Найти функцию: камера, заметки, перевод…", query)
        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(s: android.text.Editable?) { query = s?.toString().orEmpty(); fillGroups() }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        content.addView(search, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        groupsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(groupsBox)
        fillGroups()
        if (intent.getBooleanExtra(EXTRA_SCHEDULED, false)) { intent.removeExtra(EXTRA_SCHEDULED); scheduled() }
    }

    private var started = false

    /** Вернулись (например, выдав доступ): обновить пометки и подписи плиток. */
    override fun onResume() {
        super.onResume()
        if (started && ::groupsBox.isInitialized) fillGroups()
        started = true
    }

    private fun fillGroups() {
        groupsBox.removeAllViews()
        granted = AccessCheck.grantedSet(this)
        val all = groups()
        val q = query.trim().lowercase()
        if (q.isNotEmpty()) {
            val words = q.split(Regex("\\s+"))
            val found = all.flatMap { it.second }.filter { t -> val hay = (t.title + " " + t.keys).lowercase(); words.all { w -> hay.contains(w) } }
                .distinctBy { it.title }
            if (found.isEmpty()) {
                groupsBox.addView(label("Не нашёл «$query». Можно просто попросить ассистента в чате.", 14f, dim = true).apply { setPadding(dp(4), dp(20), dp(4), dp(8)) })
                button("💬 Спросить в чате: «$query»", groupsBox) { prefill(query) }
            } else group("Найдено", found)
            return
        }
        val recent = prefs.getString("hub_recent", "").orEmpty().split('\n').filter { it.isNotBlank() }
        // Ключ без текущего значения («Режимы: Эконом» → «Режимы»), чтобы недавние не терялись при смене
        val byTitle = all.flatMap { it.second }.associateBy { recentKey(it.title) }
        val recentTiles = recent.mapNotNull { byTitle[it] }.take(6)
        if (recentTiles.size >= 2) group("Недавние", recentTiles)
        all.forEach { (title, tiles) -> group(title, tiles) }
    }

    private fun recentKey(title: String) = title.substringBefore(":").trim()

    private fun remember(t: Tile) {
        val k = recentKey(t.title)
        val list = listOf(k) + prefs.getString("hub_recent", "").orEmpty().split('\n').filter { it.isNotBlank() && it != k }
        prefs.edit().putString("hub_recent", list.take(9).joinToString("\n")).apply()
    }

    private fun group(title: String, tiles: List<Tile>) {
        groupsBox.addView(label(title, 17f, bold = true).apply { setPadding(dp(2), dp(16), dp(2), dp(6)) })
        tiles.chunked(3).forEach { rowTiles ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            rowTiles.forEach { t -> row.addView(tile(t), LinearLayout.LayoutParams(0, dp(92), 1f).apply { marginEnd = dp(6); bottomMargin = dp(6) }) }
            repeat(3 - rowTiles.size) { row.addView(android.view.View(this), LinearLayout.LayoutParams(0, dp(92), 1f).apply { marginEnd = dp(6) }) }
            groupsBox.addView(row)
        }
    }

    private fun tile(t: Tile): MaterialCardView {
        val locked = t.needs != null && t.needs !in granted
        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            setPadding(dp(6), dp(8), dp(6), dp(8))
            addView(label(t.icon, 24f).apply { gravity = Gravity.CENTER })
            addView(label(t.title, 12.5f).apply { gravity = Gravity.CENTER; maxLines = 2; setPadding(0, dp(4), 0, 0) })
            if (locked) addView(label("🔒 нужен доступ", 10.5f, dim = true).apply { gravity = Gravity.CENTER; maxLines = 1 })
        }
        return MaterialCardView(this).apply {
            radius = dp(16).toFloat(); cardElevation = 0f
            setCardBackgroundColor(color(R.color.chat_surface))
            strokeWidth = dp(1); setStrokeColor(color(R.color.chat_stroke))
            isClickable = true; isFocusable = true
            contentDescription = t.title
            addView(inner)
            alpha = if (locked) 0.75f else 1f
            setOnClickListener { remember(t); if (locked) askAccess(t) else t.action() }
        }
    }

    /** Выданные доступы: считаются один раз на построение меню. */
    private var granted: Set<String> = emptySet()

    private fun mainMissing() = Access.items.count { it.main && it.id !in granted }

    /** Сколько проверок провалилось в последней «Проверке» (если она была не раньше недели назад). */
    private fun healthProblems(): Int {
        val (list, at) = HealthCheck.last(this) ?: return 0
        if (System.currentTimeMillis() - at > 7 * 86_400_000L) return 0
        return list.count { it.level == HealthCheck.FAIL }
    }

    /** Функции не хватает доступа: объяснить, что он даёт, и предложить выдать (или всё равно открыть). */
    private fun askAccess(t: Tile) {
        val a = Access.byId(t.needs ?: return) ?: return t.action()
        androidx.appcompat.app.AlertDialog.Builder(this).setTitle("${t.icon} ${t.title}")
            .setMessage("${Access.need(a.id)}\n\nС этим доступом работает:\n" + a.features.joinToString("\n") { "• $it" })
            .setPositiveButton("Разрешить") { _, _ -> startActivity(AccessActivity.intent(this, a.id)) }
            .setNeutralButton("Всё равно открыть") { _, _ -> t.action() }
            .setNegativeButton("Отмена", null).show()
    }

    private fun open(c: Class<*>) = startActivity(Intent(this, c))

    private fun chat(): Intent = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)

    /** Выполнить команду в чате. */
    private fun run(command: String) { startActivity(chat().putExtra(MainActivity.EXTRA_RUN, command)); finish() }

    /** Вставить начало просьбы в поле ввода чата. */
    /** Жесты телефоном и подсказка про виджет. */
    private fun gestures() {
        val names = arrayOf("Встряхнуть: Frend слушает команду (при включённом экране)", "Экраном вниз: тишина (пауза музыки и книги, Frend замолкает)")
        val checked = booleanArrayOf(Gestures.shakeOn(this), Gestures.flipOn(this))
        androidx.appcompat.app.AlertDialog.Builder(this).setTitle("Жесты")
            .setMultiChoiceItems(names, checked) { _, i, on -> checked[i] = on }
            .setPositiveButton("Сохранить") { _, _ ->
                Gestures.set(this, checked[0], checked[1])
                if (checked[0] && !AccessCheck.granted(this, "overlay"))
                    toast("Чтобы по встряхиванию открывалось окно, выдай «Поверх других окон» в «Доступах». Без него Frend слушает без окна")
                if ((checked[0] || checked[1]) && !AccessCheck.granted(this, "battery"))
                    toast("Совет: выдай «Без ограничений батареи», иначе жесты могут засыпать")
            }
            .setNeutralButton("Про виджет") { _, _ ->
                androidx.appcompat.app.AlertDialog.Builder(this).setTitle("Виджет Frend")
                    .setMessage("Долгое нажатие на пустое место рабочего стола → «Виджеты» → Frend. Кнопки: сказать, чат, продолжить книгу (пауза), Моя волна. Верхняя строка: что играет или читается.")
                    .setPositiveButton("ОК", null).show()
            }
            .setNegativeButton("Отмена", null).show()
    }

    private fun prefill(text: String) { startActivity(chat().putExtra(MainActivity.EXTRA_PREFILL, text)); finish() }

    /** Запланированные действия: список с отменой и добавление вручную. */
    private fun scheduled() {
        val jobs = ScheduledCommands.jobs(this).sortedBy { it.at }
        val items = jobs.map { (if (it.daily) "каждый день · " else "") + ScheduledCommands.describeWhen(it.at) + "\n" + it.command }.toTypedArray()
        val b = androidx.appcompat.app.AlertDialog.Builder(this).setTitle(if (jobs.isEmpty()) "Ничего не запланировано" else "Запланировано")
        if (jobs.isEmpty()) b.setMessage("Скажи или напиши: «через 5 минут напиши Максиму в WhatsApp доброе утро», «в 23:00 выключи Wi-Fi», «каждый день в 7:30 включи мою волну».")
        else b.setItems(items) { _, i -> jobMenu(jobs[i]) }
        b.setPositiveButton("Добавить") { _, _ -> addScheduled() }.setNegativeButton("Закрыть", null)
            .setNeutralButton("Что выполнено") { _, _ -> history() }.show()
    }

    /** Одно запланированное: выполнить сейчас, перенести, отменить. */
    private fun jobMenu(job: ScheduledCommands.Job) {
        val acts = arrayOf("▶ Выполнить сейчас", "🕑 Перенести", "✕ Отменить")
        androidx.appcompat.app.AlertDialog.Builder(this).setTitle(job.command).setItems(acts) { _, k ->
            when (k) {
                0 -> run(job.command)
                1 -> {
                    val whenField = field("Когда: через 10 минут · в 8:30 · завтра в 9")
                    formDialog("Перенести «${job.command.take(40)}»", listOf(whenField), "Перенести") { (w) ->
                        val parsed = ScheduledCommands.parse("$w ${job.command}".trim()) ?: ScheduledCommands.parse("запланируй $w ${job.command}")
                        if (parsed == null) toast("Не понял время. Пример: «через 10 минут» или «в 8:30»")
                        else { ScheduledCommands.cancelById(this, job.id); toast(ScheduledCommands.add(this, parsed.command, parsed.at, job.daily || parsed.daily)) }
                    }
                }
                else -> confirm("Отменить «${job.command}»?", "Отменить") { toast(ScheduledCommands.cancelById(this, job.id)) }
            }
        }.setNegativeButton("Назад") { _, _ -> scheduled() }.show()
    }

    /** Журнал: что и с каким результатом выполнилось по расписанию. */
    private fun history() {
        val list = ScheduledCommands.history(this)
        val f = java.text.SimpleDateFormat("d MMM HH:mm", java.util.Locale("ru"))
        val text = if (list.isEmpty()) "Пока ничего не выполнялось." else list.joinToString("\n\n") { "${f.format(java.util.Date(it.at))} — ${it.command}\n${it.result}" }
        androidx.appcompat.app.AlertDialog.Builder(this).setTitle("Выполнено по расписанию").setMessage(text).setPositiveButton("OK", null).show()
    }

    private fun addScheduled() {
        val cmd = field("Что сделать: напиши Максиму в WhatsApp доброе утро")
        val whenField = field("Когда: через 5 минут · в 8:30 · завтра в 9 · каждый день в 7:30")
        formDialog("Запланировать", listOf(cmd, whenField), "Запланировать") { (c, w) ->
            val parsed = ScheduledCommands.parse("$w $c".trim()) ?: ScheduledCommands.parse("запланируй $w $c")
            if (c.isBlank() || parsed == null) toast("Не понял время. Пример: «через 10 минут» или «в 8:30»")
            else toast(ScheduledCommands.add(this, parsed.command, parsed.at, parsed.daily))
        }
    }
}
