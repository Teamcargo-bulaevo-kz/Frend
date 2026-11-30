package com.example.assistant

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Сценарий сам учится вариантам. Показал «включи мой джем в YouTube Music» — ассистент через Groq:
 *  • придумывает, как ещё это можно попросить («поставь мой микс», «врубай мой джем», «музыку под меня в ютуб музыке»…) —
 *    фразы становятся фразами запуска и примерами для понималки (работают и без интернета);
 *  • узнаёт, как ещё могут называться нажатые кнопки («Мой джем» → «My Jam», «Мой микс») — если кнопку переименуют
 *    или телефон на другом языке, сценарий не сломается;
 *  • придумывает до трёх похожих задач на основе того же пути («включи супермикс», «включи мою волну в YouTube Music») —
 *    они сохраняются как отдельные сценарии с пометкой «придумано» и сами чинятся, если шаг не подошёл.
 * Запускается само после записи или обучения словами, раз в 5 дней — для новых сценариев, и кнопкой «✨ Варианты».
 */
object ScenarioTrainer {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun expandInBackground(context: Context, name: String) {
        if (BuildConfig.GROQ_API_KEY.isBlank()) return
        val app = context.applicationContext
        scope.launch {
            val sc = ScreenAgent.scripts(app).firstOrNull { it.name.equals(name, true) } ?: return@launch
            val msg = try { expand(app, sc) } catch (_: Exception) { return@launch }
            if (msg.startsWith("Придумал")) { ChatHistory.append(app, "assistant", msg); ChatHistory.onChanged?.invoke() }
        }
    }

    /** Все ещё не расширенные свои сценарии (для тихого дообучения раз в 5 дней). */
    suspend fun expandAll(context: Context): Int {
        var n = 0
        for (sc in ScreenAgent.scripts(context).filter { !it.expanded && !it.auto }.take(6)) {
            if (expand(context, sc).startsWith("Придумал")) n++
        }
        return n
    }

    suspend fun expand(context: Context, sc: ScreenAgent.Saved): String = withContext(Dispatchers.IO) {
        if (BuildConfig.GROQ_API_KEY.isBlank()) return@withContext "Чтобы придумать варианты, нужен интернет-ассистент (ключ Groq)."
        val client = GroqClient(BuildConfig.GROQ_API_KEY, context.applicationContext)
        val labels = AgentScript.labelsOf(sc.steps)
        val prompt = "Ты помогаешь голосовому ассистенту в Android-телефоне учиться. Есть сценарий действий на экране.\n" +
            "Название: «${sc.name}». Задача: «${sc.goal}». Шаги (JSON): ${AgentScript.toJson(sc.steps)}\n" +
            "1) phrases — 15 разных способов попросить ЭТО ЖЕ голосом по-русски: разговорно, коротко, со сленгом и с частыми ошибками распознавания речи, без «пожалуйста».\n" +
            "2) labels — для каждой надписи кнопки ${if (labels.isEmpty()) "(их нет — пустой объект)" else labels.joinToString(", ") { "«$it»" }} до 3 вариантов, как она может называться в другой версии приложения или по-английски.\n" +
            "3) similar — до 3 похожих ПОЛЕЗНЫХ задач на основе этого же пути, с изменёнными шагами (тот же формат шагов: open_app, open_url, tap {text}, type, enter, send, scroll, swipe, wait, read, task {text}) и 5 фразами для каждой. Не придумывай опасного (оплата, удаление).\n" +
            "Ответь ТОЛЬКО JSON: {\"phrases\":[…],\"labels\":{\"надпись\":[\"вариант\"]},\"similar\":[{\"name\":\"…\",\"goal\":\"…\",\"phrases\":[…],\"steps\":[…]}]}"
        val messages = JSONArray().put(JSONObject().put("role", "user").put("content", prompt))
        val text = try { (client.sendConversation(messages, null, effort = "low", maxTokens = 2500) as? GroqResult.FinalText)?.text.orEmpty() }
            catch (e: Exception) { return@withContext "Не получилось придумать варианты: ${FriendlyError.text(e)}" }
        val ex = AgentScript.parseExpansion(text) ?: return@withContext "Не получилось придумать варианты: модель ответила непонятно. Попробуй ещё раз."
        val triggers = (sc.triggers + ex.phrases.map { TextMatch.normalize(it) }).filter { it.isNotBlank() }.distinct().take(40)
        ScreenAgent.saveScript(context, sc.name, sc.goal, AgentScript.applyAlts(sc.steps, ex.labels), triggers, expanded = true, auto = sc.auto)
        val existing = ScreenAgent.scripts(context).map { TextMatch.normalize(it.name) }.toSet()
        val added = ex.similar.filter { TextMatch.normalize(it.name) !in existing && it.steps.none { s -> AgentScript.risky(s.text, "") && s.action == "tap" } }
        added.forEach { sim ->
            ScreenAgent.saveScript(context, sim.name, sim.goal, AgentScript.applyAlts(sim.steps, ex.labels),
                sim.phrases.map { TextMatch.normalize(it) } + sim.name, expanded = true, auto = true)
        }
        val altCount = ex.labels.values.sumOf { it.size }
        "Придумал для «${sc.name}»: ${ex.phrases.size} фраз, $altCount других надписей кнопок" +
            (if (added.isNotEmpty()) ", похожие задачи: ${added.joinToString(", ") { "«${it.name}»" }}" else "") +
            ". Теперь понимаю, например: «${ex.phrases.take(3).joinToString("», «")}»."
    }
}
