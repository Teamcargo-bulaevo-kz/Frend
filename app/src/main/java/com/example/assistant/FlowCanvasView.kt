package com.example.assistant

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import androidx.core.content.ContextCompat
import kotlin.math.hypot

/**
 * Холст схемы алгоритма: блоки шагов, стрелки, ромбы условий с ветками «да/нет», рамки повторов с петлёй.
 * Двигать — пальцем, масштаб — двумя пальцами; нажать блок — изменить; «+» на стрелке — вставить шаг;
 * удерживать блок и тащить — перенести на другой «+» (в том числе внутрь повтора или ветки условия);
 * удерживать и отпустить на месте — меню блока.
 */
class FlowCanvasView(context: Context) : View(context) {

    var onBoxTap: (FlowLayout.Box) -> Unit = {}
    var onBoxMenu: (FlowLayout.Box) -> Unit = {}
    var onPlusTap: (FlowLayout.Plus) -> Unit = {}
    var onMove: (FlowLayout.Box, FlowLayout.Plus) -> Unit = { _, _ -> }

    private var result: FlowLayout.Result? = null
    private val density = resources.displayMetrics.density
    private var zoom = 1f
    private var panX = 0f
    private var panY = 0f
    private var fitted = false

    private var dragging: FlowLayout.Box? = null
    private var dragX = 0f
    private var dragY = 0f
    private var dragStartX = 0f
    private var dragStartY = 0f
    private var dropTarget: FlowLayout.Plus? = null
    private var highlight: FlowStep? = null

    private fun c(id: Int) = ContextCompat.getColor(context, id)
    private val surface = c(R.color.chat_surface)
    private val stroke = c(R.color.chat_stroke)
    private val textColor = c(R.color.chat_text)
    private val dim = c(R.color.chat_text_dim)
    private val accent = c(R.color.chat_accent)
    private val bg = c(R.color.chat_bg)

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.8f; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val dash = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.4f; pathEffect = DashPathEffect(floatArrayOf(7f, 5f), 0f) }
    private val title = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 13.5f; isFakeBoldText = true }
    private val small = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 11.5f }
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 17f; textAlign = Paint.Align.CENTER }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 11f; isFakeBoldText = true }
    private val rect = RectF()
    private val path = Path()

    /** Цвет группы действий. */
    private fun kindColor(kind: String): Int = when (kind) {
        "start" -> accent
        "open_app", "open_url", "app" -> Color.parseColor("#3B82F6")
        "tap", "long_press", "type", "enter", "send" -> Color.parseColor("#F59E0B")
        "scroll", "swipe", "back", "home", "recents" -> Color.parseColor("#14B8A6")
        "wait", "wait_for", "wait_video" -> Color.parseColor("#94A3B8")
        "repeat", "if_text" -> Color.parseColor("#8B5CF6")
        "say", "read", "ask", "answer" -> Color.parseColor("#22C55E")
        "task", "command", "scenario" -> Color.parseColor("#EC4899")
        "done", "end" -> Color.parseColor("#10B981")
        else -> dim
    }

    fun show(r: FlowLayout.Result, keepView: Boolean = true) {
        result = r
        if (!keepView) fitted = false
        invalidate()
    }

    /** Подсветить блок (например, только что изменённый). */
    fun flash(step: FlowStep?) { highlight = step; invalidate(); postDelayed({ if (highlight === step) { highlight = null; invalidate() } }, 1200) }

    fun zoomBy(f: Float) { zoomAt(f, width / 2f, height / 2f) }

    /** Вписать схему по ширине и показать начало. */
    fun fit() {
        val r = result ?: return
        if (width == 0) { fitted = false; return }
        zoom = (width / (r.width * density)).coerceIn(0.45f, 1.15f)
        panX = (width - r.width * density * zoom) / 2f
        panY = 0f
        fitted = true
        invalidate()
    }

    private fun zoomAt(f: Float, fx: Float, fy: Float) {
        val nz = (zoom * f).coerceIn(0.35f, 2.5f)
        val k = nz / zoom
        panX = fx - (fx - panX) * k; panY = fy - (fy - panY) * k
        zoom = nz; clampPan(); invalidate()
    }

    private fun clampPan() {
        val r = result ?: return
        val cw = r.width * density * zoom; val ch = r.height * density * zoom
        panX = if (cw < width) panX.coerceIn(0f, width - cw) else panX.coerceIn(width - cw - 40 * density, 40 * density)
        panY = if (ch < height) panY.coerceIn(-ch / 2, height - ch / 2) else panY.coerceIn(height - ch - 120 * density, 40 * density)
    }

    /** Экран → координаты схемы (dp). */
    private fun toContent(x: Float, y: Float) = ((x - panX) / (density * zoom)) to ((y - panY) / (density * zoom))

    private fun boxAt(x: Float, y: Float): FlowLayout.Box? = result?.boxes?.lastOrNull { it.hit(x, y) }

    private fun plusAt(x: Float, y: Float, radius: Float): FlowLayout.Plus? =
        result?.pluses?.filter { hypot(it.x - x, it.y - y) <= radius }?.minByOrNull { hypot(it.x - x, it.y - y) }

    private val scale = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean { zoomAt(d.scaleFactor, d.focusX, d.focusY); return true }
    })

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (dragging != null) return false
            panX -= dx; panY -= dy; clampPan(); invalidate(); return true
        }
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            val (x, y) = toContent(e.x, e.y)
            plusAt(x, y, 20f)?.let { onPlusTap(it); return true }
            boxAt(x, y)?.let { onBoxTap(it); return true }
            return false
        }
        override fun onDoubleTap(e: MotionEvent): Boolean { zoomAt(if (zoom < 1.1f) 1.6f else 0.6f, e.x, e.y); return true }
        override fun onLongPress(e: MotionEvent) {
            val (x, y) = toContent(e.x, e.y)
            val b = boxAt(x, y) ?: return
            if (b.step == null) { onBoxTap(b); return }
            dragging = b; dragX = x; dragY = y; dragStartX = x; dragStartY = y; dropTarget = null
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            parent?.requestDisallowInterceptTouchEvent(true)
            invalidate()
        }
    })

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val d = dragging
        if (d != null) {
            val (x, y) = toContent(e.x, e.y)
            when (e.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    dragX = x; dragY = y
                    val step = d.step!!
                    dropTarget = plusAt(x, y, 46f)?.takeIf { p ->
                        !FlowOps.contains(step, p.list) && !(p.list === d.list && (p.index == d.index || p.index == d.index + 1))
                    }
                    // Палец у края — двигаем схему
                    val edge = 48 * density
                    if (e.y < edge) panY += 14 * density else if (e.y > height - edge) panY -= 14 * density
                    clampPan(); invalidate()
                }
                MotionEvent.ACTION_UP -> {
                    val t = dropTarget
                    dragging = null; dropTarget = null; invalidate()
                    if (t != null) onMove(d, t)
                    else if (hypot(x - dragStartX, y - dragStartY) < 24f) onBoxMenu(d)
                }
                MotionEvent.ACTION_CANCEL -> { dragging = null; dropTarget = null; invalidate() }
            }
            return true
        }
        scale.onTouchEvent(e)
        if (!scale.isInProgress) gestures.onTouchEvent(e)
        return true
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { super.onSizeChanged(w, h, ow, oh); if (!fitted) fit() }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(bg)
        val r = result ?: return
        if (!fitted) fit()
        canvas.save()
        canvas.translate(panX, panY)
        canvas.scale(density * zoom, density * zoom)
        // Рамки повторов
        r.frames.forEach { f ->
            dash.color = kindColor("repeat")
            rect.set(f.x, f.y, f.x + f.w, f.y + f.h); canvas.drawRoundRect(rect, 14f, 14f, dash)
        }
        // Стрелки
        r.arrows.forEach { a -> drawArrow(canvas, a) }
        // Блоки
        val dragged = dragging?.step
        r.boxes.forEach { b ->
            val inside = dragged != null && b.step != null && (b.step === dragged || FlowOps.contains(dragged, b.list ?: mutableListOf()))
            drawBox(canvas, b, if (inside) 0.35f else 1f)
        }
        // «+» на стрелках (при перетаскивании — только подходящие места, крупнее)
        r.pluses.forEach { p ->
            val target = p === dropTarget
            if (dragged != null && FlowOps.contains(dragged, p.list)) return@forEach
            val rad = if (target) 15f else if (dragged != null) 11f else 10f
            fill.color = if (target) accent else surface
            canvas.drawCircle(p.x, p.y, rad, fill)
            line.color = if (target || dragged != null) accent else stroke
            canvas.drawCircle(p.x, p.y, rad, line)
            line.color = if (target) Color.WHITE else accent
            canvas.drawLine(p.x - rad / 2.2f, p.y, p.x + rad / 2.2f, p.y, line)
            canvas.drawLine(p.x, p.y - rad / 2.2f, p.x, p.y + rad / 2.2f, line)
        }
        // Призрак перетаскиваемого блока
        dragging?.let { b ->
            canvas.save(); canvas.translate(dragX - (b.x + b.w / 2), dragY - (b.y + b.h / 2) - 24f)
            drawBox(canvas, b, 0.92f, lifted = true)
            canvas.restore()
        }
        canvas.restore()
    }

    private fun drawArrow(canvas: Canvas, a: FlowLayout.Arrow) {
        val p = a.pts
        line.color = if (a.back) kindColor("repeat") else dim
        path.reset(); path.moveTo(p[0], p[1])
        var i = 2; while (i < p.size) { path.lineTo(p[i], p[i + 1]); i += 2 }
        canvas.drawPath(path, line)
        if (a.head && p.size >= 4) {
            val x2 = p[p.size - 2]; val y2 = p[p.size - 1]; val x1 = p[p.size - 4]; val y1 = p[p.size - 3]
            val len = hypot(x2 - x1, y2 - y1).coerceAtLeast(0.01f)
            val ux = (x2 - x1) / len; val uy = (y2 - y1) / len
            path.reset(); path.moveTo(x2, y2)
            path.lineTo(x2 - ux * 9 - uy * 5, y2 - uy * 9 + ux * 5)
            path.lineTo(x2 - ux * 9 + uy * 5, y2 - uy * 9 - ux * 5); path.close()
            fill.color = line.color; canvas.drawPath(path, fill)
        }
        if (a.label.isNotBlank() && p.size >= 4) {
            val lx = if (a.back) p[4] + 4 else (p[0] + p[2]) / 2
            val ly = if (a.back) (p[5] + p[7]) / 2 else p[1] - 6
            labelPaint.color = if (a.label == "да") Color.parseColor("#22C55E") else if (a.label == "нет") Color.parseColor("#EF4444") else kindColor("repeat")
            labelPaint.textAlign = Paint.Align.CENTER
            val w = labelPaint.measureText(a.label) + 10
            fill.color = bg; rect.set(lx - w / 2, ly - 12, lx + w / 2, ly + 4); canvas.drawRoundRect(rect, 6f, 6f, fill)
            canvas.drawText(a.label, lx, ly, labelPaint)
        }
    }

    private fun drawBox(canvas: Canvas, b: FlowLayout.Box, alpha: Float, lifted: Boolean = false) {
        val col = kindColor(b.kind)
        val a = (alpha * 255).toInt()
        rect.set(b.x, b.y, b.x + b.w, b.y + b.h)
        when (b.shape) {
            FlowLayout.Shape.DIAMOND -> {
                path.reset()
                path.moveTo(b.x + b.w / 2, b.y); path.lineTo(b.x + b.w, b.y + b.h / 2); path.lineTo(b.x + b.w / 2, b.y + b.h); path.lineTo(b.x, b.y + b.h / 2); path.close()
                fill.color = surface; fill.alpha = a; canvas.drawPath(path, fill)
                line.color = col; line.alpha = a; line.strokeWidth = 2.4f; canvas.drawPath(path, line); line.strokeWidth = 1.8f
                title.color = textColor; title.alpha = a; title.textAlign = Paint.Align.CENTER
                canvas.drawText(fitText("${b.icon} ${b.title}", b.w * 0.74f, title), b.x + b.w / 2, b.y + b.h / 2 + 2, title)
                small.color = dim; small.alpha = a; small.textAlign = Paint.Align.CENTER
                canvas.drawText(b.detail, b.x + b.w / 2, b.y + b.h / 2 + 17, small)
                title.textAlign = Paint.Align.LEFT; small.textAlign = Paint.Align.LEFT
            }
            else -> {
                val radius = when (b.shape) { FlowLayout.Shape.START, FlowLayout.Shape.END -> b.h / 2; else -> 14f }
                if (lifted) { fill.color = Color.BLACK; fill.alpha = 40; rect.offset(0f, 5f); canvas.drawRoundRect(rect, radius, radius, fill); rect.offset(0f, -5f) }
                fill.color = if (b.shape == FlowLayout.Shape.START) col else surface; fill.alpha = a
                canvas.drawRoundRect(rect, radius, radius, fill)
                line.color = if (highlight != null && highlight === b.step) accent else col; line.alpha = a
                line.strokeWidth = if (highlight != null && highlight === b.step) 3.2f else 1.6f
                canvas.drawRoundRect(rect, radius, radius, line); line.strokeWidth = 1.8f
                val onStart = b.shape == FlowLayout.Shape.START
                // Значок в цветном кружке
                val ix = b.x + 26; val iy = b.y + b.h / 2
                if (!onStart) { fill.color = col; fill.alpha = (a * 0.18f).toInt(); canvas.drawCircle(ix, iy, 16f, fill) }
                iconPaint.alpha = a; iconPaint.color = if (onStart) Color.WHITE else textColor
                canvas.drawText(b.icon, ix, iy + 6, iconPaint)
                val tx = b.x + 50; val tw = b.w - 58
                title.color = if (onStart) Color.WHITE else textColor; title.alpha = a; title.textAlign = Paint.Align.LEFT
                val lines = if (b.detail.isBlank()) emptyList() else wrap(b.detail, tw, small, if (b.h > FlowLayout.H) 3 else 2)
                val total = 17f + lines.size * 14f
                var y = b.y + (b.h - total) / 2 + 13
                canvas.drawText(fitText(b.title, tw, title), tx, y, title)
                small.color = if (onStart) Color.WHITE else dim; small.alpha = a
                lines.forEach { y += 14f; canvas.drawText(it, tx, y, small) }
            }
        }
        fill.alpha = 255; line.alpha = 255; title.alpha = 255; small.alpha = 255; iconPaint.alpha = 255
    }

    private fun fitText(t: String, w: Float, p: Paint): String {
        if (p.measureText(t) <= w) return t
        var n = t.length
        while (n > 1 && p.measureText(t.substring(0, n) + "…") > w) n--
        return t.substring(0, n) + "…"
    }

    private fun wrap(text: String, w: Float, p: Paint, max: Int): List<String> {
        val out = ArrayList<String>()
        for (para in text.split('\n')) {
            var cur = ""
            for (word in para.split(' ')) {
                val cand = if (cur.isEmpty()) word else "$cur $word"
                if (p.measureText(cand) <= w || cur.isEmpty()) cur = cand else { out += cur; cur = word }
            }
            if (cur.isNotEmpty()) out += cur
        }
        if (out.size <= max) return out.map { fitText(it, w, p) }
        return out.take(max - 1).map { fitText(it, w, p) } + fitText(out.drop(max - 1).joinToString(" ") + "…", w, p)
    }
}
