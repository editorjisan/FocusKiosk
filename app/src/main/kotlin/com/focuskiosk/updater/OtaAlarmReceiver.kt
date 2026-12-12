package com.focuskiosk.updater

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log

/**
 * OtaAlarmReceiver
 * ────────────────
 * Hardware-backed recurring AlarmManager receiver that triggers background silent OTA checks.
 * Bypasses WorkManager 4-hour deferrals and OEM task restrictions.
 */
class OtaAlarmReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "OtaAlarmReceiver"
        const val ACTION_CHECK_OTA = "com.focuskiosk.ACTION_CHECK_OTA"
        private const val INTERVAL_MS = 20 * 60 * 1000L // 20 minutes (battery and CPU friendly)

        fun schedule(context: Context) {
            // Background OTA polling disabled — manual-only updates via "Software Update".
            cancel(context)
        }

        fun cancel(context: Context) {
            runCatching {
                val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                val intent = Intent(context, OtaAlarmReceiver::class.java).apply {
                    action = ACTION_CHECK_OTA
                    setPackage(context.packageName)
                }
                val pi = PendingIntent.getBroadcast(
                    context,
                    2001,
                    intent,
                    PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
                )
                if (pi != null) {
                    am.cancel(pi)
                    pi.cancel()
                    Log.i(TAG, "Cancelled legacy background OTA alarm.")
                }
            }.onFailure { Log.w(TAG, "Failed to cancel OtaAlarm: ${it.message}") }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        // 1. Fail-safe: check if lock timer expired
        com.focuskiosk.policy.KioskRestoreManager.checkAndRestoreIfExpired(context)
        // 2. Background OTA checks are disabled; cancel any lingering alarm
        cancel(context)
    }
}
