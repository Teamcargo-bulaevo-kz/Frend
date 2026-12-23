package com.example.assistant

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.format.DateFormat
import android.text.method.LinkMovementMethod
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.LeadingMarginSpan
import android.text.style.QuoteSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.URLSpan
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import java.util.Date

/**
 * Сообщения чата: свои справа, ответы слева, разделители дней, разметка (заголовки, списки, цитаты, ссылки),
 * блоки кода и наглядные блоки, строка «как понял» и подсказки-продолжения под последним ответом,
 * долгое нажатие — меню (изменить, ответить заново, удалить…), подсветка поиска, «печатает…» точками.
 */
class MessageAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private val items = ArrayList<ChatMessage>()
    private var rows: List<ChatRows.Row> = emptyList()

    /** 👍/👎 под ответом ассистента — награда или наказание в его опыт. */
    var onRate: ((ChatMessage, Double) -> Unit)? = null
    /** Долгое нажатие на сообщение — меню действий. */
    var onLongPress: ((ChatMessage) -> Unit)? = null
    /** Нажатие на строку «как понял». */
    var onMeta: ((ChatMessage) -> Unit)? = null
    /** Нажатие на подсказку-продолжение: отправить её. */
    var onChip: ((String) -> Unit)? = null
    /** Что подсвечивать (поиск по чату). */
    var highlight: String = ""
        set(v) { field = v; notifyDataSetChanged() }

    /**
     * Простой вид: под ответом только то, что помогает поправить ошибку. Строка «как понял» видна,
     * когда ассистент угадывал без модели или достраивал реплику; 👍/👎 только под последним ответом;
     * копирование через долгое нажатие.
     */
    var simple: Boolean = true
        set(v) { if (field != v) { field = v; notifyDataSetChanged() } }

    private val rated = HashMap<Long, Double>()
    private var typing = false
    private var animateFrom = Int.MAX_VALUE

    private class MessageHolder(view: View) : RecyclerView.ViewHolder(view) {
        val bubble: LinearLayout = view.findViewById(R.id.bubble)
        val content: LinearLayout = view.findViewById(R.id.content)
        val meta: TextView = view.findViewById(R.id.metaText)
        val time: TextView = view.findViewById(R.id.timeText)
        val copy: ImageButton = view.findViewById(R.id.copyButton)
        val chipsScroll: HorizontalScrollView = view.findViewById(R.id.chipsScroll)
        val chips: LinearLayout = view.findViewById(R.id.chips)
    }

    private class DayHolder(val label: TextView) : RecyclerView.ViewHolder(label)

    private class TypingHolder(view: View) : RecyclerView.ViewHolder(view) {
        val dots: List<View> = listOf(R.id.dot1, R.id.dot2, R.id.dot3).map { view.findViewById(it) }
        var animators: List<ObjectAnimator> = emptyList()
    }

    private fun rebuild() { rows = ChatRows.rows(items, System.currentTimeMillis()) }

    fun messages(): List<ChatMessage> = items

    fun setAll(messages: List<ChatMessage>) {
        items.clear()
        items.addAll(messages)
        typing = false
        animateFrom = Int.MAX_VALUE
        rebuild()
        notifyDataSetChanged()
    }

    fun add(message: ChatMessage) {
        hideTyping()
        items.add(message)
        val before = rows.size
        rebuild()
        animateFrom = rows.lastIndex
        notifyItemRangeInserted(before, rows.size - before)
        // У прошлого ответа убираем подсказки — они только у последнего
        if (before > 0) notifyItemChanged(before - 1)
    }

    fun remove(timestamp: Long) {
        val i = items.indexOfFirst { it.timestamp == timestamp }
        if (i < 0) return
        items.removeAt(i)
        rebuild()
        notifyDataSetChanged()
    }

    /** Позиция сообщения в ленте (для прокрутки к найденному). */
    fun positionOf(timestamp: Long): Int = rows.indexOfFirst { it is ChatRows.Row.Msg && items[it.index].timestamp == timestamp }

    fun showTyping() {
        if (typing) return
        typing = true
        notifyItemInserted(rows.size)
    }

    fun hideTyping() {
        if (!typing) return
        typing = false
        notifyItemRemoved(rows.size)
    }

    override fun getItemCount() = rows.size + if (typing) 1 else 0

    override fun getItemViewType(position: Int) = when {
        position >= rows.size -> 1
        rows[position] is ChatRows.Row.Day -> 2
        else -> 0
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            1 -> TypingHolder(inflater.inflate(R.layout.item_typing, parent, false))
            2 -> {
                val c = parent.context
                val d = c.resources.displayMetrics.density
                DayHolder(TextView(c).apply {
                    layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    gravity = Gravity.CENTER
                    textSize = 12f
                    setTextColor(ContextCompat.getColor(c, R.color.chat_text_dim))
                    setPadding(0, (12 * d).toInt(), 0, (6 * d).toInt())
                    typeface = Typeface.DEFAULT_BOLD
                })
            }
            else -> MessageHolder(inflater.inflate(R.layout.item_message, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (holder) {
            is TypingHolder -> { bindTyping(holder); return }
            is DayHolder -> { holder.label.text = (rows[position] as ChatRows.Row.Day).label; return }
        }
        holder as MessageHolder
        val context = holder.itemView.context
        val d = context.resources.displayMetrics.density
        val index = (rows[position] as ChatRows.Row.Msg).index
        val m = items[index]
        val mine = m.role == "user"
        val maxWidth = (context.resources.displayMetrics.widthPixels * 0.84f).toInt()
        val pad = holder.bubble.paddingStart + holder.bubble.paddingEnd
        val textColor = ContextCompat.getColor(context, if (mine) R.color.chat_on_bubble_user else R.color.chat_text)
        val dim = ContextCompat.getColor(context, if (mine) R.color.chat_on_bubble_user else R.color.chat_text_dim)
        val longPress = View.OnLongClickListener { onLongPress?.invoke(m); true }

        // Подряд от одной стороны — плотнее
        val sameAsPrev = index > 0 && items[index - 1].role == m.role && position > 0 && rows[position - 1] is ChatRows.Row.Msg
        holder.itemView.setPadding(0, ((if (sameAsPrev) 2 else 7) * d).toInt(), 0, (1 * d).toInt())

        holder.bubble.setBackgroundResource(if (mine) R.drawable.bubble_user else R.drawable.bubble_assistant)
        (holder.bubble.layoutParams as LinearLayout.LayoutParams).gravity = if (mine) Gravity.END else Gravity.START
        (holder.chipsScroll.layoutParams as LinearLayout.LayoutParams).gravity = if (mine) Gravity.END else Gravity.START

        holder.content.removeAllViews()
        val segments = MessageParser.split(m.text)
        val hasCode = segments.any { it is Segment.Code }  // код, схемы и мини-приложения — на всю ширину
        holder.bubble.layoutParams.width = if (hasCode) maxWidth else ViewGroup.LayoutParams.WRAP_CONTENT
        holder.content.layoutParams.width = if (hasCode) maxWidth - pad else ViewGroup.LayoutParams.WRAP_CONTENT

        val inflater = LayoutInflater.from(context)
        for (seg in segments) {
            when (seg) {
                is Segment.Text -> holder.content.addView(textView(context, seg.text, textColor, dim, maxWidth - pad).apply { setOnLongClickListener(longPress) })
                is Segment.Code -> {
                    // Наглядный блок: рисуем сами; если JSON не разобрался — показываем как код
                    val visual = if (seg.lang in VisualSpec.langs || (seg.lang.isEmpty() && seg.code.trimStart().startsWith("{\"type\""))) VisualSpec.parse(seg.code) else null
                    if (visual != null) {
                        // Графики формул — с ползунками прямо в чате, картинки — карточкой; нажатие — крупно и с касанием
                        val view = InteractiveVisual.view(context, visual, onOpen = { VisualDialog.show(context, visual) }).apply {
                            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = 8; bottomMargin = 8 }
                            if (visual !is Visual.Picture) setOnLongClickListener { VisualDialog.save(context, visual); true }
                        }
                        holder.content.addView(view)
                        continue
                    }
                    val box = inflater.inflate(R.layout.item_code, holder.content, false)
                    box.findViewById<TextView>(R.id.codeLang).text = seg.lang.ifEmpty { "текст" }
                    box.findViewById<TextView>(R.id.codeText).text = seg.code
                    box.findViewById<TextView>(R.id.codeCopy).setOnClickListener { copy(context, seg.code, "Скопировано") }
                    // Мини-приложение: кнопка «Открыть» запускает его в закрытой песочнице
                    if (MiniApps.isApp(seg.lang, seg.code)) {
                        val head = box.findViewById<TextView>(R.id.codeCopy).parent as LinearLayout
                        head.addView(TextView(context).apply {
                            text = "▶ Открыть"
                            setTextColor(0xFFB9B0FF.toInt())
                            textSize = 13f
                            setPadding(24, 18, 24, 18)
                            setOnClickListener { MiniApps.open(context, seg.code) }
                        }, 1)
                        box.findViewById<TextView>(R.id.codeLang).text = "мини-приложение"
                    }
                    holder.content.addView(box)
                }
            }
        }

        // Как понял и что сделал
        val meta = if (mine) null else AnswerMeta.parse(m.meta)
        val showMeta = meta != null && (!simple || meta.route in AnswerMeta.guessRoutes || meta.route == "cache" || meta.route == "plan" || meta.understood.isNotBlank())
        val metaLine = if (showMeta) meta?.let { AnswerMeta.line(it) }.orEmpty() else ""
        holder.meta.visibility = if (metaLine.isNotBlank()) View.VISIBLE else View.GONE
        holder.meta.text = if (metaLine.isNotBlank()) "🧠 $metaLine" else ""
        holder.meta.setTextColor(dim)
        holder.meta.alpha = 0.85f
        holder.meta.setOnClickListener { onMeta?.invoke(m) }

        holder.time.setTextColor(dim)
        holder.time.alpha = 0.7f
        val time = DateFormat.getTimeFormat(context).format(Date(m.timestamp))
        holder.time.text = if (m.edited) "изменено · $time" else time
        holder.copy.visibility = if (mine || simple) View.GONE else View.VISIBLE
        // Оценка ответа: 👍 — так правильно, 👎 — не то (учится, дважды «не то» не повторяет)
        val row = holder.time.parent as LinearLayout
        for (i in row.childCount - 1 downTo 0) if (row.getChildAt(i).tag == "rate") row.removeViewAt(i)
        if (!mine && index > 0 && onRate != null && (!simple || index == items.lastIndex || rated.containsKey(m.timestamp))) {
            val chosen = rated[m.timestamp]
            listOf("👍" to 1.0, "👎" to -1.0).forEach { (icon, value) ->
                row.addView(TextView(context).apply {
                    tag = "rate"; text = icon; textSize = 13f; setPadding(14, 4, 6, 4)
                    alpha = if (chosen == null) 0.45f else if (chosen == value) 1f else 0.2f
                    contentDescription = if (value > 0) "Хороший ответ" else "Не то"
                    setOnClickListener {
                        rated[m.timestamp] = value
                        onRate?.invoke(m, value)
                        @Suppress("DEPRECATION") val pos = holder.adapterPosition
                        if (pos != RecyclerView.NO_POSITION) notifyItemChanged(pos)
                    }
                })
            }
        }
        holder.copy.setOnClickListener { copy(context, m.text, "Сообщение скопировано") }
        holder.itemView.setOnLongClickListener(longPress)
        holder.bubble.setOnLongClickListener(longPress)

        // Подсказки — только под последним ответом
        holder.chips.removeAllViews()
        val chips = if (!mine && index == items.lastIndex && !typing) meta?.chips.orEmpty() else emptyList()
        holder.chipsScroll.visibility = if (chips.isEmpty()) View.GONE else View.VISIBLE
        chips.forEach { (label, prompt) ->
            holder.chips.addView(TextView(context).apply {
                text = label
                textSize = 13.5f
                setTextColor(ContextCompat.getColor(context, R.color.chat_accent))
                setBackgroundResource(R.drawable.chip_bg)
                setPadding((14 * d).toInt(), (7 * d).toInt(), (14 * d).toInt(), (7 * d).toInt())
                setOnClickListener { onChip?.invoke(prompt) }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = (8 * d).toInt() })
        }

        // Новое сообщение плавно выезжает снизу
        if (position == animateFrom) {
            animateFrom = Int.MAX_VALUE
            holder.itemView.alpha = 0f
            holder.itemView.translationY = 28f
            holder.itemView.animate().alpha(1f).translationY(0f).setDuration(220).start()
        } else {
            holder.itemView.alpha = 1f
            holder.itemView.translationY = 0f
        }
    }

    private fun textView(context: Context, raw: String, color: Int, dim: Int, maxWidth: Int): TextView {
        val d = context.resources.displayMetrics.density
        val styled = MessageParser.styled(raw)
        val sb = SpannableStringBuilder(styled.text)
        // Голые адреса — ссылки (до своих ссылок: Linkify убирает прежние)
        android.text.util.Linkify.addLinks(sb, android.text.util.Linkify.WEB_URLS)
        fun span(what: Any, r: IntRange) { if (r.first >= 0 && r.last < sb.length && r.first <= r.last) sb.setSpan(what, r.first, r.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
        styled.bold.forEach { span(StyleSpan(Typeface.BOLD), it) }
        styled.italic.forEach { span(StyleSpan(Typeface.ITALIC), it) }
        styled.strike.forEach { span(StrikethroughSpan(), it) }
        styled.mono.forEach { span(TypefaceSpan("monospace"), it); span(BackgroundColorSpan(0x33808098), it) }
        styled.headings.forEach { (r, level) -> span(StyleSpan(Typeface.BOLD), r); span(RelativeSizeSpan(when (level) { 1 -> 1.3f; 2 -> 1.18f; else -> 1.08f }), r) }
        styled.quotes.forEach { span(QuoteSpan(dim), it); span(ForegroundColorSpan(dim), it) }
        styled.items.forEach { span(LeadingMarginSpan.Standard((4 * d).toInt(), (18 * d).toInt()), it) }
        styled.links.forEach { (r, url) -> span(URLSpan(url), r) }
        styled.rules.forEach { span(ForegroundColorSpan(dim), it) }
        // Поиск по чату
        ChatRows.matches(styled.text, highlight).forEach { span(BackgroundColorSpan(0x88FFD166.toInt()), it) }
        return TextView(context).apply {
            text = sb
            setTextColor(color)
            setLinkTextColor(color)
            textSize = context.getSharedPreferences("assistant_prefs", Context.MODE_PRIVATE).getInt("chat_text_size", 16).coerceIn(13, 23).toFloat()
            setLineSpacing(0f, 1.14f)
            // Ссылки нажимаются; выделить текст — «Выделить текст» в меню по долгому нажатию
            movementMethod = LinkMovementMethod.getInstance()
            this.maxWidth = maxWidth
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }

    private fun copy(context: Context, text: String, message: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Assistant", text))
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }

    private fun bindTyping(holder: TypingHolder) {
        holder.animators.forEach { it.cancel() }
        holder.animators = holder.dots.mapIndexed { i, dot ->
            ObjectAnimator.ofFloat(dot, View.TRANSLATION_Y, 0f, -10f, 0f).apply {
                duration = 700
                startDelay = i * 160L
                repeatCount = ValueAnimator.INFINITE
                start()
            }
        }
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        if (holder is TypingHolder) holder.animators.forEach { it.cancel() }
        super.onViewRecycled(holder)
    }

    override fun onViewAttachedToWindow(holder: RecyclerView.ViewHolder) {
        super.onViewAttachedToWindow(holder)
        if (holder is TypingHolder) bindTyping(holder)
    }

    override fun onViewDetachedFromWindow(holder: RecyclerView.ViewHolder) {
        if (holder is TypingHolder) holder.animators.forEach { it.cancel() }
        super.onViewDetachedFromWindow(holder)
    }
}
