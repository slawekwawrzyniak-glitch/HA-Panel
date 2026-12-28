package io.github.chochb.hapanel

import android.content.Context
import android.graphics.Color
import android.graphics.Paint
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.time.ZonedDateTime

/**
 * apple-hasync-reminders-card (AppleHAsync karte-ha-optik e18c4a4, frontend/apple-hasync-reminders-card.js), ab 3.4.6rc4:
 * dieselbe Aufgabe wie [M3TasksCard] in der Optik von Home Assistant (ha-card wie die To-do-Liste).
 * Titel (Kartenkopf 24), Eingabe wie ha-input mit Plus 48 (Rand 16 16 0), Abschnitte „Offen“/„Erledigt“ (min. 48, Rand 0 16,
 * oben 8, Gewicht medium) mit Trenner 1, Zeilen: Kästchen 20 in 44, Text 14 (Zeilenhöhe 22, Innenabstand 11 8 9 4),
 * Priorität !!!/!!/! (700, Fehler-/Warn-/Infofarbe), Notiz 12/18 (2 Zeilen), Zeile Fälligkeit (Uhr 14) · Wiederholung · Ort ·
 * #Tags · Link. Fälligkeiten in der Zeitzone von HA. Tipp auf die Zeile öffnet [ReminderDialog]; nur das Kästchen hakt ab.
 * Texte: assets/apple-hasync-reminders-i18n.json (Deutsch, sonst Englisch).
 */
object AppleHasyncRemindersCard : CardType {
    const val TYPE = "custom:apple-hasync-reminders-card"
    override val types = setOf(TYPE)
    override val specs = mapOf(TYPE to """{"keys": ["entity", "title", "display_order", "hide_completed", "hide_create", "hide_notes"], "values": {"display_order": {"allowed": ["none", "duedate_asc", "priority", "alpha_asc"]}}}""")
    override fun defaultSize(card: JSONObject) = SectionGrid.LP(12, 0)
    override fun minSize(card: JSONObject) = SectionGrid.LP(4, 0)

    private var texts: JSONObject? = null

    /** Text der Karte (de, sonst en); {name} usw. werden ersetzt. */
    fun t(ctx: Context, key: String, vararg a: Pair<String, Any>): String {
        val all = texts ?: (try { JSONObject(ctx.assets.open("apple-hasync-reminders-i18n.json").bufferedReader().use { it.readText() }) } catch (e: Exception) { JSONObject() }).also { texts = it }
        var s = all.optJSONObject(if (I18n.lang.lowercase().startsWith("de")) "de" else "en")?.optString(key)?.takeIf { it.isNotEmpty() } ?: key
        for ((k, v) in a) s = s.replace("{$k}", v.toString())
        return s
    }

    val ERROR: Int get() = Theme.color("error-color", 0xFFDB4437.toInt())
    val INFO: Int get() = Theme.color("info-color", 0xFF039BE5.toInt())

    fun repeatText(ctx: Context, r: TaskList.Repeat?): String? = r?.let { if (it.interval > 1) t(ctx, it.frequency + "_n", "n" to it.interval) else t(ctx, it.frequency) }

    fun placeText(ctx: Context, task: TaskList.Task): String? {
        val w = task.placeWhen?.let { t(ctx, it) }.orEmpty()
        return if (task.place != null && w.isNotEmpty()) "${task.place} ($w)" else task.place ?: w.ifEmpty { null }
    }

    /** dueLabel: gestern/heute/morgen, unter 7 Tagen mit Wochentag, anderes Jahr mit Jahr, großer Anfang, dazu die Uhrzeit. */
    fun dueLabel(due: TaskList.Due, now: ZonedDateTime): Pair<String, Boolean> {
        val zone = due.at.zone
        val days = TaskList.daysUntil(due, now)
        val ms = due.at.toInstant().toEpochMilli()
        val otherYear = due.at.year != now.withZoneSameInstant(zone).year
        var label = if (Math.abs(days) <= 1) HaTime.formatRelative(HaTime.Diff(days, HaTime.Unit.DAY))
            else HaTime.format(ms, (if (Math.abs(days) < 7) "EEE" else "") + (if (otherYear) "y" else "") + "MMMd", zone)
        label = HaTime.cap(label)
        if (!due.allDay) label += ", " + HaTime.time(ms, zone)
        return label to (if (due.allDay) days < 0 else due.at.isBefore(now))
    }

    override fun create(card: JSONObject, p: Panel): View? {
        val entity = card.optString("entity").takeIf { it.startsWith("todo.") } ?: return null
        return View_(p, card, entity)
    }

    @android.annotation.SuppressLint("ViewConstructor")
    private class View_(private val p: Panel, private val cfg: JSONObject, entity: String) : LinearLayout(p.act) {
        private val ctx = p.act
        private val src = TaskSource(p, this, entity) { render() }
        private val list = LinearLayout(ctx).apply { orientation = VERTICAL }
        private val addRow = LinearLayout(ctx).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        private val input = EditText(ctx)
        private var adding = false
        private var shown: String? = null
        private val tick = Runnable { shown = null; render(); schedule() }
        private fun t(k: String, vararg a: Pair<String, Any>) = AppleHasyncRemindersCard.t(ctx, k, *a)

        init {
            orientation = VERTICAL
            background = cardBg(ctx)
            setPadding(0, 0, 0, ctx.dpi(8))
            val title = cfg.optString("title").trim()
            if (title.isNotEmpty()) addView(TextView(ctx).apply {
                text = title; haFont("var(--ha-card-header-font-size, var(--ha-font-size-2xl))", 24f); setTextColor(C.TEXT)
                maxLines = 1; ellipsize = TextUtils.TruncateAt.END; gravity = Gravity.CENTER_VERTICAL
                setPadding(ctx.dpi(16), ctx.dpi(12), ctx.dpi(16), 0)
            }, LayoutParams(MATCH, ctx.dpi(12 + 48)))
            buildAddRow(title.isNotEmpty())
            addView(addRow, LayoutParams(MATCH, WRAP))
            addView(list, LayoutParams(MATCH, WRAP))
            src.start()
            render()
        }

        override fun onAttachedToWindow() { super.onAttachedToWindow(); schedule() }
        override fun onDetachedFromWindow() { super.onDetachedFromWindow(); removeCallbacks(tick) }
        /** „Heute“ und „überfällig“ ändern sich, ohne dass sich die Liste ändert (Vorlage: alle 30 s). */
        private fun schedule() { removeCallbacks(tick); postDelayed(tick, 30_000L) }

        private fun buildAddRow(header: Boolean) {
            addRow.setPadding(ctx.dpi(16), if (header) 0 else ctx.dpi(16), ctx.dpi(16), 0)
            val field = LinearLayout(ctx).apply {
                orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                // ha-input (gefüllt): Fläche --ha-color-form-background, oben gerundet 4, unten Linie, Höhe 56
                val fill = Theme.color(arrayOf("ha-color-form-background", "input-fill-color"), HaUi.alpha(C.TEXT, 0.04f))
                val line = Theme.color(arrayOf("input-idle-line-color", "secondary-text-color"), C.DIM)
                val r = ctx.dpf(4f)
                val body = android.graphics.drawable.GradientDrawable().apply { setColor(fill); cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f) }
                val under = android.graphics.drawable.GradientDrawable().apply { setColor(line) }
                background = android.graphics.drawable.LayerDrawable(arrayOf(body, under)).apply { setLayerInset(1, 0, ctx.dpi(55), 0, 0) }
                setPadding(ctx.dpi(16), 0, ctx.dpi(16), 0)
            }
            input.apply {
                hint = t("add"); contentDescription = t("add"); setHintTextColor(C.DIM); setTextColor(C.TEXT)
                haFont("m", 14f); background = null; isSingleLine = true
                imeOptions = EditorInfo.IME_ACTION_DONE; setPadding(0, 0, 0, 0)
                setOnEditorActionListener { _, a, e ->
                    val enter = e?.keyCode == android.view.KeyEvent.KEYCODE_ENTER
                    if (a == EditorInfo.IME_ACTION_DONE || (enter && e?.action == android.view.KeyEvent.ACTION_DOWN)) { create(); true } else enter
                }
            }
            Dictate.attach(input) { v, has -> KeyboardOut.reveal(v, has) }
            field.addView(input, LayoutParams(0, ctx.dpi(56), 1f))
            addRow.addView(field, LayoutParams(0, WRAP, 1f))
            // ha-icon-button 48
            addRow.addView(IconView(ctx, 24, false).apply {
                set("mdi:plus", C.TEXT, false); gravity = Gravity.CENTER; isClickable = true; contentDescription = t("add")
                background = pressBg(ctx, Color.TRANSPARENT, HaUi.alpha(C.TEXT, 0.12f), 24f)
                setOnClickListener { create() }
            }, LayoutParams(ctx.dpi(48), ctx.dpi(48)))
        }

        /** Mit Text sofort anlegen, leer den Dialog für eine neue Erinnerung. */
        private fun create() {
            val s = input.text.toString().trim()
            if (s.isEmpty()) { ReminderDialog.show(p, src, null); return }
            if (adding) return
            adding = true
            src.call("add_item", JSONObject().put("item", s)) { err ->
                adding = false
                if (err == null) input.setText("") else android.widget.Toast.makeText(ctx, err, android.widget.Toast.LENGTH_SHORT).show()
            }
        }

        fun render() {
            val st = src.state()
            addRow.visibility = if (cfg.optBoolean("hide_create") || !src.available() || !src.supports(TaskList.F_CREATE)) GONE else VISIBLE
            val now = ZonedDateTime.now(HaTime.serverZone())
            val key = listOf(I18n.lang, st?.attrs?.optInt("supported_features"), src.available(), st != null, src.tasks,
                src.tasks?.map { it.due?.let { d -> TaskList.parseDue(d, now.zone)?.let { x -> dueLabel(x, now) } } }).toString()
            // Neuaufbau nimmt Fokus und laufendes Drücken weg, daher nur bei sichtbarer Änderung
            if (key == shown) return
            shown = key
            list.removeAllViews()
            fun message(k: String) = list.addView(TextView(ctx).apply { text = t(k); setTextColor(C.DIM); haFont("m", 14f); setPadding(ctx.dpi(16), ctx.dpi(16), ctx.dpi(16), ctx.dpi(16)) })
            if (st == null) return message("missing")
            if (!src.available()) return message("unavailable")
            val all = src.tasks ?: return
            val by = TaskList.sortKey(cfg.optString("display_order"))
            fun order(l: List<TaskList.Task>) = TaskList.sort(l, by, I18n.locale, numeric = false, zone = now.zone)
            val open = order(all.filter { !it.done })
            val done = if (cfg.optBoolean("hide_completed")) emptyList() else order(all.filter { it.done })
            if (open.isNotEmpty()) { list.addView(section(t("open"), null)); for (x in open) list.addView(row(x, now)) } else message("empty")
            if (done.isNotEmpty()) {
                list.addView(View(ctx).apply { setBackgroundColor(Theme.color("divider-color", HaUi.alpha(C.TEXT, 0.12f))) }, LayoutParams(MATCH, ctx.dpi(1)).apply { topMargin = ctx.dpi(8) })
                list.addView(section(t("done"), if (src.supports(TaskList.F_DELETE)) ({ clear(done) }) else null))
                for (x in done) list.addView(row(x, now))
            }
        }

        private fun section(title: String, onClear: (() -> Unit)?): View = LinearLayout(ctx).apply {
            orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = ctx.dpi(48); setPadding(ctx.dpi(16), 0, ctx.dpi(16), 0)
            addView(TextView(ctx).apply { text = title; setTextColor(C.TEXT); haFont("m", 14f, "medium", 500) }, LayoutParams(0, WRAP, 1f))
            if (onClear != null) addView(IconView(ctx, 24, false).apply {
                set("mdi:delete-sweep", C.TEXT, false); gravity = Gravity.CENTER; isClickable = true; contentDescription = t("clear")
                background = pressBg(ctx, Color.TRANSPARENT, HaUi.alpha(C.TEXT, 0.12f), 24f); setOnClickListener { onClear() }
            }, LayoutParams(ctx.dpi(48), ctx.dpi(48)).apply { marginEnd = -ctx.dpi(12) })
            layoutParams = LayoutParams(MATCH, WRAP).apply { topMargin = ctx.dpi(8) }
        }

        private fun clear(done: List<TaskList.Task>) =
            HaDialog.confirm(ctx, t("delete"), t("clear_text", "n" to done.size), t("delete"), danger = true, dismissText = t("cancel")) {
                src.call("remove_item", JSONObject().put("item", JSONArray(done.map { it.uid }))) { err -> if (err != null) android.widget.Toast.makeText(ctx, err, android.widget.Toast.LENGTH_SHORT).show() }
            }

        private fun row(task: TaskList.Task, now: ZonedDateTime): View {
            val editable = src.supports(TaskList.F_UPDATE)
            val done = task.done
            val apple = task.extended
            return LinearLayout(ctx).apply {
                orientation = HORIZONTAL; setPadding(ctx.dpi(8), 0, ctx.dpi(16), 0)
                addView(TodoCheck(ctx).apply {
                    state = if (done) TodoCheck.CHECKED else TodoCheck.UNCHECKED; isEnabled = editable; contentDescription = task.summary
                    onTap = { src.toggle(task) { err -> android.widget.Toast.makeText(ctx, err, android.widget.Toast.LENGTH_SHORT).show() } }
                }, LayoutParams(ctx.dpi(44), ctx.dpi(44)))
                val body = LinearLayout(ctx).apply {
                    orientation = VERTICAL; minimumHeight = ctx.dpi(44); setPadding(ctx.dpi(4), ctx.dpi(11), ctx.dpi(8), ctx.dpi(9))
                    if (editable) { isClickable = true; background = pressBg(ctx, Color.TRANSPARENT, HaUi.alpha(C.TEXT, 0.05f), 8f)
                        setOnClickListener { ReminderDialog.show(p, src, task) } }
                }
                val sb = android.text.SpannableStringBuilder()
                fun span(text: String, vararg spans: Any) { val a = sb.length; sb.append(text); for (x in spans) sb.setSpan(x, a, sb.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
                val desc = ArrayList<String>()
                val mark = mapOf("high" to "!!!", "medium" to "!!", "low" to "!")[task.priority]
                if (mark != null) { val c = when (task.priority) { "high" -> ERROR; "medium" -> C.WARNING; else -> INFO }
                    span(mark, TypefaceSpanCompat(Theme.typeface(700)), android.text.style.ForegroundColorSpan(c)); sb.append("  ")
                    desc += "${t("priority")}: ${t(task.priority!!)}" }
                if (done) span(task.summary, android.text.style.StrikethroughSpan(), android.text.style.ForegroundColorSpan(C.DIM)) else sb.append(task.summary)
                desc += task.summary
                fun icon(name: String, c: Int, label: String) { Mdi.glyph(name)?.let { g -> sb.append("  "); span(g, MdiSpan(ctx, 18f), android.text.style.ForegroundColorSpan(c)) }; desc += label }
                if (task.urgent) icon("mdi:alarm", ERROR, t("urgent"))
                if (task.flagged) icon("mdi:flag", C.WARNING, t("flagged"))
                body.addView(TextView(ctx).apply { text = sb; setTextColor(C.TEXT); haFont("m", 14f); setLineSpacing(ctx.dpf(22f) - paint.fontSpacing, 1f)
                    contentDescription = desc.joinToString(", ") })
                if (task.notes.isNotEmpty() && !cfg.optBoolean("hide_notes")) body.addView(TextView(ctx).apply {
                    text = task.notes; setTextColor(C.DIM); haFont("s", 12f); maxLines = 2; ellipsize = TextUtils.TruncateAt.END
                    setLineSpacing(ctx.dpf(18f) - paint.fontSpacing, 1f) })
                val meta = M3Flow(ctx, ctx.dpi(12), 0)
                fun item(icon: String?, label: String, color: Int = C.DIM, iconDesc: String? = null, bold: Boolean = false): LinearLayout = LinearLayout(ctx).apply {
                    orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = ctx.dpi(18)
                    if (icon != null) addView(IconView(ctx, 14, false).apply { set(icon, color, false); contentDescription = iconDesc }, LayoutParams(ctx.dpi(14), ctx.dpi(14)).apply { marginEnd = ctx.dpi(4) })
                    addView(TextView(ctx).apply { text = label; setTextColor(color); haFont("s", 12f, if (bold) "medium" else null, if (bold) 500 else 400) })
                }
                TaskList.parseDue(task.due, now.zone)?.let { due ->
                    val (label, late0) = dueLabel(due, now); val late = late0 && !done
                    meta.addView(item("mdi:clock-outline", label, if (late) ERROR else C.DIM, if (late) t("overdue") else null, late)) }
                if (apple) {
                    repeatText(ctx, task.repeat)?.let { meta.addView(item("mdi:repeat", it, iconDesc = t("repeats"))) }
                    placeText(ctx, task)?.let { meta.addView(item("mdi:map-marker-outline", it, iconDesc = t("place"))) }
                }
                for (tag in task.tags) meta.addView(item(null, "#$tag"))
                if (apple) TaskList.safeLink(task.link)?.let { link ->
                    val lv = item("mdi:link-variant", TaskList.linkHost(link)?.substringBefore(':') ?: t("url"), C.PRIMARY).apply { isClickable = true; setOnClickListener { p.act.openUrl(link) } }
                    meta.addView(lv)
                    body.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                        val r = android.graphics.Rect(); lv.getHitRect(r); var v = lv.parent as View
                        while (v !== body) { r.offset(v.left, v.top); v = v.parent as View }
                        r.inset(-ctx.dpi(4), -((ctx.dpi(44) - r.height()) / 2).coerceAtLeast(0))
                        body.touchDelegate = android.view.TouchDelegate(r, lv) }
                }
                if (meta.childCount > 0) body.addView(meta, LayoutParams(MATCH, WRAP))
                addView(body, LayoutParams(0, WRAP, 1f))
            }
        }
    }
}
