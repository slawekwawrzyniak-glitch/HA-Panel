package io.github.chochb.hapanel

import android.view.View
import org.json.JSONArray
import org.json.JSONObject

/**
 * Lesen und Schreiben einer Aufgabenliste für die Erinnerungskarten (ab 3.4.6rc4): todo/item/subscribe, bei Apple-Listen
 * nach jeder Meldung zusätzlich apple_hasync.get_reminders (return_response), Zuordnung über uid ([TaskList.merge]).
 * Schlägt der Dienst fehl, bleibt die Liste ohne Zusatzfelder. Die Ansicht [host] bekommt die Rückrufe im UI-Thread.
 */
class TaskSource(private val p: Panel, private val host: View, val entity: String, private val onChange: () -> Unit) {
    private val ui = android.os.Handler(android.os.Looper.getMainLooper())
    /** null = noch nichts geladen. */
    var tasks: List<TaskList.Task>? = null
        private set
    /** Die Liste ist eine Apple-Liste (Plattform + Dienst vorhanden). */
    var apple = false
        private set
    private var items: JSONArray? = null
    private var run = 0

    fun state() = p.state(entity)
    fun available() = state().let { it != null && it.state != "unavailable" }
    fun supports(bit: Int) = ((state()?.attrs?.optInt("supported_features", 0) ?: 0) and bit) != 0
    val name: String get() = state()?.attrs?.optString("friendly_name")?.takeIf { it.isNotEmpty() } ?: entity

    fun start() {
        p.bind(entity) { onChange() }
        // Plattform aus der Entitätsliste, Dienst aus get_services (zwischengespeichert)
        if (Registry.platformOf(entity) == TaskList.PLATFORM) hasService(p) { has -> host.post { apple = TaskList.isApple(Registry.platformOf(entity), has); reload() } }
        p.subscription { c ->
            c.subscribe(JSONObject().put("type", "todo/item/subscribe").put("entity_id", entity)) { ev ->
                host.post { items = ev.optJSONArray("items") ?: JSONArray(); reload() }
            }
        }
    }

    /** Neu zusammenstellen; bei Apple-Listen erst die Zusatzfelder holen. Ein neuerer Lauf verwirft ältere Antworten. */
    private fun reload() {
        val its = items ?: return
        val me = ++run
        if (!apple || !available()) { tasks = TaskList.merge(its, null); onChange(); return }
        val req = JSONObject().put("type", "call_service").put("domain", TaskList.PLATFORM).put("service", TaskList.SERVICE)
            .put("service_data", JSONObject()).put("target", JSONObject().put("entity_id", entity)).put("return_response", true)
        val sent = p.client?.request(req) { ok, msg ->
            ui.post {
                if (me != run) return@post
                if (!ok) AppLog.add("${TaskList.PLATFORM}.${TaskList.SERVICE}: " + TaskList.cleanError(msg.optJSONObject("error")?.optString("message")))
                tasks = TaskList.merge(its, if (ok) TaskList.extrasFrom(msg.optJSONObject("result"), entity) else null, apple = true)
                onChange()
            }
        } ?: -1
        if (sent < 0) { tasks = TaskList.merge(its, null, apple = true); onChange() }
    }

    /**
     * todo.<service> senden und die Antwort auswerten: done(null) = erledigt, sonst kurze Meldung ohne Adressen.
     * Ohne Verbindung kommt sofort eine Meldung.
     */
    fun call(service: String, data: JSONObject, done: (String?) -> Unit) {
        val req = JSONObject().put("type", "call_service").put("domain", "todo").put("service", service)
            .put("service_data", data).put("target", JSONObject().put("entity_id", entity))
        val sent = p.client?.request(req) { ok, msg ->
            ui.post {
                if (ok) done(null)
                else {
                    val err = msg.optJSONObject("error")
                    AppLog.add("todo.$service: " + TaskList.cleanError(err?.optString("message")))
                    done(TaskList.cleanError(err?.optString("message")?.ifEmpty { null } ?: err?.optString("code")).ifEmpty { I18n.s(R.string.txt_no_connection_to_ha) })
                }
            }
        } ?: -1
        if (sent < 0) done(I18n.s(R.string.txt_no_connection_to_ha))
    }

    /** Erledigt umschalten: sofort anzeigen; bei einem Fehler springt der Haken zurück. */
    fun toggle(t: TaskList.Task, failed: (String) -> Unit) {
        val status = if (t.done) "needs_action" else "completed"
        tasks = tasks?.map { if (it.uid == t.uid) it.copy(status = status) else it }
        onChange()
        call("update_item", JSONObject().put("item", t.uid).put("status", status)) { err ->
            if (err != null) { tasks = tasks?.map { if (it.uid == t.uid) it.copy(status = t.status) else it }; onChange(); failed(err) }
        }
    }

    companion object {
        private const val KEY = "services|apple_hasync"

        init {
            // nur die Domäne apple_hasync behalten (get_services enthält alle Domänen)
            Prefetch.shrink[KEY] = { m -> JSONObject().put("result", JSONObject().put(TaskList.PLATFORM, m.optJSONObject("result")?.optJSONObject(TaskList.PLATFORM) ?: JSONObject())) }
        }

        /** Gibt es apple_hasync.get_reminders? (30 min zwischengespeichert) */
        fun hasService(p: Panel, cb: (Boolean) -> Unit) {
            val c = p.client ?: return cb(false)
            Prefetch.request(c, KEY, 30 * 60_000L, { JSONObject().put("type", "get_services") }) { ok, msg ->
                cb(ok && msg.optJSONObject("result")?.optJSONObject(TaskList.PLATFORM)?.has(TaskList.SERVICE) == true)
            }
        }
    }
}
