package com.example.assistant

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Твои приложения с GitHub: ассистент читает список репозиториев владельца (настройка «GitHub»), их README и
 * applicationId из build.gradle, коротко понимает, что умеет каждое приложение (Groq), и запоминает в базу знаний.
 * Если приложение установлено на телефоне — связывает по applicationId: ассистент знает его функции, может открыть
 * и (если в нём есть Frend Connect) выполнять его команды. Приватные репозитории — с токеном (необязательно).
 */
object GitHubApps {

    private const val PREFS = "assistant_prefs"

    data class Repo(val name: String, val description: String, val branch: String, val fork: Boolean, val url: String)

    fun owner(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("github_owner", "").orEmpty()
    fun token(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("github_token", "").orEmpty()
    fun setAccount(context: Context, owner: String, token: String) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("github_owner", owner.trim().removePrefix("https://github.com/").trim('/'))
            .putString("github_token", token.trim()).apply()

    // ---------------------------------------------------------------- чистая логика (тесты)

    fun parseRepos(json: String): List<Repo> = try {
        val a = JSONArray(json)
        (0 until a.length()).map { a.getJSONObject(it) }.map {
            Repo(it.optString("name"), it.optString("description").takeIf { d -> d != "null" }.orEmpty(), it.optString("default_branch", "main"),
                it.optBoolean("fork"), it.optString("html_url"))
        }
    } catch (_: Exception) { emptyList() }

    /** applicationId или namespace из build.gradle(.kts). */
    fun parseApplicationId(gradle: String): String? =
        Regex("""applicationId\s*=?\s*["']([A-Za-z0-9_.]+)["']""").find(gradle)?.groupValues?.get(1)
            ?: Regex("""namespace\s*=?\s*["']([A-Za-z0-9_.]+)["']""").find(gradle)?.groupValues?.get(1)

    /** Ответ модели {"repo": {"about": "...", "functions": [...]}} → описания. */
    fun parseSummaries(text: String): Map<String, Pair<String, List<String>>> {
        val start = text.indexOf('{'); val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) return emptyMap()
        return try {
            val o = JSONObject(text.substring(start, end + 1))
            o.keys().asSequence().associateWith { k ->
                val v = o.optJSONObject(k)
                (v?.optString("about").orEmpty()) to (v?.optJSONArray("functions")?.let { a -> (0 until a.length()).map { a.optString(it) } }.orEmpty())
            }
        } catch (_: Exception) { emptyMap() }
    }

    // ---------------------------------------------------------------- хранение

    private fun file(context: Context) = File(AppCatalog.dir(context), "github.json")

    @Volatile private var cache: JSONObject? = null

    private fun data(context: Context): JSONObject = cache ?: try {
        file(context).takeIf { it.exists() }?.readText()?.let { JSONObject(it) } ?: JSONObject()
    } catch (_: Exception) { JSONObject() }.also { cache = it }

    /** Что известно об установленном приложении, если оно твоё с GitHub. */
    fun infoFor(context: Context, pkg: String): String? {
        val apps = data(context).optJSONArray("apps") ?: return null
        for (i in 0 until apps.length()) {
            val o = apps.optJSONObject(i) ?: continue
            if (o.optString("package") == pkg) return "${o.optString("repo")}: ${o.optString("about")}" +
                o.optJSONArray("functions")?.let { a -> if (a.length() > 0) " Умеет: " + (0 until a.length()).joinToString(", ") { a.optString(it) } else "" }.orEmpty()
        }
        return null
    }

    /** Список для экрана «Приложения». */
    fun all(context: Context): List<JSONObject> = data(context).optJSONArray("apps")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) } }.orEmpty()

    // ---------------------------------------------------------------- синхронизация

    private val http by lazy { OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(25, TimeUnit.SECONDS).build() }

    private fun get(url: String, token: String, raw: Boolean = false): String? = try {
        val b = Request.Builder().url(url).header("User-Agent", "Frend-Assistant")
            .header("Accept", if (raw) "application/vnd.github.raw" else "application/vnd.github+json")
        if (token.isNotBlank()) b.header("Authorization", "Bearer $token")
        http.newCall(b.build()).execute().use { r -> if (r.isSuccessful) r.body?.string() else null }
    } catch (_: Exception) { null }

    suspend fun sync(context: Context): String = withContext(Dispatchers.IO) {
        val owner = owner(context)
        if (owner.isBlank()) return@withContext "Укажи имя на GitHub: «Приложения» → «Мои приложения с GitHub» (или скажи «мой гитхаб <имя>»)."
        val token = token(context)
        // Токен — все репозитории, включая приватные; без токена — публичные пользователя или организации
        val list = (if (token.isNotBlank()) get("https://api.github.com/user/repos?per_page=100&affiliation=owner,organization_member", token)?.let(::parseRepos) else null)
            ?.filter { it.url.contains("/$owner/", ignoreCase = true) }?.takeIf { it.isNotEmpty() }
            ?: get("https://api.github.com/users/$owner/repos?per_page=100", token)?.let(::parseRepos)?.takeIf { it.isNotEmpty() }
            ?: get("https://api.github.com/orgs/$owner/repos?per_page=100", token)?.let(::parseRepos).orEmpty()
        val repos = list.filter { !it.fork }.take(30)
        if (repos.isEmpty()) return@withContext "Не нашёл репозиториев у «$owner» (или нет доступа: для приватных нужен токен)."
        val pm = context.packageManager
        val details = repos.map { r ->
            val readme = get("https://api.github.com/repos/$owner/${r.name}/readme", token, raw = true).orEmpty()
            val gradle = listOf("app/build.gradle.kts", "app/build.gradle").firstNotNullOfOrNull { p ->
                get("https://api.github.com/repos/$owner/${r.name}/contents/$p?ref=${r.branch}", token, raw = true)
            }.orEmpty()
            val pkg = parseApplicationId(gradle).orEmpty()
            val installed = pkg.isNotBlank() && try { pm.getPackageInfo(pkg, 0); true } catch (_: Exception) { false }
            Triple(r, readme, pkg to installed)
        }
        // Коротко: что умеет каждое приложение — по README (модель), без ключа — описание репозитория
        val summaries = HashMap<String, Pair<String, List<String>>>()
        if (BuildConfig.GROQ_API_KEY.isNotBlank()) {
            for (chunk in details.chunked(5)) {
                val prompt = "Для каждого репозитория (приложения) по README напиши по-русски: about — что это за приложение, 1–2 предложения; " +
                    "functions — 3–8 главных функций коротко. Ответь ТОЛЬКО JSON {\"имя_репозитория\":{\"about\":\"…\",\"functions\":[\"…\"]}}.\n\n" +
                    chunk.joinToString("\n\n") { (r, readme, _) -> "### ${r.name}\nОписание: ${r.description}\n${readme.take(2500)}" }
                val text = try {
                    (GroqClient(BuildConfig.GROQ_API_KEY, context.applicationContext).sendConversation(
                        JSONArray().put(JSONObject().put("role", "user").put("content", prompt)), null, effort = "low", maxTokens = 2500) as? GroqResult.FinalText)?.text.orEmpty()
                } catch (_: Exception) { "" }
                summaries += parseSummaries(text)
            }
        }
        val apps = JSONArray()
        var facts = 0
        for ((r, readme, p) in details) {
            val (about, functions) = summaries[r.name] ?: ((r.description.ifBlank { readme.lineSequence().firstOrNull { it.isNotBlank() && !it.startsWith("#") }.orEmpty().take(200) }) to emptyList())
            apps.put(JSONObject().put("repo", r.name).put("url", r.url).put("package", p.first).put("installed", p.second)
                .put("about", about).put("functions", JSONArray(functions)))
            val body = buildString {
                append(about.ifBlank { "Репозиторий ${r.url}" })
                if (functions.isNotEmpty()) append(" Умеет: ").append(functions.joinToString(", ")).append('.')
                if (p.first.isNotBlank()) append(" Пакет: ${p.first}${if (p.second) " (установлено)" else ""}.")
                append(" ${r.url}")
            }
            try { OfflineBrain.addFact(context, "Моё приложение ${r.name}", body, "GitHub"); facts++ } catch (_: Exception) {}
        }
        file(context).writeText(JSONObject().put("owner", owner).put("synced", System.currentTimeMillis()).put("apps", apps).toString(2))
        cache = null
        val inst = apps.let { a -> (0 until a.length()).count { a.getJSONObject(it).optBoolean("installed") } }
        val items = (0 until apps.length()).map { apps.getJSONObject(it) }.map { Visual.Item(it.optString("repo"), it.optString("about").take(90), if (it.optBoolean("installed")) "📱" else "📦") }
        "Изучил твои приложения на GitHub: ${repos.size}, установлено на телефоне: $inst. Записал в базу знаний ($facts) — спрашивай «что умеет …» или проси открыть." +
            VisualSpec.block(VisualSpec.listJson("Мои приложения ($owner)", "list", items.take(30)))
    }
}
