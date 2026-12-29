package com.focuskiosk.policy

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.UserManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.focuskiosk.R
import com.focuskiosk.admin.FocusDeviceAdminReceiver
import com.focuskiosk.media.RealtimeMediaObserverService
import com.focuskiosk.storage.SecureStorage
import com.focuskiosk.updater.MediaPurgeWorker
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * FullDeactivationManager
 * ───────────────────────
 * Temporarily suspends ALL FocusKiosk locks, blocks, filters, user restrictions,
 * Private DNS rules, and background enforcement for a bounded duration (default 24 hours),
 * then automatically re-enables normal FocusKiosk protection when the timer expires.
 */
object FullDeactivationManager {

    private const val TAG = "FullDeactivation"
    private const val CHANNEL_ID = "focus_full_deactivation_channel"
    private const val NOTIF_ID = 2015
    private const val REQUEST_CODE_END = 3191
    private const val REQUEST_CODE_BACKUP = 3192
    private const val WORK_NAME = "FocusKiosk_FullDeactivationEnd"
    private const val OTA_GRANT_PREFS = "focuskiosk_ota_grants"

    const val ACTION_FULL_DEACTIVATION_END = "com.focuskiosk.policy.ACTION_FULL_DEACTIVATION_END"
    const val DURATION_MS = 24 * 60 * 60_000L
    const val PERMANENT_END_MS = Long.MAX_VALUE
    const val ONE_TIME_GRANT_ID = "v1.10.9-permanent-full-unlock"

    fun isActive(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        val active = SecureStorage.getBoolean(context, SecureStorage.KEY_FULL_DEACTIVATION_ACTIVE, false)
        if (!active) return false
        val endMs = endTimeMs(context)
        return endMs == PERMANENT_END_MS || endMs > nowMs
    }

    fun isPermanent(context: Context): Boolean =
        isActive(context) && endTimeMs(context) == PERMANENT_END_MS

    fun endTimeMs(context: Context): Long =
        SecureStorage.getLong(context, SecureStorage.KEY_FULL_DEACTIVATION_END_MS, 0L)

    /**
     * One-time permanent full unlock triggered on upgrade to v1.10.9.
     * Idempotent: guarded by a persisted grant ID so it runs automatically once on upgrade.
     */
    @Synchronized
    fun startOneTimeGrant(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(OTA_GRANT_PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(ONE_TIME_GRANT_ID, false)) {
            return false
        }
        prefs.edit().putBoolean(ONE_TIME_GRANT_ID, true).commit()
        Log.i(TAG, "Granting permanent full phone unlock ($ONE_TIME_GRANT_ID).")
        activatePermanent(appContext)
        return true
    }

    /**
     * Checks whether an active deactivation has expired; if so, restores protection.
     * Permanent unlock (PERMANENT_END_MS) never expires.
     */
    @Synchronized
    fun checkAndSync(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        val appContext = context.applicationContext
        val active = SecureStorage.getBoolean(appContext, SecureStorage.KEY_FULL_DEACTIVATION_ACTIVE, false)
        if (!active) return false
        val endMs = endTimeMs(appContext)
        if (endMs == PERMANENT_END_MS) {
            return true
        }
        if (endMs <= nowMs) {
            Log.i(TAG, "Timed full deactivation expired (endMs=$endMs <= now=$nowMs). Restoring protection.")
            deactivateAndRestoreProtection(appContext)
            return false
        }
        return true
    }

    @Synchronized
    fun activatePermanent(context: Context) {
        val appContext = context.applicationContext

        SecureStorage.putBoolean(appContext, SecureStorage.KEY_FULL_DEACTIVATION_ACTIVE, true)
        SecureStorage.putLong(appContext, SecureStorage.KEY_FULL_DEACTIVATION_END_MS, PERMANENT_END_MS)

        // Cancel any previous timed expiry alarm/worker from v1.10.8
        cancelEndAlarm(appContext)

        // Stop background enforcement services & local DNS VPN
        runCatching { appContext.stopService(Intent(appContext, RealtimeMediaObserverService::class.java)) }
        runCatching {
            val stopVpn = Intent(appContext, com.focuskiosk.vpn.FocusVpnService::class.java).apply {
                action = com.focuskiosk.vpn.FocusVpnService.ACTION_STOP
            }
            appContext.startService(stopVpn)
            appContext.stopService(Intent(appContext, com.focuskiosk.vpn.FocusVpnService::class.java))
        }
        runCatching { WorkManager.getInstance(appContext).cancelUniqueWork(MediaPurgeWorker.WORK_NAME) }

        // Restore all apps (including previously blocked browsers/YT Music/Play Store) & clear lock state
        KioskRestoreManager.restoreAllApps(appContext, launchMain = false)

        // Explicitly clear all OS-level Device Owner restrictions, DNS pins, and browser policies
        clearAllDeviceOwnerRestrictions(appContext)

        showPermanentUnlockNotification(appContext)
        Log.i(TAG, "FocusKiosk permanently unlocked — all websites, browsers, apps, and restrictions cleared.")
    }

    @Suppress("DEPRECATION")
    @Synchronized
    fun removeDeviceOwner(context: Context): Boolean {
        val appContext = context.applicationContext
        activatePermanent(appContext)
        val dpm = appContext.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return false
        if (!dpm.isDeviceOwnerApp(appContext.packageName)) return false
        return runCatching {
            dpm.clearDeviceOwnerApp(appContext.packageName)
            Log.i(TAG, "Device Owner cleared for ${appContext.packageName}.")
            true
        }.getOrElse {
            Log.e(TAG, "Failed to clear Device Owner: ${it.message}", it)
            false
        }
    }

    @Synchronized
    fun activate(
        context: Context,
        durationMs: Long = DURATION_MS,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val appContext = context.applicationContext
        val endMs = nowMs + durationMs

        SecureStorage.putBoolean(appContext, SecureStorage.KEY_FULL_DEACTIVATION_ACTIVE, true)
        SecureStorage.putLong(appContext, SecureStorage.KEY_FULL_DEACTIVATION_END_MS, endMs)

        scheduleEndAlarm(appContext, endMs)

        // Stop background enforcement services
        runCatching { appContext.stopService(Intent(appContext, RealtimeMediaObserverService::class.java)) }
        runCatching { WorkManager.getInstance(appContext).cancelUniqueWork(MediaPurgeWorker.WORK_NAME) }

        // Restore all apps (including permanently blocked browsers/YT Music/Play Store) & clear lock state
        KioskRestoreManager.restoreAllApps(appContext, launchMain = false)

        // Explicitly clear any remaining OS-level Device Owner restrictions, DNS pins, and browser policies
        clearAllDeviceOwnerRestrictions(appContext)

        showNotification(appContext, endMs)
        Log.i(TAG, "FocusKiosk fully deactivated until ${SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(endMs))}.")
    }

    @Synchronized
    fun deactivateAndRestoreProtection(context: Context) {
        val appContext = context.applicationContext
        SecureStorage.putBoolean(appContext, SecureStorage.KEY_FULL_DEACTIVATION_ACTIVE, false)
        SecureStorage.putLong(appContext, SecureStorage.KEY_FULL_DEACTIVATION_END_MS, 0L)

        cancelEndAlarm(appContext)
        cancelNotification(appContext)

        // Re-assert normal 24/7 FocusKiosk protections
        PolicyEnforcer.enforcePermanentlyBlockedApps(appContext)
        PolicyEnforcer.enforcePermanentAdultShield(appContext)
        PolicyEnforcer.syncInstallRestriction(appContext)
        RealtimeMediaObserverService.start(appContext)
        MediaPurgeWorker.schedule(appContext)
        EngineGuardian.kick(appContext)
        Log.i(TAG, "FocusKiosk protection re-enabled after full deactivation.")
    }

    private fun clearAllDeviceOwnerRestrictions(context: Context) {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return
        if (!dpm.isDeviceOwnerApp(context.packageName)) return
        val admin = FocusDeviceAdminReceiver.getComponentName(context)

        // 1. Clear all user restrictions
        val restrictionsToClear = listOfNotNull(
            UserManager.DISALLOW_INSTALL_APPS,
            UserManager.DISALLOW_UNINSTALL_APPS,
            UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES,
            UserManager.DISALLOW_DEBUGGING_FEATURES,
            UserManager.DISALLOW_FACTORY_RESET,
            UserManager.DISALLOW_SAFE_BOOT,
            UserManager.DISALLOW_ADD_USER,
            UserManager.DISALLOW_APPS_CONTROL,
            UserManager.DISALLOW_MODIFY_ACCOUNTS,
            UserManager.DISALLOW_CONFIG_VPN,
            UserManager.DISALLOW_CONFIG_WIFI,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) UserManager.DISALLOW_CONFIG_PRIVATE_DNS else null
        )
        restrictionsToClear.forEach { restriction ->
            runCatching { dpm.clearUserRestriction(admin, restriction) }
        }
        runCatching { dpm.setUninstallBlocked(admin, context.packageName, false) }
        runCatching { dpm.setAlwaysOnVpnPackage(admin, null, false) }

        // 2. Clear managed browser restrictions (URLBlocklist, SafeSearch, Incognito lock)
        PolicyEnforcer.MANAGED_BROWSERS.forEach { pkg ->
            runCatching { dpm.setApplicationRestrictions(admin, pkg, Bundle()) }
        }

        // 3. Clear persistent preferred activities (deep-link blackholes + launcher overrides)
        runCatching { dpm.clearPackagePersistentPreferredActivities(admin, context.packageName) }

        // 4. Reset Private DNS to automatic/opportunistic
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                dpm.setGlobalPrivateDnsModeOpportunistic(admin)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                dpm.setGlobalSetting(admin, "private_dns_mode", "opportunistic")
                dpm.setGlobalSetting(admin, "private_dns_specifier", "")
            }
            Unit
        }

        // 5. Ensure all installed & permanently-blocked packages are unhidden, unsuspended, and unmuted
        val flags = PackageManager.MATCH_UNINSTALLED_PACKAGES or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) PackageManager.MATCH_DISABLED_COMPONENTS else 0
        val installed = runCatching { context.packageManager.getInstalledApplications(flags).map { it.packageName } }
            .getOrDefault(emptyList())
        val allPackages = (installed + PolicyEnforcer.getPermanentlyBlockedPackages(context) + "com.android.vending")
            .distinct()
        runCatching { dpm.setPackagesSuspended(admin, allPackages.toTypedArray(), false) }
        allPackages.forEach { pkg ->
            runCatching { dpm.setApplicationHidden(admin, pkg, false) }
        }
        PolicyEnforcer.restoreNotifications(context, allPackages)

        // 6. Ensure Accessibility / IMEs unrestricted
        runCatching { dpm.setPermittedAccessibilityServices(admin, null) }
        runCatching { dpm.setPermittedInputMethods(admin, null) }
    }

    private fun scheduleEndAlarm(context: Context, endMs: Long) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        if (am != null) {
            val intent = Intent(context, FullDeactivationReceiver::class.java).apply {
                action = ACTION_FULL_DEACTIVATION_END
            }
            val pi = PendingIntent.getBroadcast(
                context,
                REQUEST_CODE_END,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val backupPi = PendingIntent.getBroadcast(
                context,
                REQUEST_CODE_BACKUP,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, endMs, pi)
                } else {
                    am.setExact(AlarmManager.RTC_WAKEUP, endMs, pi)
                }
            }
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, endMs + 15_000L, backupPi)
                }
            }
        }

        val delayMs = (endMs - System.currentTimeMillis()).coerceAtLeast(1_000L)
        val work = OneTimeWorkRequestBuilder<FullDeactivationEndWorker>()
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            work
        )
    }

    private fun cancelEndAlarm(context: Context) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        if (am != null) {
            val intent = Intent(context, FullDeactivationReceiver::class.java).apply {
                action = ACTION_FULL_DEACTIVATION_END
            }
            listOf(REQUEST_CODE_END, REQUEST_CODE_BACKUP).forEach { req ->
                val pi = PendingIntent.getBroadcast(
                    context,
                    req,
                    intent,
                    PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
                )
                if (pi != null) {
                    am.cancel(pi)
                    pi.cancel()
                }
            }
        }
        runCatching { WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME) }
    }

    private fun showPermanentUnlockNotification(context: Context) {
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "FocusKiosk Full Unlock",
                    NotificationManager.IMPORTANCE_LOW
                ).apply { setShowBadge(false) }
                nm.createNotificationChannel(channel)
            }
            val notif = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_shield)
                .setContentTitle("Phone Fully Unlocked")
                .setContentText("All websites, browsers, apps, and restrictions are disabled.")
                .setAutoCancel(true)
                .build()
            nm.notify(NOTIF_ID, notif)
        }
    }

    private fun showNotification(context: Context, endMs: Long) {
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "FocusKiosk Full Unlock",
                    NotificationManager.IMPORTANCE_LOW
                ).apply { setShowBadge(false) }
                nm.createNotificationChannel(channel)
            }
            val endLabel = SimpleDateFormat("MMM d, h:mm a", Locale.getDefault()).format(Date(endMs))
            val notif = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_shield)
                .setContentTitle("FocusKiosk Fully Unlocked (24h)")
                .setContentText("All restrictions disabled until $endLabel.")
                .setAutoCancel(true)
                .build()
            nm.notify(NOTIF_ID, notif)
        }
    }

    fun cancelNotification(context: Context) {
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(NOTIF_ID)
        }
    }
}

class FullDeactivationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != FullDeactivationManager.ACTION_FULL_DEACTIVATION_END) return
        val um = context.getSystemService(Context.USER_SERVICE) as? UserManager
        if (um != null && !um.isUserUnlocked) return
        FullDeactivationManager.checkAndSync(context.applicationContext)
    }
}

class FullDeactivationEndWorker(
    appContext: Context,
    params: WorkerParameters
) : Worker(appContext, params) {
    override fun doWork(): Result {
        FullDeactivationManager.checkAndSync(applicationContext)
        return Result.success()
    }
}
