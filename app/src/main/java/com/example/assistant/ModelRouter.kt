package com.example.assistant

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import java.util.Calendar
import java.util.TimeZone
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Ключи моделей и состояние очереди на телефоне. Ключи пользователь вписывает сам (меню → «Модели ИИ»):
 * они зашифрованы ключом Android Keystore, не попадают в APK, резервную копию и отчёт для разработчика.
 * Логика очереди — в [ModelRoutes].
 */
object ModelRouter {

    private const val FILE = "model_keys"
    private const val ALIAS = "frend_model_keys"

    @Volatile private var app: Context? = null
    @Volatile private var keys: Map<String, String> = emptyMap()
    @Volatile private var available: Map<String, List<String>> = emptyMap()
    @Volatile private var resting: Map<String, Long> = emptyMap()

    /** Кто ответил последним: видно под ответом и на экране «Модели ИИ». */
    @Volatile var last: ModelRoutes.Route? = null
        private set

    private fun prefs(): android.content.SharedPreferences? = app?.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun init(c: Context) {
        app = c.applicationContext
        val p = prefs() ?: return
        keys = (ModelRoutes.services.map { it.id } + ModelRoutes.CUSTOM).mapNotNull { id -> p.getString("k_$id", null)?.let { open(it) }?.let { id to it } }.toMap()
        available = ModelRoutes.services.associate { s -> s.id to list(p.getString("m_${s.id}", null)) }
        resting = try {
            val o = JSONObject(p.getString("rest", "{}") ?: "{}")
            o.keys().asSequence().associateWith { o.optLong(it) }.filter { it.value > System.currentTimeMillis() }
        } catch (_: Exception) { emptyMap() }
    }

    private fun list(json: String?): List<String> = try { JSONArray(json ?: "[]").let { a -> (0 until a.length()).map { a.optString(it) } } } catch (_: Exception) { emptyList() }

    // ---------------------------------------------------------------- ключи

    fun key(service: String): String = keys[service] ?: if (service == ModelRoutes.GROQ) BuildConfig.GROQ_API_KEY else ""
    /** Ключ вписан на телефоне (а не вшит в сборку). */
    fun own(service: String) = keys.containsKey(service)
    fun services(): Set<String> = (ModelRoutes.services.map { it.id } + ModelRoutes.CUSTOM)
        .filter { key(it).isNotBlank() && (it != ModelRoutes.CUSTOM || base(it).isNotBlank() && customModel().isNotBlank()) }.toSet()
    /** Есть ли хоть одна модель. */
    fun any() = services().isNotEmpty()

    /** false — не сохранилось. */
    @Synchronized
    fun setKey(service: String, value: String): Boolean {
        val p = prefs() ?: return false
        val sealed = seal(value) ?: return false
        if (!p.edit().putString("k_$service", sealed).commit()) return false
        keys = keys + (service to value)
        wake(service)
        return true
    }

    @Synchronized
    fun removeKey(service: String) {
        prefs()?.edit()?.remove("k_$service")?.commit()
        keys = keys - service
        wake(service)
    }

    private fun secret(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }

    private fun seal(v: String): String? = try {
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, secret()) }
        Base64.encodeToString(c.iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(c.doFinal(v.toByteArray()), Base64.NO_WRAP)
    } catch (_: Exception) { null }

    private fun open(v: String): String? = try {
        val (iv, data) = v.split(':').map { Base64.decode(it, Base64.NO_WRAP) }
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, secret(), GCMParameterSpec(128, iv)) }
        String(c.doFinal(data)).takeIf { it.isNotBlank() }
    } catch (_: Exception) { null }

    // ---------------------------------------------------------------- выбор пользователя

    fun main(): String = prefs()?.getString("main", "").orEmpty()
    fun setMain(id: String) { prefs()?.edit()?.putString("main", id)?.apply() }
    fun customModel(): String = prefs()?.getString("custom_model", "").orEmpty()
    fun base(service: String): String = ModelRoutes.service(service)?.base ?: prefs()?.getString("custom_base", "").orEmpty()
    fun setCustom(base: String, model: String) { prefs()?.edit()?.putString("custom_base", base)?.putString("custom_model", model)?.apply() }

    fun models(service: String): List<String> = available[service].orEmpty()

    @Synchronized
    fun setModels(service: String, ids: List<String>) {
        if (ids.isEmpty()) return
        available = available + (service to ids)
        prefs()?.edit()?.putString("m_$service", JSONArray(ids).toString())?.putLong("m_at_$service", System.currentTimeMillis())?.apply()
    }

    /** Список моделей сервиса пора обновить (раз в сутки): имена у бесплатных моделей меняются часто. */
    fun modelsStale(service: String) = service != ModelRoutes.CUSTOM && System.currentTimeMillis() - (prefs()?.getLong("m_at_$service", 0L) ?: 0L) > 24 * 3_600_000L
    /** Отметить попытку, чтобы неудача не повторялась при каждом запросе. */
    fun touchModels(service: String) { prefs()?.edit()?.putLong("m_at_$service", System.currentTimeMillis() - 20 * 3_600_000L)?.apply() }

    // ---------------------------------------------------------------- очередь

    fun plan(role: String, prefer: String? = null): List<ModelRoutes.Route> =
        ModelRoutes.plan(role, services(), available, main(), customModel(), resting, System.currentTimeMillis(), prefer)

    /** Есть ли кому ответить кроме основной модели Groq (её лимит считает ModelBudget). */
    fun spare(): Boolean = plan(ModelRoutes.FAST).any { it.key != GROQ_MAIN }

    fun ok(r: ModelRoutes.Route) {
        last = r
        if (resting.containsKey(r.key) || resting.containsKey(r.service)) { resting = resting - r.key - r.service; saveRest() }
    }

    @Synchronized
    fun failed(r: ModelRoutes.Route, code: Int, headers: Map<String, String>, body: String) {
        val now = System.currentTimeMillis()
        val rest = ModelRoutes.rest(r.service, code, headers, body, now, untilPacificMidnight(now))
        if (rest == null) {   // запрос не понравился сервису: причину видно в отчёте, модель не наказываем
            log("${ModelRoutes.title(r.service)} ${r.model}: отказ $code ${body.replace(Regex("\\s+"), " ").take(160)}")
            return
        }
        resting = resting.filterValues { it > now } + ((if (rest.all) r.service else r.key) to now + rest.ms)
        saveRest()
        // Причина — в журнал, без ключа и текста запроса
        log("${ModelRoutes.title(r.service)} ${r.model}: отказ $code, отдых ${ModelBudget.inMinutes(rest.ms)}")
    }

    private fun log(text: String) { app?.let { try { ListenLog.add(it, "модель", text) } catch (_: Exception) {} } }

    /** Отдыхает ли сейчас (мог уйти на отдых уже во время этого запроса). */
    fun asleep(r: ModelRoutes.Route): Boolean { val now = System.currentTimeMillis(); return (resting[r.key] ?: 0L) > now || (resting[r.service] ?: 0L) > now }

    @Synchronized
    fun wake(service: String? = null) {
        resting = if (service == null) emptyMap() else resting.filterKeys { it != service && !it.startsWith("$service|") }
        saveRest()
    }

    private fun saveRest() { prefs()?.edit()?.putString("rest", JSONObject(resting).toString())?.apply() }

    /** Ближайшее время, когда хоть одна модель снова ответит. */
    fun nextIn(): Long { val now = System.currentTimeMillis(); return ((resting.values.filter { it > now }.minOrNull() ?: (now + 30_000L)) - now).coerceAtLeast(1_000L) }

    private fun untilPacificMidnight(now: Long): Long {
        val c = Calendar.getInstance(TimeZone.getTimeZone("America/Los_Angeles")).apply {
            timeInMillis = now; add(Calendar.DAY_OF_YEAR, 1); set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 1); set(Calendar.SECOND, 0)
        }
        return c.timeInMillis - now
    }

    // ---------------------------------------------------------------- для экрана

    fun status(service: String): String {
        val now = System.currentTimeMillis()
        if (service !in services()) return "нет ключа"
        resting[service]?.takeIf { it > now }?.let { return "⛔ отдыхает ещё ${ModelBudget.inMinutes(it - now)} (лимит или ключ)" }
        val asleep = resting.filter { it.key.startsWith("$service|") && it.value > now }
        val awake = listOf(ModelRoutes.SMART, ModelRoutes.GOOD, ModelRoutes.FAST)
            .flatMap { ModelRoutes.models(service, models(service), it, customModel()) }.distinct().filter { "$service|$it" !in asleep }
        if (awake.isEmpty()) return "⛔ лимит кончился, ещё ${ModelBudget.inMinutes((asleep.values.minOrNull() ?: now) - now)}"
        return "✅ " + awake.take(3).joinToString(", ") { ModelRoutes.nice(it) }
    }

    /** Коротко: «Gemini ✅ · Groq ⛔». */
    fun summary(): String = services().joinToString("; ") { "${ModelRoutes.title(it)}: ${status(it)}" }

    const val GROQ_MAIN = "groq|openai/gpt-oss-120b"
}
