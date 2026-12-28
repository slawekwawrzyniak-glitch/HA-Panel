package io.github.chochb.hapanel

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * custom:timer-bar-card (rianadon/timer-bar-card v1.32.0, ab 3.4.6b9, #91): Restzeit eines Timers als Balken.
 *
 * Wie das Original: `entity` = eine Zeile OHNE eigene Kartenfläche (timer-bar-entity-row direkt), `entities` = ha-card
 * mit optionalem Kopf (`name`) und einer Zeile je Entität (Kartenoptionen gelten für alle, Objekte überschreiben sie).
 * Zeile wie hui-generic-entity-row (Symbol 40, Name 14) mit rechts je nach Modus: aktiv = Balken + Restzeit,
 * pausiert = Zustand + Restzeit, wartend = Zustand + Startzeit, sonst Zustandstext. `layout: hide_name` ohne Namen
 * (Balken füllt die Breite), `full_row` ohne Symbol und Namen.
 *
 * Restzeit wie helpers.ts: HA-Timer aus `remaining` (aktiv minus Zeit seit last_changed), sonst `end_time`,
 * `start_time` + `duration`, `remain_time`, zuletzt last_changed + `duration`; Zeitangaben aus Attribut, anderer
 * Entität, Zustand, `fixed` oder Skript, mit `units`. Läuft nur sichtbar sekundengenau nach (kein Takt im Hintergrund).
 * Nicht nachgebaut: `mushroom`, `modifications`, `header_entity`, `bar_icon`, `image`, `sync_issues`, `debug`.
 */
object TimerBarCard : CardType {
    const val TYPE = "custom:timer-bar-card"
    override val types = setOf(TYPE)

    private val TIME_KEYS = listOf("duration", "remain_time", "start_time", "end_time")

    /** Was die Prüfung der Integration zu diesem Typ wissen muss (Schlüssel, Werte). */
    override val specs = mapOf(
        "custom:timer-bar-card" to """
            {
              "keys": [
                "entity", "entities", "name", "icon", "active_icon", "pause_icon", "waiting_icon", "idle_icon", "state_color", "invert", "bar_width", "bar_height",
                "bar_foreground", "bar_background", "bar_direction", "bar_radius", "text_width", "text_min_width", "full_row", "layout", "state", "state.fixed",
                "active_state", "pause_state", "waiting_state", "state_attribute", "guess_mode", "duration", "duration.attribute", "duration.entity",
                "duration.state", "duration.fixed", "duration.script", "duration.units", "remain_time", "remain_time.attribute", "remain_time.entity",
                "remain_time.state", "remain_time.fixed", "remain_time.script", "remain_time.units", "start_time", "start_time.attribute", "start_time.entity",
                "start_time.state", "start_time.fixed", "start_time.script", "start_time.units", "end_time", "end_time.attribute", "end_time.entity",
                "end_time.state", "end_time.fixed", "end_time.script", "end_time.units", "resolution", "format", "translations", "tap_action", "hold_action",
                "double_tap_action", "compressed", "filter", "show_empty"
              ],
              "values": {"layout": {"allowed": ["normal", "hide_name", "full_row"]}, "resolution": {"allowed": ["seconds", "minutes", "automatic"]}, "bar_direction": {"allowed": ["ltr", "rtl"]}}
            }
        """.trimIndent(),
    )

    enum class Mode { ACTIVE, PAUSE, WAITING, IDLE }

    /** Rechenkern ohne Android (Tests): Zustände über [state], Uhrzeit [now] in ms. */
    class Calc(val cfg: JSONObject, val state: (String) -> EntityState?, val now: Long) {
        val entity: String? = cfg.optString("entity").ifEmpty { null }
        val st: EntityState? get() = entity?.let(state)

        private fun list(key: String, def: List<String>): List<String> = when (val v = cfg.opt(key)) {
            is String -> listOf(v)
            is JSONArray -> (0 until v.length()).map { v.optString(it) }
            else -> def
        }

        private fun timeCfg(key: String): JSONObject? = when (val v = cfg.opt(key)) {
            is JSONObject -> v
            null -> JSONObject().put("attribute", key)   // fillConfig: { attribute: <key> }
            else -> null
        }

        private fun nullify(s: String?) = s?.takeUnless { it == "unavailable" || it == "unknown" }

        /** attribute(): Rohwert einer Zeitangabe (String oder Zahl) oder null. */
        fun attribute(key: String): Any? {
            val a = timeCfg(key) ?: return null
            if (a.has("fixed")) return a.opt("fixed")
            if (a.has("script")) return state(a.optString("script"))?.attrs?.optString("last_action")?.let { Regex("[\\d:]+$").find(it)?.value }
            if (a.has("entity")) {
                val o = state(a.optString("entity")) ?: return null
                return if (a.has("attribute")) o.attrs.opt(a.optString("attribute")).takeUnless { it == JSONObject.NULL } else nullify(o.state)
            }
            val o = st ?: return null
            if (a.has("state")) return nullify(o.state)
            return o.attrs.opt(a.optString("attribute")).takeUnless { it == JSONObject.NULL }
        }

        /** timeAttribute(): Sekunden (units oder „H:MM:SS“), null wenn nicht gesetzt. */
        fun seconds(key: String): Double? {
            val raw = attribute(key) ?: return null
            val s = raw.toString().takeIf { it.isNotEmpty() } ?: return null
            val n = when (timeCfg(key)?.optString("units")) { "hours" -> 3600.0; "minutes" -> 60.0; "seconds" -> 1.0; else -> null }
            if (n != null) return s.toDoubleOrNull()?.times(n)
            return durationToSeconds(s)
        }

        /** Zeitpunkt in ms: Zahl = Sekunden seit 1970, sonst ISO (auch mit Leerzeichen, ohne Zone = lokal). */
        fun timestamp(key: String): Long? {
            val raw = attribute(key) ?: return null
            (raw as? Number)?.let { return (it.toDouble() * 1000).toLong() }
            val s = raw.toString().trim().ifEmpty { return null }
            s.toDoubleOrNull()?.let { return (it * 1000).toLong() }
            return HaTime.parseMs(s.replaceFirst(Regex("^(\\d{4}-\\d\\d-\\d\\d) "), "$1T"))
        }

        private val lastChangedMs: Long? get() = st?.lc?.takeIf { it > 0 }?.let { (it * 1000).toLong() }

        private fun isState(states: List<String>): Boolean {
            val o = st ?: return false
            val v = cfg.optString("state_attribute").ifEmpty { null }?.let { o.attrs.optString(it) } ?: o.state
            return v in states
        }

        fun duration(): Double? {
            seconds("duration")?.let { if (it != 0.0) return it }
            val start = timestamp("start_time"); val end = timestamp("end_time")
            if (start != null && end != null) return (end - start) / 1000.0
            val lc = lastChangedMs ?: return null
            if (end != null) return (end - lc) / 1000.0
            val rem = seconds("remain_time") ?: return null
            // durationFromRemaining: vergangene Zeit bis zur Meldung + gemeldete Restzeit
            val srcLc = (timeCfg("remain_time")?.optString("entity")?.ifEmpty { null }?.let { state(it)?.lc } ?: st?.lc)?.times(1000)?.toLong() ?: lc
            return Math.round((srcLc - (start ?: lc)) / 1000.0) + rem
        }

        fun remaining(): Double? {
            val o = st
            val r = o?.attrs?.optString("remaining")?.takeIf { it.isNotEmpty() && it != "null" }
            if (r != null) {
                var left = durationToSeconds(r) ?: return null
                if (isState(activeStates)) left = max(left - (now - (lastChangedMs ?: now)) / 1000.0, 0.0)
                return left
            }
            timestamp("end_time")?.let { return (it - now) / 1000.0 }
            val d = seconds("duration")
            timestamp("start_time")?.let { s -> if (d != null) return (s - now) / 1000.0 + d }
            seconds("remain_time")?.let { return it }
            val lc = lastChangedMs ?: return null
            return d?.let { (lc - now) / 1000.0 + it }
        }

        /** timerTimePercent: vergangener Anteil 0..100 (null ohne Dauer/Restzeit). */
        fun percent(): Double? {
            val rem = remaining() ?: return null; val d = duration() ?: return null
            if (d == 0.0 || rem == 0.0) return null
            return min((d - floor(rem)) / d * 100, 100.0)
        }

        val activeStates get() = list("active_state", listOf("active", "on", "manual", "program", "once_program"))

        private fun stateMode(): Mode {
            cfg.optJSONObject("state")?.optString("fixed")?.ifEmpty { null }?.let {
                return when (it.replace("paused", "pause")) { "active" -> Mode.ACTIVE; "pause" -> Mode.PAUSE; "waiting" -> Mode.WAITING; else -> Mode.IDLE }
            }
            if (isState(activeStates) && (remaining() ?: 0.0) > 0) return Mode.ACTIVE
            if (isState(list("pause_state", listOf("paused")))) return Mode.PAUSE
            if (isState(list("waiting_state", listOf("waiting")))) return Mode.WAITING
            return Mode.IDLE
        }

        private fun autoMode(): Mode? {
            val end = timestamp("end_time")
            val d0 = seconds("duration"); val s0 = timestamp("start_time"); val r0 = seconds("remain_time")
            val usesLc = (d0 == null && end == null) || (d0 == null && s0 == null) || (d0 == null && r0 == null) || (end == null && s0 == null && r0 == null)
            if (usesLc && end == null) return null
            val sm = stateMode(); if (sm == Mode.PAUSE || sm == Mode.WAITING) return null
            val d = duration() ?: return null; val rem = remaining() ?: return null
            if (d == 0.0 || rem == 0.0) return null
            return if (rem >= 0 && rem <= d + 0.5) Mode.ACTIVE else null
        }

        fun mode(): Mode = if (cfg.optBoolean("guess_mode")) autoMode() ?: stateMode() else stateMode()
    }

    /** durationToSeconds (custom-card-helpers): „H:MM:SS“, „MM:SS“, auch „1 day, 0:10:00“. */
    fun durationToSeconds(s: String): Double? {
        val days = Regex("^(\\d+) days?, ").find(s)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0
        val p = s.substringAfter(", ").split(':').map { it.trim().toDoubleOrNull() ?: return null }
        val v = when (p.size) { 3 -> p[0] * 3600 + p[1] * 60 + p[2]; 2 -> p[0] * 60 + p[1]; 1 -> p[0]; else -> return null }
        return days * 86400 + v
    }

    private fun pad(n: Long) = if (kotlin.math.abs(n) < 10) "0${kotlin.math.abs(n)}" else "${kotlin.math.abs(n)}"
    private fun colons(h: Long, m: Long, s: Long) = when { h != 0L -> "$h:${pad(m)}:${pad(s)}"; m != 0L -> "$m:${pad(s)}"; else -> "$s" }
    private fun hms(d: Double): String { val t = d.toLong(); return colons(t / 3600, t % 3600 / 60, t % 3600 % 60) }
    private fun hm(d: Double): String {
        var h = (d / 3600).toLong(); var m = ceil((d % 3600) / 60).toLong()
        if (m == 60L) { h += 1; m = 0 }
        return colons(0, h, m)
    }
    private fun signTrunc(d: Double): String { val r = d.toLong(); return if (d < 0 && r == 0L) "-0" else "$r" }

    private fun component(d: Double, s: String): String? {
        val sl = s.lowercase()
        return when {
            sl.startsWith("hms") -> hms(d) + s.substring(3)
            sl.startsWith("hm") -> hm(d) + s.substring(2)
            s.startsWith("d") -> "${ceil(d / 86400).toLong()}" + s.substring(1)
            s.startsWith("h") -> "${ceil(d / 3600).toLong()}" + s.substring(1)
            s.startsWith("m") -> "${ceil(d / 60).toLong()}" + s.substring(1)
            s.startsWith("s") -> "${ceil(d).toLong()}" + s.substring(1)
            s.startsWith("HH") -> pad(((d % 86400) / 3600).toLong()) + s.substring(2)
            s.startsWith("MM") -> pad(((d % 3600) / 60).toLong()) + s.substring(2)
            s.startsWith("SS") -> pad((d % 60).toLong()) + s.substring(2)
            s.startsWith("D") -> signTrunc(d / 86400) + s.substring(1)
            s.startsWith("H") -> signTrunc((d % 86400) / 3600) + s.substring(1)
            s.startsWith("M") -> signTrunc((d % 3600) / 60) + s.substring(1)
            s.startsWith("S") -> signTrunc(d % 60) + s.substring(1)
            else -> null
        }
    }

    /** format-time.ts: hms/hm/d/h/m/s oder Platzhalter `%hms`, `%dur:…`, `%ela:…`, `%perc`. */
    fun formatTime(d: Double, format: String, duration: Double? = null): String {
        when (format) {
            "hms" -> return hms(d); "hm" -> return hm(d)
            "d" -> return "${ceil(d / 86400).toLong()}"; "h" -> return "${ceil(d / 3600).toLong()}"
            "m" -> return "${ceil(d / 60).toLong()}"; "s" -> return "${ceil(d).toLong()}"
        }
        return Regex("%(?:(ela|dur):)?(\\w+)").replace(format) { m ->
            val which = m.groupValues[1]; val s = m.groupValues[2]
            if (which.isEmpty() && s.startsWith("perc")) {
                if (duration == null || duration == 0.0) return@replace m.value
                return@replace "${floor(min(max((duration - d) / duration * 100, 0.0), 100.0)).toLong()}" + s.substring(4)
            }
            val t = when (which) { "" -> d; "dur" -> duration ?: return@replace m.value; else -> max((duration ?: return@replace m.value) - d, 0.0) }
            component(t, s) ?: m.value
        }
    }

    fun formatFor(cfg: JSONObject, remaining: Double): String =
        cfg.optString("format").ifEmpty { null } ?: when (cfg.optString("resolution", "seconds")) {
            "minutes" -> "hm"; "automatic" -> if (remaining >= 3600) "hm" else "hms"; else -> "hms"
        }

    /** Kartenoptionen + Entitätsobjekt (_configFor; Kartenname gilt nicht für die Zeilen). */
    fun rowConfig(card: JSONObject, e: Any?): JSONObject? {
        val c = JSONObject(card.toString()); c.remove("name"); c.remove("entities"); c.remove("type")
        when (e) {
            is String -> c.put("entity", e)
            is JSONObject -> for (k in e.keys()) c.put(k, e.get(k))
            else -> return null
        }
        return c
    }

    override fun create(card: JSONObject, p: Panel): View? {
        val ctx = p.act
        val one = card.optString("entity").ifEmpty { null }
        val list = card.optJSONArray("entities")
        if (one != null && list != null) return null
        if (one != null) return Row(p, card)
        list ?: return null
        val root = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; background = cardBg(ctx) }
        val title = Ha.cardName(card, "name", null, null)?.takeIf { it.isNotBlank() }
        if (title != null) root.addView(cardHeader(ctx, title), LinearLayout.LayoutParams(MATCH, WRAP))
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dpi(16), if (title == null) ctx.dpi(16) else 0, ctx.dpi(16), ctx.dpi(16))
        }
        root.addView(box, LinearLayout.LayoutParams(MATCH, WRAP))
        val rows = (0 until list.length()).mapNotNull { i -> rowConfig(card, list.opt(i))?.let { Row(p, it) } }
        val compressed = card.optBoolean("compressed")
        for (r in rows) box.addView(r, LinearLayout.LayoutParams(MATCH, if (compressed) ctx.dpi(36) else WRAP))
        if (!card.optBoolean("filter")) return root
        // filter: nur nicht-ruhende, sortiert aktiv → pausiert → wartend; show_empty statt leerer Karte
        val empty = TextView(ctx).apply { haFont("m", 14f); setTextColor(C.TEXT); text = card.optString("show_empty") }
        box.addView(empty, LinearLayout.LayoutParams(MATCH, WRAP))
        fun refilter() {
            val order = listOf(Mode.ACTIVE, Mode.PAUSE, Mode.WAITING)
            val shown = order.flatMap { m -> rows.filter { it.mode == m } }
            rows.forEach { it.visibility = if (it in shown) View.VISIBLE else View.GONE }
            shown.forEachIndexed { i, r -> if (box.indexOfChild(r) != i) { box.removeView(r); box.addView(r, i) } }
            val showEmpty = card.has("show_empty")
            empty.visibility = if (shown.isEmpty() && showEmpty) View.VISIBLE else View.GONE
            val vis = if (shown.isEmpty() && !showEmpty) View.GONE else View.VISIBLE
            if (root.visibility != vis) root.visibility = vis
        }
        rows.forEach { it.onModeChange = { refilter() } }
        refilter()
        return root
    }

    /** Balken: Spur (bar_background) und Anteil (bar_foreground), Höhe/Radius aus der Konfiguration, oben 2 dp Abstand. */
    @SuppressLint("ViewConstructor")
    class Bar(ctx: Context, private val heightPx: Float, private val radiusPx: Float, private val bg: Int, private val fg: Int, private val rtl: Boolean) : View(ctx) {
        var frac = 0f; set(v) { if (field != v) { field = v; invalidate() } }
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val r = RectF()
        override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(MeasureSpec.getSize(w), max((heightPx + context.dpf(2f)).toInt(), context.dpi(21)))
        override fun onDraw(c: Canvas) {
            val top = (height - heightPx) / 2f + context.dpf(1f)
            c.save()
            r.set(0f, top, width.toFloat(), top + heightPx)
            val clip = android.graphics.Path().apply { addRoundRect(r, radiusPx, radiusPx, android.graphics.Path.Direction.CW) }
            c.clipPath(clip)
            paint.color = bg; c.drawRect(r, paint)
            val w = width * frac
            paint.color = fg
            if (rtl) c.drawRect(width - w, top, width.toFloat(), top + heightPx, paint) else c.drawRect(0f, top, w, top + heightPx, paint)
            c.restore()
        }
    }

    /** Eine Zeile (timer-bar-entity-row). Bindet Entität + Zeitquellen, tickt nur angehängt und nur im Modus aktiv. */
    @SuppressLint("ViewConstructor")
    class Row(private val p: Panel, private val cfg: JSONObject) : LinearLayout(p.act) {
        var mode = Mode.IDLE; private set
        var onModeChange: (() -> Unit)? = null
        private val id: String? = cfg.optString("entity").ifEmpty { null }
        private val layout = if (cfg.optBoolean("full_row")) "full_row" else cfg.optString("layout", "normal")
        private val em = 14f
        private val textW: String = cfg.optString("text_width").ifEmpty { "auto" }
        private val autoText = textW == "auto"
        private val icon = IconView(context, 40, false).apply { setTextSize(TypedValue.COMPLEX_UNIT_DIP, 24f); gravity = Gravity.CENTER }
        private val name = TextView(context).apply { haFont("m", 14f); setTextColor(C.TEXT); maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        private val bar: Bar
        private val time = TextView(context).apply {
            haFont("m", 14f); setTextColor(C.TEXT); gravity = Gravity.END or Gravity.CENTER_VERTICAL; maxLines = 1
            fontFeatureSettings = "tnum"
        }
        private val status = TextView(context).apply { haFont("m", 14f); setTextColor(C.DIM); maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        private var rowWidthDp = 0f
        private var textPx = WRAP
        private val hiddenText = !autoText && (Theme.len(textW, 0f, em) ?: 1f) == 0f

        private fun len(key: String, def: String, ref: Float = rowWidthDp): Float? = Theme.len(cfg.optString(key).ifEmpty { def }.trim().trimEnd(';'), ref, em)
        private fun color(key: String, def: Int): Int {
            val raw = cfg.optString(key).trim().trimEnd(';').trim()
            if (raw.isEmpty() || raw == "var(--mdc-theme-primary, #6200ee)") return def
            return Theme.parse(raw) ?: def
        }

        private val tick = object : Runnable { override fun run() { refresh() } }

        init {
            orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            minimumHeight = context.dpi(40)
            bar = Bar(context, context.dpf(len("bar_height", "8px") ?: 8f), context.dpf(len("bar_radius", "0") ?: 0f),
                color("bar_background", 0xFFEEEEEE.toInt()), color("bar_foreground", C.PRIMARY), cfg.optString("bar_direction") == "rtl")
            if (layout != "full_row") {
                addView(icon, LayoutParams(context.dpi(40), context.dpi(40)))
                if (layout != "hide_name") addView(name, LayoutParams(0, WRAP, 1f).apply { marginStart = context.dpi(16) })
            }
            addView(status, LayoutParams(WRAP, WRAP))
            addView(bar, LayoutParams(WRAP, WRAP))
            addView(time, LayoutParams(WRAP, WRAP))
            if (cfg.optJSONObject("tap_action")?.optString("action") != "none" || cfg.has("hold_action") || cfg.has("double_tap_action"))
                attachActions(this, p, cfg, id, "more-info")
            val sources = listOfNotNull(id) + TIME_KEYS.mapNotNull { k -> cfg.optJSONObject(k)?.let { it.optString("entity").ifEmpty { null } ?: it.optString("script").ifEmpty { null } } }
            for (s in sources.distinct()) p.bind(s) { refresh() }
            addOnAttachStateChangeListener(object : OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = refresh()
                override fun onViewDetachedFromWindow(v: View) { removeCallbacks(tick) }
            })
        }

        override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
            super.onSizeChanged(w, h, ow, oh)
            val dp = w / resources.displayMetrics.density
            if (dp != rowWidthDp) { rowWidthDp = dp; post { applyWidths() } }
        }

        /** Breiten wie die CSS des Originals: Balken bar_width (hide_name/full_row füllt), Text text_width bzw. min. text_min_width. */
        private fun applyWidths() {
            val fill = layout != "normal"
            textPx = if (autoText) WRAP else context.dpf(len("text_width", "0") ?: 0f).toInt()
            val minText = if (autoText) context.dpf(len("text_min_width", "3.5em") ?: 49f).toInt() else 0
            val barDp = if (fill && (layout == "hide_name" || autoText)) null else if (layout == "full_row") rowWidthDp - (len("text_width", "0") ?: 0f) else len("bar_width", "calc(70% - 7em)")
            (bar.layoutParams as LayoutParams).apply {
                if (barDp == null) { width = 0; weight = 1f } else { width = context.dpf(max(barDp, 0f)).toInt(); weight = 0f }
                marginStart = if (layout == "hide_name") context.dpi(8) else 0
            }
            time.minWidth = minText
            (status.layoutParams as LayoutParams).apply {
                val st = (barDp ?: 0f) + (if (autoText) (len("text_min_width", "3.5em") ?: 49f) else (len("text_width", "0") ?: 0f))
                if (barDp == null || layout != "normal") { width = 0; weight = 1f } else { width = context.dpf(st).toInt(); weight = 0f }
            }
            show(bar.visibility == View.VISIBLE, time.visibility != View.GONE, status.visibility == View.VISIBLE)
        }

        private fun stateText(raw: String?): String {
            val st = id?.let { p.state(it) }
            val v = raw ?: st?.state ?: return ""
            // fillConfig: Standard-Übersetzungen, eigene `translations` gehen vor
            cfg.optJSONObject("translations")?.optString(v)?.ifEmpty { null }?.let { return it }
            DEFAULT_TR[v]?.let { return it }
            val t = id?.let { Ha.stateText(it, EntityState(v, st?.attrs ?: JSONObject(), st?.lc ?: 0.0)) } ?: v
            return if (t.isEmpty()) t else t.substring(0, 1).uppercase() + t.substring(1)
        }

        fun refresh() {
            removeCallbacks(tick)
            val c = Calc(cfg, { p.state(it) }, System.currentTimeMillis())
            val st = id?.let { p.state(it) }
            val m = runCatching { c.mode() }.getOrDefault(Mode.IDLE)
            if (m != mode) { mode = m; onModeChange?.invoke() }
            if (layout == "normal") name.text = Ha.cardName(cfg, "name", st, id) ?: id ?: ""
            if (id != null && layout != "full_row") {
                val ic = when (m) {
                    Mode.ACTIVE -> cfg.optString("active_icon"); Mode.PAUSE -> cfg.optString("pause_icon").ifEmpty { cfg.optString("active_icon") }
                    Mode.WAITING -> cfg.optString("waiting_icon"); Mode.IDLE -> cfg.optString("idle_icon")
                }.ifEmpty { cfg.optString("icon") }.ifEmpty { null }
                icon.set(ic ?: Icons.forEntity(id, st), StdUtil.iconColor(id, st, cfg.optBoolean("state_color")), false)
            }
            val rem = if (m != Mode.IDLE) runCatching { c.remaining() }.getOrNull() else null
            val dur = runCatching { c.duration() }.getOrNull()
            fun timeText() = formatTime(rem ?: 0.0, formatFor(cfg, rem ?: 0.0), dur)
            val fixed = cfg.optJSONObject("state")?.optString("fixed")?.ifEmpty { null }
            when (m) {
                Mode.ACTIVE -> {
                    var pc = runCatching { c.percent() }.getOrNull() ?: 0.0
                    if (cfg.optBoolean("invert")) pc = 100 - pc
                    bar.frac = (pc / 100).toFloat().coerceIn(0f, 1f)
                    show(bar = true, time = true, status = false)
                    time.text = timeText()
                    bar.contentDescription = "${Math.round(pc)} %"
                }
                Mode.PAUSE -> { status.text = stateText(fixed?.replace(Regex("^pause$"), "paused")); show(bar = false, time = true, status = true); time.text = timeText() }
                Mode.WAITING -> {
                    val start = runCatching { c.timestamp("start_time") }.getOrNull()
                    status.text = stateText(fixed) + (start?.let { " " + java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT, I18n.locale).format(java.util.Date(it)) } ?: "")
                    show(bar = false, time = false, status = true)
                }
                Mode.IDLE -> { time.text = stateText(fixed?.replace(Regex("^pause$"), "paused")); show(bar = false, time = true, status = false) }
            }
            if (m == Mode.ACTIVE && isAttachedToWindow) {
                // wie _scheduleTick: 30 ms nach dem nächsten vollen Sekundenwechsel der Restzeit
                val r = rem ?: Double.NaN
                val delay = if (r.isFinite()) ((r - floor(r)) * 1000 + 30).toLong() else 1000L
                postDelayed(tick, max(delay, 30L))
            }
        }

        private fun show(bar: Boolean, time: Boolean, status: Boolean) {
            this.bar.visibility = if (bar) View.VISIBLE else View.GONE
            this.status.visibility = if (status) View.VISIBLE else View.GONE
            // text_width 0: Restzeit verborgen (Original: visibility hidden), Platz bleibt
            this.time.visibility = if (!time) View.GONE else if (hiddenText) View.INVISIBLE else View.VISIBLE
            // ohne Namen und ohne Balken/Status rückt der Text (Zustand) wie im Original nach rechts
            val fillTime = time && !bar && !status && layout != "normal"
            (this.time.layoutParams as LayoutParams).apply {
                val w = if (fillTime) 0 else textPx; val wt = if (fillTime) 1f else 0f
                if (width != w || weight != wt) { width = w; weight = wt; this@Row.time.requestLayout() }
            }
        }

        private companion object {
            val DEFAULT_TR = mapOf("scheduled_for" to "Scheduled for", "once_program" to "Once Program", "program" to "Program", "manual" to "Manual", "waiting" to "Waiting")
        }
    }
}
