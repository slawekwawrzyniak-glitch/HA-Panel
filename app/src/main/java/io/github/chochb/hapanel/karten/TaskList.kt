package io.github.chochb.hapanel

import org.json.JSONArray
import org.json.JSONObject
import java.text.Collator
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale

/**
 * Datenschicht der Erinnerungskarten (custom:m3-tasks-card, custom:apple-hasync-reminders-card), ab 3.4.6rc4.
 * Nach m3-cards dev/tasks-card fc37611 src/shared/task-list.ts + todo-due.ts und AppleHAsync karte-ha-optik e18c4a4
 * (apple-hasync-reminders-card.js). Rein (ohne Android), daher in TaskListTest geprüft.
 *
 * Ein Eintrag kommt aus todo/item/subscribe (uid, summary, status, due, description). Listen von AppleHAsync mit dem
 * Dienst apple_hasync.get_reminders bringen dazu Priorität, dringend, Markierung, Ort, Wiederholung, Link und Tags;
 * dann gilt deren `notes` statt `description` (dort stehen die Zusatzfelder als Markdown).
 */
object TaskList {
    const val PLATFORM = "apple_hasync"
    const val SERVICE = "get_reminders"

    /** TodoListEntityFeature */
    const val F_CREATE = 1
    const val F_DELETE = 2
    const val F_UPDATE = 4
    const val F_DUE_DATE = 16
    const val F_DUE_DATETIME = 32
    const val F_DESCRIPTION = 64

    /** Aufsteigend wie TASK_PRIORITIES (low, medium, high). */
    val PRIORITIES = listOf("low", "medium", "high")
    private val REPEATS = setOf("daily", "weekly", "monthly", "yearly")

    data class Repeat(val frequency: String, val interval: Int)

    data class Task(
        val uid: String,
        val summary: String,
        val status: String,
        val notes: String,
        val due: String?,
        /** Die Integration kennt die Felder unten; Priorität und Link sind änderbar. */
        val extended: Boolean = false,
        val priority: String? = null,
        val link: String? = null,
        val urgent: Boolean = false,
        val flagged: Boolean = false,
        val place: String? = null,
        val placeWhen: String? = null,
        val repeat: Repeat? = null,
        val tags: List<String> = emptyList(),
    ) {
        val done: Boolean get() = status == "completed"
    }

    /** Liste gehört zu Apple: Plattform apple_hasync und der Dienst ist da. */
    fun isApple(platform: String?, hasService: Boolean): Boolean = platform == PLATFORM && hasService

    private fun text(o: JSONObject?, k: String): String = if (o == null || o.isNull(k)) "" else (o.opt(k) as? String).orEmpty()

    /** toTask: To-do-Eintrag, mit dem, was die Integration ergänzt. */
    fun toTask(item: JSONObject, extra: JSONObject? = null): Task {
        val base = Task(
            uid = text(item, "uid"), summary = text(item, "summary"), status = text(item, "status"),
            notes = text(item, "description"), due = text(item, "due").ifEmpty { null },
        )
        if (extra == null) return base
        val rec = extra.optJSONObject("recurrence")
        val freq = rec?.let { text(it, "frequency") }
        val tags = extra.optJSONArray("tags")?.let { a -> (0 until a.length()).mapNotNull { a.opt(it) as? String }.filter { it.isNotEmpty() } } ?: emptyList()
        val pr = extra.opt("priority") as? String
        val lw = extra.opt("location_when") as? String
        return base.copy(
            notes = text(extra, "notes"), extended = true,
            priority = pr?.takeIf { it in PRIORITIES },
            link = text(extra, "url").ifEmpty { null },
            urgent = extra.opt("urgent") == true, flagged = extra.opt("flagged") == true,
            place = text(extra, "location").ifEmpty { null },
            placeWhen = lw?.takeIf { it == "arrive" || it == "leave" },
            repeat = if (freq != null && freq in REPEATS) Repeat(freq, (rec?.opt("interval") as? Number)?.toInt() ?: 1) else null,
            tags = tags,
        )
    }

    /** Antwort von apple_hasync.get_reminders (`response[entity].reminders`) als uid → Felder. */
    fun extrasFrom(result: JSONObject?, entity: String): Map<String, JSONObject> {
        val arr = result?.optJSONObject("response")?.optJSONObject(entity)?.optJSONArray("reminders") ?: return emptyMap()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.associateBy { text(it, "uid") }
    }

    /**
     * Für Apple-Listen: Eintrag ohne Felder aus get_reminders (Dienst fehlgeschlagen, Eintrag fehlt) zeigt die Notiz
     * ohne die Markdown-Zeilen, die AppleHAsync unter die Notiz schreibt.
     */
    fun merge(items: JSONArray?, extras: Map<String, JSONObject>?, apple: Boolean = false): List<Task> {
        if (items == null) return emptyList()
        return (0 until items.length()).mapNotNull { items.optJSONObject(it) }.map { item ->
            val extra = extras?.get(text(item, "uid"))
            val t = toTask(item, extra)
            if (apple && extra == null) t.copy(notes = stripFields(t.notes)) else t
        }
    }

    // AppleHAsync todo_display.py: _LINE, _LABELS (en, de), LEGACY_MARKER
    private val FIELD_LINE = Regex("""^[-*]\s+\*\*([^*:]+):\*\*\s*(.*)$""")
    private val FIELD_LABELS = setOf("priority", "urgent", "flagged", "location", "repeats", "url", "tags",
        "priorität", "dringend", "markiert", "ort", "wiederholung", "link")
    private const val LEGACY_MARKER = "---applehasync---"

    /** parse_todo_description: Notiz ohne die Feldzeilen am Ende (und ohne alten Fußteil). */
    fun stripFields(description: String): String {
        val text = description.trim()
        if (LEGACY_MARKER in text) return text.substringBefore(LEGACY_MARKER).trim()
        val lines = text.lines().toMutableList()
        while (lines.isNotEmpty()) {
            val m = FIELD_LINE.find(lines.last().trim()) ?: break
            if (m.groupValues[1].trim().lowercase() !in FIELD_LABELS) break
            lines.removeAt(lines.size - 1)
        }
        return lines.joinToString("\n").trim()
    }

    // ---- Fälligkeit (todo-due.ts) ------------------------------------------

    /** Ein reines Datum ist am Ende dieses Tages fällig (in der Zone des Lesers). */
    data class Due(val at: ZonedDateTime, val allDay: Boolean)

    private val DAY_ONLY = Regex("""^(\d{4})-(\d{2})-(\d{2})$""")

    fun parseDue(due: String?, zone: ZoneId): Due? {
        if (due.isNullOrEmpty()) return null
        return try {
            if (DAY_ONLY.matches(due)) Due(LocalDate.parse(due).atTime(23, 59, 59, 999_000_000).atZone(zone), true)
            else Due(instant(due, zone).atZone(zone), false)
        } catch (e: Exception) { null }
    }

    /** new Date(due): mit Zone/Versatz wie angegeben, ohne als Ortszeit. */
    private fun instant(s: String, zone: ZoneId): Instant = try { java.time.OffsetDateTime.parse(s).toInstant() }
        catch (e: Exception) { LocalDateTime.parse(s.replace(' ', 'T')).atZone(zone).toInstant() }

    /** Tage von heute bis zum Fälligkeitstag (Kalendertage in der Zone). */
    fun daysUntil(due: Due, now: ZonedDateTime): Long =
        java.time.temporal.ChronoUnit.DAYS.between(now.withZoneSameInstant(due.at.zone).toLocalDate(), due.at.toLocalDate())

    /** Überfällig: mit Uhrzeit ab dem Zeitpunkt, ganztägig ab dem Folgetag. */
    fun late(due: Due, now: ZonedDateTime): Boolean = due.at.isBefore(now)

    // ---- Sortierung ---------------------------------------------------------

    /** sort_by der M3-Karte; display_order der HA-Karte wird darauf abgebildet. */
    fun sortKey(displayOrder: String?): String = when (displayOrder) {
        "duedate_asc" -> "due"; "priority" -> "priority"; "alpha_asc" -> "name"; else -> "list"
    }

    /**
     * sortTasks: due = früheste zuerst (ohne Datum dahinter, Reihenfolge bleibt), priority = höchste zuerst,
     * name = nach Titel (numeric wie localeCompare(…, { numeric: true }) bei der M3-Karte), sonst wie die Liste.
     */
    fun sort(tasks: List<Task>, by: String?, locale: Locale, numeric: Boolean = true, zone: ZoneId = ZoneId.systemDefault()): List<Task> = when (by) {
        "due" -> tasks.withIndex().sortedWith(compareBy({ parseDue(it.value.due, zone)?.at?.toInstant()?.toEpochMilli() ?: Long.MAX_VALUE }, { it.index })).map { it.value }
        "name" -> { val c = Collator.getInstance(locale); tasks.sortedWith { a, b -> if (numeric) natural(a.summary, b.summary, c) else c.compare(a.summary, b.summary) } }
        "priority" -> tasks.sortedByDescending { t -> t.priority?.let { PRIORITIES.indexOf(it) } ?: -1 }
        else -> tasks
    }

    /** Zahlen im Titel als Zahlen (2 vor 10), der Rest nach der Sprache. */
    fun natural(a: String, b: String, c: Collator): Int {
        val ra = Regex("""\d+|\D+""").findAll(a).map { it.value }.toList()
        val rb = Regex("""\d+|\D+""").findAll(b).map { it.value }.toList()
        for (i in 0 until minOf(ra.size, rb.size)) {
            val x = ra[i]; val y = rb[i]
            val r = if (x[0].isDigit() && y[0].isDigit()) x.trimStart('0').length.compareTo(y.trimStart('0').length).takeIf { it != 0 } ?: x.trimStart('0').compareTo(y.trimStart('0'))
            else c.compare(x, y)
            if (r != 0) return r
        }
        return ra.size.compareTo(rb.size)
    }

    // ---- Links ----------------------------------------------------------------

    private val SAFE = Regex("""^(https?://|mailto:|tel:)""", RegexOption.IGNORE_CASE)

    /** Nur was ein Gerät öffnen darf: http, https, mailto, tel (kein javascript: und dergleichen). */
    fun safeLink(link: String?): String? = link?.takeIf { SAFE.containsMatchIn(it) }

    /** Anzeige eines Links: Host ohne www. bei http(s), sonst null (dann „Link“). */
    fun linkHost(link: String): String? =
        if (Regex("^https?:", RegexOption.IGNORE_CASE).containsMatchIn(link)) link.replace(Regex("^https?://(www\\.)?", RegexOption.IGNORE_CASE), "").split('/', '?', '#')[0] else null

    // ---- Bearbeiten ---------------------------------------------------------------

    /** Was das Blatt hält; Datum yyyy-MM-dd, Uhrzeit HH:mm (leer = nicht gesetzt), Priorität "" = keine. */
    data class Draft(val summary: String = "", val notes: String = "", val date: String = "", val time: String = "",
                     val priority: String = "", val link: String = "")

    /** Wie die Vorlage schreibt: M3 = Priorität klein, Fälligkeit als ISO-Zeitpunkt; HA = Groß, „Datum Uhrzeit“ in HAs Zone. */
    enum class Style { M3, HA }

    fun draftOf(task: Task?, zone: ZoneId): Draft {
        val due = parseDue(task?.due, zone)
        return Draft(
            summary = task?.summary.orEmpty(), notes = task?.notes.orEmpty(),
            date = due?.at?.toLocalDate()?.toString().orEmpty(),
            time = if (due != null && !due.allDay) String.format(Locale.ROOT, "%02d:%02d", due.at.hour, due.at.minute) else "",
            priority = task?.priority.orEmpty(), link = task?.link.orEmpty(),
        )
    }

    enum class Problem { TITLE, DATE, LINK }

    /** Was das Speichern verhindert. Ein Link, der schon vorher da war, bleibt unbeanstandet. */
    fun problem(d: Draft, before: Draft): Problem? {
        if (d.summary.isBlank()) return Problem.TITLE
        if (d.time.isNotEmpty() && d.date.isEmpty()) return Problem.DATE
        val link = d.link.trim()
        if (link.isNotEmpty() && link != before.link.trim() && safeLink(link) == null) return Problem.LINK
        return null
    }

    private val HA_PRIORITY = mapOf("high" to "High", "medium" to "Medium", "low" to "Low")

    /**
     * draftChanges: Felder für todo.add_item / todo.update_item nur für das Geänderte (ein anderes Gerät kann den Rest
     * inzwischen geändert haben); null = nichts geändert. Priorität und Link gehen als Zeilen unter der Notiz in
     * description; wird description gesendet, geht die Notiz immer mit.
     */
    fun changes(d: Draft, task: Task?, style: Style, zone: ZoneId): JSONObject? {
        val before = draftOf(task, zone)
        fun changed(a: String, b: String) = a.trim() != b.trim()
        val out = JSONObject()
        if (changed(d.summary, before.summary)) out.put(if (task != null) "rename" else "item", d.summary.trim())
        if (changed(d.date, before.date) || changed(d.time, before.time)) {
            if (d.date.isNotEmpty() && d.time.isNotEmpty()) out.put("due_datetime", dueDateTime(d.date, d.time, style, zone))
            else out.put("due_date", d.date.ifEmpty { null } ?: JSONObject.NULL)
        }
        val lines = ArrayList<String>()
        if (changed(d.priority, before.priority)) {
            val pv = d.priority.trim()
            lines += "- **Priority:** " + if (pv.isEmpty()) "None" else if (style == Style.HA) HA_PRIORITY[pv] ?: "None" else pv
        }
        if (changed(d.link, before.link)) lines += "- **URL:** " + d.link.trim().ifEmpty { "None" }
        if (lines.isNotEmpty() || changed(d.notes, before.notes)) {
            val desc = listOf(d.notes.trim(), lines.joinToString("\n")).filter { it.isNotEmpty() }.joinToString("\n\n")
            out.put("description", desc.ifEmpty { null } ?: JSONObject.NULL)
        }
        return if (out.length() > 0) out else null
    }

    /** M3: new Date(`${date}T${time}`).toISOString() (Zone des Displays); HA: `${date} ${time}` in HAs Zone (naiv). */
    fun dueDateTime(date: String, time: String, style: Style, zone: ZoneId): String {
        val ldt = LocalDateTime.of(LocalDate.parse(date), LocalTime.parse(time))
        return if (style == Style.HA) "$date $time:00" else ldt.atZone(zone).toInstant().let { Instant.ofEpochMilli(it.toEpochMilli()) }.toString()
    }

    // ---- Fehlermeldungen ----------------------------------------------------------

    private val ADDRESS = Regex("""([a-z][a-z0-9+.-]*://\S+)|(\b\d{1,3}(\.\d{1,3}){3}(:\d+)?\b)|(\b[\w-]+(\.[\w-]+)*\.(local|lan|home|internal|fritz\.box)(:\d+)?\b)""", RegexOption.IGNORE_CASE)

    /** Kurze Meldung für das Blatt: ohne Adressen, höchstens 160 Zeichen. */
    fun cleanError(msg: String?): String {
        val s = ADDRESS.replace(msg.orEmpty(), "…").replace(Regex("\\s+"), " ").trim()
        return if (s.length > 160) s.take(159).trimEnd() + "…" else s
    }
}
