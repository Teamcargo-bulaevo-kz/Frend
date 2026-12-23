package com.example.assistant

import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.text.InputType
import androidx.appcompat.app.AlertDialog
import kotlinx.coroutines.launch

/**
 * «Модели ИИ»: какие модели подключены, ключ для каждой (вписывается здесь, хранится зашифрованным на телефоне),
 * проверка ключа, какая главная. Кончился лимит у одной — отвечает следующая.
 */
class ModelsActivity : KitActivity() {

    override val screenTitle = "Модели ИИ"

    private var busy: String? = null
    private var built = false
    private val results = HashMap<String, String>()

    override fun build() {
        built = true
        val top = card()
        val n = ModelRouter.services().size
        top.addView(label(if (n == 0) "Пока ни одной модели" else "Подключено сервисов: $n", 17f, bold = true))
        top.addView(label("Простое отвечает быстрая модель, обдумывание и разговор — умная. Кончился лимит у одной, отвечает следующая." +
            (ModelRouter.last?.let { "\nПоследней ответила: ${ModelRoutes.nice(it.model)} (${ModelRoutes.title(it.service)})." } ?: ""), 13.5f, dim = true)
            .apply { setPadding(0, dp(4), 0, 0) })

        ModelRoutes.services.forEach { s -> service(s.id, s.title, s.about, s.keyUrl) }
        service(ModelRoutes.CUSTOM, "Свой сервис", "Любой другой с адресом в стиле OpenAI: адрес, модель и ключ." +
            (ModelRouter.customModel().takeIf { it.isNotBlank() }?.let { "\nСейчас: $it" } ?: ""), null)

        section("Какая главная", "Главную спрашиваю первой всегда, остальные подменяют.")
        val ids = listOf("") + ModelRouter.services().toList()
        val names = ids.map { if (it.isEmpty()) "Авто: быстрая для команд, умная для сложного" else ModelRoutes.title(it) }
        val main = ModelRouter.main().takeIf { it in ids } ?: ""
        button(names[ids.indexOf(main)] + " ›") {
            AlertDialog.Builder(this).setTitle("Главная модель").setSingleChoiceItems(names.toTypedArray(), ids.indexOf(main)) { d, i ->
                ModelRouter.setMain(ids[i]); d.dismiss(); rebuild()
            }.setNegativeButton("Отмена", null).show()
        }

        section("Важно знать")
        val c = card()
        c.addView(label("• Ключ хранится только на телефоне, зашифрован, в резервную копию не попадает. Никому его не показывай.\n" +
            "• На бесплатных тарифах сервисы могут читать запросы и учить на них свои модели. Пароли, документы и чужие секреты туда не пиши.\n" +
            "• Лимиты бесплатных тарифов задаёт сервис и может их менять.\n" +
            "• Поиск в интернете работает только через Groq.", 13.5f))
        button("Разбудить все модели") { ModelRouter.wake(); toast("Следующий вопрос пойдёт по полной очереди"); rebuild() }
    }

    override fun onResume() { super.onResume(); if (built && busy == null) rebuild() }

    private fun service(id: String, title: String, about: String, keyUrl: String?) {
        val has = id in ModelRouter.services()
        val c = card()
        c.addView(label(title, 16f, bold = true))
        c.addView(label(about, 13f, dim = true).apply { setPadding(0, dp(2), 0, dp(4)) })
        c.addView(label(if (busy == id) "⏳ Проверяю…" else results[id] ?: (if (has) ModelRouter.status(id) else "▫️ Не подключён"), 13.5f))
        if (id == ModelRoutes.GROQ && has && !ModelRouter.own(id))
            c.addView(label("Работает ключ, вшитый в приложение. Надёжнее вписать свой новый.", 12.5f, dim = true))
        if (busy != null) return
        if (keyUrl != null && !ModelRouter.own(id)) button("1. Получить ключ на сайте", c) {
            try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(keyUrl))) } catch (_: Exception) { toast("Не нашёл браузер") }
        }
        button(if (ModelRouter.own(id)) "Заменить ключ" else if (keyUrl != null) "2. Вписать ключ" else "Подключить", c, outlined = ModelRouter.own(id)) {
            if (id == ModelRoutes.CUSTOM) custom() else enter(id, title)
        }
        if (has) button("Проверить", c) { check(id) }
        if (ModelRouter.own(id)) button("Убрать ключ", c) {
            confirm("Убрать ключ «$title» с телефона?", "Убрать") { ModelRouter.removeKey(id); results.remove(id); rebuild() }
        }
    }

    private fun keyField(id: String) = field("Вставь ключ сюда").apply {
        // Точками: ключ не виден на экране, клавиатура его не запоминает
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        // Ключ только что скопирован на сайте: подставляем, если похоже на ключ
        val clip = try { (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).primaryClip?.getItemAt(0)?.text?.toString() } catch (_: Exception) { null }
        clip?.let { ModelRoutes.cleanKey(it) }?.takeIf { ModelRoutes.keyOwner(it).let { o -> o == null || o == id } }?.let { setText(it); toast("Подставил ключ из буфера обмена") }
    }

    private fun enter(id: String, title: String) = formDialog("Ключ $title", listOf(keyField(id)), "Сохранить и проверить") { (raw) -> save(id, raw) }

    private fun save(id: String, raw: String) {
        val key = ModelRoutes.cleanKey(raw)
        if (key == null) { toast("Это не похоже на ключ: скопируй его целиком"); return }
        ModelRoutes.keyOwner(key)?.takeIf { it != id && id != ModelRoutes.CUSTOM }?.let { toast("Это ключ от ${ModelRoutes.title(it)}, впиши его там"); return }
        if (!ModelRouter.setKey(id, key)) { toast("Не получилось сохранить ключ на телефоне"); return }
        check(id)
    }

    private fun custom() {
        val base = field("Адрес, например https://…/v1", ModelRouter.base(ModelRoutes.CUSTOM)).apply { inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI }
        val model = field("Имя модели", ModelRouter.customModel()).apply { inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD }
        formDialog("Свой сервис", listOf(base, model, keyField(ModelRoutes.CUSTOM)), "Сохранить и проверить") { (b, m, k) ->
            val url = ModelRoutes.cleanBase(b)
            if (url == null) toast("Адрес должен начинаться с https://")
            else if (m.isBlank()) toast("Впиши имя модели")
            else { ModelRouter.setCustom(url, m); save(ModelRoutes.CUSTOM, k) }
        }
    }

    private fun check(id: String) {
        busy = id; results.remove(id); rebuild()
        ui.launch {
            results[id] = try {
                val (model, ms) = GroqClient(ModelRouter.key(ModelRoutes.GROQ), applicationContext).check(id)
                "✅ Работает: ${ModelRoutes.nice(model)}, ответ за ${String.format(java.util.Locale.ROOT, "%.1f", ms / 1000.0).replace('.', ',')} с"
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: GroqApiException) {
                if (ModelRoutes.dataPolicy(e.message.orEmpty())) "❌ Ключ принят, но бесплатные модели не разрешены. Включи их на openrouter.ai/settings/privacy и проверь ещё раз."
                else if (ModelRoutes.badKey(e.code, e.message.orEmpty())) "❌ Сервис не принял ключ. Скопируй его ещё раз целиком (или сервис не работает в твоей стране)."
                else if (e.code == 429) "⏳ Ключ принят, но лимит сейчас занят. Попробуй позже."
                else "❌ Отказ сервиса (${e.code}). Попробуй позже."
            } catch (e: Exception) { "❌ " + FriendlyError.text(e) }
            busy = null
            rebuild()
        }
    }
}
