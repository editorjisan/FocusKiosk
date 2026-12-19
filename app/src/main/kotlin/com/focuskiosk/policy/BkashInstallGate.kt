package com.focuskiosk.policy

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.UserManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.focuskiosk.R
import com.focuskiosk.storage.SecureStorage
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * BkashInstallGate
 * ────────────────
 * Strict Play Store install gate allowing ONLY official Bangladeshi banking apps:
 *  • bKash   (com.bKash.customerapp)
 *  • CellFin (com.ibbl.cellfin)
 *
 * Security guarantees:
 *  • Focus Lock stays 100% active (all blocked apps remain hidden/suspended, web filtering
 *    and 24/7 content shield stay on, and unknown-source APK sideloading stays blocked).
 *  • Temporarily lifts ONLY UserManager.DISALLOW_INSTALL_APPS for up to 10 minutes.
 *  • The instant an authorized app finishes installing, it is whitelisted/unblocked and
 *    Play Store installs are immediately re-locked.
 *  • If ANY other app is installed during the window, PackageAddedReceiver immediately
 *    suspends, hides, and mutes it because strict Focus Lock never turned off.
 */
object BkashInstallGate {

    private const val TAG = "BkashInstallGate"
    private const val CHANNEL_ID = "focus_bkash_install_channel"
    private const val NOTIF_ID = 2012
    private const val REQUEST_CODE_END = 3111
    private const val REQUEST_CODE_BACKUP = 3112

    const val BKASH_PACKAGE = "com.bKash.customerapp"
    const val CELLFIN_PACKAGE = "com.ibbl.cellfin"
    const val DURATION_MS = 10 * 60_000L
    const val ACTION_BKASH_GATE_END = "com.focuskiosk.policy.ACTION_BKASH_GATE_END"

    data class AllowedApp(val packageName: String, val label: String)

    val ALLOWED_APPS: List<AllowedApp> = listOf(
        AllowedApp(BKASH_PACKAGE, "bKash"),
        AllowedApp(CELLFIN_PACKAGE, "CellFin")
    )

    val ALLOWED_PACKAGES: Set<String> = ALLOWED_APPS.map { it.packageName }.toSet()

    /** Pure package check helper for deterministic unit testing. */
    fun isAuthorizedPackage(packageName: String?): Boolean =
        packageName != null && packageName in ALLOWED_PACKAGES

    fun labelFor(packageName: String): String =
        ALLOWED_APPS.firstOrNull { it.packageName == packageName }?.label ?: packageName

    fun isAppInstalled(context: Context, packageName: String): Boolean = runCatching {
        context.packageManager.getApplicationInfo(packageName, 0)
        true
    }.getOrDefault(false)

    fun isBkashInstalled(context: Context): Boolean = isAppInstalled(context, BKASH_PACKAGE)

    fun missingApps(context: Context): List<AllowedApp> =
        ALLOWED_APPS.filterNot { isAppInstalled(context, it.packageName) }

    fun areAllInstalled(context: Context): Boolean = missingApps(context).isEmpty()

    fun endTimeMs(context: Context): Long =
        SecureStorage.getLong(context, SecureStorage.KEY_BKASH_GATE_END_MS, 0L)

    fun isOpen(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        val endMs = endTimeMs(context)
        if (endMs <= nowMs) return false
        return !areAllInstalled(context)
    }

    /**
     * Opens the banking-only Play Store install gate for up to 10 minutes.
     * Returns true if the gate is open, false if the requested app (or all apps) is already installed.
     */
    @Synchronized
    fun open(context: Context, targetPackage: String? = null): Boolean {
        val appContext = context.applicationContext

        // Pre-clear any stale DPM hidden/suspended flags on bKash & CellFin BEFORE opening Play Store:
        // Android silently cancels Play Store installs if setApplicationHidden(pkg, true) is still set.
        ALLOWED_PACKAGES.forEach { ensurePackageAllowed(appContext, it) }

        if (targetPackage != null && isAuthorizedPackage(targetPackage) && isAppInstalled(appContext, targetPackage)) {
            close(appContext, installedLabel = labelFor(targetPackage))
            return false
        }
        if (areAllInstalled(appContext)) {
            close(appContext, installedLabel = null)
            return false
        }

        val now = System.currentTimeMillis()
        val endMs = now + DURATION_MS
        SecureStorage.putLong(appContext, SecureStorage.KEY_BKASH_GATE_END_MS, endMs)
        scheduleEndAlarm(appContext, endMs)

        // Clear Play Store install restrictions + ensure Play Store & DownloadManager deps are active
        PolicyEnforcer.allowPlayStoreOnlyForBkash(appContext)

        val targetLabel = targetPackage?.let { labelFor(it) } ?: "bKash / CellFin"
        showNotification(
            appContext,
            "$targetLabel Play Store Install Open",
            "Only bKash & CellFin are allowed. Play Store locks again once installed or at ${fmt(endMs)}.",
            ongoing = true
        )
        Log.i(TAG, "Banking Play Store gate opened ($targetLabel) until ${fmt(endMs)}")
        return true
    }

    /** Closes the install gate and immediately re-applies Play Store install lock. */
    @Synchronized
    fun close(context: Context, installedLabel: String? = null) {
        val appContext = context.applicationContext
        val hadGate = endTimeMs(appContext) > 0L
        SecureStorage.putLong(appContext, SecureStorage.KEY_BKASH_GATE_END_MS, 0L)
        cancelEndAlarm(appContext)
        cancelNotification(appContext)

        PolicyEnforcer.syncInstallRestriction(appContext)
        PolicyEnforcer.reassertHidden(appContext)

        if (installedLabel != null) {
            showNotification(
                appContext,
                "$installedLabel Installed",
                "$installedLabel is allowed and Play Store installs are locked again.",
                ongoing = false
            )
            Log.i(TAG, "$installedLabel installed — gate closed and Play Store re-locked.")
        } else if (hadGate) {
            Log.i(TAG, "Banking install gate closed — Play Store re-locked.")
        }
    }

    /**
     * Called by PackageAddedReceiver when any package finishes installing.
     * Returns true ONLY if the installed package is bKash or CellFin (authorized & gate closed).
     * Returns false for all other packages so PackageAddedReceiver immediately locks them.
     */
    @Synchronized
    fun onPackageAdded(context: Context, packageName: String): Boolean {
        if (!isAuthorizedPackage(packageName)) return false
        val appContext = context.applicationContext
        allowPackageAndClose(appContext, packageName, showInstalledNotice = true)
        return true
    }

    private fun ensurePackageAllowed(context: Context, packageName: String) {
        val whitelist = SecureStorage.getPackageSet(context, SecureStorage.KEY_WHITELIST_PACKAGES) + packageName
        SecureStorage.putPackageSet(context, SecureStorage.KEY_WHITELIST_PACKAGES, whitelist)

        val blocked = SecureStorage.getBlockedPackages(context)
        if (packageName in blocked) {
            SecureStorage.setBlockedPackages(context, blocked - packageName)
        }

        PolicyEnforcer.unsuspendPackages(context, arrayOf(packageName))
        PolicyEnforcer.unhideApplication(context, packageName)
        PolicyEnforcer.restoreNotifications(context, listOf(packageName))
    }

    private fun allowPackageAndClose(context: Context, packageName: String, showInstalledNotice: Boolean) {
        ensurePackageAllowed(context, packageName)
        close(context, installedLabel = if (showInstalledNotice) labelFor(packageName) else null)
    }

    /** Idempotent sync called on app start, screen wake, boot, alarm expiry, and UI tick. */
    fun checkAndSync(context: Context) {
        val appContext = context.applicationContext
        val endMs = endTimeMs(appContext)
        if (endMs <= 0L) return
        if (areAllInstalled(appContext)) {
            ALLOWED_PACKAGES.forEach { ensurePackageAllowed(appContext, it) }
            close(appContext, installedLabel = "Banking Apps")
        } else if (System.currentTimeMillis() >= endMs) {
            close(appContext, installedLabel = null)
        }
    }

    /** Launches Google Play Store directly to an authorized banking app listing. */
    fun openPlayStoreFor(context: Context, packageName: String): Boolean {
        if (!isAuthorizedPackage(packageName)) return false
        val marketIntent = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$packageName")).apply {
            setPackage("com.android.vending")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        }
        return runCatching {
            context.startActivity(marketIntent)
            true
        }.getOrElse {
            runCatching {
                val webIntent = Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://play.google.com/store/apps/details?id=$packageName")
                ).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(webIntent)
                true
            }.getOrDefault(false)
        }
    }

    fun openPlayStoreForBkash(context: Context): Boolean = openPlayStoreFor(context, BKASH_PACKAGE)

    private fun endPendingIntent(context: Context, requestCode: Int): PendingIntent =
        PendingIntent.getBroadcast(
            context, requestCode,
            Intent(context, BkashInstallGateReceiver::class.java).setAction(ACTION_BKASH_GATE_END),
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
                    NotificationChannel(CHANNEL_ID, "Banking Play Store Install", NotificationManager.IMPORTANCE_HIGH)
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

class BkashInstallGateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val um = context.getSystemService(Context.USER_SERVICE) as? UserManager
        if (um != null && !um.isUserUnlocked) return
        val pending = goAsync()
        val appContext = context.applicationContext
        Thread {
            try {
                BkashInstallGate.checkAndSync(appContext)
            } catch (e: Exception) {
                Log.e("BkashInstallGateReceiver", "Gate sync failed: ${e.message}", e)
            } finally {
                pending.finish()
            }
        }.start()
    }
}
