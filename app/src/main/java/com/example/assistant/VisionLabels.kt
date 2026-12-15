package com.example.assistant

/**
 * Подписи распознанного на камере по-русски. ML Kit отдаёт английские метки (около 450 в базовой модели) —
 * здесь самые частые; неизвестные остаются по-английски. Плюс логика «что озвучить»: новое и уверенное,
 * не чаще раза в 30 секунд на предмет.
 */
object VisionLabels {

    private val ru = mapOf(
        // крупные классы детектора объектов
        "fashion good" to "одежда", "food" to "еда", "home good" to "вещь для дома", "place" to "место", "plant" to "растение",
        // люди и тело
        "person" to "человек", "selfie" to "селфи", "smile" to "улыбка", "hand" to "рука", "beard" to "борода", "hair" to "волосы",
        "eyelash" to "ресницы", "ear" to "ухо", "nail" to "ноготь", "tattoo" to "татуировка", "baby" to "малыш", "child" to "ребёнок",
        // животные
        "dog" to "собака", "cat" to "кошка", "bird" to "птица", "fish" to "рыба", "horse" to "лошадь", "insect" to "насекомое",
        "butterfly" to "бабочка", "pet" to "питомец", "cattle" to "скот", "animal" to "животное",
        // вещи
        "cup" to "чашка", "mug" to "кружка", "bottle" to "бутылка", "glasses" to "очки", "sunglasses" to "солнечные очки", "bag" to "сумка",
        "handbag" to "сумочка", "backpack" to "рюкзак", "shoe" to "обувь", "sneakers" to "кроссовки", "jacket" to "куртка", "jeans" to "джинсы",
        "hat" to "шапка", "cap" to "кепка", "watch" to "часы", "clock" to "часы", "jewellery" to "украшения", "ring" to "кольцо",
        "umbrella" to "зонт", "toy" to "игрушка", "balloon" to "шарик", "book" to "книга", "paper" to "бумага", "pen" to "ручка",
        "scissors" to "ножницы", "phone" to "телефон", "mobile phone" to "мобильный телефон", "computer" to "компьютер", "laptop" to "ноутбук",
        "keyboard" to "клавиатура", "mouse" to "мышь", "television" to "телевизор", "monitor" to "монитор", "screen" to "экран",
        "camera" to "камера", "headphones" to "наушники", "musical instrument" to "музыкальный инструмент", "guitar" to "гитара",
        "piano" to "пианино", "bicycle" to "велосипед", "car" to "машина", "vehicle" to "транспорт", "bus" to "автобус", "truck" to "грузовик",
        "motorcycle" to "мотоцикл", "wheel" to "колесо", "tire" to "шина", "boat" to "лодка", "airplane" to "самолёт", "train" to "поезд",
        "bridge" to "мост", "road" to "дорога", "car interior" to "салон машины", "key" to "ключ", "money" to "деньги", "wallet" to "кошелёк",
        "card" to "карта", "flag" to "флаг", "poster" to "плакат", "picture frame" to "рамка", "painting" to "картина", "drawing" to "рисунок",
        "text" to "текст", "menu" to "меню", "receipt" to "чек", "newspaper" to "газета", "box" to "коробка", "bucket" to "ведро",
        "lamp" to "лампа", "light" to "свет", "candle" to "свеча", "fire" to "огонь", "tool" to "инструмент", "screwdriver" to "отвёртка",
        // дом
        "room" to "комната", "kitchen" to "кухня", "bathroom" to "ванная", "bedroom" to "спальня", "furniture" to "мебель", "table" to "стол",
        "desk" to "письменный стол", "chair" to "стул", "couch" to "диван", "sofa" to "диван", "bed" to "кровать", "cushion" to "подушка",
        "pillow" to "подушка", "curtain" to "штора", "window" to "окно", "door" to "дверь", "shelf" to "полка", "cabinet" to "шкаф",
        "wardrobe" to "шкаф", "mirror" to "зеркало", "sink" to "раковина", "toilet" to "унитаз", "bathtub" to "ванна", "refrigerator" to "холодильник",
        "oven" to "духовка", "stove" to "плита", "microwave" to "микроволновка", "countertop" to "столешница", "tableware" to "посуда",
        "plate" to "тарелка", "bowl" to "миска", "fork" to "вилка", "spoon" to "ложка", "knife" to "нож", "carpet" to "ковёр", "floor" to "пол",
        "wall" to "стена", "ceiling" to "потолок", "stairs" to "лестница", "building" to "здание", "house" to "дом", "tower" to "башня",
        "interior design" to "интерьер",
        // еда
        "fruit" to "фрукт", "vegetable" to "овощ", "bread" to "хлеб", "cake" to "торт", "cookie" to "печенье", "pizza" to "пицца",
        "sushi" to "суши", "coffee" to "кофе", "tea" to "чай", "drink" to "напиток", "juice" to "сок", "wine" to "вино", "beer" to "пиво",
        "egg" to "яйцо", "meat" to "мясо", "cheese" to "сыр", "salad" to "салат", "soup" to "суп", "dessert" to "десерт", "candy" to "конфета",
        "apple" to "яблоко", "banana" to "банан", "orange" to "апельсин", "lunch" to "обед", "dinner" to "ужин", "breakfast" to "завтрак",
        // природа и улица
        "sky" to "небо", "cloud" to "облако", "sun" to "солнце", "sunset" to "закат", "moon" to "луна", "tree" to "дерево", "flower" to "цветок",
        "grass" to "трава", "leaf" to "лист", "forest" to "лес", "mountain" to "гора", "beach" to "пляж", "sea" to "море", "lake" to "озеро",
        "river" to "река", "water" to "вода", "snow" to "снег", "rock" to "камень", "sand" to "песок", "garden" to "сад", "park" to "парк",
        "city" to "город", "street" to "улица", "shop" to "магазин", "market" to "рынок", "night" to "ночь", "rainbow" to "радуга",
        // прочее
        "pattern" to "узор", "metal" to "металл", "wood" to "дерево", "glass" to "стекло", "plastic" to "пластик", "leather" to "кожа",
        "denim" to "джинса", "fun" to "веселье", "event" to "событие", "party" to "праздник", "christmas" to "Новый год", "team" to "команда",
        "sports" to "спорт", "ball" to "мяч", "game" to "игра", "flora" to "растения", "nature" to "природа", "vacation" to "отдых", "skyline" to "силуэт города"
    )

    fun ru(label: String): String = ru[label.trim().lowercase()] ?: label

    /** Что озвучить: уверенные метки, которых не было в последние [gapMs]. Возвращает новые и обновлённую память. */
    fun toAnnounce(labels: List<Pair<String, Float>>, spokenAt: Map<String, Long>, now: Long, minConf: Float = 0.72f, gapMs: Long = 30_000L): List<String> =
        labels.filter { it.second >= minConf }.map { ru(it.first) }.distinct()
            .filter { now - (spokenAt[it] ?: 0L) >= gapMs }.take(3)

    /**
     * Рамка с кадра анализа на экран превью (PreviewView, FILL_CENTER): масштаб по большей стороне, обрезка по центру,
     * для фронтальной камеры — зеркально. Возвращает [left, top, right, bottom] в пикселях экрана.
     */
    fun mapBox(l: Float, t: Float, r: Float, b: Float, imgW: Int, imgH: Int, viewW: Int, viewH: Int, mirror: Boolean): FloatArray {
        val s = maxOf(viewW.toFloat() / imgW, viewH.toFloat() / imgH)
        val dx = (viewW - imgW * s) / 2f; val dy = (viewH - imgH * s) / 2f
        var left = l * s + dx; var right = r * s + dx
        if (mirror) { val nl = viewW - right; right = viewW - left; left = nl }
        return floatArrayOf(left, t * s + dy, right, b * s + dy)
    }

    /** Подсказка для модели: что увидел детектор на кадре. */
    fun hint(labels: List<String>): String =
        if (labels.isEmpty()) "" else "Распознавание на телефоне видит: ${labels.distinct().take(8).joinToString(", ")} (может ошибаться). "
}
