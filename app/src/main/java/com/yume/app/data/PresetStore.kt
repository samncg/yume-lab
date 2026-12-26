package com.yume.app.data

import android.content.Context
import com.yume.app.engine.BrushLibrary
import com.yume.app.engine.BrushPreset
import org.json.JSONArray
import kotlin.math.abs

/**
 * Persists the brush library: built-in presets keep their id (so a reset can
 * restore the factory settings) and user-created presets are stored alongside
 * them in the same category list.
 */
class PresetStore(context: Context) {

    private val prefs = context.getSharedPreferences("yume_presets", Context.MODE_PRIVATE)

    fun load(): List<BrushPreset> {
        val raw = prefs.getString(KEY, null) ?: return BrushLibrary.defaults
        return runCatching { parse(raw, prefs.getBoolean(KEY_NEVER_DRY, false)) }.getOrDefault(BrushLibrary.defaults)
    }

    fun save(presets: List<BrushPreset>) {
        val array = JSONArray()
        presets.forEach { array.put(it.toJson()) }
        // What is saved has been through [load], so it is never moved along again:
        // from here on a brush runs dry only because someone turned that up.
        prefs.edit().putString(KEY, array.toString()).putBoolean(KEY_NEVER_DRY, true).apply()
    }

    companion object {
        private const val KEY = "presets_v1"
        private const val KEY_NEVER_DRY = "never_dry_v1"

        /**
         * The saved library in [raw]. Unless [neverDry] (saved since brushes
         * stopped running out of paint by default), built-in brushes still at
         * their old default stop running dry; a value set by hand stays.
         */
        internal fun parse(raw: String, neverDry: Boolean): List<BrushPreset> {
            val array = JSONArray(raw)
            val out = ArrayList<BrushPreset>(array.length())
            for (i in 0 until array.length()) {
                val o = array.getJSONObject(i)
                val id = o.optString("id", "")
                if (id.isEmpty()) continue
                val base = BrushLibrary.defaults.firstOrNull { it.id == id }
                    ?: BrushLibrary.defaults.first()
                // One preset per id; a built-in keeps its current library name.
                if (out.any { it.id == id }) continue
                var loaded = BrushPreset.fromJson(o, base)
                if (loaded.builtIn && base.id == id) {
                    loaded = loaded.copy(name = base.name)
                    val former = BrushLibrary.formerDryout[id]
                    if (!neverDry && former != null && abs(loaded.dryout - former) < 0.002f) {
                        loaded = loaded.copy(dryout = base.dryout)
                    }
                }
                out.add(loaded)
            }
            if (out.isEmpty()) return BrushLibrary.defaults
            // Built-ins added by a newer version join the saved library.
            val have = out.mapTo(HashSet()) { it.id }
            val added = BrushLibrary.defaults.filter { it.id !in have }
            return out + added
        }
    }
}
