package com.focuskiosk.storage

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * SecureStorage
 * ─────────────
 * Encrypted key/value store backed by EncryptedSharedPreferences.
 *
 * Security properties:
 *  • The MasterKey is an AES-256-GCM key stored in the Android Keystore
 *    hardware security module (TEE). It never leaves the TEE.
 *  • Both preference keys and values are encrypted at rest using AES-256-SIV
 *    (deterministic, for keys) and AES-256-GCM (randomised, for values).
 *  • Factory-resetting the device destroys the Keystore, making all stored
 *    data permanently inaccessible — this is intentional; it prevents the
 *    lock being bypassed via backup restore.
 *  • Singleton is initialised lazily and protected by double-checked locking.
 */
object SecureStorage {

    private const val PREFS_FILE = "focus_kiosk_secure_prefs"

    // ── Key constants ────────────────────────────────────────────────────────
    const val KEY_UNLOCK_TIMESTAMP_MS = "unlock_timestamp_ms"
    const val KEY_WHITELIST_PACKAGES   = "whitelist_packages"
    const val KEY_BLOCKED_PACKAGES     = "blocked_packages"
    const val KEY_LOCK_ACTIVE          = "lock_active"
    const val KEY_BLOCK_FACTORY_RESET  = "block_factory_reset"
    const val KEY_BLOCK_USB_DEBUGGING  = "block_usb_debugging"
    const val KEY_VPN_ENABLED          = "vpn_enabled"
    const val KEY_FINANCIAL_PACKAGES   = "financial_packages"
    const val KEY_SETUP_COMPLETE       = "setup_complete"

    // ── Scheduled Work / Video Upload Window Constants ──────────────────────
    const val KEY_WORK_WINDOW_ENABLED       = "work_window_enabled"
    const val KEY_WORK_WINDOW_INTERVAL_DAYS = "work_window_interval_days" // 1 = Daily, 2 = Every 2 Days, 3 = Every 3 Days
    const val KEY_WORK_WINDOW_START_HOUR    = "work_window_start_hour"    // 0..23
    const val KEY_WORK_WINDOW_START_MINUTE  = "work_window_start_minute"  // 0..59
    const val KEY_WORK_WINDOW_DURATION_MINS = "work_window_duration_mins" // e.g. 60
    const val KEY_WORK_WINDOW_PACKAGES      = "work_window_packages"      // Selected apps for upload window
    /** Bump the suffix only in a release that should wipe locks once on install. */
    const val KEY_CLEAN_SLATE_DONE          = "reset_v171_clean_slate"
    const val KEY_WORK_WINDOW_ACTIVE        = "work_window_active"        // Currently inside unlocked window
    const val KEY_WORK_WINDOW_ANCHOR_MS     = "work_window_anchor_ms"     // Epoch anchor for multi-day calculation
    const val KEY_NEXT_WINDOW_START_MS      = "next_window_start_ms"
    const val KEY_NEXT_WINDOW_END_MS        = "next_window_end_ms"
    const val KEY_WORK_WINDOW_CYCLE_ID      = "work_window_cycle_id"      // Unique cycle key (e.g. "2026-10-27-20") to prevent repeat unlocks
    const val KEY_RESET_APPLIED_V144        = "reset_applied_v144"        // Force reset flag for v1.4.4 clean slate
    const val KEY_ACTIVE_WINDOW_START_MS    = "active_window_start_ms"    // Start of the window that is open right now
    const val KEY_LOCK_START_MS             = "lock_start_ms"             // When the current focus lock began
    const val KEY_LAST_DURATION_MINS        = "last_duration_mins"        // Last lock duration chosen in the UI

    // ── Emergency Unlock (hardcoded: max 1/day, max 5 minutes) ──────────────
    const val KEY_EMERGENCY_UNLOCK_ACTIVE   = "emergency_unlock_active"
    const val KEY_EMERGENCY_UNLOCK_END_MS   = "emergency_unlock_end_ms"
    const val KEY_EMERGENCY_UNLOCK_LAST_DAY = "emergency_unlock_last_day" // YYYY-MM-DD local date

    // ── Antigravity-Only Play Store Install Gate (max 10 min, auto-closes on install) ─
    const val KEY_ANTIGRAVITY_GATE_END_MS   = "antigravity_gate_end_ms"

    // ── Temporary 24h Full Deactivation (suspends all locks, filters, and restrictions) ─
    const val KEY_FULL_DEACTIVATION_ACTIVE  = "full_deactivation_active"
    const val KEY_FULL_DEACTIVATION_END_MS  = "full_deactivation_end_ms"

    // ── Dynamically Discovered Browser Packages (persisted so hidden browsers stay blocked) ─
    const val KEY_DISCOVERED_BROWSERS       = "discovered_browser_packages"

    // ── Permanent OS-Level Notification Mute (survives Focus Lock & reboot) ─
    const val KEY_PERM_MUTED_NOTIF_APPS     = "perm_muted_notif_apps"
    // ─────────────────────────────────────────────────────────────────────────

    // ── Legacy (pre-1.5) alarm keys — alarms now live in alarm.AlarmStore ──────
    const val KEY_ALARM_ENABLED            = "alarm_enabled"
    const val KEY_ALARM_HOUR               = "alarm_hour"               // 0..23, default 6
    const val KEY_ALARM_MINUTE             = "alarm_minute"             // 0..59, default 30
    const val KEY_ALARM_USER_ID            = "alarm_user_id"            // default "jisan"
    const val KEY_ALARM_PASSWORD           = "alarm_password"           // default "1234"
    const val KEY_NEXT_ALARM_TIMESTAMP_MS  = "next_alarm_timestamp_ms"
    const val KEY_ALARM_RINGING            = "alarm_ringing"
    const val KEY_MULTI_ALARMS_JSON        = "multi_alarms_json"        // JSON list of AlarmItems
    const val KEY_SAVED_APP_PRESETS_JSON   = "saved_app_presets_json"   // JSON map of presetName -> packageSet
    // ─────────────────────────────────────────────────────────────────────────

    @Volatile private var instance: SharedPreferences? = null

    private fun getPrefs(context: Context): SharedPreferences =
        instance ?: synchronized(this) {
            instance ?: buildPrefs(context).also { instance = it }
        }

    private fun buildPrefs(context: Context): SharedPreferences {
        // Build the hardware-backed AES-256-GCM master key.
        val masterKey = MasterKey.Builder(context.applicationContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()

        return EncryptedSharedPreferences.create(
            context.applicationContext,
            PREFS_FILE,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    // ── Primitive accessors ───────────────────────────────────────────────────

    fun putLong(context: Context, key: String, value: Long) =
        getPrefs(context).edit().putLong(key, value).apply()

    fun getLong(context: Context, key: String, default: Long = 0L): Long =
        getPrefs(context).getLong(key, default)

    fun putBoolean(context: Context, key: String, value: Boolean) =
        getPrefs(context).edit().putBoolean(key, value).apply()

    fun getBoolean(context: Context, key: String, default: Boolean = false): Boolean =
        getPrefs(context).getBoolean(key, default)

    fun putInt(context: Context, key: String, value: Int) =
        getPrefs(context).edit().putInt(key, value).apply()

    fun getInt(context: Context, key: String, default: Int = 0): Int =
        getPrefs(context).getInt(key, default)

    fun putString(context: Context, key: String, value: String) =
        getPrefs(context).edit().putString(key, value).apply()

    fun getString(context: Context, key: String, default: String = ""): String =
        getPrefs(context).getString(key, default) ?: default

    /**
     * Persists a package-name set as a pipe-delimited sorted string.
     * We avoid SharedPreferences StringSet because its ordering is undefined
     * and it cannot be encrypted key-by-key with AES-256-SIV reliably.
     */
    fun putPackageSet(context: Context, key: String, packages: Set<String>) =
        putString(context, key, packages.sorted().joinToString("|"))

    fun getPackageSet(context: Context, key: String): Set<String> {
        val raw = getString(context, key)
        return if (raw.isBlank()) emptySet() else raw.split("|").toSet()
    }

    // ── Convenience helpers ───────────────────────────────────────────────────

    fun isLockActive(context: Context): Boolean =
        getBoolean(context, KEY_LOCK_ACTIVE)

    fun setBlockedPackages(context: Context, packages: Set<String>) =
        putPackageSet(context, KEY_BLOCKED_PACKAGES, packages)

    fun getBlockedPackages(context: Context): Set<String> =
        getPackageSet(context, KEY_BLOCKED_PACKAGES)

    fun getUnlockTimestampMs(context: Context): Long =
        getLong(context, KEY_UNLOCK_TIMESTAMP_MS)

    fun isUnlockTimePassed(context: Context): Boolean =
        System.currentTimeMillis() >= getUnlockTimestampMs(context)

    fun setSetupCompleted(context: Context, completed: Boolean) =
        putBoolean(context, KEY_SETUP_COMPLETE, completed)

    fun isSetupCompleted(context: Context): Boolean =
        getBoolean(context, KEY_SETUP_COMPLETE, false)
}
