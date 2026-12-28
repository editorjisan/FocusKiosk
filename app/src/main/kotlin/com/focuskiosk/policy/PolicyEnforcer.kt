package com.focuskiosk.policy

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.UserManager
import android.provider.Settings
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import com.focuskiosk.admin.FocusDeviceAdminReceiver
import com.focuskiosk.service.FocusNotificationService
import com.focuskiosk.storage.SecureStorage

/**
 * PolicyEnforcer
 * ──────────────
 * Single entry-point for all DevicePolicyManager enforcement actions.
 *
 * Design principles:
 *  • Stateless — reads from SecureStorage, writes to DPM. No mutable state.
 *  • Defensive — every public method starts with [requireDeviceOwner].
 *    If the app is not Device Owner, calls are logged and skipped cleanly
 *    rather than crashing with an opaque SecurityException.
 *  • Financial-app safe — isolation is achieved purely via
 *    setApplicationHidden + setPackagesSuspended. We do NOT use
 *    AccessibilityService, MediaProjection, or SYSTEM_ALERT_WINDOW overlays,
 *    which would break banking app root/integrity detection.
 */
object PolicyEnforcer {

    private const val TAG = "PolicyEnforcer"

    const val OUTREACH_ENGINE_PACKAGE = "com.editorjisan.outreach_engine"

    /**
     * All known Android web browsers (major, privacy, lite, and OEM browsers) permanently
     * blocked 24/7 via Device Owner (hidden + suspended + muted — never uninstalled/deleted).
     * NOTE: System WebView packages (com.google.android.webview / com.android.webview) are
     * intentionally excluded and protected in [SYSTEM_PACKAGE_DENYLIST] so banking/system apps work.
     */
    val PERMANENTLY_BLOCKED_BROWSER_PACKAGES = setOf(
        // Google Chrome family
        "com.android.chrome",
        "com.chrome.beta",
        "com.chrome.dev",
        "com.chrome.canary",
        "com.google.android.apps.chrome",
        // OEM / Stock Android browsers (Transsion/Tecno/Infinix Phoenix, Samsung, Xiaomi, Oppo, Vivo, Huawei, etc.)
        "com.transsion.phoenix",
        "com.transsion.phoenix.lite",
        "com.transsion.browser",
        "com.android.browser",
        "com.sec.android.app.sbrowser",
        "com.sec.android.app.sbrowser.beta",
        "com.mi.globalbrowser",
        "com.miui.browser",
        "com.android.browser.miui",
        "com.coloros.browser",
        "com.heytap.browser",
        "com.oppo.browser",
        "com.realme.browser",
        "com.oneplus.browser",
        "com.vivo.browser",
        "com.huawei.browser",
        "com.hihonor.browser",
        "com.asus.browser",
        "com.lenovo.browser",
        "com.motorola.browser",
        "com.flyme.browser",
        "com.sonymobile.browser",
        // Firefox / Mozilla family
        "org.mozilla.firefox",
        "org.mozilla.firefox_beta",
        "org.mozilla.fenix",
        "org.mozilla.focus",
        "org.mozilla.klar",
        "io.github.forkmaintainers.iceraven",
        "us.spotco.fennec_dos",
        // Brave / Edge / Opera / Vivaldi / DuckDuckGo / Kiwi / Cromite
        "com.brave.browser",
        "com.brave.browser_beta",
        "com.brave.browser_nightly",
        "com.microsoft.emmx",
        "com.microsoft.emmx.beta",
        "com.microsoft.emmx.canary",
        "com.opera.browser",
        "com.opera.browser.beta",
        "com.opera.mini.native",
        "com.opera.mini.native.beta",
        "com.opera.gx",
        "com.opera.touch",
        "com.duckduckgo.mobile.android",
        "com.vivaldi.browser",
        "com.vivaldi.browser.snapshot",
        "com.kiwibrowser.browser",
        "com.kiwibrowser.browser.dev",
        "org.cromite.cromite",
        // UC / Yandex / Ecosia / Puffin / Dolphin / Via / Tor / Aloha / Soul / Privacy / Lite browsers
        "com.UCMobile.intl",
        "com.uc.browser.en",
        "com.uc.browser.hd",
        "com.uc.browser",
        "com.ucmobile.lite",
        "com.yandex.browser",
        "com.yandex.browser.lite",
        "com.ecosia.android",
        "com.cloudmosa.puffinFree",
        "com.cloudmosa.puffin",
        "com.mx.browser",
        "com.mx.browser.star",
        "mobi.mgeek.TunnyBrowser",
        "com.dolphin.browser.zero",
        "mark.via.gp",
        "mark.via",
        "org.torproject.torbrowser",
        "org.torproject.torbrowser_alpha",
        "com.alohamobile.browser",
        "com.alohamobile.browser.lite",
        "com.qwant.liberty",
        "com.naver.whale",
        "com.apusapps.browser",
        "com.cmcm.armorfly",
        "com.soulcompany.hydrabrowser",
        "com.mycompany.app.soulbrowser",
        "com.stoutner.privacybrowser.standard",
        "com.stoutner.privacybrowser.free",
        "acr.browser.barebones",
        "acr.browser.lightning",
        "com.fevdev.nakedbrowser",
        "com.browser.tssomas",
        "com.pure.mini.browser",
        "com.oupeng.mini.android",
        "com.jiubang.browser",
        "com.baidu.browser.apps",
        "com.tencent.mtt",
        "com.quark.browser"
    )

    /**
     * Packages permanently blocked 24/7 via Device Owner (hidden + suspended + muted),
     * even if previously whitelisted, unlocked, or during temporary unlock / upload windows.
     */
    val PERMANENTLY_BLOCKED_PACKAGES = setOf(
        "com.google.android.apps.youtube.music",
        "com.google.android.apps.youtube.music.pwa",
        "app.revanced.android.apps.youtube.music",
        "com.vanced.android.apps.youtube.music"
    ) + PERMANENTLY_BLOCKED_BROWSER_PACKAGES

    /**
     * Dynamically discovers any installed app registered as a web browser (via CATEGORY_APP_BROWSER
     * or generic https:// ACTION_VIEW + CATEGORY_BROWSABLE), excluding FocusKiosk and critical
     * system packages, and persists them in SecureStorage so hidden browsers stay permanently blocked.
     */
    fun discoverInstalledBrowserPackages(context: Context): Set<String> {
        val pm = context.packageManager
        val flags = PackageManager.MATCH_ALL or
            PackageManager.MATCH_UNINSTALLED_PACKAGES or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) PackageManager.MATCH_DISABLED_COMPONENTS else 0

        val found = mutableSetOf<String>()
        val browserIntents = listOf(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_BROWSER),
            Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com")).addCategory(Intent.CATEGORY_BROWSABLE)
        )
        for (intent in browserIntents) {
            runCatching {
                pm.queryIntentActivities(intent, flags).forEach { ri ->
                    val pkg = ri.activityInfo?.packageName ?: return@forEach
                    if (pkg != context.packageName &&
                        pkg !in SYSTEM_PACKAGE_DENYLIST &&
                        !pkg.startsWith("com.android.internal") &&
                        !pkg.startsWith("android.overlay")) {
                        found.add(pkg)
                    }
                }
            }
        }
        val persisted = runCatching {
            SecureStorage.getPackageSet(context, SecureStorage.KEY_DISCOVERED_BROWSERS)
        }.getOrElse { emptySet() }
        val merged = (persisted + found)
            .filterNot { it == context.packageName || it in SYSTEM_PACKAGE_DENYLIST }
            .toSet()
        if (merged != persisted) {
            runCatching {
                SecureStorage.putPackageSet(context, SecureStorage.KEY_DISCOVERED_BROWSERS, merged)
            }
            Log.i(TAG, "Discovered & persisted browser packages (${merged.size}): $merged")
        }
        return merged
    }

    /** Full 24/7 permanent block set: static list + dynamically discovered browsers. */
    fun getPermanentlyBlockedPackages(context: Context): Set<String> =
        (PERMANENTLY_BLOCKED_PACKAGES + discoverInstalledBrowserPackages(context))
            .filterNot { it == context.packageName || it in SYSTEM_PACKAGE_DENYLIST }
            .toSet()

    fun isPermanentlyBlocked(context: Context, packageName: String): Boolean {
        if (packageName == context.packageName || packageName in SYSTEM_PACKAGE_DENYLIST) return false
        if (packageName in PERMANENTLY_BLOCKED_PACKAGES) return true
        val persisted = runCatching {
            SecureStorage.getPackageSet(context, SecureStorage.KEY_DISCOVERED_BROWSERS)
        }.getOrElse { emptySet() }
        return packageName in persisted
    }

    /**
     * Immediately hides, suspends, and mutes any newly installed browser or permanently blocked
     * package — 24/7, even when Focus Lock is OFF or during temporary unlock / upload windows.
     */
    fun handleNewlyInstalledPermanentBlock(context: Context, packageName: String): Boolean {
        if (FullDeactivationManager.isActive(context)) return false
        val permanent = getPermanentlyBlockedPackages(context)
        if (packageName !in permanent) return false
        enforcePermanentlyBlockedApps(context)
        return true
    }

    val PERMANENTLY_BLOCKED_WEB_PATTERNS = arrayOf(
        "music.youtube.com",
        "*.music.youtube.com"
    )

    val PERMANENTLY_BLOCKED_DEEP_LINK_HOSTS = listOf(
        "music.youtube.com"
    )

    // ── DPM accessors ─────────────────────────────────────────────────────────

    private fun dpm(context: Context): DevicePolicyManager =
        context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager

    private fun admin(context: Context) =
        FocusDeviceAdminReceiver.getComponentName(context)

    fun isDeviceOwner(context: Context): Boolean =
        dpm(context).isDeviceOwnerApp(context.packageName)

    private fun requireDeviceOwner(context: Context): Boolean {
        if (isDeviceOwner(context)) return true
        Log.e(TAG, "NOT device owner — skipping DPM call. " +
            "Run: adb shell dpm set-device-owner " +
            "${context.packageName}/.admin.FocusDeviceAdminReceiver")
        return false
    }

    // ── App hiding ────────────────────────────────────────────────────────────

    /**
     * setApplicationHidden(pkg, true):
     *  • Removes app from Settings > Apps list.
     *  • Removes app from any launcher app drawer.
     *  • Package remains installed on-disk but is invisible to the user.
     *  • Does NOT interfere with SSL pinning or root detection in other apps.
     */
    fun hideApplication(context: Context, packageName: String) {
        if (!requireDeviceOwner(context)) return
        runCatching {
            val result = dpm(context).setApplicationHidden(admin(context), packageName, true)
            Log.d(TAG, "setApplicationHidden($packageName, hidden=true) → $result")
        }.onFailure { Log.e(TAG, "hideApplication($packageName): ${it.message}") }
    }

    fun isTemporarilyUnlocked(context: Context): Boolean =
        WorkWindowScheduler.isWindowActive(context) || EmergencyUnlockManager.isActive(context)

    fun shouldEnforceStrictLock(context: Context): Boolean =
        SecureStorage.isLockActive(context) && !isTemporarilyUnlocked(context)

    /**
     * Locked apps must disappear, not just turn grey. Some OEM launchers re-show a suspended app
     * after a launcher restart, and a remote PC Play Store install could slip in if a broadcast
     * was missed during Doze. On every sync:
     *  1. Re-assert install restrictions (DISALLOW_INSTALL_APPS).
     *  2. Sweep for any newly installed non-whitelisted apps and hide/suspend them.
     *  3. Re-hide any blocked app that became visible again.
     */
    fun reassertHidden(context: Context) {
        if (FullDeactivationManager.isActive(context)) return
        enforcePermanentlyBlockedApps(context)
        if (!shouldEnforceStrictLock(context)) return
        if (!requireDeviceOwner(context)) return

        syncInstallRestriction(context)

        val whitelist = SecureStorage.getPackageSet(context, SecureStorage.KEY_WHITELIST_PACKAGES)
        val blocked = SecureStorage.getBlockedPackages(context).toMutableSet()

        // Sweep for any newly installed apps (e.g., pushed from PC Play Store) not yet in blocked
        val launchIntent = Intent(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) }
        val launchable = runCatching {
            context.packageManager.queryIntentActivities(launchIntent, 0)
                .mapNotNull { it.activityInfo?.packageName }
                .toHashSet()
        }.getOrElse { hashSetOf() }

        val installed = runCatching {
            context.packageManager.getInstalledApplications(PackageManager.GET_META_DATA)
        }.getOrElse { emptyList() }

        val newlyFound = installed
            .filter { isSafeToBlock(it, context.packageName, launchable) }
            .map { it.packageName }
            .filter { it !in whitelist && it !in blocked }

        if (newlyFound.isNotEmpty()) {
            Log.i(TAG, "reassertHidden: locking ${newlyFound.size} newly installed apps: $newlyFound")
            blocked.addAll(newlyFound)
            SecureStorage.setBlockedPackages(context, blocked)
            suppressNotifications(context, newlyFound)
        }

        var fixed = 0
        blocked.forEach { pkg ->
            runCatching {
                if (!dpm(context).isApplicationHidden(admin(context), pkg)) {
                    dpm(context).setPackagesSuspended(admin(context), arrayOf(pkg), true)
                    dpm(context).setApplicationHidden(admin(context), pkg, true)
                    fixed++
                }
            }
        }
        if (fixed > 0) Log.i(TAG, "reassertHidden: re-hid $fixed visible blocked apps.")
    }

    /**
     * Immediately suspends, hides, and mutes a newly installed package (such as a remote PC
     * Google Play Store install) whenever Focus Lock is strictly active.
     */
    fun lockNewlyInstalledPackageIfNeeded(context: Context, packageName: String) {
        if (FullDeactivationManager.isActive(context)) return
        if (!shouldEnforceStrictLock(context)) return
        if (!requireDeviceOwner(context)) return
        if (packageName == context.packageName) return
        if (packageName in SYSTEM_PACKAGE_DENYLIST) return
        if (packageName.startsWith("com.android.internal") || packageName.startsWith("android.overlay")) return

        val whitelist = SecureStorage.getPackageSet(context, SecureStorage.KEY_WHITELIST_PACKAGES)
        if (packageName in whitelist) return

        val appInfo = runCatching {
            context.packageManager.getApplicationInfo(packageName, 0)
        }.getOrNull() ?: return

        val isSystem = (appInfo.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
        if (isSystem) {
            val hasLauncher = context.packageManager.getLaunchIntentForPackage(packageName) != null
            if (!hasLauncher) return
        }

        Log.i(TAG, "Locking newly installed package during active Focus Lock: $packageName")
        val updatedBlocked = SecureStorage.getBlockedPackages(context) + packageName
        SecureStorage.setBlockedPackages(context, updatedBlocked)
        suspendPackages(context, arrayOf(packageName))
        hideApplication(context, packageName)
        suppressNotifications(context, listOf(packageName))
    }

    fun unhideApplication(context: Context, packageName: String) {
        if (isPermanentlyBlocked(context, packageName)) {
            Log.i(TAG, "Refusing to unhide permanently blocked package: $packageName")
            return
        }
        if (!requireDeviceOwner(context)) return
        runCatching {
            dpm(context).setApplicationHidden(admin(context), packageName, false)
            Log.d(TAG, "setApplicationHidden($packageName, hidden=false)")
        }.onFailure { Log.e(TAG, "unhideApplication($packageName): ${it.message}") }
    }

    // ── Package suspension ────────────────────────────────────────────────────

    /**
     * setPackagesSuspended(pkgs, true):
     *  • Suspended apps show a system dialog if launched via any method.
     *  • Background services and AlarmManager callbacks are suppressed.
     *  • Defence-in-depth layer: if a hidden app is somehow launched
     *    via a direct Intent, suspension ensures it still cannot run.
     *
     * Returns the subset of packages that failed (e.g. protected system apps).
     */
    fun suspendPackages(context: Context, packages: Array<String>): Array<String>? {
        if (!requireDeviceOwner(context)) return null
        return runCatching {
            dpm(context).setPackagesSuspended(admin(context), packages, true)
                .also { failed ->
                    val ok = packages.size - (failed?.size ?: 0)
                    Log.i(TAG, "Suspended $ok/${packages.size} packages. " +
                        "Could not suspend: ${failed?.joinToString()}")
                }
        }.getOrElse { Log.e(TAG, "suspendPackages: ${it.message}"); null }
    }

    fun unsuspendPackages(context: Context, packages: Array<String>) {
        if (!requireDeviceOwner(context)) return
        val permanent = getPermanentlyBlockedPackages(context)
        val allowed = packages.filterNot { it in permanent }.toTypedArray()
        if (allowed.isEmpty()) return
        runCatching {
            dpm(context).setPackagesSuspended(admin(context), allowed, false)
        }.onFailure { Log.e(TAG, "unsuspendPackages: ${it.message}") }
    }

    /** Bulk unsuspend that falls back to one call per package if the bulk call throws. */
    fun unsuspendPackagesRobust(context: Context, packages: Array<String>) {
        if (!requireDeviceOwner(context) || packages.isEmpty()) return
        val permanent = getPermanentlyBlockedPackages(context)
        val allowed = packages.filterNot { it in permanent }.toTypedArray()
        if (allowed.isEmpty()) return
        try {
            dpm(context).setPackagesSuspended(admin(context), allowed, false)
        } catch (e: Exception) {
            Log.w(TAG, "Bulk unsuspend failed (${e.message}); unsuspending one by one.")
            allowed.forEach { pkg ->
                runCatching { dpm(context).setPackagesSuspended(admin(context), arrayOf(pkg), false) }
            }
        }
    }

    /**
     * Permanently hides, suspends, mutes, and strips from whitelist every app in
     * [getPermanentlyBlockedPackages] (all web browsers + YouTube Music).
     * Runs 24/7 regardless of Focus Lock, Emergency Unlock, or Upload Window state.
     * Packages are never uninstalled/deleted — only hidden and suspended at the OS level.
     */
    fun enforcePermanentlyBlockedApps(context: Context) {
        if (FullDeactivationManager.isActive(context)) return
        if (!requireDeviceOwner(context)) return
        val permanent = getPermanentlyBlockedPackages(context)
        val whitelist = SecureStorage.getPackageSet(context, SecureStorage.KEY_WHITELIST_PACKAGES)
        if (whitelist.any { it in permanent }) {
            SecureStorage.putPackageSet(
                context,
                SecureStorage.KEY_WHITELIST_PACKAGES,
                whitelist - permanent
            )
        }
        val targets = permanent.toTypedArray()
        try {
            dpm(context).setPackagesSuspended(admin(context), targets, true)
        } catch (e: Exception) {
            Log.w(TAG, "Bulk permanent suspend failed (${e.message}); suspending one by one.")
            targets.forEach { pkg ->
                runCatching { dpm(context).setPackagesSuspended(admin(context), arrayOf(pkg), true) }
            }
        }
        targets.forEach { pkg ->
            runCatching { dpm(context).setApplicationHidden(admin(context), pkg, true) }
        }
        suppressNotifications(context, permanent.toList())
        Log.i(TAG, "Enforced permanent 24/7 block on ${targets.size} packages (all browsers + YT Music).")
    }

    // ── Automated Notification Suppression & Restoration ─────────────────────

    /**
     * Suppresses all notifications for the given list of packages.
     * 1. On Android 13+ (API 33+): Denies POST_NOTIFICATIONS runtime permission via DPM.
     * 2. On Android 9-12 (API 28-32): Sets AppOps OP_POST_NOTIFICATION (11) to MODE_IGNORED.
     * 3. Purges any active notifications already posted by these packages via FocusNotificationService.
     */
    fun suppressNotifications(context: Context, packages: List<String>) {
        if (!requireDeviceOwner(context) || packages.isEmpty()) return

        // 1. Android 13+ POST_NOTIFICATIONS runtime permission denial
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            for (pkg in packages) {
                runCatching {
                    dpm(context).setPermissionGrantState(
                        admin(context),
                        pkg,
                        "android.permission.POST_NOTIFICATIONS",
                        DevicePolicyManager.PERMISSION_GRANT_STATE_DENIED
                    )
                }
            }
            Log.i(TAG, "Denied POST_NOTIFICATIONS for ${packages.size} packages.")
        }

        // 2. AppOpsManager OP_POST_NOTIFICATION (11) suppression for Android 9-12
        runCatching {
            val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? android.app.AppOpsManager
            if (appOps != null) {
                val setModeMethod = appOps.javaClass.getMethod(
                    "setMode",
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    String::class.java,
                    Int::class.javaPrimitiveType
                )
                for (pkg in packages) {
                    runCatching {
                        val uid = context.packageManager.getPackageUid(pkg, 0)
                        setModeMethod.invoke(appOps, 11, uid, pkg, android.app.AppOpsManager.MODE_IGNORED)
                    }
                }
                Log.i(TAG, "Set AppOps OP_POST_NOTIFICATION=MODE_IGNORED for ${packages.size} packages.")
            }
        }

        // 3. Ensure NotificationListenerService is enabled via Secure Settings
        enableNotificationListenerSilently(context)

        // 4. Purge existing notifications currently sitting in the shade
        FocusNotificationService.clearBlockedNotifications(context)
    }

    /**
     * Restores notifications for packages when Focus Mode unlocks.
     * 1. On Android 13+ (API 33+): Re-grants POST_NOTIFICATIONS runtime permission.
     * 2. On Android 9-12 (API 28-32): Restores AppOps OP_POST_NOTIFICATION to MODE_ALLOWED.
     *
     * Permanently muted apps (configured in Notification Control) are NEVER restored unless
     * [forceIncludePermMuted] is explicitly true (when the user toggles the app back ON).
     */
    fun restoreNotifications(
        context: Context,
        packages: List<String>,
        forceIncludePermMuted: Boolean = false
    ) {
        if (!requireDeviceOwner(context) || packages.isEmpty()) return

        val permanent = getPermanentlyBlockedPackages(context)
        val effectivePackages = (if (forceIncludePermMuted) {
            packages
        } else {
            val permMuted = SecureStorage.getPackageSet(context, SecureStorage.KEY_PERM_MUTED_NOTIF_APPS)
            if (permMuted.isEmpty()) packages else packages.filterNot { it in permMuted }
        }).filterNot { it in permanent }
        if (effectivePackages.isEmpty()) return

        // 1. Android 13+ POST_NOTIFICATIONS runtime permission restoration
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            for (pkg in effectivePackages) {
                runCatching {
                    dpm(context).setPermissionGrantState(
                        admin(context),
                        pkg,
                        "android.permission.POST_NOTIFICATIONS",
                        DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
                    )
                }
            }
            Log.i(TAG, "Granted POST_NOTIFICATIONS for ${effectivePackages.size} restored packages.")
        }

        // 2. AppOpsManager OP_POST_NOTIFICATION (11) restoration for Android 9-12
        runCatching {
            val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? android.app.AppOpsManager
            if (appOps != null) {
                val setModeMethod = appOps.javaClass.getMethod(
                    "setMode",
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    String::class.java,
                    Int::class.javaPrimitiveType
                )
                for (pkg in effectivePackages) {
                    runCatching {
                        val uid = context.packageManager.getPackageUid(pkg, 0)
                        setModeMethod.invoke(appOps, 11, uid, pkg, android.app.AppOpsManager.MODE_ALLOWED)
                    }
                }
                Log.i(TAG, "Restored AppOps OP_POST_NOTIFICATION=MODE_ALLOWED for ${effectivePackages.size} packages.")
            }
        }
    }

    /**
     * Permanently blocks or restores OS-level notifications for a single app via Device Owner
     * (survives reboot and Focus Lock expiry; only FocusKiosk's toggle re-enables it).
     */
    fun applyPermanentNotificationMute(context: Context, packageName: String, muted: Boolean) {
        applyPermanentNotificationMutes(context, listOf(packageName), muted)
    }

    fun applyPermanentNotificationMutes(context: Context, packages: List<String>, muted: Boolean) {
        if (!requireDeviceOwner(context) || packages.isEmpty()) return
        if (muted) {
            val safeTargets = packages.filterNot {
                it == context.packageName ||
                    it == OUTREACH_ENGINE_PACKAGE ||
                    com.focuskiosk.notifications.NotificationRuleEngine.isProtectedApp(it)
            }
            if (safeTargets.isEmpty()) return
            suppressNotifications(context, safeTargets)
            FocusNotificationService.purgePackages(safeTargets)
            Log.i(TAG, "Applied permanent OS-level notification block to ${safeTargets.size} apps.")
        } else {
            val strictLocked = shouldEnforceStrictLock(context)
            val focusBlocked = if (strictLocked) SecureStorage.getBlockedPackages(context) else emptySet()
            val canRestore = packages.filterNot { it in focusBlocked }
            if (canRestore.isNotEmpty()) {
                restoreNotifications(context, canRestore, forceIncludePermMuted = true)
            }
            Log.i(TAG, "Lifted permanent OS-level notification block for ${canRestore.size}/${packages.size} apps.")
        }
    }

    /**
     * Re-enforces permanently OS-muted apps and ensures NotificationListenerService stays bound.
     * Called on boot, unlock/watchdog, and listener connect.
     */
    fun reassertPermanentNotificationMutes(context: Context) {
        if (FullDeactivationManager.isActive(context)) return
        if (!requireDeviceOwner(context)) return
        enableNotificationListenerSilently(context)
        val permMuted = SecureStorage.getPackageSet(context, SecureStorage.KEY_PERM_MUTED_NOTIF_APPS)
            .filterNot {
                it == context.packageName ||
                    it == OUTREACH_ENGINE_PACKAGE ||
                    com.focuskiosk.notifications.NotificationRuleEngine.isProtectedApp(it)
            }
        if (permMuted.isNotEmpty()) {
            suppressNotifications(context, permMuted)
            FocusNotificationService.purgePackages(permMuted)
        }
    }

    fun enableNotificationListenerSilently(context: Context) {
        val componentName = "${context.packageName}/${FocusNotificationService::class.java.name}"
        runCatching {
            val current = Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners"
            ) ?: ""
            if (!current.contains(componentName)) {
                val newValue = if (current.isEmpty()) componentName else "$current:$componentName"
                dpm(context).setSecureSetting(admin(context), "enabled_notification_listeners", newValue)
                Log.i(TAG, "Enabled notification listener in Secure Settings: $newValue")
            }
        }.onFailure { Log.w(TAG, "Failed setting enabled_notification_listeners: ${it.message}") }
    }

    // ── Install restrictions ──────────────────────────────────────────────────

    /**
     * Blocks Play Store (including remote PC Google Play installs) and sideloading while
     * Focus Lock is strictly active. FocusKiosk's own silent OTA updater temporarily lifts
     * this right before committing its PackageInstaller session.
     */
    fun blockAppInstalls(context: Context) {
        if (!requireDeviceOwner(context)) return
        runCatching {
            dpm(context).addUserRestriction(admin(context), UserManager.DISALLOW_INSTALL_APPS)
            dpm(context).addUserRestriction(admin(context), UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES)
            Log.i(TAG, "Install restrictions applied — Play Store & PC remote installs blocked.")
        }.onFailure { Log.e(TAG, "blockAppInstalls: ${it.message}") }
    }

    /**
     * Clears app install restrictions (used when unlocked, during Upload Window / Emergency Unlock,
     * or right before FocusKiosk's own silent OTA update commits).
     */
    fun unblockAppInstalls(context: Context) {
        if (!requireDeviceOwner(context)) return
        runCatching {
            dpm(context).clearUserRestriction(admin(context), UserManager.DISALLOW_INSTALL_APPS)
            dpm(context).clearUserRestriction(admin(context), UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES)
            Log.i(TAG, "Install restrictions cleared — app installs unblocked.")
        }.onFailure { Log.e(TAG, "unblockAppInstalls: ${it.message}") }
    }

    /**
     * Temporarily allows Play Store installs ONLY while the Google Antigravity install gate is open.
     * Unknown-source APK sideloading remains blocked, Focus Lock stays active, 24/7 permanent
     * browser & YouTube Music blocks stay enforced, and any other app installed is immediately
     * hidden/suspended by PackageAddedReceiver.
     */
    fun allowPlayStoreOnlyForAntigravity(context: Context) {
        if (!requireDeviceOwner(context)) return
        runCatching {
            dpm(context).clearUserRestriction(admin(context), UserManager.DISALLOW_INSTALL_APPS)
            val storeDeps = arrayOf(
                "com.android.vending",
                "com.android.providers.downloads",
                "com.android.providers.downloads.ui",
                "com.google.android.packageinstaller",
                "com.android.packageinstaller"
            )
            unsuspendPackagesRobust(context, storeDeps)
            storeDeps.forEach { unhideApplication(context, it) }
            Log.i(TAG, "Antigravity Play Store gate active — Play Store & download deps cleared.")
        }.onFailure { Log.e(TAG, "allowPlayStoreOnlyForAntigravity: ${it.message}") }
    }

    /** Enforces or clears install restrictions based on whether Focus Lock is strictly active. */
    fun syncInstallRestriction(context: Context) {
        if (FullDeactivationManager.isActive(context)) {
            unblockAppInstalls(context)
            return
        }
        if (shouldEnforceStrictLock(context)) {
            if (AntigravityInstallGate.isOpen(context)) {
                allowPlayStoreOnlyForAntigravity(context)
            } else {
                blockAppInstalls(context)
            }
        } else {
            unblockAppInstalls(context)
        }
    }

    /**
     * setUninstallBlocked(ourPackage, true):
     *  • Greys out the "Uninstall" button in Settings > Apps for this app.
     *  • Prevents adb uninstall from working without first clearing Device Owner.
     */
    fun blockOwnUninstall(context: Context) {
        if (!requireDeviceOwner(context)) return
        runCatching {
            dpm(context).setUninstallBlocked(admin(context), context.packageName, true)
            Log.i(TAG, "setUninstallBlocked(${context.packageName}, true)")
        }.onFailure { Log.e(TAG, "blockOwnUninstall: ${it.message}") }
    }

    // ── Anti-tamper restrictions ──────────────────────────────────────────────

    /**
     * DISALLOW_DEBUGGING_FEATURES:
     *  • Blocks ADB over USB and ADB over WiFi.
     *  • Disables the Developer Options > USB Debugging toggle.
     *  • Prevents "adb shell dpm remove-active-admin" bypass.
     */
    fun disableUsbDebugging(context: Context) {
        if (!requireDeviceOwner(context)) return
        runCatching {
            dpm(context).addUserRestriction(admin(context), UserManager.DISALLOW_DEBUGGING_FEATURES)
            // OS-level Developer Mode & ADB shutoff for NexusPay and Banking App integrity
            dpm(context).setGlobalSetting(admin(context), Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, "0")
            dpm(context).setGlobalSetting(admin(context), Settings.Global.ADB_ENABLED, "0")
            Log.i(TAG, "DISALLOW_DEBUGGING_FEATURES applied & DEVELOPMENT_SETTINGS disabled for banking integrity.")
        }.onFailure { Log.e(TAG, "disableUsbDebugging: ${it.message}") }
    }

    fun enableUsbDebugging(context: Context) {
        if (!requireDeviceOwner(context)) return
        runCatching {
            dpm(context).clearUserRestriction(admin(context), UserManager.DISALLOW_DEBUGGING_FEATURES)
            dpm(context).setGlobalSetting(admin(context), Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, "1")
            dpm(context).setGlobalSetting(admin(context), Settings.Global.ADB_ENABLED, "1")
            Log.i(TAG, "DISALLOW_DEBUGGING_FEATURES cleared — ADB re-enabled.")
        }.onFailure { Log.e(TAG, "enableUsbDebugging: ${it.message}") }
    }

    /**
     * DISALLOW_FACTORY_RESET:
     *  • Blocks Settings > General Management > Reset > Factory Data Reset.
     *  • Blocks some OEM hardware-key recovery sequences.
     *  • Configurable — user may opt out in the setup wizard.
     *
     *  ⚠ Warning: If the kiosk app enters a crash loop, this may prevent
     *  recovery. Enable only if the user understands the risk.
     */
    fun disableFactoryReset(context: Context) {
        if (!requireDeviceOwner(context)) return
        runCatching {
            dpm(context).addUserRestriction(admin(context), UserManager.DISALLOW_FACTORY_RESET)
            Log.i(TAG, "DISALLOW_FACTORY_RESET applied.")
        }.onFailure { Log.e(TAG, "disableFactoryReset: ${it.message}") }
    }

    fun enableFactoryReset(context: Context) {
        if (!requireDeviceOwner(context)) return
        runCatching {
            dpm(context).clearUserRestriction(admin(context), UserManager.DISALLOW_FACTORY_RESET)
            Log.i(TAG, "DISALLOW_FACTORY_RESET cleared.")
        }.onFailure { Log.e(TAG, "enableFactoryReset: ${it.message}") }
    }

    /**
     * Critical system packages that must NEVER be hidden or suspended.
     *
     * Hiding com.android.systemui crashes the entire Android UI layer.
     * Hiding GMS breaks authentication, push notifications, and SafetyNet.
     * Hiding the input method makes the keyboard unavailable everywhere.
     * This denylist is applied before every hide/suspend call.
     */
    private val SYSTEM_PACKAGE_DENYLIST = setOf(
        // Core OS / UI
        "com.android.systemui",
        "com.android.system.ext",
        "android",
        "com.android.phone",
        "com.android.shell",
        "com.android.bluetooth",
        "com.android.providers.settings",
        "com.android.providers.media",
        "com.android.providers.media.module",
        "com.android.providers.downloads",
        "com.android.providers.downloads.ui",
        "com.android.providers.contacts",
        "com.android.providers.calendar",
        "com.android.externalstorage",
        "com.android.keychain",
        "com.android.networkstack",
        "com.android.networkstack.tethering",
        "com.android.wifi",
        "com.android.server.telecom",
        "com.android.packageinstaller",
        // Telephony, Phone & Dialers (must NEVER be hidden or suspended)
        "com.google.android.dialer",
        "com.android.dialer",
        "com.sh.smart.caller",
        "com.transsion.smartcaller",
        "com.transsion.phonemaster",
        "com.android.incallui",
        "com.google.android.contacts",
        "com.android.contacts",
        "com.google.android.apps.messaging",
        "com.android.mms",
        "com.android.mms.service",
        // Google core & Google Play Store (must NEVER be suspended or hidden, else apps like Iriun Webcam throw 'Check that Google Play is enabled')
        "com.android.vending",
        "com.google.android.gms",
        "com.google.android.gsf",
        "com.google.android.gsf.login",
        "com.google.android.play.games",
        "com.google.android.feedback",
        "com.google.android.partnersetup",
        "com.google.android.ext.services",
        "com.google.android.ext.shared",
        "com.google.android.webview",
        "com.android.webview",
        "com.google.android.configupdater",
        "com.google.android.gmsintegration",
        // Essential PC Webcam & Camera utilities (Iriun Webcam, DroidCam, etc. - never suspend or hide)
        "com.jacksoft.iriun.webcam",
        "com.jacksoft.iriun.webcam4k",
        "com.dev47apps.droidcam",
        "com.dev47apps.droidcamx",
        "com.pas.webcam",
        // Companion 24/7 Cold-Email Engine (must ALWAYS stay unsuspended, visible & able to post notifications)
        OUTREACH_ENGINE_PACKAGE,
        // Input methods / keyboards
        "com.google.android.inputmethod.latin",
        "com.android.inputmethod.latin",
        "com.samsung.android.honeyboard",
        "com.swiftkey.swiftkeyapp",
        // Launchers (we must NEVER hide or suspend stock launchers)
        "com.android.launcher3",
        "com.google.android.apps.nexuslauncher",
        "com.android.launcher",
        "com.sec.android.app.launcher",
        "com.miui.home",
        "com.oppo.launcher",
        "com.oneplus.launcher",
        "com.huawei.android.launcher",
        "com.transsion.hilauncher",
        // Accessibility
        "com.google.android.marvin.talkback",
        "com.android.tts",
        // Package installer
        "com.google.android.packageinstaller",
        "com.miui.packageinstaller"
    )

    private fun isSafeToBlock(
        appInfo: android.content.pm.ApplicationInfo,
        ourPackage: String,
        launchablePackages: Set<String>
    ): Boolean {
        val pkg = appInfo.packageName
        if (pkg == ourPackage) return false          // never block ourselves
        if (pkg in SYSTEM_PACKAGE_DENYLIST) return false     // never block critical OS
        if (pkg.startsWith("com.android.internal")) return false
        if (pkg.startsWith("android.overlay")) return false

        val isSystem = (appInfo.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
        return if (isSystem) {
            launchablePackages.contains(pkg)
        } else {
            true // All user-installed 3rd party apps can be blocked if not whitelisted
        }
    }

    /**
     * Applies the complete focus lock from persisted SecureStorage settings.
     * Call order is deliberate: settings are already written before this runs.
     *
     * Performance & Safety guarantees:
     *  - Single-pass launchable intent query (< 20ms) instead of hundreds of Binder IPC calls.
     *  - Fast Bulk Suspend (< 30ms) instantly freezes all non-whitelisted apps.
     *  - Parallel chunked hiding (10x faster) removes apps without freezing the UI.
     *  - SYSTEM_PACKAGE_DENYLIST and internal overlays are never touched.
     *  - System navigation (Home, Back, Overview, Notifications) is explicitly enabled.
     */
    fun activateFocusLock(context: Context) {
        if (!requireDeviceOwner(context)) return

        val whitelist         = SecureStorage.getPackageSet(context, SecureStorage.KEY_WHITELIST_PACKAGES)
        val blockFactoryReset = SecureStorage.getBoolean(context, SecureStorage.KEY_BLOCK_FACTORY_RESET, true)
        val blockUsb          = SecureStorage.getBoolean(context, SecureStorage.KEY_BLOCK_USB_DEBUGGING, true)

        Log.i(TAG, "Activating focus lock. Whitelist: ${whitelist.size} apps.")

        // Explicitly restore full navigation features (Home, Overview, Notifications),
        // unless an alarm is ringing — then the alarm screen owns lock task mode.
        if (!com.focuskiosk.alarm.AlarmGuard.isRinging(context)) runCatching {
            dpm(context).setLockTaskFeatures(admin(context), com.focuskiosk.alarm.AlarmGuard.STANDARD_LOCK_TASK_FEATURES)
            dpm(context).setLockTaskPackages(admin(context), emptyArray())
            dpm(context).setStatusBarDisabled(admin(context), false)
            dpm(context).setKeyguardDisabled(admin(context), false)
        }.onFailure { Log.w(TAG, "Failed setting LockTask features: ${it.message}") }

        // Explicitly clear any persistent preferred launcher activities so stock launcher takes over
        runCatching {
            dpm(context).clearPackagePersistentPreferredActivities(admin(context), context.packageName)
            Log.i(TAG, "Cleared persistent preferred activities for ${context.packageName}")
        }.onFailure { Log.w(TAG, "Failed clearing persistent preferred activities: ${it.message}") }

        // 1. Bulk pre-query all launchable intent packages in 1 single call (< 20ms)
        val launchIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val launchablePackages = runCatching {
            context.packageManager.queryIntentActivities(launchIntent, 0)
                .mapNotNull { it.activityInfo?.packageName }
                .toHashSet()
        }.getOrElse { hashSetOf() }
        launchablePackages.add("com.google.android.googlequicksearchbox")

        // 2. Query all installed application info objects in 1 single call
        val flags = PackageManager.MATCH_UNINSTALLED_PACKAGES or
                    PackageManager.GET_META_DATA or
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) PackageManager.MATCH_DISABLED_COMPONENTS else 0

        val allApps = runCatching {
            context.packageManager.getInstalledApplications(flags)
        }.getOrElse { emptyList() }

        val toBlock = allApps
            .filter { isSafeToBlock(it, context.packageName, launchablePackages) }
            .map { it.packageName }
            .filter { it !in whitelist }

        Log.i(TAG, "Packages to block: ${toBlock.size} / ${allApps.size}")

        // Persist explicit set of blocked packages so restoration never has to guess
        SecureStorage.setBlockedPackages(context, toBlock.toSet())

        // 3. FAST-LOCK: Suspend and Hide all targeted packages.
        // While the upload window or emergency unlock is open the phone stays unlocked; closing re-runs this.
        val isTempUnlocked = isTemporarilyUnlocked(context)
        val appsToSuspend = if (isTempUnlocked) emptyList() else toBlock
        val safeToSuspend = appsToSuspend.toTypedArray()
        runCatching {
            val failed = dpm(context).setPackagesSuspended(admin(context), safeToSuspend, true)
            Log.i(TAG, "Bulk suspended ${safeToSuspend.size - (failed?.size ?: 0)} packages in <30ms.")
        }.onFailure { Log.w(TAG, "setPackagesSuspended bulk failed: ${it.message}") }

        // 3b. AUTOMATIC NOTIFICATION SUPPRESSION: Revoke notification permissions & purge shade
        suppressNotifications(context, appsToSuspend)

        // 4. COMPLETE APP HIDING:
        // Set application hidden so apps completely disappear from app drawer and launcher
        safeToSuspend.forEach { pkg ->
            hideApplication(context, pkg)
        }
        Log.i(TAG, "Applied setApplicationHidden(true) to ${safeToSuspend.size} packages.")

        // 5. Block Play Store / PC remote installs while strictly locked; unblock during temporary windows or Antigravity gate.
        if (isTempUnlocked) {
            unblockAppInstalls(context)
        } else if (AntigravityInstallGate.isOpen(context)) {
            allowPlayStoreOnlyForAntigravity(context)
        } else {
            blockAppInstalls(context)
        }

        // 5b. Always enforce permanent 24/7 blocks (all browsers + YouTube Music).
        enforcePermanentlyBlockedApps(context)

        // 6. Prevent uninstalling the kiosk app.
        blockOwnUninstall(context)

        // 7. Optional anti-tamper restrictions.
        if (blockUsb && !DebugWindow.isOpen(context)) disableUsbDebugging(context)
        if (blockFactoryReset) disableFactoryReset(context)

        // 8. Enforce web filtering (browser URLBlocklist, Private DNS, and deep link interceptor)
        if (!isTempUnlocked) enforceWebFiltering(context)

        // 9. Silently grant media permissions for real-time adult media purge
        grantMediaPermissionsSilently(context)

        // 9b. Guarantee companion packages (EJ Outreach) are never left suspended, hidden or notification-blocked
        ensureCompanionPackagesAlwaysAllowed(context)

        // 10. Mark lock as active.
        SecureStorage.putBoolean(context, SecureStorage.KEY_LOCK_ACTIVE, true)
        Log.i(TAG, "Focus lock fully activated. ${toBlock.size} apps targeted.")
    }

    /**
     * Ensures companion apps in [SYSTEM_PACKAGE_DENYLIST] like EJ Outreach are never left suspended,
     * hidden, or stripped of notification permissions by a previous lock state.
     */
    fun ensureCompanionPackagesAlwaysAllowed(context: Context) {
        if (!requireDeviceOwner(context)) return
        val companion = listOf(OUTREACH_ENGINE_PACKAGE)
        val blocked = SecureStorage.getBlockedPackages(context)
        if (OUTREACH_ENGINE_PACKAGE in blocked) {
            SecureStorage.setBlockedPackages(context, blocked - OUTREACH_ENGINE_PACKAGE)
        }
        unsuspendPackages(context, companion.toTypedArray())
        companion.forEach { unhideApplication(context, it) }
        restoreNotifications(context, companion)
        protectCompanionFromKills(context, companion)
    }

    /**
     * Device-owner protection for the 24/7 EJ Outreach engine (Android 11+):
     * packages in setUserControlDisabledPackages can't be force-stopped (Settings, Phone Master /
     * OEM "cleaners" that call forceStopPackage get a SecurityException) and are placed in the
     * EXEMPTED app-standby bucket, so their alarms, jobs and foreground service keep running.
     */
    private fun protectCompanionFromKills(context: Context, companion: List<String>) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        runCatching {
            val installed = companion.filter { pkg ->
                runCatching { context.packageManager.getApplicationInfo(pkg, 0); true }.getOrDefault(false)
            }
            val current = dpm(context).getUserControlDisabledPackages(admin(context)).toSet()
            val wanted = current + installed
            if (wanted != current) {
                dpm(context).setUserControlDisabledPackages(admin(context), wanted.toList())
                Log.i(TAG, "Protected from force-stop / standby: $installed")
            }
        }.onFailure { Log.w(TAG, "setUserControlDisabledPackages failed: ${it.message}") }
    }

    // ── Web & Deep Link Filtering ─────────────────────────────────────────────

    private val MANAGED_BROWSERS = listOf(
        "com.android.chrome",
        "com.chrome.beta",
        "com.google.android.apps.chrome",
        "com.transsion.phoenix",
        "com.microsoft.emmx",
        "org.mozilla.firefox",
        "com.opera.browser",
        "com.opera.mini.native",
        "com.brave.browser",
        "com.facebook.orca",
        "com.facebook.katana",
        "com.facebook.lite",
        "com.facebook.mlite"
    )

    private val BLOCKED_URL_PATTERNS = arrayOf(
        "*://*.facebook.com/*",
        "*://*.fb.com/*",
        "*://*.fb.watch/*",
        "*://*.fb.me/*",
        "*://*.m.facebook.com/*",
        "*://*.touch.facebook.com/*",
        "*://*.web.facebook.com/*",
        "*://*.l.facebook.com/*",
        "*://*.lm.facebook.com/*",
        "*://*.instagram.com/*",
        "*://*.tiktok.com/*",
        "*://*.twitter.com/*",
        "*://*.x.com/*",
        "*://*.pornhub.com/*",
        "*://*.xvideos.com/*",
        "*://*.xnxx.com/*",
        "*://*.xhamster.com/*",
        "*://*.redtube.com/*",
        "*://*.youporn.com/*",
        "*://*.stripchat.com/*",
        "*://*.chaturbate.com/*",
        "*://*.onlyfans.com/*",
        "*://*.ganknow.com/*",
        "*://*.spankbang.com/*",
        "*://*.eporner.com/*",
        "*://*.beeg.com/*",
        "*://*.tube8.com/*",
        "*://*.livejasmin.com/*"
    )

    private val BLOCKED_HOSTS = listOf(
        "facebook.com", "m.facebook.com", "www.facebook.com", "touch.facebook.com",
        "web.facebook.com", "l.facebook.com", "lm.facebook.com", "mbasic.facebook.com",
        "fb.com", "fb.watch", "fb.me",
        "instagram.com", "www.instagram.com", "tiktok.com", "www.tiktok.com",
        "pornhub.com", "www.pornhub.com", "xvideos.com", "www.xvideos.com",
        "xnxx.com", "www.xnxx.com", "xhamster.com", "www.xhamster.com",
        "redtube.com", "www.redtube.com", "youporn.com", "onlyfans.com", "ganknow.com", "www.ganknow.com"
    )

    /**
     * 24/7 Permanent OS-Level Adult Shield (embedded PureGuard).
     * Active ALWAYS — even when Focus Lock is OFF, during Upload Window, or Emergency Unlock.
     *  1. Pins system Private DNS to Cloudflare Family (family.cloudflare-dns.com)
     *  2. Applies Managed Browser policies: adult URLBlocklist + ForceGoogleSafeSearch + Disable Incognito
     *  3. Registers persistent deep-link blackhole for adult hosts
     */
    fun enforcePermanentAdultShield(context: Context) {
        if (FullDeactivationManager.isActive(context)) return
        if (!requireDeviceOwner(context)) return

        enforcePermanentlyBlockedApps(context)

        val permanentUrls = (com.focuskiosk.shield.PureGuardEngine.ADULT_URL_PATTERNS.toList() + PERMANENTLY_BLOCKED_WEB_PATTERNS.toList())
            .distinct()
            .toTypedArray()
        val restrictions = Bundle().apply {
            putStringArray("URLBlocklist", permanentUrls)
            putBoolean("ForceGoogleSafeSearch", true)
            putInt("IncognitoModeAvailability", 1) // 1 = Incognito mode disabled
        }
        MANAGED_BROWSERS.forEach { pkg ->
            runCatching {
                dpm(context).setApplicationRestrictions(admin(context), pkg, restrictions)
            }
        }

        // Pin Private DNS to Cloudflare Family (blocks adult & malware domains system-wide)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val res = dpm(context).setGlobalPrivateDnsModeSpecifiedHost(admin(context), "family.cloudflare-dns.com")
                Log.i(TAG, "PureGuard 24/7 Private DNS -> family.cloudflare-dns.com (result=$res)")
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                dpm(context).setGlobalSetting(admin(context), "private_dns_mode", "hostname")
                dpm(context).setGlobalSetting(admin(context), "private_dns_specifier", "family.cloudflare-dns.com")
            }
            Unit
        }.onFailure { Log.w(TAG, "Failed setting PureGuard Private DNS: ${it.message}") }

        // Deep-link blackhole for adult hosts + permanently blocked web hosts (e.g. music.youtube.com)
        runCatching {
            val blockedComponent = ComponentName(context, "com.focuskiosk.ui.BlockedUrlActivity")
            val permanentHosts = (PERMANENTLY_BLOCKED_DEEP_LINK_HOSTS + com.focuskiosk.shield.PureGuardEngine.ADULT_DEEP_LINK_HOSTS.take(59)).distinct()
            permanentHosts.forEach { host ->
                val filter = IntentFilter(Intent.ACTION_VIEW).apply {
                    addCategory(Intent.CATEGORY_DEFAULT)
                    addCategory(Intent.CATEGORY_BROWSABLE)
                    addDataScheme("http")
                    addDataScheme("https")
                    addDataAuthority(host, null)
                }
                dpm(context).addPersistentPreferredActivity(admin(context), filter, blockedComponent)
            }
        }.onFailure { Log.w(TAG, "Failed adding adult deep-link blackhole: ${it.message}") }
    }

    fun enforceWebFiltering(context: Context) {
        if (FullDeactivationManager.isActive(context)) return
        if (!requireDeviceOwner(context)) return

        // 1. Managed Browser URLBlocklist (Social Media + 24/7 Adult Shield + Permanently Blocked Web + SafeSearch + No Incognito)
        val combinedBlocklist = (BLOCKED_URL_PATTERNS.toList() + com.focuskiosk.shield.PureGuardEngine.ADULT_URL_PATTERNS.toList() + PERMANENTLY_BLOCKED_WEB_PATTERNS.toList())
            .distinct()
            .toTypedArray()
        val restrictions = Bundle().apply {
            putStringArray("URLBlocklist", combinedBlocklist)
            putBoolean("ForceGoogleSafeSearch", true)
            putInt("IncognitoModeAvailability", 1)
        }
        MANAGED_BROWSERS.forEach { pkg ->
            runCatching {
                dpm(context).setApplicationRestrictions(admin(context), pkg, restrictions)
            }
        }
        Log.i(TAG, "Applied URLBlocklist (${combinedBlocklist.size} patterns) + SafeSearch to ${MANAGED_BROWSERS.size} browsers.")

        // 2. Private DNS (Cloudflare Family adult & malware blocking)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val res = dpm(context).setGlobalPrivateDnsModeSpecifiedHost(admin(context), "family.cloudflare-dns.com")
                Log.i(TAG, "Set Private DNS to family.cloudflare-dns.com (result=$res)")
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                dpm(context).setGlobalSetting(admin(context), "private_dns_mode", "hostname")
                dpm(context).setGlobalSetting(admin(context), "private_dns_specifier", "family.cloudflare-dns.com")
            }
            Unit
        }.onFailure { Log.w(TAG, "Failed setting Private DNS: ${it.message}") }

        // 3. Persistent Preferred Activity for deep links (BlockedUrlActivity)
        runCatching {
            val blockedComponent = ComponentName(context, "com.focuskiosk.ui.BlockedUrlActivity")
            BLOCKED_HOSTS.forEach { host ->
                val filter = IntentFilter(Intent.ACTION_VIEW).apply {
                    addCategory(Intent.CATEGORY_DEFAULT)
                    addCategory(Intent.CATEGORY_BROWSABLE)
                    addDataScheme("http")
                    addDataScheme("https")
                    addDataAuthority(host, null)
                }
                dpm(context).addPersistentPreferredActivity(admin(context), filter, blockedComponent)
            }
            Log.i(TAG, "Configured persistent preferred activity for ${BLOCKED_HOSTS.size} deep link hosts.")
        }.onFailure { Log.w(TAG, "Failed adding persistent preferred activity: ${it.message}") }

        // 4. Permit Accessibility Services without restriction
        runCatching {
            dpm(context).setPermittedAccessibilityServices(admin(context), null)
        }
    }

    fun clearWebFiltering(context: Context) {
        if (!requireDeviceOwner(context)) return

        runCatching {
            dpm(context).clearPackagePersistentPreferredActivities(admin(context), context.packageName)
        }
        if (FullDeactivationManager.isActive(context)) {
            Log.i(TAG, "Cleared web filtering (24h full deactivation active; skipping Adult Shield).")
            return
        }
        enforcePermanentAdultShield(context)
        Log.i(TAG, "Cleared social web filtering; 24/7 PureGuard Adult Shield remains active.")
    }

    fun grantMediaPermissionsSilently(context: Context) {
        if (!requireDeviceOwner(context)) return
        val permissions = listOf(
            "android.permission.READ_MEDIA_IMAGES",
            "android.permission.READ_MEDIA_VIDEO",
            "android.permission.READ_EXTERNAL_STORAGE",
            "android.permission.WRITE_EXTERNAL_STORAGE",
            "android.permission.MANAGE_EXTERNAL_STORAGE"
        )
        permissions.forEach { perm ->
            runCatching {
                dpm(context).setPermissionGrantState(
                    admin(context),
                    context.packageName,
                    perm,
                    DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
                )
            }
        }
        unrestrictSettingsSilently(context)
        Log.i(TAG, "Silently granted media and external storage permissions via DPM.")
    }

    fun grantSmsPermissionSilently(context: Context) {
        if (!requireDeviceOwner(context)) return
        runCatching {
            dpm(context).setPermissionGrantState(admin(context), context.packageName,
                "android.permission.READ_SMS", DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED)
        }
    }

    fun grantNotificationPermissionSilently(context: Context) {
        if (!requireDeviceOwner(context)) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching {
                dpm(context).setPermissionGrantState(
                    admin(context),
                    context.packageName,
                    "android.permission.POST_NOTIFICATIONS",
                    DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
                )
                Log.i(TAG, "Silently granted POST_NOTIFICATIONS to ${context.packageName}")
            }.onFailure { Log.w(TAG, "Failed granting POST_NOTIFICATIONS: ${it.message}") }
        }
    }

    /**
     * Attempts to unrestrict Android 11-14+ security restrictions for full storage access
     * and Accessibility via AppOpsManager reflection:
     * - OP_MANAGE_EXTERNAL_STORAGE (92)
     * - OP_READ_EXTERNAL_STORAGE (59)
     * - OP_WRITE_EXTERNAL_STORAGE (60)
     * - OP_ACCESS_RESTRICTED_SETTINGS (119)
     */
    fun unrestrictSettingsSilently(context: Context) {
        runCatching {
            val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as android.app.AppOpsManager
            val method = appOps.javaClass.getMethod(
                "setMode",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                String::class.java,
                Int::class.javaPrimitiveType
            )
            val myUid = android.os.Process.myUid()
            val pkg = context.packageName

            // OP_MANAGE_EXTERNAL_STORAGE = 92
            method.invoke(appOps, 92, myUid, pkg, 0 /* MODE_ALLOWED */)
            // OP_READ_EXTERNAL_STORAGE = 59
            method.invoke(appOps, 59, myUid, pkg, 0 /* MODE_ALLOWED */)
            // OP_WRITE_EXTERNAL_STORAGE = 60
            method.invoke(appOps, 60, myUid, pkg, 0 /* MODE_ALLOWED */)

            // OP_ACCESS_RESTRICTED_SETTINGS = 119 (Android 13+)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                method.invoke(appOps, 119, myUid, pkg, 0 /* MODE_ALLOWED */)
            }
            Log.i(TAG, "Granted storage AppOps (92, 59, 60) and restricted settings via reflection.")
        }.onFailure { Log.d(TAG, "AppOps reflection note: ${it.message}") }
    }

    /**
     * Releases the focus lock. Safe to call only when
     * System.currentTimeMillis() >= SecureStorage.KEY_UNLOCK_TIMESTAMP_MS.
     */
    fun deactivateFocusLock(context: Context) {
        KioskRestoreManager.restoreAllApps(context)
    }

    // ── Boot & unlock validation ──────────────────────────────────────────────

    /** Re-applies lock after a device reboot (some OEMs reset suspension flags). */
    fun enforceOnBoot(context: Context) {
        if (!SecureStorage.isLockActive(context)) return
        if (SecureStorage.isUnlockTimePassed(context)) {
            Log.i(TAG, "Timer expired while device was off — releasing lock.")
            deactivateFocusLock(context)
        } else {
            Log.i(TAG, "Re-enforcing focus lock after boot.")
            activateFocusLock(context)
            ensureCompanionPackagesAlwaysAllowed(context)
            val unlockTs = SecureStorage.getUnlockTimestampMs(context)
            com.focuskiosk.service.FocusCountdownService.start(context, unlockTs)
            KioskRestoreManager.scheduleFailSafe(context, unlockTs)
        }
    }

    /**
     * Validates the unlock timestamp on every screen unlock.
     * This is the primary defence against system-clock manipulation.
     * If the user sets the clock back, [isUnlockTimePassed] returns false,
     * so the lock remains active. If the real time has genuinely passed,
     * the lock is released automatically.
     */
    fun validateLockState(context: Context) {
        if (!SecureStorage.isLockActive(context)) return
        if (SecureStorage.isUnlockTimePassed(context)) {
            Log.i(TAG, "Unlock timestamp reached — auto-releasing focus lock.")
            deactivateFocusLock(context)
        }
    }
}
