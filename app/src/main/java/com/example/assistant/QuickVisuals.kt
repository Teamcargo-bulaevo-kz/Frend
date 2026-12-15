package com.example.assistant

/**
 * Наглядное без модели: «построй график y = x^2 - 4», «график sin(x) и cos(x)» — сразу живой график с ползунками;
 * «покажи как выглядит жираф», «покажи фото Эйфелевой башни» — карточка с фото и справкой.
 */
object QuickVisuals {

    private val plotRe = Regex("^(?:построй|нарисуй|покажи|начерти)?\\s*(?:мне\\s+)?графики?\\s*(?:функции|функций)?\\s*(.+)$", RegexOption.IGNORE_CASE)
    private val pictureRe = Regex("^(?:покажи|найди)\\s+(?:мне\\s+)?(?:как выглядит|как выглядят|картинку|картинки|изображение|фото|фотографию|фотку)\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val notPicture = Regex("^(мо[июяе]|из галере|последн|экран|скрин|с камеры|на телефоне)")

    /** Формулы из просьбы: «y = x^2 и y = 2x+1» → ["x^2", "2x+1"]; null — это не формула. */
    fun formulas(text: String): List<String>? {
        val m = plotRe.find(text.trim()) ?: return null
        val parts = m.groupValues[1].replace("y =", "y=").split(Regex("\\s+(?:и|,)\\s+|;"))
            .map { it.trim().removePrefix("y=").removePrefix("f(x)=").trim().trimEnd('.', '?', '!') }.filter { it.isNotBlank() }
        if (parts.isEmpty() || parts.size > 4) return null
        // Русская «х» как отдельная буква — это икс; любые другие русские слова — значит, это не формула («график расхода батареи»)
        val fixed = parts.map { it.lowercase().replace(Regex("(?<![а-яё])х(?![а-яё])"), "x") }
        if (fixed.any { f -> Regex("[а-яё]").containsMatchIn(f) || !f.contains('x') }) return null
        if (fixed.any { f -> Expr.variables(f).any { it.length > 1 } || !Expr.valid(f, Expr.variables(f)) }) return null
        return fixed
    }

    fun pictureQuery(text: String): String? {
        val m = pictureRe.find(text.trim()) ?: return null
        val q = m.groupValues[1].trim().trimEnd('.', '?', '!')
        if (q.length < 2 || notPicture.containsMatchIn(q.lowercase())) return null
        return q
    }

    /** Готовый ответ с наглядным блоком или null. */
    fun answer(text: String): String? {
        formulas(text)?.let { fs ->
            val o = VisualSpec.plotJson(fs.joinToString(", ") { "y = $it" }, fs.first())
            if (fs.size > 1) { o.remove("f"); o.put("fs", org.json.JSONArray(fs)) }
            val params = fs.flatMap { Expr.variables(it) }.filter { it != "x" }.distinct()
            return "График" + (if (params.isNotEmpty()) " — двигай ползунки ${params.joinToString(", ")}, кривая меняется сразу" else "") +
                ". Нажми на него — крупно, веди пальцем — значения." + VisualSpec.block(o)
        }
        pictureQuery(text)?.let { q -> return "Вот: $q." + VisualSpec.block(VisualSpec.pictureJson(q)) }
        return null
    }
}
