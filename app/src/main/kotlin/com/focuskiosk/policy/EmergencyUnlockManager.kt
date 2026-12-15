package com.focuskiosk.policy

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.UserManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.focuskiosk.R
import com.focuskiosk.storage.SecureStorage
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.ZoneId
import java.util.Date
import java.util.Locale

/**
 * EmergencyUnlockManager
 * ──────────────────────
 * Hardcoded, tamper-proof emergency unlock:
 *  • Maximum 1 unlock per calendar day (local date, cannot be changed or reset in UI).
 *  • Maximum 5 minutes duration (cannot be extended or configured).
 *  • Auto-relocks via setAlarmClock + backup exact alarm + cloud push + WatchdogReceiver.
 *  • User can also tap "I'm Done — Lock Now" early.
 */
object EmergencyUnlockManager {

    private const val TAG = "EmergencyUnlock"
    private const val CHANNEL_ID = "focus_emergency_unlock_channel"
    private const val NOTIF_ID = 2009
    private const val REQUEST_CODE_END = 3091
    private const val REQUEST_CODE_BACKUP = 3092

    const val ACTION_EMERGENCY_UNLOCK_END = "com.focuskiosk.policy.ACTION_EMERGENCY_UNLOCK_END"

    /** Fixed, unchangeable duration for daily emergency unlock: 5 minutes. */
    const val DURATION_MS = 5 * 60_000L

    /** One-time 15-minute verification unlock granted on upgrade to v1.10.1. */
    const val ONE_TIME_GRANT_ID = "v1.10.1-telegram-15m"
    const val ONE_TIME_GRANT_DURATION_MS = 15 * 60_000L
    private const val OTA_GRANT_PREFS = "focuskiosk_ota_grants"

    /** Pure date key helper for deterministic daily cap checks and unit testing. */
    fun todayKey(nowMs: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): String =
        Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate().toString()

    fun isUsedToday(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean =
        SecureStorage.getString(context, SecureStorage.KEY_EMERGENCY_UNLOCK_LAST_DAY, "") == todayKey(nowMs)

    fun isActive(context: Context): Boolean =
        SecureStorage.getBoolean(context, SecureStorage.KEY_EMERGENCY_UNLOCK_ACTIVE, false)

    fun endTimeMs(context: Context): Long =
        SecureStorage.getLong(context, SecureStorage.KEY_EMERGENCY_UNLOCK_END_MS, 0L)

    fun canUseToday(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (!SecureStorage.isLockActive(context)) return false
        if (WorkWindowScheduler.isWindowActive(context)) return false
        if (isActive(context)) return false
        return !isUsedToday(context, nowMs)
    }

    /**
     * Activates today's single 5-minute emergency unlock.
     * Returns true if activated, false if unavailable or already used today.
     */
    @Synchronized
    fun start(context: Context): Boolean {
        val appContext = context.applicationContext
        val now = System.currentTimeMillis()
        if (!canUseToday(appContext, now)) {
            Log.w(TAG, "Emergency unlock refused (usedToday=${isUsedToday(appContext, now)}, active=${isActive(appContext)})")
            return false
        }

        val lockEnd = SecureStorage.getUnlockTimestampMs(appContext)
        val rawEnd = now + DURATION_MS
        val endMs = if (lockEnd in 1 until rawEnd) lockEnd else rawEnd

        // Record daily usage & active state FIRST so a crash can never grant a second unlock.
        SecureStorage.putString(appContext, SecureStorage.KEY_EMERGENCY_UNLOCK_LAST_DAY, todayKey(now))
        SecureStorage.putBoolean(appContext, SecureStorage.KEY_EMERGENCY_UNLOCK_ACTIVE, true)
        SecureStorage.putLong(appContext, SecureStorage.KEY_EMERGENCY_UNLOCK_END_MS, endMs)

        // Arm exact relock alarm + backup + cloud push wake-up BEFORE unlocking apps.
        scheduleEndAlarm(appContext, endMs)
        com.focuskiosk.cloud.FkCloud.report(appContext)

        unlockAllApps(appContext)
        PolicyEnforcer.unblockAppInstalls(appContext)
        PolicyEnforcer.clearWebFiltering(appContext)
        PolicyEnforcer.restoreNotifications(appContext, SecureStorage.getBlockedPackages(appContext).toList())

        showNotification(
            appContext,
            "Emergency Unlock Active (5 min)",
            "All apps unlocked until ${fmt(endMs)}. Focus Lock returns automatically.",
            ongoing = true
        )
        Log.i(TAG, "Emergency unlock started — auto-relock at ${fmt(endMs)}")
        return true
    }

    /**
     * One-time temporary unlock granted by a specific OTA release (e.g. v1.10.1 for Telegram OTP).
     * Preserves the active Focus Lock schedule and 24/7 Adult Shield, unlocks apps for [durationMs],
     * and auto-relocks via AlarmManager + backup alarm + cloud push + WatchdogReceiver.
     * Never triggers more than once per [grantId].
     */
    @Synchronized
    fun startOneTimeGrant(
        context: Context,
        grantId: String = ONE_TIME_GRANT_ID,
        durationMs: Long = ONE_TIME_GRANT_DURATION_MS
    ): Boolean {
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(OTA_GRANT_PREFS, Context.MODE_PRIVATE)
        if (prefs.getString("last_grant_id", null) == grantId) return false
        if (!SecureStorage.isLockActive(appContext)) return false
        if (WorkWindowScheduler.isWindowActive(appContext)) return false

        val now = System.currentTimeMillis()
        val lockEnd = SecureStorage.getUnlockTimestampMs(appContext)
        val rawEnd = now + durationMs
        val endMs = if (lockEnd in 1 until rawEnd) lockEnd else rawEnd

        // Persist grant consumption & active unlock state FIRST so it can never re-trigger.
        prefs.edit().putString("last_grant_id", grantId).commit()
        SecureStorage.putBoolean(appContext, SecureStorage.KEY_EMERGENCY_UNLOCK_ACTIVE, true)
        SecureStorage.putLong(appContext, SecureStorage.KEY_EMERGENCY_UNLOCK_END_MS, endMs)

        scheduleEndAlarm(appContext, endMs)
        com.focuskiosk.cloud.FkCloud.report(appContext)

        unlockAllApps(appContext)
        PolicyEnforcer.unblockAppInstalls(appContext)
        PolicyEnforcer.clearWebFiltering(appContext)
        PolicyEnforcer.restoreNotifications(appContext, SecureStorage.getBlockedPackages(appContext).toList())

        val mins = (durationMs / 60_000L).coerceAtLeast(1L)
        showNotification(
            appContext,
            "Temporary Unlock Active ($mins min)",
            "Apps unlocked until ${fmt(endMs)}. Focus Lock returns automatically.",
            ongoing = true
        )
        Log.i(TAG, "One-time OTA grant '$grantId' started — auto-relock at ${fmt(endMs)}")
        return true
    }

    /** Ends the emergency unlock and immediately re-applies Focus Lock. */
    @Synchronized
    fun end(context: Context, manual: Boolean = false) {
        val appContext = context.applicationContext
        val wasActive = isActive(appContext)
        SecureStorage.putBoolean(appContext, SecureStorage.KEY_EMERGENCY_UNLOCK_ACTIVE, false)
        SecureStorage.putLong(appContext, SecureStorage.KEY_EMERGENCY_UNLOCK_END_MS, 0L)
        cancelEndAlarm(appContext)
        cancelNotification(appContext)

        if (!wasActive) return
        if (!SecureStorage.isLockActive(appContext)) return
        if (WorkWindowScheduler.isWindowActive(appContext)) return

        Log.i(TAG, "Emergency unlock ended (manual=$manual) — re-applying Focus Lock.")
        PolicyEnforcer.activateFocusLock(appContext)
        com.focuskiosk.cloud.FkCloud.report(appContext)

        showNotification(
            appContext,
            "Focus Lock Restored",
            if (manual) "Temporary unlock ended early." else "Time is up — Focus Lock is back on.",
            ongoing = false
        )
    }

    /** Idempotent sync called on screen wake, boot, cloud push, and UI tick. */
    fun checkAndSync(context: Context) {
        val appContext = context.applicationContext
        if (!isActive(appContext)) return
        val endMs = endTimeMs(appContext)
        if (!SecureStorage.isLockActive(appContext)) {
            resetActiveOnly(appContext)
            return
        }
        if (endMs <= 0L || System.currentTimeMillis() >= endMs) {
            end(appContext, manual = false)
        }
    }

    /** Clears active state/alarms when the main Focus Lock expires; preserves daily usage record. */
    fun resetActiveOnly(context: Context) {
        val appContext = context.applicationContext
        SecureStorage.putBoolean(appContext, SecureStorage.KEY_EMERGENCY_UNLOCK_ACTIVE, false)
        SecureStorage.putLong(appContext, SecureStorage.KEY_EMERGENCY_UNLOCK_END_MS, 0L)
        cancelEndAlarm(appContext)
        cancelNotification(appContext)
    }

    private fun unlockAllApps(context: Context) {
        val pm = context.packageManager
        val flags = PackageManager.MATCH_UNINSTALLED_PACKAGES or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) PackageManager.MATCH_DISABLED_COMPONENTS else 0
        val installed = runCatching { pm.getInstalledApplications(flags).map { it.packageName } }.getOrElse { emptyList() }
        val blocked = SecureStorage.getBlockedPackages(context)
        val packages = (blocked.toList() + installed + context.packageName).distinct()
        PolicyEnforcer.unsuspendPackagesRobust(context, blocked.toTypedArray())
        PolicyEnforcer.unsuspendPackagesRobust(context, packages.toTypedArray())
        blocked.forEach { PolicyEnforcer.unhideApplication(context, it) }
        packages.filter { it !in blocked }.forEach { PolicyEnforcer.unhideApplication(context, it) }
    }

    private fun endPendingIntent(context: Context, requestCode: Int): PendingIntent =
        PendingIntent.getBroadcast(
            context, requestCode,
            Intent(context, EmergencyUnlockReceiver::class.java).setAction(ACTION_EMERGENCY_UNLOCK_END),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun scheduleEndAlarm(context: Context, triggerMs: Long) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val op = endPendingIntent(context, REQUEST_CODE_END)
        runCatching {
            val show = PendingIntent.getActivity(
                context, REQUEST_CODE_END + 100,
                Intent(context, com.focuskiosk.MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            am.setAlarmClock(AlarmManager.AlarmClockInfo(triggerMs, show), op)
        }.onFailure {
            runCatching { am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMs, op) }
        }
        // Backup 30 seconds later in case the first alarm is delayed by OEM battery saver
        runCatching {
            am.setExactAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                triggerMs + 30_000L,
                endPendingIntent(context, REQUEST_CODE_BACKUP)
            )
        }
    }

    private fun cancelEndAlarm(context: Context) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        runCatching { am.cancel(endPendingIntent(context, REQUEST_CODE_END)) }
        runCatching { am.cancel(endPendingIntent(context, REQUEST_CODE_BACKUP)) }
    }

    private fun showNotification(context: Context, title: String, text: String, ongoing: Boolean) {
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "Emergency Unlock", NotificationManager.IMPORTANCE_HIGH)
                )
            }
            val openApp = PendingIntent.getActivity(
                context, 0,
                Intent(context, com.focuskiosk.MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_shield)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(openApp)
                .setOngoing(ongoing)
                .setAutoCancel(!ongoing)
                .build()
            nm.notify(NOTIF_ID, notif)
        }
    }

    private fun cancelNotification(context: Context) {
        runCatching {
            (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(NOTIF_ID)
        }
    }

    private fun fmt(ms: Long) = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date(ms))
}

class EmergencyUnlockReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val um = context.getSystemService(Context.USER_SERVICE) as? UserManager
        if (um != null && !um.isUserUnlocked) return
        val pending = goAsync()
        val appContext = context.applicationContext
        Thread {
            try {
                EmergencyUnlockManager.checkAndSync(appContext)
            } catch (e: Exception) {
                Log.e("EmergencyUnlockReceiver", "Relock failed: ${e.message}", e)
            } finally {
                pending.finish()
            }
        }.start()
    }
}
