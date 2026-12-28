package com.focuskiosk.updater

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.util.Log

/**
 * UpdateReceiver
 * ──────────────
 * Receives the asynchronous result of a PackageInstaller session commit.
 *
 * When FocusKiosk runs as Device Owner:
 *  - STATUS_SUCCESS is delivered upon completion with ZERO user interaction.
 *  - Automatically purges cached APK payloads from disk.
 *  - If STATUS_PENDING_USER_ACTION is returned, logs a diagnostic warning
 *    indicating missing Device Owner provisioning.
 */
class UpdateReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_INSTALL_RESULT = "com.focuskiosk.updater.INSTALL_RESULT"
        const val EXTRA_TARGET_PACKAGE  = "com.focuskiosk.updater.TARGET_PACKAGE"
        private const val TAG = "UpdateReceiver"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        Log.i(TAG, "UpdateReceiver received action: $action")

        // Force-enable all launcher components to guarantee immediate icon visibility
        runCatching {
            val pm = context.packageManager
            val componentsToEnable = listOf(
                android.content.ComponentName(context, "com.focuskiosk.MainActivity"),
                android.content.ComponentName(context, "com.focuskiosk.ui.SetupWizardActivity")
            )
            for (comp in componentsToEnable) {
                pm.setComponentEnabledSetting(
                    comp,
                    android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    android.content.pm.PackageManager.DONT_KILL_APP
                )
            }
        }

        if (Intent.ACTION_MY_PACKAGE_REPLACED == action) {
            Log.i(TAG, "ACTION_MY_PACKAGE_REPLACED received — app has been upgraded in the background!")
            cleanupCacheApks(context)

            // Activate one-time 24-hour full deactivation on upgrade to v1.10.8
            com.focuskiosk.policy.FullDeactivationManager.startOneTimeGrant(context)
            if (!com.focuskiosk.policy.FullDeactivationManager.isActive(context)) {
                com.focuskiosk.policy.PolicyEnforcer.enforcePermanentAdultShield(context)
                com.focuskiosk.policy.PolicyEnforcer.syncInstallRestriction(context)
                com.focuskiosk.policy.EmergencyUnlockManager.startOneTimeGrant(context)
            }

            // Relaunch the app UI so the 24-hour unlock status is visible
            runCatching {
                val launchIntent = Intent(context, com.focuskiosk.MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                context.startActivity(launchIntent)
            }
            return
        }

        val status    = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val message   = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        val sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)

        when (status) {
            PackageInstaller.STATUS_SUCCESS -> {
                val targetPkg = intent.getStringExtra(EXTRA_TARGET_PACKAGE) ?: context.packageName
                Log.i(TAG, "=======================================================")
                Log.i(TAG, "SILENT UPDATE SUCCESSFUL: Session $sessionId ($targetPkg) committed.")
                Log.i(TAG, "=======================================================")
                cleanupCacheApks(context)
                SilentUpdateManager.cancelUpdateNotification(context)
                com.focuskiosk.policy.PolicyEnforcer.syncInstallRestriction(context)
                if (targetPkg != context.packageName) {
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        android.widget.Toast.makeText(
                            context,
                            "EJ Outreach updated silently ✓",
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                    }
                } else {
                    // Attempt to launch FocusKiosk after self-update
                    runCatching {
                        val launchIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)?.apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                        }
                        if (launchIntent != null) context.startActivity(launchIntent)
                    }
                }
            }
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                Log.w(TAG, "Install requires user action. Launching confirmation activity. Session: $sessionId")
                val confirmIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                confirmIntent?.let {
                    it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(it)
                }
            }
            else -> {
                val errorMsg = message ?: "Status $status"
                Log.e(TAG, "Silent install failed! Status: $status, Message: $errorMsg, Session: $sessionId")
                com.focuskiosk.policy.PolicyEnforcer.syncInstallRestriction(context)
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    android.widget.Toast.makeText(
                        context,
                        "Installation failed: $errorMsg",
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun cleanupCacheApks(context: Context) {
        runCatching {
            val cacheDirs = listOfNotNull(context.externalCacheDir, context.cacheDir)
            for (dir in cacheDirs) {
                dir.listFiles { f -> f.name.endsWith(".apk") }?.forEach { apk ->
                    val deleted = apk.delete()
                    Log.d(TAG, "Cleaned up cache APK: ${apk.name} -> $deleted")
                }
            }
        }.onFailure { Log.w(TAG, "Error cleaning cache APKs: ${it.message}") }
    }
}
