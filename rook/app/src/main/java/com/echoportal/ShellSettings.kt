package com.echoportal

import android.content.SharedPreferences
import android.os.Build

/** Persisted shell preferences (thin wrapper so faces/shell never touch SharedPreferences directly). */
class ShellSettings(private val p: SharedPreferences) {
    /** Stable per-device id, generated once and reused across restarts/reinstalls. */
    val deviceId: String
        get() {
            val saved = p.getString("device_id", "") ?: ""
            if (saved.isNotEmpty()) return saved
            val generated = java.util.UUID.randomUUID().toString()
            p.edit().putString("device_id", generated).apply()
            return generated
        }

    /** Human-readable label for this Spot; falls back to the hardware model. */
    var deviceName: String
        get() = (p.getString("device_name", "") ?: "").ifEmpty { Build.MODEL }
        set(v) = p.edit().putString("device_name", v.trim()).apply()

    var server: String
        get() = p.getString("server", "") ?: ""
        set(v) = p.edit().putString("server", v).apply()

    /** Media/API base for the same PC, e.g. `http://192.168.0.147:8766`. Null if the server is unset. */
    val mediaBase: String?
        get() {
            val s = server.trim()
            if (s.isEmpty()) return null
            return try {
                val uri = java.net.URI(if (s.contains("://")) s else "ws://$s")
                uri.host?.let { "http://$it:8766" }
            } catch (_: Exception) { null }
        }

    /** Shared token for the PC hub/API; empty means the PC trusts the LAN. */
    var apiToken: String
        get() = p.getString("api_token", "") ?: ""
        set(v) = p.edit().putString("api_token", v).apply()

    /** File inside the PC's media/ folder that the Video Clock loops. */
    var videoClip: String
        get() = p.getString("video_clip", "fireplace.mp4") ?: "fireplace.mp4"
        set(v) = p.edit().putString("video_clip", v).apply()

    var lastFace: String
        get() = p.getString("last_face", "clock") ?: "clock"
        set(v) = p.edit().putString("last_face", v).apply()
    var brightness: Float
        get() = p.getFloat("brightness", 0.8f)
        set(v) = p.edit().putFloat("brightness", v).apply()
    var ambientBrightness: Float
        get() = p.getFloat("ambient_brightness", 0.06f)
        set(v) = p.edit().putFloat("ambient_brightness", v).apply()
    var ambientEnabled: Boolean
        get() = p.getBoolean("ambient_enabled", true)
        set(v) = p.edit().putBoolean("ambient_enabled", v).apply()
    var idleMinutes: Int
        get() = p.getInt("idle_minutes", 10)
        set(v) = p.edit().putInt("idle_minutes", v).apply()
    var nightMode: Boolean
        get() = p.getBoolean("night_mode", true)
        set(v) = p.edit().putBoolean("night_mode", v).apply()
    var nightStart: Int
        get() = p.getInt("night_start", 23)
        set(v) = p.edit().putInt("night_start", v).apply()
    var nightEnd: Int
        get() = p.getInt("night_end", 7)
        set(v) = p.edit().putInt("night_end", v).apply()
    var sleepEnabled: Boolean
        get() = p.getBoolean("sleep_enabled", true)
        set(v) = p.edit().putBoolean("sleep_enabled", v).apply()
    var alwaysOn: Boolean        // keep the panel lit and un-dimmed while the PC agent is connected
        get() = p.getBoolean("always_on", true)
        set(v) = p.edit().putBoolean("always_on", v).apply()
    var wakeWord: Boolean        // listen for "Jarvis" on-device with offline OpenWakeWord models
        get() = p.getBoolean("wake_word", false)
        set(v) = p.edit().putBoolean("wake_word", v).apply()
    var sleepStart: Int          // legacy hour picker, kept for old preferences
        get() = p.getInt("sleep_start", 20)
        set(v) = p.edit().putInt("sleep_start", v).apply()
    var sleepEnd: Int            // legacy hour picker, kept for old preferences
        get() = p.getInt("sleep_end", 7)
        set(v) = p.edit().putInt("sleep_end", v).apply()

    // Minute-of-day windows. The installer still writes the legacy hour-only keys, so a missing
    // minute preference inherits 20:00-07:00 instead of silently falling back to a different
    // schedule. This was the reason the visible 20:00-07:00 setting had no effect.
    private val legacySleepStart get() = p.getInt("sleep_start", 20).coerceIn(0, 23) * 60
    private val legacySleepEnd get() = p.getInt("sleep_end", 7).coerceIn(0, 23) * 60
    private fun minuteOrLegacy(key: String, legacy: Int): Int =
        (if (p.contains(key)) p.getInt(key, legacy) else legacy).coerceIn(0, 1439)

    var sleepWeekdayStart: Int
        get() = minuteOrLegacy("sleep_weekday_start", legacySleepStart)
        set(v) = p.edit().putInt("sleep_weekday_start", v).apply()
    var sleepWeekdayEnd: Int
        get() = minuteOrLegacy("sleep_weekday_end", legacySleepEnd)
        set(v) = p.edit().putInt("sleep_weekday_end", v).apply()
    var sleepWeekendStart: Int
        get() = minuteOrLegacy("sleep_weekend_start", legacySleepStart)
        set(v) = p.edit().putInt("sleep_weekend_start", v).apply()
    var sleepWeekendEnd: Int
        get() = minuteOrLegacy("sleep_weekend_end", legacySleepEnd)
        set(v) = p.edit().putInt("sleep_weekend_end", v).apply()

    // Optional weekday morning override. It starts and ends at the sleep end time by default, so
    // it is disabled unless a preference explicitly asks for it. Older installs that set
    // 07:30-09:15 keep that behaviour.
    var awakeWeekdayStart: Int
        get() = minuteOrLegacy("awake_weekday_start", legacySleepEnd)
        set(v) = p.edit().putInt("awake_weekday_start", v).apply()
    var awakeWeekdayEnd: Int
        get() = minuteOrLegacy("awake_weekday_end", legacySleepEnd)
        set(v) = p.edit().putInt("awake_weekday_end", v).apply()
    var bgMode: String           // Background.BLACK / COLOR / SKY / IMAGE
        get() = p.getString("bg_mode", "black") ?: "black"
        set(v) = p.edit().putString("bg_mode", v).apply()
    var bgColor: Int
        get() = p.getInt("bg_color", 0xFF0B1E3A.toInt())
        set(v) = p.edit().putInt("bg_color", v).apply()
    var clockStyle: Int
        get() = p.getInt("clock_style", 0)
        set(v) = p.edit().putInt("clock_style", v).apply()
    var calDx: Float
        get() = p.getFloat("cal_dx", -2f)
        set(v) = p.edit().putFloat("cal_dx", v).apply()
    var calDy: Float
        get() = p.getFloat("cal_dy", 26f)
        set(v) = p.edit().putFloat("cal_dy", v).apply()
    var calScale: Float
        get() = p.getFloat("cal_scale", 1.07f)
        set(v) = p.edit().putFloat("cal_scale", v).apply()
}
