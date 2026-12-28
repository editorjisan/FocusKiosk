package com.focuskiosk.policy

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.UserManager
import android.util.Log

/**
 * PackageAddedReceiver
 * ────────────────────
 * Second layer of the Double Lock against remote PC Google Play Store installs:
 * if any non-whitelisted app ever finishes installing while Focus Lock is active,
 * immediately suspend, hide, and mute it so it can never be opened or seen.
 */
class PackageAddedReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "PackageAddedReceiver"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_PACKAGE_ADDED) return
        if (intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) return
        val pkg = intent.data?.schemeSpecificPart ?: return

        val um = context.getSystemService(Context.USER_SERVICE) as? UserManager
        if (um != null && !um.isUserUnlocked) return

        val appContext = context.applicationContext
        if (FullDeactivationManager.isActive(appContext)) return
        val pending = goAsync()
        Thread {
            try {
                Log.i(TAG, "Package added: $pkg — checking permanent browser block & Focus Lock policy.")
                if (PolicyEnforcer.handleNewlyInstalledPermanentBlock(appContext, pkg)) {
                    Log.i(TAG, "Permanently blocked newly installed browser/app: $pkg")
                    return@Thread
                }
                if (AntigravityInstallGate.onPackageAdded(appContext, pkg)) {
                    Log.i(TAG, "Authorized Google Antigravity install completed — Play Store re-locked.")
                    return@Thread
                }
                PolicyEnforcer.lockNewlyInstalledPackageIfNeeded(appContext, pkg)
                PolicyEnforcer.syncInstallRestriction(appContext)
            } catch (e: Exception) {
                Log.e(TAG, "Failed handling PACKAGE_ADDED for $pkg: ${e.message}", e)
            } finally {
                pending.finish()
            }
        }.start()
    }
}
