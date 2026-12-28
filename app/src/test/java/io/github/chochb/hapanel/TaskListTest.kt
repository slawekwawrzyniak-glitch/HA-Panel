package io.github.chochb.hapanel

import io.github.chochb.hapanel.TaskList.Draft
import io.github.chochb.hapanel.TaskList.Style
import io.github.chochb.hapanel.TaskList.Task
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale

/** Erinnerungskarten (m3-tasks-card, apple-hasync-reminders-card): nach src/shared/task-list.test.ts, mit erfundenen Aufgaben. */
class TaskListTest {
    private val zone = ZoneId.of("Europe/Berlin")
    private val item = JSONObject().put("uid", "1").put("summary", "Water plants").put("status", "needs_action")
        .put("description", "Balcony\n\n- **Priority:** High").put("due", "2026-12-28")
    private val extra = JSONObject().put("uid", "1").put("notes", "Balcony").put("priority", "high").put("url", "https://example.com")
        .put("urgent", true).put("flagged", false).put("location", "Home").put("location_when", "arrive")
        .put("recurrence", JSONObject().put("frequency", "weekly").put("interval", 2)).put("tags", JSONArray().put("a").put("").put(3))
    private val extended = TaskList.toTask(item, extra)
    private val plain = TaskList.toTask(item)

    private fun edit(task: Task?, style: Style = Style.M3, change: (Draft) -> Draft) =
        TaskList.changes(change(TaskList.draftOf(task, zone)), task, style, zone)

    /** Gleich als JSON (Reihenfolge der Schlüssel egal). */
    private fun eq(expected: String, actual: JSONObject?) = assertTrue("$expected != $actual", actual != null && same(JSONObject(expected), actual))

    private fun same(a: Any?, b: Any?): Boolean = when {
        a is JSONObject && b is JSONObject -> a.length() == b.length() && a.keys().asSequence().all { b.has(it) && same(a.get(it), b.get(it)) }
        a is JSONArray && b is JSONArray -> a.length() == b.length() && (0 until a.length()).all { same(a.get(it), b.get(it)) }
        a is Number && b is Number -> a.toDouble() == b.toDouble()
        else -> a == b
    }

    // ---- Lesen ----

    @Test fun knowsTheListsThatSayMore() {
        assertTrue(TaskList.isApple("apple_hasync", true))
        assertFalse(TaskList.isApple("local_todo", true))
        assertFalse(TaskList.isApple("apple_hasync", false))
        assertFalse(TaskList.isApple(null, true))
    }

    @Test fun keepsAPlainItem() {
        assertEquals(item.getString("description"), plain.notes)
        assertFalse(plain.extended); assertEquals(emptyList<String>(), plain.tags)
    }

    @Test fun takesNotesAndFieldsFromTheIntegration() {
        assertEquals("Balcony", extended.notes)
        assertEquals("high", extended.priority); assertEquals("https://example.com", extended.link)
        assertTrue(extended.urgent); assertFalse(extended.flagged)
        assertEquals("Home", extended.place); assertEquals("arrive", extended.placeWhen)
        assertEquals(TaskList.Repeat("weekly", 2), extended.repeat)
        assertEquals(listOf("a"), extended.tags)
    }

    @Test fun ignoresValuesItDoesNotKnow() {
        val t = TaskList.toTask(item, JSONObject().put("priority", "sometime").put("recurrence", JSONObject().put("frequency", "hourly"))
            .put("location_when", "near").put("tags", JSONObject.NULL))
        assertNull(t.priority); assertNull(t.repeat); assertNull(t.placeWhen); assertEquals("", t.notes); assertTrue(t.tags.isEmpty())
    }

    @Test fun mapsExtrasByUid() {
        val resp = JSONObject().put("response", JSONObject().put("todo.a", JSONObject().put("reminders", JSONArray().put(extra))))
        val ex = TaskList.extrasFrom(resp, "todo.a")
        assertEquals(setOf("1"), ex.keys)
        val items = JSONArray().put(item).put(JSONObject().put("uid", "2").put("summary", "Other").put("status", "completed").put("description", JSONObject.NULL))
        val tasks = TaskList.merge(items, ex)
        assertTrue(tasks[0].extended); assertFalse(tasks[1].extended); assertEquals("", tasks[1].notes)
        // Dienst fehlgeschlagen: ohne Zusatzfelder weiter
        assertEquals(listOf(plain), TaskList.merge(JSONArray().put(item), null))
        assertTrue(TaskList.extrasFrom(JSONObject(), "todo.a").isEmpty())
    }

    // ---- Fälligkeit ----

    @Test fun dueDates() {
        val day = TaskList.parseDue("2026-12-28", zone)!!
        assertTrue(day.allDay); assertEquals(LocalDateTime.of(2026, 12, 28, 23, 59, 59, 999_000_000), day.at.toLocalDateTime())
        val timed = TaskList.parseDue("2026-12-28T17:30:00Z", zone)!!
        assertFalse(timed.allDay); assertEquals(18, timed.at.hour)
        assertNull(TaskList.parseDue("soon", zone)); assertNull(TaskList.parseDue(null, zone))
        val now = LocalDateTime.of(2026, 12, 28, 20, 0).atZone(zone)
        assertFalse(TaskList.late(day, now)); assertTrue(TaskList.late(timed, now))
        assertEquals(0L, TaskList.daysUntil(day, now))
        assertTrue(TaskList.late(day, now.plusDays(1)))
    }

    // ---- Sortierung ----

    private fun t(uid: String, summary: String, priority: String? = null, due: String? = null) = plain.copy(uid = uid, summary = summary, priority = priority, due = due)
    private val tasks = listOf(t("a", "b"), t("b", "c", "low"), t("c", "a", "high", "2026-01-01"))
    private fun order(by: String?) = TaskList.sort(tasks, by, Locale.GERMAN, zone = zone).joinToString("") { it.uid }

    @Test fun sortsByWhatIsAskedFor() {
        assertEquals(listOf("abc", "abc", "cba", "cab", "cab"), listOf(order(null), order("list"), order("priority"), order("name"), order("due")))
        assertEquals(listOf("list", "due", "priority", "name"), listOf(null, "duedate_asc", "priority", "alpha_asc").map { TaskList.sortKey(it) })
        val numbered = listOf(t("x", "Task 10"), t("y", "Task 2"))
        assertEquals("yx", TaskList.sort(numbered, "name", Locale.GERMAN).joinToString("") { it.uid })
        assertEquals("xy", TaskList.sort(numbered, "name", Locale.GERMAN, numeric = false).joinToString("") { it.uid })
    }

    // ---- Bearbeiten ----

    @Test fun sendsNothingWithoutAChange() {
        assertNull(edit(extended) { it })
        assertNull(edit(plain) { it.copy(summary = " Water plants ") })
    }

    @Test fun sendsOnlyWhatChanged() {
        eq("""{"rename":"New"}""", edit(extended) { it.copy(summary = "New") })
        eq("""{"description":"Balcony\n\n- **Priority:** None"}""", edit(extended) { it.copy(priority = "") })
        eq("""{"description":"Balcony\n\n- **Priority:** low\n- **URL:** None"}""", edit(extended) { it.copy(link = "", priority = "low") })
        eq("""{"description":null}""", edit(extended) { it.copy(notes = "") })
        eq("""{"description":"Just text"}""", edit(plain) { it.copy(notes = "Just text") })
    }

    @Test fun haStyleWritesPriorityLikeTheIntegration() {
        eq("""{"description":"Balcony\n\n- **Priority:** Low"}""", edit(extended, Style.HA) { it.copy(priority = "low") })
        eq("""{"description":"Balcony\n\n- **Priority:** None"}""", edit(extended, Style.HA) { it.copy(priority = "") })
    }

    @Test fun writesDueDatesAndTimes() {
        eq("""{"due_date":null}""", edit(plain) { it.copy(date = "") })
        eq("""{"due_date":"2026-12-30"}""", edit(plain) { it.copy(date = "2026-12-30") })
        eq("""{"due_datetime":"2026-12-28T17:30:00Z"}""", edit(plain) { it.copy(time = "18:30") })
        eq("""{"due_datetime":"2026-12-28 18:30:00"}""", edit(plain, Style.HA) { it.copy(time = "18:30") })
        val timed = plain.copy(due = "2026-12-28T17:30:00Z")
        val d = TaskList.draftOf(timed, zone)
        assertEquals("2026-12-28", d.date); assertEquals("18:30", d.time)
        eq("""{"due_date":"2026-12-28"}""", edit(timed) { it.copy(time = "") })
    }

    @Test fun addsATask() {
        eq("""{"item":"New","description":"N\n\n- **Priority:** medium"}""", edit(null) { it.copy(summary = "New", priority = "medium", notes = "N") })
    }

    @Test fun namesWhatIsMissing() {
        val before = TaskList.draftOf(extended, zone)
        assertEquals(TaskList.Problem.TITLE, TaskList.problem(before.copy(summary = " "), before))
        assertEquals(TaskList.Problem.DATE, TaskList.problem(before.copy(date = "", time = "10:00"), before))
        assertEquals(TaskList.Problem.LINK, TaskList.problem(before.copy(link = "javascript:alert(1)"), before))
        assertNull(TaskList.problem(before, before))
        val odd = before.copy(link = "message://1")
        assertNull(TaskList.problem(odd, odd))
    }

    @Test fun opensOnlyHarmlessLinks() {
        assertEquals(listOf("HTTPS://example.com", "tel:1", null, null, "mailto:a@b.c"),
            listOf("HTTPS://example.com", "tel:1", "javascript:1", " https://a", "mailto:a@b.c").map { TaskList.safeLink(it) })
        assertEquals("example.com", TaskList.linkHost("https://www.example.com/a?b"))
        assertNull(TaskList.linkHost("tel:1"))
    }

    @Test fun errorsWithoutAddresses() {
        assertEquals("Failed to call … : timeout", TaskList.cleanError("Failed to call http://192.168.1.5:8123/api : timeout"))
        assertEquals("Host … unreachable", TaskList.cleanError("Host 10.0.0.2 unreachable"))
        assertEquals("Mac … offline", TaskList.cleanError("Mac macmini.local offline"))
        assertEquals(160, TaskList.cleanError("x".repeat(300)).length)
    }

    @Test fun dropsTheFieldLinesWhenTheServiceFails() {
        val desc = "Etwas Kleines\n\n- **Priority:** Low\n- **URL:** https://example.org/x"
        assertEquals("Etwas Kleines", TaskList.stripFields(desc))
        assertEquals("", TaskList.stripFields("- **Priorität:** Hoch\n- **Ort:** Büro (bei Ankunft)"))
        assertEquals("Notiz\n- **Einkauf:** Milch", TaskList.stripFields("Notiz\n- **Einkauf:** Milch"))
        assertEquals("Alt", TaskList.stripFields("Alt\n---applehasync---\nPriority: High"))
        val items = JSONArray().put(JSONObject().put("uid", "a").put("summary", "A").put("status", "needs_action").put("description", desc))
        assertEquals("Etwas Kleines", TaskList.merge(items, null, apple = true)[0].notes)
        assertEquals(desc, TaskList.merge(items, null)[0].notes)
    }
}
