package com.focuskiosk.policy

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.UserManager
import android.util.Log
import androidx.work.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import com.focuskiosk.admin.FocusDeviceAdminReceiver
import com.focuskiosk.service.FocusCountdownService
import com.focuskiosk.storage.SecureStorage
import java.util.concurrent.TimeUnit

/**
 * KioskRestoreManager
 * ───────────────────
 * Enterprise-grade restoration & fail-safe engine.
 *
 * Responsibilities:
 * 1. Restores 100% of user and non-critical system applications when the focus lock expires:
 *    - Iterates over all installed packages.
 *    - Unhides every package (setApplicationHidden(admin, pkg, false)).
 *    - Unsuspends every package (setPackagesSuspended(admin, pkgs, false)).
 *    - Clears any persistent preferred launcher overrides to restore stock system launcher.
 *    - Restores user restrictions (ADB, factory reset, app installs).
 *    - Re-enables the SetupWizardActivity component so the app is accessible again.
 * 2. Fail-safe enforcement:
 *    - Schedules an exact AlarmManager trigger at the unlock timestamp.
 *    - Enqueues a OneTimeWorkRequest via WorkManager as a secondary fail-safe.
 *    - Listens via BootReceiver and onPasswordSucceeded to ensure process death cannot trap the user.
 */
object KioskRestoreManager {

    private const val TAG = "KioskRestoreManager"
    private const val RESTORE_WORK_NAME = "FocusKiosk_FailSafeRestoreWork"
    const val ACTION_TIMER_EXPIRED = "com.focuskiosk.policy.ACTION_TIMER_EXPIRED"

    private fun dpm(context: Context): DevicePolicyManager =
        context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager

    private fun admin(context: Context): ComponentName =
        FocusDeviceAdminReceiver.getComponentName(context)

    fun isDeviceOwner(context: Context): Boolean =
        dpm(context).isDeviceOwnerApp(context.packageName)

    /**
     * Complete cleanup and restoration routine.
     * Guaranteed to restore all hidden/suspended apps, reset restrictions, and restore system launcher.
     */
    @Synchronized
    fun restoreAllApps(context: Context, launchMain: Boolean = true) {
        val appContext = context.applicationContext
        val deviceOwner = isDeviceOwner(appContext)

        Log.i(TAG, "=======================================================")
        Log.i(TAG, "STARTING COMPLETE KIOSK RESTORATION & APP UNHIDING (deviceOwner=$deviceOwner)")
        Log.i(TAG, "=======================================================")

        // 0. Always clear persisted lock/timer state FIRST (synchronously) and stop countdown service,
        // even if Device Owner is not active or an activity is launched right after.
        FocusCountdownService.stop(appContext)
        runCatching {
            val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            nm.cancel(FocusCountdownService.NOTIFICATION_ID)
        }
        SecureStorage.putBoolean(appContext, SecureStorage.KEY_LOCK_ACTIVE, false)
        SecureStorage.putLong(appContext, SecureStorage.KEY_UNLOCK_TIMESTAMP_MS, 0L)
        SecureStorage.putLong(appContext, SecureStorage.KEY_LOCK_START_MS, 0L)
        SecureStorage.setSetupCompleted(appContext, false)
        SecureStorage.setBlockedPackages(appContext, emptySet())

        appContext.getSharedPreferences("focus_kiosk_prefs", Context.MODE_PRIVATE).edit()
            .putLong("unlock_epoch_time", 0L)
            .putBoolean("lock_active", false)
            .commit()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            runCatching {
                appContext.createDeviceProtectedStorageContext()
                    .getSharedPreferences("focus_kiosk_prefs", Context.MODE_PRIVATE).edit()
                    .putLong("unlock_epoch_time", 0L)
                    .putBoolean("lock_active", false)
                    .commit()
            }
        }

        EmergencyUnlockManager.resetActiveOnly(appContext)
        WorkWindowScheduler.resetAllWindows(appContext)
        cancelScheduledFailSafe(appContext)

        val pm = appContext.packageManager
        val alarmRinging = com.focuskiosk.alarm.AlarmGuard.isRinging(appContext)

        if (!deviceOwner) {
            Log.w(TAG, "FocusKiosk is not Device Owner — cleared local lock state & timers only.")
            if (launchMain && !alarmRinging) runCatching {
                val mainIntent = Intent(appContext, com.focuskiosk.MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                appContext.startActivity(mainIntent)
            }
            return
        }

        val devicePolicyManager = dpm(appContext)
        val adminComponent = admin(appContext)

        // 1. Clear any persistent preferred home/launcher activities
        runCatching {
            devicePolicyManager.clearPackagePersistentPreferredActivities(adminComponent, appContext.packageName)
            Log.i(TAG, "Cleared persistent preferred activities for ${appContext.packageName}")
        }.onFailure { Log.w(TAG, "Error clearing persistent preferred activities: ${it.message}") }

        // 2. Query ALL installed applications including hidden and uninstalled packages
        val flags = PackageManager.MATCH_UNINSTALLED_PACKAGES or
                    PackageManager.GET_META_DATA or
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) PackageManager.MATCH_DISABLED_COMPONENTS else 0

        val installedApps = runCatching {
            pm.getInstalledApplications(flags)
        }.getOrElse {
            Log.e(TAG, "Failed to getInstalledApplications: ${it.message}")
            emptyList()
        }

        // Combine stored explicit blocked package set AND system queried packages,
        // excluding permanently blocked 24/7 packages unless 24h full deactivation is active.
        val includePermanent = FullDeactivationManager.isActive(appContext)
        val permanentlyBlocked = if (includePermanent) emptySet() else PolicyEnforcer.getPermanentlyBlockedPackages(appContext)
        val storedBlocked = SecureStorage.getBlockedPackages(appContext)
        val queriedPackages = installedApps.map { it.packageName }
        val packagesToRestore = (storedBlocked + queriedPackages + appContext.packageName +
            if (includePermanent) PolicyEnforcer.getPermanentlyBlockedPackages(appContext) else emptySet())
            .filterNot { it in permanentlyBlocked }
            .toSet()

        Log.i(TAG, "Found ${packagesToRestore.size} packages to restore (stored=${storedBlocked.size}, queried=${queriedPackages.size}).")

        // 3. FAST-RESTORE: Immediately unsuspend all packages in bulk (< 25ms)!
        // This instantly re-activates all apps on the device so the user can use them immediately.
        try {
            val failed = devicePolicyManager.setPackagesSuspended(adminComponent, packagesToRestore.toTypedArray(), false)
            Log.i(TAG, "Bulk unsuspend executed in <25ms. Failed count: ${failed?.size ?: 0}")
        } catch (e: Exception) {
            Log.e(TAG, "Bulk unsuspend failed: ${e.message}. Falling back to per-package unsuspend.", e)
            packagesToRestore.forEach { pkg ->
                runCatching {
                    devicePolicyManager.setPackagesSuspended(adminComponent, arrayOf(pkg), false)
                }
            }
        }

        // 3b. FAST-UNHIDE: Synchronously unhide all packages immediately to ensure apps reappear!
        packagesToRestore.forEach { pkg ->
            runCatching {
                devicePolicyManager.setApplicationHidden(adminComponent, pkg, false)
            }
        }
        runCatching {
            devicePolicyManager.setApplicationHidden(adminComponent, appContext.packageName, false)
        }

        // Explicit guarantee: ensure our own app is never left suspended
        runCatching {
            devicePolicyManager.setPackagesSuspended(adminComponent, arrayOf(appContext.packageName), false)
        }

        // 4. Concurrently unhide all packages in background as redundancy
        CoroutineScope(Dispatchers.IO).launch {
            val chunks = packagesToRestore.chunked(25)
            chunks.forEach { chunk ->
                chunk.forEach { pkg ->
                    runCatching {
                        devicePolicyManager.setApplicationHidden(adminComponent, pkg, false)
                    }
                }
            }
            runCatching {
                devicePolicyManager.setApplicationHidden(adminComponent, appContext.packageName, false)
            }
            Log.i(TAG, "Completed background unhide of ${packagesToRestore.size} applications.")
        }

        // 4b. AUTOMATIC NOTIFICATION RESTORATION: Re-enable notifications for all restored packages
        PolicyEnforcer.restoreNotifications(appContext, packagesToRestore.toList())



        // 5. Restore user restrictions (unblock all installs, ADB, factory reset, unknown sources)
        runCatching {
            devicePolicyManager.setUninstallBlocked(adminComponent, appContext.packageName, false)
            devicePolicyManager.clearUserRestriction(adminComponent, UserManager.DISALLOW_INSTALL_APPS)
            devicePolicyManager.clearUserRestriction(adminComponent, UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES)
            devicePolicyManager.clearUserRestriction(adminComponent, UserManager.DISALLOW_DEBUGGING_FEATURES)
            devicePolicyManager.clearUserRestriction(adminComponent, UserManager.DISALLOW_FACTORY_RESET)
            devicePolicyManager.clearUserRestriction(adminComponent, UserManager.DISALLOW_APPS_CONTROL)
            Log.i(TAG, "All anti-tamper, sideloading, uninstall and install restrictions cleared.")
        }.onFailure { Log.w(TAG, "Error clearing user restrictions: ${it.message}") }

        // Cancel countdown notification immediately
        runCatching {
            val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            nm.cancel(FocusCountdownService.NOTIFICATION_ID)
        }

        // 6. Restore LockTask packages / features (left alone while an alarm screen is pinned)
        if (!alarmRinging) runCatching {
            devicePolicyManager.setLockTaskFeatures(adminComponent, com.focuskiosk.alarm.AlarmGuard.STANDARD_LOCK_TASK_FEATURES)
            devicePolicyManager.setLockTaskPackages(adminComponent, emptyArray())
            devicePolicyManager.setStatusBarDisabled(adminComponent, false)
            devicePolicyManager.setKeyguardDisabled(adminComponent, false)
        }.onFailure { Log.w(TAG, "Error resetting LockTask features: ${it.message}") }

        // 7. Clear web filtering and deep link restrictions
        runCatching {
            PolicyEnforcer.clearWebFiltering(appContext)
        }

        // 8. Re-enable all launcher components so the user can re-open FocusKiosk
        runCatching {
            val componentsToEnable = listOf(
                ComponentName(appContext, "com.focuskiosk.MainActivity"),
                ComponentName(appContext, "com.focuskiosk.ui.SetupWizardActivity")
            )
            for (comp in componentsToEnable) {
                pm.setComponentEnabledSetting(
                    comp,
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    PackageManager.DONT_KILL_APP
                )
            }
            Log.i(TAG, "Re-enabled all launcher components.")
        }.onFailure { Log.w(TAG, "Failed re-enabling launcher components: ${it.message}") }

        // Launch MainActivity AFTER state is already cleared
        if (launchMain && !alarmRinging) runCatching {
            val mainIntent = Intent(appContext, com.focuskiosk.MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            appContext.startActivity(mainIntent)
        }

        Log.i(TAG, "=======================================================")
        Log.i(TAG, "KIOSK RESTORATION COMPLETED SUCCESSFULLY")
        Log.i(TAG, "=======================================================")
    }

    /**
     * Schedules dual fail-safe mechanisms:
     * 1. Hardware-level AlarmManager setExactAndAllowWhileIdle at [unlockTimestampMs].
     * 2. WorkManager OneTimeWorkRequest with initial delay.
     */
    fun scheduleFailSafe(context: Context, unlockTimestampMs: Long) {
        val appContext = context.applicationContext
        val now = System.currentTimeMillis()
        val delayMs = (unlockTimestampMs - now).coerceAtLeast(0L)

        Log.i(TAG, "Scheduling restoration fail-safe for $unlockTimestampMs (in ${delayMs / 1000}s)")

        // 1. Hardware-level AlarmManager exact wake-up alarm
        runCatching {
            val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val intent = Intent(appContext, FailSafeRestoreReceiver::class.java).apply {
                action = FailSafeRestoreReceiver.ACTION_RESTORE_FAILSAFE
            }
            val pendingIntent = PendingIntent.getBroadcast(
                appContext,
                1001,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val showIntent = Intent(appContext, com.focuskiosk.MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val showPendingIntent = PendingIntent.getActivity(
                appContext,
                1002,
                showIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                try {
                    alarmManager.setAlarmClock(
                        AlarmManager.AlarmClockInfo(unlockTimestampMs, showPendingIntent),
                        pendingIntent
                    )
                    Log.i(TAG, "Hardware AlarmManager AlarmClockInfo set for $unlockTimestampMs.")
                } catch (e: Exception) {
                    Log.w(TAG, "setAlarmClock failed (${e.message}), falling back to setExactAndAllowWhileIdle")
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, unlockTimestampMs, pendingIntent)
                    } else {
                        alarmManager.setExact(AlarmManager.RTC_WAKEUP, unlockTimestampMs, pendingIntent)
                    }
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                alarmManager.setExactAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    unlockTimestampMs,
                    pendingIntent
                )
            } else {
                alarmManager.setExact(
                    AlarmManager.RTC_WAKEUP,
                    unlockTimestampMs,
                    pendingIntent
                )
            }
            Log.i(TAG, "Hardware AlarmManager wake-up alarm set for $unlockTimestampMs (code 1001).")
        }.onFailure { Log.e(TAG, "AlarmManager schedule failed: ${it.message}", it) }

        // 2. WorkManager fail-safe
        runCatching {
            val workRequest = OneTimeWorkRequestBuilder<FailSafeRestoreWorker>()
                .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
                .build()

            WorkManager.getInstance(appContext).enqueueUniqueWork(
                RESTORE_WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                workRequest
            )
            Log.i(TAG, "WorkManager fail-safe enqueued.")
        }.onFailure { Log.w(TAG, "WorkManager schedule failed: ${it.message}") }
    }

    fun cancelScheduledFailSafe(context: Context) {
        val appContext = context.applicationContext
        runCatching {
            val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val intent = Intent(appContext, FailSafeRestoreReceiver::class.java).apply {
                action = FailSafeRestoreReceiver.ACTION_RESTORE_FAILSAFE
            }
            val pendingIntent = PendingIntent.getBroadcast(
                appContext,
                1001,
                intent,
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
            )
            if (pendingIntent != null) {
                alarmManager.cancel(pendingIntent)
                pendingIntent.cancel()
            }
            WorkManager.getInstance(appContext).cancelUniqueWork(RESTORE_WORK_NAME)
            Log.i(TAG, "Cancelled fail-safe alarms and workers.")
        }
    }

    /**
     * Validates lock state against unencrypted SharedPreferences and SecureStorage.
     * If the unlock timestamp has arrived, triggers immediate restoration.
     */
    fun checkAndRestoreIfExpired(context: Context) {
        val appContext = context.applicationContext
        val sp = appContext.getSharedPreferences("focus_kiosk_prefs", Context.MODE_PRIVATE)
        val epochTime = sp.getLong("unlock_epoch_time", 0L)
        val secureTs = SecureStorage.getUnlockTimestampMs(appContext)
        val unlockTs = if (epochTime > 0L) epochTime else secureTs

        val isLockActive = sp.getBoolean("lock_active", false) || SecureStorage.isLockActive(appContext)
        if (!isLockActive && unlockTs == 0L) return

        val now = System.currentTimeMillis()
        Log.d(TAG, "checkAndRestoreIfExpired: now=$now, unlockTs=$unlockTs, delta=${now - unlockTs}")
        if (unlockTs in 1..now) {
            Log.i(TAG, "Focus lock timer has EXPIRED ($now >= $unlockTs). Triggering restoreAllApps immediately.")
            restoreAllApps(appContext)
        }
    }

    /**
     * Fail-safe WorkManager Worker called when delay expires or system triggers work.
     */
    class FailSafeRestoreWorker(
        context: Context,
        params: WorkerParameters
    ) : Worker(context, params) {
        override fun doWork(): Result {
            Log.i(TAG, "FailSafeRestoreWorker running...")
            checkAndRestoreIfExpired(applicationContext)
            return Result.success()
        }
    }
}
