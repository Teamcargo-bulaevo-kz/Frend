package com.example.assistant

import kotlin.math.abs
import kotlin.math.pow

/**
 * Формулы для интерактивных графиков: «a*sin(b*x)+c», «x^2-4», «sqrt(x)», «2x+1», «e^(-x)».
 * Переменные (x и параметры с ползунков), функции sin cos tan asin acos atan sqrt abs ln log exp floor ceil round sign,
 * константы pi и e, неявное умножение («2x», «3(x+1)», «2sin(x)»). Чистая логика, есть тесты.
 */
object Expr {

    private val functions: Map<String, (Double) -> Double> = mapOf(
        "sin" to { v: Double -> kotlin.math.sin(v) }, "cos" to { v: Double -> kotlin.math.cos(v) }, "tan" to { v: Double -> kotlin.math.tan(v) },
        "tg" to { v: Double -> kotlin.math.tan(v) }, "asin" to { v: Double -> kotlin.math.asin(v) }, "acos" to { v: Double -> kotlin.math.acos(v) },
        "atan" to { v: Double -> kotlin.math.atan(v) }, "arctg" to { v: Double -> kotlin.math.atan(v) }, "sqrt" to { v: Double -> kotlin.math.sqrt(v) },
        "abs" to { v: Double -> abs(v) }, "ln" to { v: Double -> kotlin.math.ln(v) }, "log" to { v: Double -> kotlin.math.log10(v) },
        "lg" to { v: Double -> kotlin.math.log10(v) }, "exp" to { v: Double -> kotlin.math.exp(v) }, "floor" to { v: Double -> kotlin.math.floor(v) },
        "ceil" to { v: Double -> kotlin.math.ceil(v) }, "round" to { v: Double -> kotlin.math.round(v) }, "sign" to { v: Double -> kotlin.math.sign(v) }
    )

    /** Значение формулы; NaN — не определено в этой точке (деление на ноль, корень из отрицательного). */
    fun eval(expr: String, vars: Map<String, Double> = emptyMap()): Double = try {
        val p = Parser(clean(expr), vars)
        val v = p.expression()
        if (p.pos != p.s.length) Double.NaN else v
    } catch (_: Exception) { Double.NaN }

    /** Формула разбирается (неизвестные имена — ошибка). */
    fun valid(expr: String, vars: Set<String>): Boolean = try {
        val p = Parser(clean(expr), vars.associateWith { 1.0 }); p.expression(); p.pos == p.s.length
    } catch (_: Exception) { false }

    /** Имена переменных в формуле, кроме функций и констант. */
    fun variables(expr: String): Set<String> =
        Regex("[a-zа-я_][a-zа-я_0-9]*").findAll(clean(expr)).map { it.value }.filter { it !in functions && it != "pi" && it != "e" && it != "π" }.toSet()

    private fun clean(expr: String) = expr.lowercase().replace(" ", "").replace("·", "*").replace("×", "*").replace("−", "-")
        .replace("**", "^").replace(',', '.').removePrefix("y=").removePrefix("f(x)=")

    /** Точки графика: n значений x на [xMin, xMax] и y (NaN — разрыв). */
    fun sample(expr: String, vars: Map<String, Double>, xMin: Double, xMax: Double, n: Int = 200): List<Pair<Double, Double>> =
        (0 until n).map { i -> val x = xMin + (xMax - xMin) * i / (n - 1); x to eval(expr, vars + ("x" to x)) }

    /** Разумные границы по y: без выбросов (асимптоты tan, 1/x), с запасом 10%. */
    fun yRange(values: List<Double>): Pair<Double, Double> {
        val v = values.filter { it.isFinite() }.sorted()
        if (v.isEmpty()) return -1.0 to 1.0
        val lo = v[(v.size * 0.02).toInt()]; val hi = v[((v.size - 1) * 0.98).toInt()]
        if (abs(hi - lo) < 1e-9) return (lo - 1) to (hi + 1)
        val pad = (hi - lo) * 0.1
        return (lo - pad) to (hi + pad)
    }

    private class Parser(val s: String, val vars: Map<String, Double>, val strict: Boolean = false) {
        var pos = 0
        fun peek(): Char? = s.getOrNull(pos)
        fun expression(): Double {
            var v = term()
            while (true) when (peek()) { '+' -> { pos++; v += term() }; '-' -> { pos++; v -= term() }; else -> return v }
        }
        fun term(): Double {
            var v = unary()
            while (true) {
                val c = peek()
                when {
                    c == '*' -> { pos++; v *= unary() }
                    c == '/' -> { pos++; v /= unary() }
                    // Неявное умножение: 2x, 2(x+1), (x+1)(x-1), 2sin(x)
                    c != null && (c == '(' || c.isLetter() || c == 'π') -> v *= power()
                    else -> return v
                }
            }
        }
        fun unary(): Double = when (peek()) { '-' -> { pos++; -unary() }; '+' -> { pos++; unary() }; else -> power() }
        fun power(): Double {
            val base = atom()
            if (peek() == '^') { pos++; return base.pow(unary()) }
            return base
        }
        fun atom(): Double {
            val c = peek() ?: throw IllegalArgumentException()
            if (c == '(') { pos++; val v = expression(); if (peek() != ')') throw IllegalArgumentException(); pos++; return v }
            if (c == 'π') { pos++; return Math.PI }
            if (c.isDigit() || c == '.') {
                val start = pos
                while (peek()?.let { it.isDigit() || it == '.' } == true) pos++
                return s.substring(start, pos).toDouble()
            }
            if (c.isLetter() || c == '_') {
                val start = pos
                while (peek()?.let { it.isLetterOrDigit() || it == '_' } == true) pos++
                var name = s.substring(start, pos)
                // «xsin» / «ax» — разбить на известные имена: сначала функция в конце, иначе переменная из одной буквы
                functions.keys.sortedByDescending { it.length }.firstOrNull { name.length > it.length && name.endsWith(it) && peek() == '(' }?.let { f ->
                    pos = start + name.length - f.length; name = s.substring(start, pos)
                }
                functions[name]?.let { f ->
                    if (peek() != '(') throw IllegalArgumentException()
                    pos++; val v = expression(); if (peek() != ')') throw IllegalArgumentException(); pos++
                    return f(v)
                }
                if (name == "pi") return Math.PI
                if (name == "e") return Math.E
                vars[name]?.let { return it }
                // «ax» без знака умножения: переменные по одной букве
                if (name.length > 1 && name.all { it.isLetter() } && name.all { vars.containsKey(it.toString()) || it == 'e' }) {
                    return name.fold(1.0) { acc, ch -> acc * (vars[ch.toString()] ?: Math.E) }
                }
                throw IllegalArgumentException("неизвестно: $name")
            }
            throw IllegalArgumentException()
        }
    }
}
