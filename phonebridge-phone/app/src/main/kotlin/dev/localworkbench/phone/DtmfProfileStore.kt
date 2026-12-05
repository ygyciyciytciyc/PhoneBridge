package dev.localworkbench.phone

import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal class DtmfProfileStore(private val prefs: SharedPreferences) {
    private val byName = compareBy<DtmfProfile, String>(String.CASE_INSENSITIVE_ORDER) { it.name }.thenBy { it.id }
    var profiles by mutableStateOf(prefs.all.mapNotNull { (id, json) ->
        (json as? String)?.let { decode(id, it) }
    }.sortedWith(byName))
        private set

    fun save(profile: DtmfProfile) {
        require(profile.valid)
        val steps = JSONArray()
        for (step in profile.steps) {
            steps.put(JSONObject().put("action", step.action.name).put("value", step.value))
        }
        val json = JSONObject().put("name", profile.name).put("gapMs", profile.gapMs).put("steps", steps)
        prefs.edit { putString(profile.id, json.toString()) }
        profiles = (profiles.filterNot { it.id == profile.id } + profile).sortedWith(byName)
    }

    fun delete(id: String) {
        prefs.edit { remove(id) }
        profiles = profiles.filterNot { it.id == id }
    }

    // Reject the entire sequence if any step is unreadable, including a confirmation step.
    private fun decode(id: String, raw: String): DtmfProfile? {
        return try {
            val json = JSONObject(raw)
            val array = json.getJSONArray("steps")
            if (array.length() !in 1..64) return null
            val steps = List(array.length()) { index ->
                val item = array.getJSONObject(index)
                val action = DtmfAction.entries.find { it.name == item.getString("action") } ?: return null
                DtmfStep(action, item.get("value") as? String ?: return null)
            }
            DtmfProfile(id, json.getString("name"), json.getInt("gapMs"), steps).takeIf { it.valid }
        } catch (_: JSONException) { null }
    }
}
