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
 * AntigravityInstallGate
 * ──────────────────────
 * Strict Play Store install gate allowing ONLY the official Google Antigravity Android app:
 *  • Google Antigravity (com.google.android.apps.antigravity)
 *
 * Security guarantees:
 *  • Focus Lock stays 100% active (all blocked apps remain hidden/suspended, 24/7 permanent
 *    all-browser & YouTube Music blocks stay enforced, and unknown-source APK sideloading
 *    remains blocked).
 *  • Temporarily lifts ONLY UserManager.DISALLOW_INSTALL_APPS for up to 10 minutes.
 *  • The instant Google Antigravity finishes installing, it is whitelisted/unblocked and
 *    Play Store installs are immediately re-locked.
 *  • If ANY other app is installed during the window, PackageAddedReceiver immediately
 *    suspends, hides, and mutes it because strict Focus Lock never turned off.
 */
object AntigravityInstallGate {

    private const val TAG = "AntigravityInstallGate"
    private const val CHANNEL_ID = "focus_antigravity_install_channel"
    private const val NOTIF_ID = 2013
    private const val REQUEST_CODE_END = 3113
    private const val REQUEST_CODE_BACKUP = 3114

    const val ANTIGRAVITY_PACKAGE = "com.google.android.apps.antigravity"
    const val ANTIGRAVITY_LABEL = "Google Antigravity"
    const val DURATION_MS = 10 * 60_000L
    const val ACTION_ANTIGRAVITY_GATE_END = "com.focuskiosk.policy.ACTION_ANTIGRAVITY_GATE_END"

    /** Pure package check helper for deterministic unit testing. */
    fun isAuthorizedPackage(packageName: String?): Boolean =
        packageName == ANTIGRAVITY_PACKAGE

    fun isAppInstalled(context: Context, packageName: String = ANTIGRAVITY_PACKAGE): Boolean = runCatching {
        context.packageManager.getApplicationInfo(packageName, 0)
        true
    }.getOrDefault(false)

    fun endTimeMs(context: Context): Long =
        SecureStorage.getLong(context, SecureStorage.KEY_ANTIGRAVITY_GATE_END_MS, 0L)

    fun isOpen(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        val endMs = endTimeMs(context)
        if (endMs <= nowMs) return false
        return !isAppInstalled(context, ANTIGRAVITY_PACKAGE)
    }

    /**
     * Opens the Antigravity-only Play Store install gate for up to 10 minutes.
     * Returns true if the gate is open, false if Google Antigravity is already installed.
     */
    @Synchronized
    fun open(context: Context): Boolean {
        val appContext = context.applicationContext

        // Pre-clear any stale DPM hidden/suspended flags BEFORE opening Play Store:
        // Android silently cancels Play Store installs if setApplicationHidden(pkg, true) is still set.
        ensurePackageAllowed(appContext, ANTIGRAVITY_PACKAGE)

        if (isAppInstalled(appContext, ANTIGRAVITY_PACKAGE)) {
            close(appContext, installed = true)
            return false
        }

        val now = System.currentTimeMillis()
        val endMs = now + DURATION_MS
        SecureStorage.putLong(appContext, SecureStorage.KEY_ANTIGRAVITY_GATE_END_MS, endMs)
        scheduleEndAlarm(appContext, endMs)

        // Clear Play Store install restriction + ensure Play Store & DownloadManager deps are active
        PolicyEnforcer.allowPlayStoreOnlyForAntigravity(appContext)

        showNotification(
            appContext,
            "$ANTIGRAVITY_LABEL Play Store Install Open",
            "Only $ANTIGRAVITY_LABEL is allowed. Play Store locks again once installed or at ${fmt(endMs)}.",
            ongoing = true
        )
        Log.i(TAG, "Antigravity Play Store gate opened until ${fmt(endMs)}")
        return true
    }

    /** Closes the install gate and immediately re-applies Play Store install lock. */
    @Synchronized
    fun close(context: Context, installed: Boolean = false) {
        val appContext = context.applicationContext
        val hadGate = endTimeMs(appContext) > 0L
        SecureStorage.putLong(appContext, SecureStorage.KEY_ANTIGRAVITY_GATE_END_MS, 0L)
        cancelEndAlarm(appContext)
        cancelNotification(appContext)

        PolicyEnforcer.syncInstallRestriction(appContext)
        PolicyEnforcer.reassertHidden(appContext)

        if (installed) {
            showNotification(
                appContext,
                "$ANTIGRAVITY_LABEL Installed",
                "$ANTIGRAVITY_LABEL is allowed and Play Store installs are locked again.",
                ongoing = false
            )
            Log.i(TAG, "$ANTIGRAVITY_LABEL installed — gate closed and Play Store re-locked.")
        } else if (hadGate) {
            Log.i(TAG, "Antigravity install gate closed — Play Store re-locked.")
        }
    }

    /**
     * Called by PackageAddedReceiver when any package finishes installing.
     * Returns true ONLY if the installed package is Google Antigravity (whitelisted & gate closed).
     * Returns false for all other packages so PackageAddedReceiver immediately locks them.
     */
    @Synchronized
    fun onPackageAdded(context: Context, packageName: String): Boolean {
        if (!isAuthorizedPackage(packageName)) return false
        val appContext = context.applicationContext
        ensurePackageAllowed(appContext, packageName)
        close(appContext, installed = true)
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

    /** Idempotent sync called on app start, screen wake, boot, alarm expiry, and UI tick. */
    fun checkAndSync(context: Context) {
        val appContext = context.applicationContext
        val endMs = endTimeMs(appContext)
        if (endMs <= 0L) return
        if (isAppInstalled(appContext, ANTIGRAVITY_PACKAGE)) {
            ensurePackageAllowed(appContext, ANTIGRAVITY_PACKAGE)
            close(appContext, installed = true)
        } else if (System.currentTimeMillis() >= endMs) {
            close(appContext, installed = false)
        }
    }

    /** Launches Google Play Store directly to the Google Antigravity listing. */
    fun openPlayStore(context: Context): Boolean {
        val marketIntent = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("market://details?id=$ANTIGRAVITY_PACKAGE")
        ).apply {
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
                    Uri.parse("https://play.google.com/store/apps/details?id=$ANTIGRAVITY_PACKAGE")
                ).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(webIntent)
                true
            }.getOrDefault(false)
        }
    }

    private fun endPendingIntent(context: Context, requestCode: Int): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            requestCode,
            Intent(context, AntigravityInstallGateReceiver::class.java).setAction(ACTION_ANTIGRAVITY_GATE_END),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun scheduleEndAlarm(context: Context, triggerMs: Long) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val op = endPendingIntent(context, REQUEST_CODE_END)
        runCatching {
            val show = PendingIntent.getActivity(
                context,
                REQUEST_CODE_END + 100,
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
                    NotificationChannel(CHANNEL_ID, "Antigravity Play Store Install", NotificationManager.IMPORTANCE_HIGH)
                )
            }
            val openApp = PendingIntent.getActivity(
                context,
                0,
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

class AntigravityInstallGateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val um = context.getSystemService(Context.USER_SERVICE) as? UserManager
        if (um != null && !um.isUserUnlocked) return
        val pending = goAsync()
        val appContext = context.applicationContext
        Thread {
            try {
                AntigravityInstallGate.checkAndSync(appContext)
            } catch (e: Exception) {
                Log.e("AntigravityGateRcvr", "Gate sync failed: ${e.message}", e)
            } finally {
                pending.finish()
            }
        }.start()
    }
}
