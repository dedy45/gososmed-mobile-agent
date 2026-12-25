package com.gososmed.agent.hiding

import org.json.JSONArray
import org.json.JSONObject

/**
 * Representasi satu kunci setting sistem yang dipantau atau disembunyikan.
 */
data class SettingKey(
    val namespace: String,
    val name: String,
    val hiddenValue: String,
    val defaultVisibleValue: String? = null
) {
    val id: String get() = "$namespace/$name"
}

/**
 * Daftar sinyal sistem yang sering diperiksa oleh aplikasi perbankan, finansial,
 * dan platform lain untuk menolak eksekusi (pola per-app terinspirasi Shizuku-Next).
 *
 * Catatan urutan kunci pada ACCESSIBILITY:
 * Saat menyembunyikan, kosongkan `enabled_accessibility_services` dan set
 * `accessibility_enabled = 0`. Saat memulihkan, `DynamicHidingManager` memulihkan
 * `enabled_accessibility_services` terlebih dahulu sebelum `accessibility_enabled`.
 */
enum class Signal(val keys: List<SettingKey>) {
    DEVELOPER_OPTIONS(
        listOf(SettingKey("global", "development_settings_enabled", "0", defaultVisibleValue = "1"))
    ),

    USB_DEBUGGING(
        listOf(SettingKey("global", "adb_enabled", "0", defaultVisibleValue = "1"))
    ),

    WIRELESS_DEBUGGING(
        listOf(SettingKey("global", "adb_wifi_enabled", "0", defaultVisibleValue = "1"))
    ),

    ACCESSIBILITY(
        listOf(
            SettingKey("secure", "enabled_accessibility_services", "", defaultVisibleValue = null),
            SettingKey("secure", "accessibility_enabled", "0", defaultVisibleValue = "1")
        )
    )
}

/**
 * Konfigurasi persisten Anti-Deteksi per aplikasi.
 */
data class HidingConfig(
    val masterEnabled: Boolean = true,
    val rules: Map<String, Set<Signal>> = emptyMap(),
) {
    fun signalsFor(packageName: String?): Set<Signal>? {
        if (!masterEnabled || packageName.isNullOrBlank()) return null
        return rules[packageName]?.takeIf { it.isNotEmpty() }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("master_enabled", masterEnabled)
        val rulesObj = JSONObject()
        for ((pkg, signals) in rules.toSortedMap()) {
            if (signals.isEmpty()) continue
            rulesObj.put(pkg, JSONArray(signals.map { it.name }.sorted()))
        }
        put("rules", rulesObj)
    }

    companion object {
        fun fromJson(json: JSONObject, fallbackRules: Map<String, Set<Signal>>): HidingConfig {
            val master = json.optBoolean("master_enabled", true)
            val rulesObj = json.optJSONObject("rules") ?: return HidingConfig(master, fallbackRules)
            val parsed = linkedMapOf<String, Set<Signal>>()
            val keys = rulesObj.keys()
            while (keys.hasNext()) {
                val pkg = keys.next().trim()
                if (pkg.isEmpty()) continue
                val arr = rulesObj.optJSONArray(pkg) ?: continue
                val signals = linkedSetOf<Signal>()
                for (i in 0 until arr.length()) {
                    val name = arr.optString(i, "").trim()
                    Signal.values().firstOrNull { it.name == name }?.let { signals.add(it) }
                }
                if (signals.isNotEmpty()) parsed[pkg] = signals
            }
            return HidingConfig(masterEnabled = master, rules = parsed)
        }
    }
}

/**
 * Interface abstraksi penyimpanan nilai asli sebelum disembunyikan.
 */
interface HidingStore {
    fun saveOriginal(keyId: String, value: String)
    fun getOriginal(keyId: String): String?
    fun clearOriginal(keyId: String)
    fun getAllSavedKeys(): Set<String>
    fun clearAll()
}

/**
 * Penyimpanan konfigurasi aturan per-app.
 */
interface HidingConfigStore {
    fun load(defaultConfig: HidingConfig): HidingConfig
    fun save(config: HidingConfig)
}

/**
 * Implementasi in-memory untuk pengujian unit test JVM.
 */
class MemoryHidingStore : HidingStore {
    private val map = mutableMapOf<String, String>()

    override fun saveOriginal(keyId: String, value: String) {
        if (!map.containsKey(keyId)) map[keyId] = value
    }

    override fun getOriginal(keyId: String): String? = map[keyId]

    override fun clearOriginal(keyId: String) {
        map.remove(keyId)
    }

    override fun getAllSavedKeys(): Set<String> = map.keys.toSet()

    override fun clearAll() {
        map.clear()
    }
}

class MemoryHidingConfigStore(private var current: HidingConfig? = null) : HidingConfigStore {
    override fun load(defaultConfig: HidingConfig): HidingConfig = current ?: defaultConfig
    override fun save(config: HidingConfig) {
        current = config
    }
}

/**
 * Parser murni JVM untuk membaca package foreground teratas dari
 * `dumpsys activity activities` (dipakai ADB foreground watcher saat
 * Signal.ACCESSIBILITY sedang disembunyikan).
 */
object ForegroundDumpParser {
    private val RESUMED_REGEX = Regex(
        """(?:topResumedActivity|mResumedActivity|ResumedActivity|mFocusedActivity)[:=]\s*ActivityRecord\{[^}]*\s([a-zA-Z0-9._$]+)/"""
    )

    fun parseTopPackage(dumpsysOutput: String): String? {
        for (line in dumpsysOutput.lineSequence()) {
            val m = RESUMED_REGEX.find(line)
            if (m != null) {
                return m.groupValues[1].trim().takeIf { it.isNotEmpty() }
            }
        }
        return null
    }
}
