package com.example.assistant

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Ассоциации — что для тебя значат твои слова. «Мой джем» → сценарий «YouTube Music: мой джем»,
 * «я дома» → команда «включи вайфай», «как там мама» → ответ «Позвони ей, у неё день рождения 12 мая»,
 * «чайник» → команда приложения. Создаёшь и правишь сам («Обучение → Ассоциации»), голосом («свяжи „мой джем“
 * с „включи мой джем в ютуб музыке“»), их предлагает и модель (по ошибкам и истории) — ты принимаешь.
 * Работают и без интернета: точное совпадение (с местами {x}) и похожие фразы через понималку.
 * Хранится в Assistant/База/ассоциации.json.
 */
object Associations {

    /** kind: command — сказать как команду; scenario — запустить сценарий; answer — ответить текстом; app — команда приложения «пакет|команда». */
    data class Assoc(val id: String, val phrases: List<String>, val kind: String, val value: String, val note: String = "", val auto: Boolean = false)

    val kinds = linkedMapOf("command" to "Команда (как будто сказал её)", "scenario" to "Сценарий на экране", "answer" to "Ответ текстом", "app" to "Команда моего приложения")

    // ---------------------------------------------------------------- чистая логика

    private val voiceRes = listOf(
        Regex("^(?:свяжи|ассоциируй|соедини)\\s+[«\"]?(.+?)[»\"]?\\s+(?:с|со)\\s+[«\"]?(.+?)[»\"]?$"),
        Regex("^(?:запомни ассоциацию|ассоциация|новая ассоциация)[:\\s]+[«\"]?(.+?)[»\"]?\\s*(?:=|—|-|это)\\s*[«\"]?(.+?)[»\"]?$"),
        Regex("^(?:пусть|когда я говорю)\\s+[«\"]?(.+?)[»\"]?\\s+(?:значит|означает|это)\\s+[«\"]?(.+?)[»\"]?$")
    )

    /** «Свяжи „мой джем“ с „включи мой джем в ютуб музыке“» → (фраза, команда). */
    fun parseVoice(prompt: String): Pair<String, String>? {
        val t = prompt.trim().trimEnd('.', '!').lowercase().replace('ё', 'е')
        for (re in voiceRes) {
            val m = re.find(t) ?: continue
            val a = m.groupValues[1].trim(); val b = m.groupValues[2].trim()
            if (a.length in 2..80 && b.length in 2..200 && a != b) return a to b
        }
        return null
    }

    /** Какая ассоциация подходит к фразе и какие слова попали на места {x}. */
    fun matchIn(list: List<Assoc>, prompt: String): Pair<Assoc, Map<String, String>>? {
        for (a in list) for (p in a.phrases) AgentScript.matchTrigger(p, prompt)?.let { return a to it }
        return null
    }

    fun fill(value: String, values: Map<String, String>): String { var v = value; values.forEach { (k, x) -> v = v.replace("{$k}", x) }; return v }

    fun parseList(json: String): List<Assoc> = try {
        val a = JSONArray(json)
        (0 until a.length()).map { a.getJSONObject(it) }.mapNotNull { o ->
            val phrases = o.optJSONArray("phrases")?.let { x -> (0 until x.length()).map { x.optString(it).trim() }.filter { it.isNotBlank() } }.orEmpty()
            if (phrases.isEmpty() || o.optString("value").isBlank()) null
            else Assoc(o.optString("id").ifBlank { "a" + phrases.first().hashCode() }, phrases, o.optString("kind", "command"), o.optString("value"), o.optString("note"), o.optBoolean("auto"))
        }
    } catch (_: Exception) { emptyList() }

    fun toJson(list: List<Assoc>): String = JSONArray().apply {
        list.forEach { a -> put(JSONObject().put("id", a.id).put("phrases", JSONArray(a.phrases)).put("kind", a.kind).put("value", a.value).put("note", a.note).put("auto", a.auto)) }
    }.toString(2)

    // ---------------------------------------------------------------- хранение

    private fun file(context: Context) = File(OfflineBrain.dataDir(context), "ассоциации.json")

    fun all(context: Context): List<Assoc> = try { parseList(file(context).readText()) } catch (_: Exception) { emptyList() }

    fun saveAll(context: Context, list: List<Assoc>) { file(context).writeText(toJson(list)); OfflineBrain.invalidate() }

    fun upsert(context: Context, a: Assoc) = saveAll(context, all(context).filterNot { it.id == a.id } + a)

    fun remove(context: Context, id: String) = saveAll(context, all(context).filterNot { it.id == id })

    fun add(context: Context, phrase: String, kind: String, value: String, note: String = "", auto: Boolean = false): Assoc {
        val a = Assoc("a${System.currentTimeMillis()}", listOf(phrase.trim().lowercase()), kind, value.trim(), note, auto)
        upsert(context, a); return a
    }

    fun match(context: Context, prompt: String) = matchIn(all(context), prompt)

    /** Фразы без мест — примеры для понималки («assoc:id»): похожие формулировки тоже срабатывают. */
    fun examples(context: Context): List<Pair<String, String>> =
        all(context).flatMap { a -> a.phrases.filter { !it.contains('{') }.map { "assoc:${a.id}" to it } }

    fun byId(context: Context, id: String) = all(context).firstOrNull { it.id == id }

    // ---------------------------------------------------------------- предложения модели

    /** Модель смотрит на ошибки и частые просьбы и предлагает ассоциации — ты выбираешь, какие принять. */
    suspend fun suggest(context: Context): List<Assoc> {
        if (BuildConfig.GROQ_API_KEY.isBlank()) return emptyList()
        val lessons = Lessons.all(context).takeLast(40).joinToString("\n") { "- [${it.kind}] «${it.prompt}» → «${it.answer.take(120)}»" }
        val recent = ChatHistory.load(context).filter { it.role == "user" }.takeLast(40).joinToString("\n") { "- ${it.text.take(100)}" }
        val scenarios = ScreenAgent.scripts(context).map { it.name }.take(60)
        val prompt = "Ты — ассистент в телефоне. Предложи до 10 полезных АССОЦИАЦИЙ: короткая фраза пользователя → что она значит. " +
            "kind: command (value — команда, как её сказал бы пользователь), scenario (value — точное имя сценария из списка), answer (value — готовый ответ). " +
            "Основывайся на ошибках и частых просьбах; не повторяй уже понятные команды.\nОшибки:\n$lessons\nЧастые просьбы:\n$recent\nСценарии: ${scenarios.joinToString("; ")}\n" +
            "Ответь ТОЛЬКО JSON {\"associations\":[{\"phrase\":\"…\",\"kind\":\"command|scenario|answer\",\"value\":\"…\",\"note\":\"почему\"}]}"
        val text = try {
            (GroqClient(BuildConfig.GROQ_API_KEY, context).sendConversation(JSONArray().put(JSONObject().put("role", "user").put("content", prompt)), null,
                effort = "low", maxTokens = 1500) as? GroqResult.FinalText)?.text.orEmpty()
        } catch (_: Exception) { "" }
        return parseSuggestions(text, scenarios)
    }

    fun parseSuggestions(text: String, scenarios: List<String>): List<Assoc> {
        val start = text.indexOf('{'); val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) return emptyList()
        return try {
            val a = JSONObject(text.substring(start, end + 1)).optJSONArray("associations") ?: return emptyList()
            (0 until a.length()).mapNotNull { i ->
                val o = a.optJSONObject(i) ?: return@mapNotNull null
                val phrase = o.optString("phrase").trim().lowercase(); val value = o.optString("value").trim()
                val kind = o.optString("kind", "command").takeIf { it in kinds.keys } ?: "command"
                if (phrase.length !in 2..80 || value.isBlank() || (kind == "scenario" && value !in scenarios)) null
                else Assoc("a${System.currentTimeMillis()}$i", listOf(phrase), kind, value, o.optString("note").take(200), auto = true)
            }.take(10)
        } catch (_: Exception) { emptyList() }
    }
}
