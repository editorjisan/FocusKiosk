package com.focuskiosk.policy

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * WatchdogReceiver
 * ────────────────
 * Fail-safe receiver listening for SCREEN_ON, USER_PRESENT, and BOOT_COMPLETED.
 * Whenever the user wakes, turns on, or unlocks their phone, checks if the unlock epoch time has arrived.
 * If elapsed, immediately triggers KioskRestoreManager.restoreAllApps(context).
 */
class WatchdogReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "WatchdogReceiver"
    }

    override fun onReceive(context: Context, intent: Intent) {
        // Direct Boot: credential-encrypted SecureStorage is unreadable until the first unlock;
        // BOOT_COMPLETED follows once the user unlocks.
        if (!(context.getSystemService(Context.USER_SERVICE) as android.os.UserManager).isUserUnlocked) return
        val action = intent?.action
        Log.i(TAG, "Watchdog triggered by action: $action")
        if (FullDeactivationManager.checkAndSync(context)) {
            Log.i(TAG, "24h full deactivation active — skipping watchdog enforcement.")
            return
        }
        when (action) {
            Intent.ACTION_SCREEN_ON,
            Intent.ACTION_USER_PRESENT,
            Intent.ACTION_BOOT_COMPLETED,
            "android.intent.action.LOCKED_BOOT_COMPLETED" -> {
                KioskRestoreManager.checkAndRestoreIfExpired(context)
                EmergencyUnlockManager.checkAndSync(context)
                AntigravityInstallGate.checkAndSync(context)
                WorkWindowScheduler.checkAndSyncWindow(context)
                PolicyEnforcer.reassertHidden(context)
                PolicyEnforcer.reassertPermanentNotificationMutes(context)
                if (!PolicyEnforcer.shouldEnforceStrictLock(context)) {
                    PolicyEnforcer.enforcePermanentAdultShield(context)
                }
                EngineGuardian.kick(context)
            }
            else -> {
                KioskRestoreManager.checkAndRestoreIfExpired(context)
                EmergencyUnlockManager.checkAndSync(context)
                AntigravityInstallGate.checkAndSync(context)
                WorkWindowScheduler.checkAndSyncWindow(context)
                PolicyEnforcer.reassertHidden(context)
                PolicyEnforcer.reassertPermanentNotificationMutes(context)
            }
        }
    }
}
