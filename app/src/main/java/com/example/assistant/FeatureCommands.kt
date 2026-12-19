package com.example.assistant

/**
 * Команды новых функций (управление экраном, сценарии, запись, расписание, экраны приложения, уточнения,
 * наглядность). Канонические фразы — в assets/brain/features.tsv: понималка сводит к ним разговорные варианты,
 * а этот разбор превращает канон в действие. Чистый Kotlin, есть тесты.
 */
object FeatureCommands {

    private val canon = mapOf(
        "включи управление экраном" to "agent_on",
        "выключи управление экраном" to "agent_off",
        "мои сценарии" to "scripts",
        "запиши сценарий" to "record",
        "закончи запись сценария" to "record_stop",
        "что запланировано" to "scheduled",
        "отмени все запланированное" to "scheduled_cancel_all",
        "открой заметки" to "open_notes",
        "открой проводник" to "open_explorer",
        "открой меню возможностей" to "open_hub",
        "открой промпт и навыки" to "open_prompt",
        "переспрашивай чаще" to "clarify_often",
        "переспрашивай если не уверен" to "clarify_normal",
        "не переспрашивай" to "clarify_never",
        "показывай наглядно чаще" to "visual_often",
        "показывай схемы реже" to "visual_rare",
        "изучи все приложения" to "apps_learn_all",
        "изучи мои приложения с гитхаба" to "apps_github",
        "покажи мои приложения" to "apps_list",
        "изучи это приложение" to "apps_learn_current",
        "начни ночное обучение" to "night_start",
        "чему ты учишься" to "goals_list",
        "учись сейчас" to "goals_practice",
        "открой обучение" to "open_learning",
        "покажи свои мысли" to "open_thoughts",
        "мои ассоциации" to "open_associations",
        "почему ты так сделал" to "explain_last",
        "открой схемы алгоритмов" to "open_flows",
        "покажи свой опыт" to "open_experience",
        "открой домашний экран" to "open_home",
        "мои привычки" to "habits_list",
        "перебери опыт" to "sleep_now",
        "отчет за неделю" to "weekly_report",
        "сделай резервную копию" to "backup_now",
        "что вокруг" to "context_now",
        "мои ситуации" to "situations_list",
        "экономный режим ассистента" to "power_eco",
        "обычный режим ассистента" to "power_normal",
        "максимальный режим ассистента" to "power_max",
        "какой режим питания" to "power_status",
        "думай глубже" to "depth_deep",
        "отвечай быстрее" to "depth_fast",
        "обычная глубина ответов" to "depth_normal",
        "покажи режимы" to "modes_open",
        "покажи разрешения" to "access_open",
        "обработай опыт сейчас" to "process_now",
        "включи умную камеру" to "camera_live",
        "что ты видишь через камеру" to "camera_describe",
        "прочитай через камеру" to "camera_read",
        "давай порисуем" to "open_draw",
        "сводка дня" to "brief_day",
        "итоги дня" to "brief_evening",
        "что я пропустил" to "missed",
        "сколько осталось лимита" to "limit_status",
        "проверь все ли работает" to "health_check",
        "первая настройка" to "setup_open",
        "сколько места занимает френд" to "storage_open",
        "очисти кэш френда" to "storage_clean",
        "включи утреннюю сводку" to "brief_on",
        "выключи утреннюю сводку" to "brief_off",
        "включи автокопию" to "autobackup_on",
        "выключи автокопию" to "autobackup_off"
    )

    val canonicals: Set<String> get() = canon.keys

    /** Ключ действия или null. */
    fun parse(text: String): String? {
        val t = TextMatch.normalize(text)
        canon[t]?.let { return it }
        return when {
            Regex("^(уточняй|переспрашивай) (чаще|всегда|побольше)$").matches(t) -> "clarify_often"
            Regex("^(не переспрашивай|не уточняй|хватит переспрашивать)$").matches(t) -> "clarify_never"
            t == "открой проводник ассистента" || t == "открой проводник файлов" -> "open_explorer"
            t == "открой меню" || t == "покажи меню" -> "open_hub"
            Regex("^(покажи |сделай |дай )?(отчет|итоги) (за|по) недел[юиь]$").matches(t) -> "weekly_report"
            Regex("^(включи |поставь |перейди в |переключи на |переключись на )?(экономн[а-яё]+|энергосберегающ[а-яё]+) режим (ассистента|помощника|фрэнда|френда)$").matches(t) -> "power_eco"
            Regex("^(включи |поставь |перейди в |переключи на |переключись на )?(максимальн[а-яё]+|полн[а-яё]+) режим (ассистента|помощника|фрэнда|френда)$").matches(t) -> "power_max"
            Regex("^(включи |поставь |перейди в |переключи на |переключись на )?(обычн[а-яё]+|нормальн[а-яё]+|сбалансированн[а-яё]+) режим (ассистента|помощника|фрэнда|френда)$").matches(t) -> "power_normal"
            Regex("^(сделай |сохрани )?(резервную копию|бэкап|бекап)( всего| всего выученного)?$").matches(t) -> "backup_now"
            Regex("^(а )?(почему|зачем|с чего) (ты )?(так )?(сделал|ответил|решил|это сделал|это включил|включил|открыл)$").matches(t) -> "explain_last"
            Regex("^(что|чего) (я )?(пропустил|пропустила|пропустили)( пока меня не было)?$").matches(t) -> "missed"
            Regex("^(дай |сделай |покажи |расскажи )?(утреннюю |вечернюю )?(сводку|сводка)( дня| на день| на сегодня)?$").matches(t) ->
                if (t.contains("вечерн")) "brief_evening" else "brief_day"
            Regex("^(подведи |покажи )?(итоги|итог) (дня|за день|сегодняшнего дня)$").matches(t) -> "brief_evening"
            else -> null
        }
    }
}
