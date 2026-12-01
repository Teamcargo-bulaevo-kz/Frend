package com.example.assistant

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Ход мыслей ассистента: по каждому заданию на экране, сценарию, учебной попытке и ночному разбору —
 * что он думал, что решил, какие шаги сделал и что вышло. Видно в «Обучение → Мысли»; удачный ход можно
 * сохранить сценарием и поправить в редакторе. Хранится в Assistant/База/мысли.json (последние 40).
 */
object AgentTrace {

    data class Round(val app: String, val thought: String, val say: String, val steps: String, val log: List<String>, val failure: String?)
    data class Run(val at: Long, val kind: String, val goal: String, val rounds: List<Round>, val result: String, val ok: Boolean, val script: String)

    private const val MAX = 40
    private var current: MutableList<Round>? = null
    private var currentGoal = ""
    private var currentKind = ""
    private var startedAt = 0L

    @Synchronized
    fun begin(goal: String, kind: String) {
        current = ArrayList(); currentGoal = goal; currentKind = kind; startedAt = System.currentTimeMillis()
    }

    @Synchronized
    fun round(app: String, thought: String, say: String, steps: String, log: List<String>, failure: String?) {
        current?.add(Round(app, thought.take(400), say.take(200), steps.take(3000), log.takeLast(20).map { it.take(120) }, failure?.take(200)))
    }

    /** Сколько кругов записано в текущем задании — чтобы потом взять только свои (учебная попытка внутри ночи). */
    @Synchronized
    fun mark(): Int = current?.size ?: 0

    @Synchronized
    fun roundsSince(mark: Int): List<Round> = current?.drop(mark).orEmpty()

    @Synchronized
    fun finish(context: Context, result: String, ok: Boolean, script: String) {
        val rounds = current ?: return
        current = null
        save(context, Run(startedAt, currentKind, currentGoal, rounds.toList(), VisualSpec.plain(result).take(600), ok, script.take(6000)))
    }

    /** Отдельная запись (ночной разбор, учебная попытка). */
    fun note(context: Context, kind: String, goal: String, thoughts: List<String>, result: String, ok: Boolean) =
        save(context, Run(System.currentTimeMillis(), kind, goal, thoughts.map { Round("", it, "", "", emptyList(), null) }, result, ok, ""))

    private fun file(context: Context) = File(OfflineBrain.dataDir(context), "мысли.json")

    @Synchronized
    private fun save(context: Context, run: Run) {
        try {
            val f = file(context)
            val a = if (f.exists()) JSONArray(f.readText()) else JSONArray()
            a.put(toJson(run))
            val keep = JSONArray(); for (i in maxOf(0, a.length() - MAX) until a.length()) keep.put(a.get(i))
            f.writeText(keep.toString())
        } catch (_: Exception) {}
    }

    fun toJson(r: Run): JSONObject = JSONObject().put("at", r.at).put("kind", r.kind).put("goal", r.goal).put("result", r.result).put("ok", r.ok)
        .put("script", r.script).put("rounds", JSONArray().apply {
            r.rounds.forEach { x ->
                put(JSONObject().put("app", x.app).put("thought", x.thought).put("say", x.say).put("steps", x.steps)
                    .put("log", JSONArray(x.log)).put("failure", x.failure ?: ""))
            }
        })

    fun parse(o: JSONObject): Run = Run(o.optLong("at"), o.optString("kind"), o.optString("goal"),
        o.optJSONArray("rounds")?.let { a -> (0 until a.length()).map { a.getJSONObject(it) }.map { x ->
            Round(x.optString("app"), x.optString("thought"), x.optString("say"), x.optString("steps"),
                x.optJSONArray("log")?.let { l -> (0 until l.length()).map { l.optString(it) } }.orEmpty(), x.optString("failure").ifBlank { null })
        } }.orEmpty(), o.optString("result"), o.optBoolean("ok"), o.optString("script"))

    fun all(context: Context): List<Run> = try {
        val a = JSONArray(file(context).readText())
        (0 until a.length()).map { parse(a.getJSONObject(it)) }.reversed()
    } catch (_: Exception) { emptyList() }

    /** Текст хода мыслей для экрана. Чистая логика. */
    fun describe(r: Run): String = buildString {
        append("Задача: ").append(r.goal).append('\n')
        r.rounds.forEachIndexed { i, x ->
            append("\n— Круг ${i + 1}").append(if (x.app.isNotBlank()) " (${x.app})" else "").append('\n')
            if (x.thought.isNotBlank()) append("💭 ").append(x.thought).append('\n')
            if (x.say.isNotBlank()) append("🗣 ").append(x.say).append('\n')
            if (x.log.isNotEmpty()) append("▶ ").append(x.log.joinToString("; ")).append('\n')
            x.failure?.let { append("✗ ").append(it).append('\n') }
        }
        append("\nИтог: ").append(if (r.ok) "✓ " else "✗ ").append(r.result)
    }
}
