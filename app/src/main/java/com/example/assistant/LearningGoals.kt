package com.example.assistant

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Задачи на обучение: «научись включать мой джем в YouTube Music», «научись находить мои заказы на Ozon».
 * Ассистент учится сам: делает учебную попытку на экране (до цели, но без отправки, звонков и оплат), потом
 * разбирает свой ход мыслей — получилось ли, где ошибся, какой кратчайший путь — и сохраняет чистый сценарий
 * с фразами запуска и заметкой о том, что понял. Не вышло — пишет почему и пробует снова (до 3 раз; ночью — сам).
 * Задачи видно и можно править в «Обучение → Задачи». Хранится в Assistant/База/цели.json.
 */
object LearningGoals {

    data class Goal(val id: String, val text: String, val status: String, val attempts: Int, val result: String, val scenario: String,
                    val created: Long, val updated: Long)

    data class Reflection(val achieved: Boolean, val mistakes: String, val rule: String, val scenario: AgentScript.Similar?)

    // ---------------------------------------------------------------- разбор фраз (чистая логика)

    private val learnRe = Regex("^(?:научись|выучи|научи себя|освой|разберись как|пойми как|задача на обучение)\\s+(.{4,120})$")

    /** «Научись включать мой джем» → «включать мой джем». null — не задача (есть «:», «когда я говорю…», «пользоваться приложением»). */
    fun parseLearn(prompt: String): String? {
        if (prompt.contains(':')) return null
        val t = TextMatch.normalize(prompt)
        val m = learnRe.find(t) ?: return null
        val goal = m.groupValues[1].trim()
        if (goal.startsWith("когда") || goal.startsWith("пользоваться ") || goal.startsWith("приложени") || goal.startsWith("все приложения")) return null
        return goal
    }

    /** Ответ модели после учебной попытки. */
    fun parseReflection(text: String): Reflection? {
        val start = text.indexOf('{'); val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return try {
            val o = JSONObject(text.substring(start, end + 1))
            val sc = o.optJSONObject("scenario")?.let { x ->
                val steps = AgentScript.parseSteps(x.optJSONArray("steps"), 0)
                val name = x.optString("name").trim()
                if (name.isBlank() || steps.isEmpty()) null
                else AgentScript.Similar(name.take(60), x.optString("goal", name), x.optJSONArray("triggers")?.let { a -> (0 until a.length()).map { a.optString(it).trim().lowercase() }.filter { it.length in 2..80 } }.orEmpty(), steps)
            }
            Reflection(o.optBoolean("achieved"), o.optString("mistakes").trim().take(400), o.optString("rule").trim().take(200), sc)
        } catch (_: Exception) { null }
    }

    // ---------------------------------------------------------------- хранение

    private fun file(context: Context) = File(OfflineBrain.dataDir(context), "цели.json")

    fun all(context: Context): List<Goal> = try {
        val a = JSONArray(file(context).readText())
        (0 until a.length()).map { a.getJSONObject(it) }.map {
            Goal(it.optString("id"), it.optString("text"), it.optString("status", "new"), it.optInt("attempts"), it.optString("result"),
                it.optString("scenario"), it.optLong("created"), it.optLong("updated"))
        }
    } catch (_: Exception) { emptyList() }

    @Synchronized
    private fun saveAll(context: Context, list: List<Goal>) {
        val a = JSONArray()
        list.forEach { g -> a.put(JSONObject().put("id", g.id).put("text", g.text).put("status", g.status).put("attempts", g.attempts)
            .put("result", g.result).put("scenario", g.scenario).put("created", g.created).put("updated", g.updated)) }
        file(context).writeText(a.toString(2))
    }

    fun add(context: Context, text: String): Goal {
        val now = System.currentTimeMillis()
        val g = Goal("g$now", text.trim().take(200), "new", 0, "", "", now, now)
        saveAll(context, all(context).filterNot { TextMatch.normalize(it.text) == TextMatch.normalize(text) } + g)
        return g
    }

    fun update(context: Context, g: Goal) = saveAll(context, all(context).map { if (it.id == g.id) g.copy(updated = System.currentTimeMillis()) else it })

    fun remove(context: Context, id: String) = saveAll(context, all(context).filterNot { it.id == id })

    fun pending(context: Context) = all(context).filter { it.status == "new" || it.status == "failed" && it.attempts < 3 }

    fun listText(context: Context): String {
        val all = all(context)
        if (all.isEmpty()) return "Задач на обучение нет. Скажи: «научись включать мой джем в YouTube Music» — разберусь сам."
        val items = all.map { g ->
            Visual.Item(g.text, when (g.status) { "done" -> "выучено" + if (g.scenario.isNotBlank()) ": сценарий «${g.scenario}»" else ""; "failed" -> "не вышло (${g.attempts}): ${g.result.take(80)}"; else -> "в очереди" },
                done = g.status == "done")
        }
        return "Задачи на обучение: ${all.size}, выучено ${all.count { it.status == "done" }}. «Учись сейчас» — начну." + VisualSpec.block(VisualSpec.listJson("Учусь", "check", items))
    }

    // ---------------------------------------------------------------- учёба

    /** Учебные попытки по задачам в очереди (до limit). Должно вызываться внутри ScreenAgent.work. */
    suspend fun practice(context: Context, limit: Int = 3): List<String> {
        val out = ArrayList<String>()
        if (AssistantAccessibilityService.instance == null) return listOf("Задачи: нужна служба специальных возможностей.")
        if (BuildConfig.GROQ_API_KEY.isBlank()) return listOf("Задачи: нужен интернет-ассистент (ключ Groq).")
        for (g in pending(context).take(limit)) {
            if (ScreenAgent.stopped()) break
            ScreenAgent.status("🎓 Учусь: ${g.text}")
            ScreenAgent.practice = true
            val mark = AgentTrace.mark()
            val result = try { ScreenAgent.run(context, g.text, useSaved = false) } finally { ScreenAgent.practice = false }
            // Ход мыслей именно этой попытки
            val trace = AgentTrace.Run(System.currentTimeMillis(), "practice", g.text, AgentTrace.roundsSince(mark), VisualSpec.plain(result), false, "")
            val reflection = reflect(context, g.text, result, trace)
            if (reflection?.achieved == true && reflection.scenario != null) {
                val sc = reflection.scenario
                ScreenAgent.saveScript(context, sc.name, sc.goal.ifBlank { g.text }, sc.steps, sc.phrases + sc.name + g.text, expanded = false, auto = true,
                    reason = "учебная задача", note = "Задача «${g.text}». ${reflection.mistakes}".trim())
                update(context, g.copy(status = "done", attempts = g.attempts + 1, result = reflection.mistakes.ifBlank { "получилось" }, scenario = sc.name))
                ScenarioTrainer.expandInBackground(context, sc.name)
                out += "✓ «${g.text}» — выучил, сценарий «${sc.name}»"
            } else {
                update(context, g.copy(status = "failed", attempts = g.attempts + 1, result = reflection?.mistakes?.ifBlank { null } ?: VisualSpec.plain(result).take(200)))
                out += "✗ «${g.text}» — пока не вышло: ${(reflection?.mistakes ?: result).take(100)}"
            }
            reflection?.rule?.takeIf { it.isNotBlank() }?.let { PromptStore.addSelfRules(context, listOf(it)) }
            AgentTrace.note(context, "goal", g.text, listOfNotNull(reflection?.mistakes?.takeIf { it.isNotBlank() }?.let { "Разбор: $it" },
                reflection?.rule?.takeIf { it.isNotBlank() }?.let { "Правило: $it" }), result, reflection?.achieved == true)
            withContextMainHome()
        }
        if (out.isEmpty()) out += "Задач на обучение в очереди нет."
        return out
    }

    private suspend fun withContextMainHome() = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
        AssistantAccessibilityService.instance?.globalAction("home")
    }

    private suspend fun reflect(context: Context, goal: String, result: String, trace: AgentTrace.Run?): Reflection? {
        val prompt = "Ты — ассистент в Android-телефоне, учишься выполнять задачу «$goal». Вот твоя учебная попытка (ход мыслей и шаги):\n" +
            (trace?.let { AgentTrace.describe(it).take(5000) } ?: "нет записи") + "\nИтог: $result\n\n" +
            "Подумай: достигнута ли цель (achieved; дойти до отправки и не отправить — это тоже достигнуто), где ты ошибался или делал лишнее (mistakes, коротко), " +
            "какое правило вывести на будущее (rule, одно предложение или пусто). Если цель достигнута — составь ЧИСТЫЙ сценарий кратчайшим путём " +
            "(scenario: name, goal, triggers — 6 фраз, как пользователь будет просить, steps — формат: open_app {text}, open_url {text}, tap {text, alts[]}, type {text}, enter, wait {sec}, wait_video, swipe {dir}, scroll {dir}, read, task {text}; " +
            "нажимай по надписям, без номеров элементов; отправку, звонок и оплату НЕ включай). " +
            "Ответь ТОЛЬКО JSON {\"achieved\":true,\"mistakes\":\"…\",\"rule\":\"…\",\"scenario\":{…}}"
        val text = try {
            (GroqClient(BuildConfig.GROQ_API_KEY, context).sendConversation(JSONArray().put(JSONObject().put("role", "user").put("content", prompt)), null,
                effort = "medium", maxTokens = 2500) as? GroqResult.FinalText)?.text.orEmpty()
        } catch (_: Exception) { "" }
        return parseReflection(text)
    }
}
