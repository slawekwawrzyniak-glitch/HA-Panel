package io.github.chochb.hapanel

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test

/** ab 2.48b4: every card/feature spec must be valid JSON – one broken spec dropped all capabilities (2.47–2.48b3). */
class CardSpecsTest {
    @Test fun allCardSpecsParse() {
        val bad = mutableListOf<String>()
        for (t in CardRegistry.ALL) for ((type, spec) in t.specs) try { JSONObject(spec) } catch (e: Exception) { bad += "$type: ${e.message}" }
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
    }

    @Test fun allFeatureSpecsParse() {
        val bad = mutableListOf<String>()
        for (t in FeatureRegistry.ALL) for ((type, spec) in t.specs) try { JSONArray(spec) } catch (e: Exception) { bad += "$type: ${e.message}" }
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
    }

    /** ab 3.4.6b5 (HA-Panel#86): every "values" rule is an object ({"allowed": [...]} etc.); a plain list broke the dashboard check. */
    @Test fun allValueRulesAreObjects() {
        val bad = mutableListOf<String>()
        for (t in CardRegistry.ALL) for ((type, spec) in t.specs) {
            val v = runCatching { JSONObject(spec).optJSONObject("values") }.getOrNull() ?: continue
            for (k in v.keys()) if (v.optJSONObject(k) == null) bad += "$type: values.$k"
        }
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
    }
}
