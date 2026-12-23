package com.antigravity.multitube

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class InstanceConfig(
    val id: String,
    val name: String,
    val url: String = DEFAULT_YOUTUBE_URL,
    val muted: Boolean = false,
    val sleeping: Boolean = false,
    val colorHex: Int = 0xFFFF4E45.toInt()
) {
    val profileName: String
        get() = "slot_$id"

    companion object {
        const val DEFAULT_YOUTUBE_URL = "https://m.youtube.com"
    }
}

data class AppPrefs(
    val backgroundKeepAlive: Boolean = true,
    val gridMode: Boolean = false,
    val cardHeightDp: Int = 340
)

class InstanceStore(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun loadInstances(): MutableList<InstanceConfig> {
        val raw = prefs.getString(KEY_INSTANCES, null)
        if (raw.isNullOrBlank()) {
            return defaultInstances()
        }
        return try {
            val arr = JSONArray(raw)
            val list = mutableListOf<InstanceConfig>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                list.add(
                    InstanceConfig(
                        id = obj.getString("id"),
                        name = obj.optString("name", "YouTube ${i + 1}"),
                        url = obj.optString("url", InstanceConfig.DEFAULT_YOUTUBE_URL),
                        muted = obj.optBoolean("muted", false),
                        sleeping = obj.optBoolean("sleeping", false),
                        colorHex = obj.optInt("colorHex", accentColorFor(i))
                    )
                )
            }
            if (list.isEmpty()) defaultInstances() else list
        } catch (_: Exception) {
            defaultInstances()
        }
    }

    fun saveInstances(instances: List<InstanceConfig>) {
        val arr = JSONArray()
        for (item in instances) {
            arr.put(
                JSONObject().apply {
                    put("id", item.id)
                    put("name", item.name)
                    put("url", item.url)
                    put("muted", item.muted)
                    put("sleeping", item.sleeping)
                    put("colorHex", item.colorHex)
                }
            )
        }
        prefs.edit().putString(KEY_INSTANCES, arr.toString()).apply()
    }

    fun loadPrefs(): AppPrefs {
        return AppPrefs(
            backgroundKeepAlive = prefs.getBoolean(KEY_BG_KEEP_ALIVE, true),
            gridMode = prefs.getBoolean(KEY_GRID_MODE, false),
            cardHeightDp = prefs.getInt(KEY_CARD_HEIGHT_DP, 340)
        )
    }

    fun savePrefs(appPrefs: AppPrefs) {
        prefs.edit()
            .putBoolean(KEY_BG_KEEP_ALIVE, appPrefs.backgroundKeepAlive)
            .putBoolean(KEY_GRID_MODE, appPrefs.gridMode)
            .putInt(KEY_CARD_HEIGHT_DP, appPrefs.cardHeightDp)
            .apply()
    }

    private fun defaultInstances(): MutableList<InstanceConfig> = mutableListOf(
        InstanceConfig(
            id = "1",
            name = "YouTube #1",
            url = InstanceConfig.DEFAULT_YOUTUBE_URL,
            muted = false,
            sleeping = false,
            colorHex = accentColorFor(0)
        ),
        InstanceConfig(
            id = "2",
            name = "YouTube #2",
            url = InstanceConfig.DEFAULT_YOUTUBE_URL,
            muted = true,
            sleeping = false,
            colorHex = accentColorFor(1)
        )
    )

    companion object {
        private const val PREFS_NAME = "multitube_prefs"
        private const val KEY_INSTANCES = "instances_json"
        private const val KEY_BG_KEEP_ALIVE = "bg_keep_alive"
        private const val KEY_GRID_MODE = "grid_mode"
        private const val KEY_CARD_HEIGHT_DP = "card_height_dp"

        private val ACCENTS = intArrayOf(
            0xFFFF4E45.toInt(), // Coral Red
            0xFF3B82F6.toInt(), // Blue
            0xFF10B981.toInt(), // Emerald
            0xFFF59E0B.toInt(), // Amber
            0xFF8B5CF6.toInt(), // Violet
            0xFFEC4899.toInt(), // Pink
            0xFF06B6D4.toInt(), // Cyan
            0xFF84CC16.toInt(), // Lime
            0xFFF97316.toInt(), // Orange
            0xFF6366F1.toInt()  // Indigo
        )

        fun accentColorFor(index: Int): Int = ACCENTS[index % ACCENTS.size]
    }
}
