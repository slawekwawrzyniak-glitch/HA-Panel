package io.github.chochb.hapanel

import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * m3-tasks-card (m3-cards dev/tasks-card fc37611, src/m3-tasks-card.ts, docs/cards/tasks-card.md), ab 3.4.6rc4.
 * Gleichwertig custom:m3-tasks-card-vorab (Vorabfassung in HA; entfällt nach der Veröffentlichung der Karte).
 * Kopf wie renderCardHeader (Symbol 44/16 in Akzent 20 %, Name 15/700, „x offen · y erledigt“), Eingabe 48/24 (Fokus 12)
 * + Knopf 48/16 im Akzent, Zeilen min. 52/16 (Fläche Text 6 %) mit Haken 48 breit (24, Radius 12 offen / 8 erledigt),
 * Titel 14/600 (3 Zeilen) mit Prioritätszeichen !!!/!!/! (800), Notiz 12/17 (2 Zeilen), Zeile Fälligkeit · Wiederholung ·
 * Ort · #Tags · Link (12/17, Symbole 14), Abstand 6; Erledigt-Leiste 44/16 mit Papierkorb 44.
 * Nur der Haken hakt ab; Tipp auf die Zeile öffnet das Blatt ([M3TaskSheet]). Daten: [TaskSource], Regeln: [TaskList].
 */
object M3TasksCard : CardType {
    private const val KEYS = """["accent_color", "animation", "card_background", "card_version", "corners", "entity", "glass_background", "icon", "name", "radius", "secondary_text_color", "show_add", "show_completed", "show_header", "show_notes", "sort_by", "text_color"]"""
    private const val SPEC = """{"keys": $KEYS, "values": {"sort_by": {"allowed": ["list", "due", "priority", "name"]}, "animation": {"allowed": ["auto", "on", "off"]}}}"""
    override val types = setOf("custom:m3-tasks-card", "custom:m3-tasks-card-vorab")
    override val specs = types.associateWith { SPEC }
    override fun defaultSize(card: JSONObject) = SectionGrid.LP(12, 0)
    override fun minSize(card: JSONObject) = SectionGrid.LP(6, 0)

    /** Apples eigene Zeichen; das Wort steht in der Beschreibung für den Bildschirmleser. */
    private val MARK = mapOf("high" to "!!!", "medium" to "!!", "low" to "!")

    /** Farben der Karte (buildCssVars in render). */
    class Colors(card: JSONObject) {
        val accent = M3.color(card.opt("accent_color")) ?: M3.HOME
        val well = M3.tint(accent, 20f)
        val iconFg = M3.ink(accent, well)
        val ink = M3.on(accent)
        val accentFg = M3.ink(accent, M3.surface, 4.5)
        val text = M3.color(card.opt("text_color")) ?: C.TEXT
        val sec = M3.color(card.opt("secondary_text_color")) ?: C.DIM
        val high = M3.ink(M3.HEAT, M3.surface, 4.5)
        val medium = M3.ink(M3.SOLAR, M3.surface, 4.5)
        val low = M3.ink(M3.HOME, M3.surface, 4.5)
        val wash = M3.tint(C.TEXT, 6f)
        fun prio(p: String?) = when (p) { "high" -> high; "medium" -> medium; else -> low }
    }

    fun t(p: Panel, key: String, vararg a: Pair<String, Any>) = M3.t(p.act, key, *a)

    fun repeatText(p: Panel, r: TaskList.Repeat?): String? = r?.let {
        if (it.interval > 1) t(p, "tasks_every_${it.frequency}", "n" to it.interval) else t(p, "tasks_${it.frequency}") }

    fun placeText(p: Panel, task: TaskList.Task): String? {
        val w = task.placeWhen?.let { t(p, if (it == "arrive") "tasks_arrive" else "tasks_leave") }.orEmpty()
        return if (task.place != null && w.isNotEmpty()) "${task.place} ($w)" else task.place ?: w.ifEmpty { null }
    }

    /** dueLabel (todo-due.ts): „heute“, „morgen, 18:00“, „28.12.“, mit anderem Jahr auch das Jahr. */
    fun dueLabel(p: Panel, card: JSONObject, due: TaskList.Due, now: ZonedDateTime): String {
        val days = TaskList.daysUntil(due, now)
        val ms = due.at.toInstant().toEpochMilli()
        val text = when {
            Math.abs(days) <= 1 -> HaTime.formatRelative(HaTime.Diff(days, HaTime.Unit.DAY))
            due.at.year == now.year || Math.abs(days) < 180 -> M3.dayMonth(ms)
            else -> HaTime.format(ms, "yMMMd", due.at.zone)
        }
        return if (due.allDay) text else "$text, ${M3.hm(ms, card, p.act)}"
    }

    override fun create(card: JSONObject, p: Panel): View? {
        val ctx = p.act
        val f = M3Frame(p, card)
        val entity = M3.str(card, "entity")
        if (entity == null) {
            f.add(M3.text(ctx, 12f, 400, C.DIM).apply { text = t(p, "tasks_no_entity"); gravity = Gravity.CENTER; setPadding(0, ctx.dpi(10), 0, ctx.dpi(10)) })
            return f
        }
        val col = Colors(card)
        var showDone = false
        var adding = false
        lateinit var src: TaskSource
        lateinit var render: () -> Unit
        val zone = ZoneId.systemDefault()

        fun toast(msg: String) = Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()

        // Eingabe (bleibt über Neuaufbauten erhalten, damit Text und Fokus bleiben)
        val inputBg = GradientDrawable().apply { cornerRadius = ctx.dpf(24f); setColor(col.wash) }
        val input = EditText(ctx).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES; setSingleLine()
            setTextColor(col.text); textSize = 16f; typeface = Theme.typeface(400); hint = t(p, "todo_add_placeholder")
            setHintTextColor(col.sec); setPadding(ctx.dpi(18), 0, ctx.dpi(18), 0); imeOptions = EditorInfo.IME_ACTION_DONE
            background = inputBg; contentDescription = t(p, "todo_add_placeholder")
            Dictate.attach(this) { v, has -> inputBg.cornerRadius = ctx.dpf(if (has) 12f else 24f); KeyboardOut.reveal(v, has) }
        }
        fun openSheet(task: TaskList.Task?) {
            if (!src.supports(if (task != null) TaskList.F_UPDATE else TaskList.F_CREATE)) return
            M3TaskSheet.open(p, card, src, task, col)
        }
        fun add() {
            val item = input.text.toString().trim()
            if (item.isEmpty()) { openSheet(null); return }
            if (adding) return
            adding = true
            src.call("add_item", JSONObject().put("item", item)) { err ->
                adding = false
                if (err == null) input.setText("") else toast(err)
            }
        }
        input.setOnEditorActionListener { v, a, e -> if (a == EditorInfo.IME_ACTION_DONE || (e?.keyCode == KeyEvent.KEYCODE_ENTER && e.action == KeyEvent.ACTION_DOWN)) { add(); true } else false }

        fun check(done: Boolean, enabled: Boolean, onTap: () -> Unit): View = FrameLayout(ctx).apply {
            val box = FrameLayout(ctx).apply {
                background = GradientDrawable().apply { cornerRadius = ctx.dpf(if (done) 8f else 12f)
                    if (done) { setColor(col.accent); setStroke(ctx.dpi(2), col.accentFg) } else setStroke(ctx.dpi(2), HaUi.alpha(C.TEXT, 0.55f)) }
                if (done) addView(IconView(ctx, 15, false).apply { gravity = Gravity.CENTER; set("mdi:check", col.ink, false) }, FrameLayout.LayoutParams(-1, -1)) }
            addView(box, FrameLayout.LayoutParams(ctx.dpi(24), ctx.dpi(24), Gravity.CENTER))
            isEnabled = enabled; isClickable = enabled
            if (enabled) setOnClickListener { onTap() }
        }

        fun metaItem(icon: String?, label: String, color: Int, bold: Boolean = false, desc: String? = null): LinearLayout = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            if (icon != null) addView(IconView(ctx, 14, false).apply { set(icon, color, false); contentDescription = desc },
                LinearLayout.LayoutParams(ctx.dpi(14), ctx.dpi(14)).apply { marginEnd = ctx.dpi(4) })
            addView(M3.text(ctx, 12f, if (bold) 700 else 400, color).apply { text = label; setLineSpacing(0f, 1f); maxLines = 2 })
        }

        fun row(task: TaskList.Task): View {
            val done = task.done
            val editable = src.supports(TaskList.F_UPDATE)
            val now = ZonedDateTime.now(zone)
            val due = TaskList.parseDue(task.due, zone)
            val late = due != null && !done && TaskList.late(due, now)
            return LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL; minimumHeight = ctx.dpi(52)
                background = M3.rounded(col.wash, 16f, ctx)
                addView(check(done, editable) { src.toggle(task) { toast(it) } }.apply { contentDescription = task.summary },
                    LinearLayout.LayoutParams(ctx.dpi(48), ctx.dpi(52)))
                val body = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = ctx.dpi(52)
                    setPadding(0, ctx.dpi(8), ctx.dpi(14), ctx.dpi(8))
                    if (editable) { isClickable = true; background = pressBg(ctx, android.graphics.Color.TRANSPARENT, HaUi.alpha(C.TEXT, 0.06f), 16f)
                        setOnClickListener { openSheet(task) } }
                }
                // Titelzeile: Priorität, Titel, dringend, markiert (ein Text, damit die Zeichen dem Titel folgen)
                val sb = android.text.SpannableStringBuilder()
                fun span(text: String, vararg spans: Any) { val a = sb.length; sb.append(text); for (x in spans) sb.setSpan(x, a, sb.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
                val desc = ArrayList<String>()
                task.priority?.let { pr -> span(MARK.getValue(pr), TypefaceSpanCompat(Theme.typeface(800)), android.text.style.ForegroundColorSpan(col.prio(pr))); sb.append("  ")
                    desc += "${t(p, "tasks_priority")}: ${t(p, "tasks_priority_$pr")}" }
                if (done) span(task.summary, android.text.style.StrikethroughSpan()) else sb.append(task.summary)
                desc += task.summary
                fun mark(icon: String, c: Int, label: String) { Mdi.glyph(icon)?.let { g -> sb.append("  "); span(g, MdiSpan(ctx, 16f), android.text.style.ForegroundColorSpan(c)) }; desc += label }
                if (task.urgent) mark("mdi:alarm", col.high, t(p, "tasks_urgent"))
                if (task.flagged) mark("mdi:flag", col.medium, t(p, "tasks_flagged"))
                val line = M3.text(ctx, 14f, if (done) 400 else 600, if (done) col.sec else col.text, 3).apply {
                    text = sb; contentDescription = desc.joinToString(", "); setLineSpacing(ctx.dpf(20f) - textSize * 1.17f, 1f) }
                body.addView(line, LinearLayout.LayoutParams(-1, -2))
                if (task.notes.isNotEmpty() && M3.bool(card, "show_notes", true)) body.addView(M3.text(ctx, 12f, 400, col.sec, 2).apply {
                    text = task.notes; setLineSpacing(ctx.dpf(3f), 1f) }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dpi(2) })
                val meta = M3Flow(ctx, ctx.dpi(12), 0)
                if (due != null) meta.addView(metaItem(if (late) "mdi:calendar-alert" else "mdi:calendar", dueLabel(p, card, due, now),
                    if (late) col.high else col.sec, late, t(p, if (late) "tasks_overdue" else "tasks_due")))
                repeatText(p, task.repeat)?.let { meta.addView(metaItem("mdi:repeat", it, col.sec, desc = t(p, "tasks_repeat"))) }
                placeText(p, task)?.let { meta.addView(metaItem("mdi:map-marker-outline", it, col.sec, desc = t(p, "tasks_place"))) }
                for (tag in task.tags) meta.addView(metaItem(null, "#$tag", col.sec))
                TaskList.safeLink(task.link)?.let { link ->
                    val lv = metaItem("mdi:link-variant", TaskList.linkHost(link) ?: t(p, "tasks_link"), col.accentFg).apply {
                        (getChildAt(1) as TextView).typeface = Theme.typeface(600)
                        isClickable = true; setOnClickListener { p.act.openUrl(link) } }
                    meta.addView(lv)
                    // 44 dp zum Tippen, ohne die Zeile höher zu machen (Treffer über die Zeile hinaus)
                    body.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                        val r = android.graphics.Rect(); lv.getHitRect(r); var v = lv.parent as View
                        while (v !== body) { r.offset(v.left, v.top); v = v.parent as View }
                        val grow = ((ctx.dpi(44) - r.height()) / 2).coerceAtLeast(0); r.inset(-ctx.dpi(4), -grow)
                        body.touchDelegate = android.view.TouchDelegate(r, lv) }
                }
                if (meta.childCount > 0) body.addView(meta, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ctx.dpi(2) })
                addView(body, LinearLayout.LayoutParams(0, -2, 1f))
            }
        }

        fun rows(list: List<TaskList.Task>) = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL
            list.forEachIndexed { i, task -> addView(row(task), LinearLayout.LayoutParams(-1, -2).apply { if (i > 0) topMargin = ctx.dpi(6) }) } }

        fun empty(text: String) = M3.text(ctx, 12f, 400, col.sec).apply { this.text = text; gravity = Gravity.CENTER; setPadding(0, ctx.dpi(10), 0, ctx.dpi(10)) }

        fun clear(done: List<TaskList.Task>) {
            val d = M3SheetDialog(p, card, t(p, "todo_clear_completed"), "mdi:trash-can-outline", col.accent)
            d.content.addView(d.text(t(p, "tasks_clear_text", "n" to done.size)))
            d.footerAction(t(p, "tasks_cancel"), false) { d.dismiss() }
            d.footerAction(t(p, "tasks_delete"), true) { d.dismiss()
                src.call("remove_item", JSONObject().put("item", org.json.JSONArray(done.map { it.uid }))) { err -> if (err != null) toast(err) } }
            d.show()
        }

        render = render@{
            f.removeAllViews()
            val st = src.state()
            if (st == null) { f.add(empty(t(p, "todo_unavailable"))); return@render }
            val avail = src.available()
            val all = src.tasks
            val open = TaskList.sort(all.orEmpty().filter { !it.done }, card.optString("sort_by").ifEmpty { "list" }, I18n.locale, zone = zone)
            val done = all.orEmpty().filter { it.done }
            if (M3.bool(card, "show_header", true)) {
                val head = M3Header(ctx)
                val sub = when { !avail -> t(p, "todo_unavailable"); all != null -> t(p, "todo_open_done", "offen" to open.size, "erledigt" to done.size); else -> "" }
                head.bind(M3.str(card, "icon") ?: "mdi:format-list-checks", col.accent, 20f, M3.str(card, "name") ?: src.name, sub)
                head.icon.set(M3.str(card, "icon") ?: "mdi:format-list-checks", col.iconFg, false)
                head.name.setTextColor(col.text); head.sub.setTextColor(col.text)
                f.add(head)
            }
            if (!avail) return@render
            if (M3.bool(card, "show_add", true) && src.supports(TaskList.F_CREATE)) {
                (input.parent as? android.view.ViewGroup)?.removeView(input)
                f.add(LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                    addView(input, LinearLayout.LayoutParams(0, ctx.dpi(48), 1f))
                    addView(M3Button(ctx, 16f, 24f) { add() }.apply { bind(col.accent, col.ink, "mdi:plus"); contentDescription = t(p, "todo_add") },
                        LinearLayout.LayoutParams(ctx.dpi(48), ctx.dpi(48)).apply { marginStart = ctx.dpi(8) }) })
            }
            if (open.isNotEmpty()) f.add(rows(open)) else if (all != null) f.add(empty(t(p, "todo_empty")))
            if (M3.bool(card, "show_completed", true) && done.isNotEmpty()) {
                f.add(LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL
                    addView(LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                        setPadding(ctx.dpi(14), 0, ctx.dpi(14), 0); background = M3.rounded(col.wash, 16f, ctx)
                        addView(M3.text(ctx, 13f, 600, col.sec).apply { text = t(p, "todo_done_count", "n" to done.size) }, LinearLayout.LayoutParams(0, -2, 1f))
                        addView(IconView(ctx, 18, false).apply { set(if (showDone) "mdi:chevron-up" else "mdi:chevron-down", col.sec, false) })
                        setOnClickListener { showDone = !showDone; render() } }, LinearLayout.LayoutParams(0, ctx.dpi(44), 1f))
                    if (showDone && src.supports(TaskList.F_DELETE)) addView(FrameLayout(ctx).apply { background = M3.rounded(col.wash, 16f, ctx)
                        contentDescription = t(p, "todo_clear_completed")
                        addView(IconView(ctx, 20, false).apply { gravity = Gravity.CENTER; set("mdi:trash-can-outline", col.high, false) }, FrameLayout.LayoutParams(-1, -1))
                        setOnClickListener { clear(done) } }, LinearLayout.LayoutParams(ctx.dpi(44), ctx.dpi(44)).apply { marginStart = ctx.dpi(8) }) })
                if (showDone) f.add(rows(done))
            }
        }

        src = TaskSource(p, f, entity) { render() }
        // „Heute“ und „überfällig“ ändern sich mit der Minute, nicht mit der Liste
        val tick = object : Runnable { override fun run() { if (src.tasks?.any { it.due != null } == true) render(); f.postDelayed(this, 60_000L - System.currentTimeMillis() % 60_000L + 500) } }
        f.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) { f.removeCallbacks(tick); f.postDelayed(tick, 60_000L - System.currentTimeMillis() % 60_000L + 500) }
            override fun onViewDetachedFromWindow(v: View) { f.removeCallbacks(tick) } })
        src.start()
        render()
        return f
    }
}
