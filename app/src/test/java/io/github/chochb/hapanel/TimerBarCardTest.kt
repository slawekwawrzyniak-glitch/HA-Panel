package io.github.chochb.hapanel

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** custom:timer-bar-card (#91): Restzeit, Anteil, Modus und Zeitformat wie rianadon/timer-bar-card 1.32.0. */
class TimerBarCardTest {
    private val now = 1_800_000_000_000L
    private fun calc(cfg: JSONObject, states: Map<String, EntityState>, t: Long = now) =
        TimerBarCard.Calc(cfg, { states[it] }, t)

    private fun timer(state: String, remaining: String, duration: String, changedSecAgo: Double) =
        EntityState(state, JSONObject().put("remaining", remaining).put("duration", duration), (now / 1000.0) - changedSecAgo)

    @Test fun haTimerActive() {
        val c = calc(JSONObject().put("entity", "timer.ac"), mapOf("timer.ac" to timer("active", "0:10:00", "0:10:00", 150.0)))
        assertEquals(TimerBarCard.Mode.ACTIVE, c.mode())
        assertEquals(450.0, c.remaining()!!, 0.001)
        assertEquals(600.0, c.duration()!!, 0.001)
        assertEquals(25.0, c.percent()!!, 0.001)
    }

    @Test fun haTimerPausedAndIdle() {
        val paused = calc(JSONObject().put("entity", "timer.ac"), mapOf("timer.ac" to timer("paused", "0:02:30", "0:10:00", 999.0)))
        assertEquals(TimerBarCard.Mode.PAUSE, paused.mode())
        assertEquals(150.0, paused.remaining()!!, 0.001)
        val idle = calc(JSONObject().put("entity", "timer.ac"), mapOf("timer.ac" to timer("idle", "0:10:00", "0:10:00", 5.0)))
        assertEquals(TimerBarCard.Mode.IDLE, idle.mode())
    }

    @Test fun finishedActiveTimerIsIdle() {
        val c = calc(JSONObject().put("entity", "timer.ac"), mapOf("timer.ac" to timer("active", "0:01:00", "0:01:00", 120.0)))
        assertEquals(TimerBarCard.Mode.IDLE, c.mode())
    }

    @Test fun endTimeFromOtherEntityAndActiveState() {
        val cfg = JSONObject().put("entity", "switch.pump").put("active_state", "on")
            .put("end_time", JSONObject().put("entity", "sensor.pump_end"))
        val end = java.time.Instant.ofEpochMilli(now + 300_000).toString()
        val states = mapOf("switch.pump" to EntityState("on", JSONObject(), (now - 300_000) / 1000.0), "sensor.pump_end" to EntityState(end, JSONObject()))
        val c = calc(cfg, states)
        assertEquals(TimerBarCard.Mode.ACTIVE, c.mode())
        assertEquals(300.0, c.remaining()!!, 0.01)
        assertEquals(600.0, c.duration()!!, 0.01)
        assertEquals(50.0, c.percent()!!, 0.01)
    }

    @Test fun durationUnitsAndFixed() {
        val cfg = JSONObject().put("entity", "input_boolean.x").put("active_state", JSONArray(listOf("on")))
            .put("duration", JSONObject().put("fixed", 20).put("units", "minutes"))
        val c = calc(cfg, mapOf("input_boolean.x" to EntityState("on", JSONObject(), (now - 60_000) / 1000.0)))
        assertEquals(1200.0, c.duration()!!, 0.001)
        assertEquals(1140.0, c.remaining()!!, 0.01)
    }

    @Test fun missingEntityHasNoRemaining() {
        assertNull(calc(JSONObject().put("entity", "timer.x"), emptyMap()).remaining())
    }

    @Test fun formats() {
        assertEquals("9:05", TimerBarCard.formatTime(545.4, "hms"))
        assertEquals("1:00:05", TimerBarCard.formatTime(3605.0, "hms"))
        assertEquals("45", TimerBarCard.formatTime(45.9, "hms"))
        assertEquals("1:01", TimerBarCard.formatTime(3601.0, "hm"))
        assertEquals("10 minutes", TimerBarCard.formatTime(545.0, "%m minutes"))
        assertEquals("50%", TimerBarCard.formatTime(300.0, "%perc%", 600.0))
        assertEquals("5:00 / 10:00", TimerBarCard.formatTime(300.0, "%hms / %dur:hms", 600.0))
        assertEquals("hm", TimerBarCard.formatFor(JSONObject().put("resolution", "automatic"), 3600.0))
        assertEquals("hms", TimerBarCard.formatFor(JSONObject(), 3600.0))
    }

    @Test fun rowConfigMergesCardOptions() {
        val card = JSONObject().put("type", TimerBarCard.TYPE).put("name", "Timers").put("invert", true).put("entities", JSONArray())
        val r = TimerBarCard.rowConfig(card, JSONObject().put("entity", "timer.a").put("name", "A"))!!
        assertEquals("timer.a", r.getString("entity")); assertEquals("A", r.getString("name")); assertEquals(true, r.getBoolean("invert"))
        val s = TimerBarCard.rowConfig(card, "timer.b")!!
        assertEquals(false, s.has("name"))
    }
}
