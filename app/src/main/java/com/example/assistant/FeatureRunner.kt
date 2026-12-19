package com.example.assistant

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Команды функций («открой обучение», «режим эконом», «покажи разрешения», «сводка дня»…): канон из [FeatureCommands]
 * превращается здесь в действие. Вынесено из AssistantRepository, чтобы тот был короче.
 * @param apps действия с приложениями (список, изучение) — живут в AssistantRepository
 */
class FeatureRunner(private val context: Context, private val apps: suspend (String, String) -> String) {

    suspend fun run(key: String): String {
        fun open(c: Class<*>, title: String, extra: (android.content.Intent) -> Unit = {}): String {
            val i = android.content.Intent(context, c).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            extra(i)
            return if (PhoneActions.launch(context, i)) "Открываю: $title" else "Не получилось открыть «$title»"
        }
        return when (key) {
            "open_experience" -> open(LearningActivity::class.java, "опыт") { it.putExtra("tab", 3) }
            "open_home" -> open(HomeActivity::class.java, "домашний экран Frend")
            "habits_list" -> {
                val h = withContext(Dispatchers.IO) { Experience.habits(Experience.episodes(context), System.currentTimeMillis()) }
                if (h.isEmpty()) "Привычек пока не вижу: нужно хотя бы 4 дня одинаковых просьб примерно в одно время."
                else "Твои привычки:\n" + h.take(8).joinToString("\n") { "• «${it.prompt}» около ${Experience.hhmm(it.minuteOfDay)}" + (if (it.weekdaysOnly) " по будням" else "") + " (${it.days} дн.)" } +
                    "\nСделать какую-то сам каждый день — «Обучение → Опыт»."
            }
            "weekly_report" -> withContext(Dispatchers.IO) { WeeklyReport.make(context) }
            "power_eco", "power_normal", "power_max" -> withContext(Dispatchers.Main) {
                PowerMode.set(context, when (key) { "power_eco" -> PowerMode.ECO; "power_max" -> PowerMode.MAX; else -> PowerMode.NORMAL })
                "Включил режим «${PowerMode.title(PowerMode.chosen(context))}»: ${PowerMode.describe(PowerMode.chosen(context))}."
            }
            "power_status" -> PowerMode.status(context)
            "depth_deep", "depth_fast", "depth_normal" -> {
                ModePicker.setDepth(context, when (key) { "depth_deep" -> Modes.DEEP; "depth_fast" -> Modes.FAST; else -> Modes.NORMAL })
                val d = ModePicker.depth(context)
                "Глубина ответа: «${Modes.depthTitle(d)}» — ${Modes.depthDescribe(d)}."
            }
            "access_open" -> withContext(Dispatchers.Main) {
                PhoneActions.launch(context, AccessActivity.intent(context).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                Access.summary(AccessCheck.grantedSet(context)) + " Открыл «Доступы и разрешения»: там видно, что каждое даёт, и кнопка «Разрешить»."
            }
            "modes_open" -> withContext(Dispatchers.Main) {
                val i = android.content.Intent(context, MainActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra(MainActivity.EXTRA_MODES, true)
                PhoneActions.launch(context, i)
                "Режимы сейчас: " + ModePicker.pill(context).removeSuffix(" ▾") + ". Открыл выбор."
            }
            "open_draw" -> withContext(Dispatchers.Main) {
                context.startActivity(DrawActivity.intent(context).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                "Открыл холст: рисуй пальцем. «🤖 Что это?» — угадаю рисунок, «✍️ Распознай и реши» — прочитаю написанное и решу пример."
            }
            "camera_live", "camera_describe", "camera_read" -> withContext(Dispatchers.Main) {
                context.startActivity(CameraActivity.intent(context, when (key) { "camera_describe" -> "describe"; "camera_read" -> "read"; else -> null })
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                when (key) {
                    "camera_describe" -> "Открываю камеру — наведи на то, что хочешь показать, сейчас скажу, что вижу."
                    "camera_read" -> "Открываю камеру — наведи на текст, прочитаю."
                    else -> "Открываю умную камеру: предметы подписываются прямо на видео. «🗣» — озвучивать, «🔍» — что это, «📖» — прочитать текст."
                }
            }
            "process_now" -> withContext(Dispatchers.IO) {
                val lines = Experience.sleep(context) + PhoneCapabilities.scan(context)
                "Обработал опыт и память:\n" + lines.joinToString("\n") { "• $it" } + "\nПолная обработка с разбором ошибок — в разрешённое время (" +
                    PowerMode.window(context).let { (f, t) -> "${PowerMode.hhmm(f)}–${PowerMode.hhmm(t)}" } + ")."
            }
            "backup_now" -> withContext(Dispatchers.IO) {
                val (f, what) = Backup.export(context)
                "Сохранил всё выученное в файл «${f.name}» (${f.parentFile?.name}): $what. Восстановить: Настройки → Самообучение → «Восстановить из копии»."
            }
            "context_now" -> withContext(Dispatchers.IO) {
                ContextSense.invalidate()
                val s = ContextSense.current(context)
                val d = ContextSense.describe(s).ifBlank { "ничего особенного не вижу" }
                "Сейчас: $d." + (if (s.net == "wifi" && s.ssid.isBlank()) "\nИмя сети Wi-Fi не вижу — дай разрешение на местоположение (Настройки → Самообучение), чтобы я узнавал дом и работу." else "")
            }
            "situations_list" -> withContext(Dispatchers.IO) {
                val rules = Situations.rules(context)
                val learned = try { Observations.habits(context) } catch (_: Exception) { emptyList() }
                val lines = rules.map { "• когда ${Observations.eventWords(it.event)} → «${it.command}» (" + (when (it.mode) { "auto" -> "делаю сам"; "ask" -> "спрашиваю"; else -> "выключено" }) + ")" } +
                    learned.filter { h -> rules.none { it.event == h.event } }.take(5).map { "• заметил: когда ${Observations.eventWords(it.event)}, ты обычно «${it.command}» (${it.days} из ${it.eventDays} дн.)" }
                if (lines.isEmpty()) "Ситуаций пока нет. Я замечаю, что ты делаешь после того, как подключаешь машину, наушники, зарядку или приходишь в свой Wi-Fi, — через несколько дней предложу делать это сам."
                else "Ситуации:\n" + lines.joinToString("\n") + "\nНастроить — «Обучение → Опыт»."
            }
            "sleep_now" -> withContext(Dispatchers.IO) {
                val lines = Experience.sleep(context) + PhoneCapabilities.scan(context)
                "Разобрал опыт:\n" + lines.joinToString("\n") { "• $it" }
            }
            "explain_last" -> Decisions.explain(Decisions.last)
            "night_start" -> NightTrainer.start(context)
            "goals_list" -> LearningGoals.listText(context)
            "goals_practice" -> {
                if (LearningGoals.pending(context).isEmpty()) "Задач на обучение в очереди нет. Скажи: «научись …»."
                else ScreenAgent.work(context, "🎓 Учусь") { LearningGoals.practice(context).joinToString("\n") }
            }
            "open_learning" -> open(LearningActivity::class.java, "обучение") { it.putExtra("tab", 0) }
            "open_thoughts" -> open(LearningActivity::class.java, "мысли ассистента") { it.putExtra("tab", 2) }
            "open_associations" -> open(LearningActivity::class.java, "ассоциации") { it.putExtra("tab", 1) }
            "open_flows" -> open(PromptSkillsActivity::class.java, "схемы алгоритмов") { it.putExtra("tab", 2) }
            "apps_learn_all" -> AppLearner.learnAll(context)
            "apps_github" -> GitHubApps.sync(context)
            "apps_list" -> apps("list", "")
            "apps_learn_current" -> {
                val svc = AssistantAccessibilityService.instance
                val pkg = svc?.currentPackage().orEmpty()
                if (svc == null || pkg.isBlank() || pkg == context.packageName) "Открой нужное приложение и скажи «Пятница, изучи это приложение»."
                else AppLearner.learn(context, svc.currentAppLabel())
            }
            "agent_on" -> ScreenAgent.setMode(context, true)
            "agent_off" -> ScreenAgent.setMode(context, false)
            "scripts" -> ScreenAgent.manage(context, "мои сценарии") ?: ""
            "record" -> ScreenRecorder.start(context, "")
            "record_stop" -> ScreenRecorder.finish(context, null)
            "scheduled" -> ScheduledCommands.list(context)
            "scheduled_cancel_all" -> ScheduledCommands.cancel(context, "все")
            "open_notes" -> open(NotesActivity::class.java, "заметки и память")
            "open_explorer" -> open(ExplorerActivity::class.java, "проводник")
            "open_hub" -> open(HubActivity::class.java, "меню возможностей")
            "open_prompt" -> open(PromptSkillsActivity::class.java, "промпт и навыки")
            "clarify_often" -> { PromptStore.setClarifyLevel(context, "often"); "Хорошо, буду уточнять чаще: если что-то неясно — сначала спрошу." }
            "clarify_normal" -> { PromptStore.setClarifyLevel(context, "normal"); "Хорошо: переспрашиваю, только когда не уверен." }
            "clarify_never" -> { PromptStore.setClarifyLevel(context, "never"); "Хорошо, без лишних вопросов: делаю самое вероятное и говорю, как понял. Перед необратимым всё равно спрошу." }
            "visual_often" -> { PromptStore.setVisualLevel(context, "often"); "Буду показывать наглядно почти всегда." }
            "visual_rare" -> { PromptStore.setVisualLevel(context, "rare"); "Схемы и диаграммы — только по просьбе." }
            "brief_day" -> withContext(Dispatchers.IO) { DayBrief.make(context) }
            "brief_evening" -> withContext(Dispatchers.IO) { DayBrief.make(context, evening = true) }
            "brief_on" -> DayBrief.schedule(context, DayBrief.scheduledAt(context) ?: (8 * 60))
            "brief_off" -> DayBrief.schedule(context, null)
            "missed" -> withContext(Dispatchers.IO) { MissedWatch.summary(context) }
            "limit_status" -> ModelBudget.describe(context) + AnswerCache.count(context).let { n -> if (n > 0) " Ответов в памяти: $n." else "" }
            "health_check" -> withContext(Dispatchers.IO) {
                val list = HealthCheck.run(context, pingModel = true)
                HealthCheck.save(context, list)
                val bad = list.filter { !it.ok }
                if (bad.isNotEmpty()) withContext(Dispatchers.Main) { open(HealthActivity::class.java, "проверка") }
                HealthCheck.text(list)
            }
            "setup_open" -> open(SetupActivity::class.java, "первая настройка")
            "storage_open" -> {
                val r = withContext(Dispatchers.IO) { Storage.scan(context) }
                open(StorageActivity::class.java, "место")
                Storage.summary(r)
            }
            "storage_clean" -> withContext(Dispatchers.IO) {
                val freed = Storage.clean(context)
                "Очистил кэш Frend: ${Storage.size(freed)}. Выученное, книги, заметки и копии не трогал."
            }
            "autobackup_on" -> { AutoBackup.setOn(context, true); "Автокопия включена: раз в неделю (на зарядке или при заряде от 50%), в «${AutoBackup.where(context)}». Старые копии не удаляю." }
            "autobackup_off" -> { AutoBackup.setOn(context, false); "Автокопия выключена. Сделать копию вручную: «сделай резервную копию»." }
            else -> "Не понял команду."
        }
    }
}
