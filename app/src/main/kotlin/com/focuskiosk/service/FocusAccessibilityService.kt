package com.focuskiosk.service

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import com.focuskiosk.policy.PolicyEnforcer
import com.focuskiosk.shield.PureGuardEngine
import com.focuskiosk.storage.SecureStorage
import com.focuskiosk.ui.PureGuardBlockActivity

/**
 * FocusAccessibilityService
 * ─────────────────────────
 * Real-time guard intercepting unauthorized in-app web browsing, social media escapes,
 * and launches of blocked applications via notifications or deep links.
 */
@Suppress("DEPRECATION")
class FocusAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "FocusAccessibility"
        private var lastActionTimestamp = 0L
        private var lastPureGuardScanTimestamp = 0L
        private var lastPureGuardBlockTimestamp = 0L

        private val PUREGUARD_IGNORED_PACKAGES = setOf(
            "com.focuskiosk",
            "com.android.systemui",
            "com.android.settings",
            "com.android.phone",
            "com.android.dialer",
            "com.google.android.dialer",
            "com.android.inputmethod.latin",
            "com.google.android.inputmethod.latin"
        )

        private val PUREGUARD_SEARCH_APPS = setOf(
            "com.google.android.googlequicksearchbox",
            "com.google.android.youtube",
            "com.reddit.frontpage",
            "com.twitter.android",
            "org.telegram.messenger",
            "org.telegram.messenger.web",
            "com.instagram.android",
            "com.zhiliaoapp.musically",
            "com.ss.android.ugc.trill",
            "com.android.vending",
            "com.duckduckgo.mobile.android",
            "com.ecosia.android",
            "com.yandex.browser",
            "com.UCMobile.intl",
            "org.mozilla.focus",
            "com.kiwibrowser.browser",
            "com.vivaldi.browser"
        )

        private val PROHIBITED_DOMAINS = listOf(
            "facebook.com",
            "m.facebook.com",
            "touch.facebook.com",
            "web.facebook.com",
            "fb.watch",
            "fb.com",
            "fb.me",
            "instagram.com",
            "tiktok.com",
            "pornhub.com",
            "xvideos.com",
            "xnxx.com",
            "xhamster.com",
            "redtube.com",
            "youporn.com",
            "onlyfans.com"
        )

        private val BROWSER_PACKAGES = setOf(
            "com.android.chrome",
            "com.chrome.beta",
            "com.chrome.dev",
            "com.chrome.canary",
            "com.google.android.apps.chrome",
            "com.transsion.phoenix",
            "com.sec.android.app.sbrowser",
            "org.mozilla.firefox",
            "com.opera.browser",
            "com.opera.mini.native",
            "com.microsoft.emmx",
            "com.brave.browser",
            "com.mi.globalbrowser",
            "com.coloros.browser",
            "com.heytap.browser",
            "com.vivo.browser"
        )

        fun isEnabled(context: Context): Boolean {
            val expectedServiceName = "${context.packageName}/${FocusAccessibilityService::class.java.name}"
            val enabledServices = android.provider.Settings.Secure.getString(
                context.contentResolver,
                android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            return enabledServices.contains(expectedServiceName) || enabledServices.contains(FocusAccessibilityService::class.java.simpleName)
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (com.focuskiosk.policy.FullDeactivationManager.isActive(applicationContext)) return

        val pkg = event.packageName?.toString() ?: return
        val className = event.className?.toString() ?: ""

        // 0. Financial & Banking App Safe Guard: NexusPay, bKash, Nagad, Cellfin
        // Banking apps in Bangladesh check if any AccessibilityService with canRetrieveWindowContent is active.
        // Automatically disable accessibility so NexusPay launches with zero security warnings!
        val isBankingApp = pkg == "com.dbbl.nexus.pay" || pkg.contains("nexus", ignoreCase = true) ||
                           pkg.contains("dbbl", ignoreCase = true) ||
                           pkg == "com.bKash.customerapp" || pkg == "com.konasl.nagad" ||
                           pkg == "com.ibbl.cellfin" || pkg == "com.islami_bank.cellfin" || pkg == "com.citybank.citytouch" ||
                           pkg == "com.thecitybank.citytouch" || pkg == "com.bracbank.astha"
        if (isBankingApp) {
            Log.i(TAG, "Banking app detected ('$pkg'). Disabling accessibility service immediately to allow secure banking access.")
            mainHandler.post {
                Toast.makeText(
                    applicationContext,
                    "Focus Kiosk: Accessibility disabled for NexusPay security.",
                    Toast.LENGTH_SHORT
                ).show()
            }
            disableSelf()
            return
        }

        // 0.25. 24/7 Permanent Block Trap (ALL web browsers + YouTube Music)
        // Active ALWAYS — even when Focus Lock is OFF, during Upload Window, or Emergency Unlock.
        if (PolicyEnforcer.isPermanentlyBlocked(applicationContext, pkg)) {
            val now = System.currentTimeMillis()
            if (now - lastActionTimestamp > 350L) {
                lastActionTimestamp = now
                Log.w(TAG, "PERMANENT BLOCK TRAP (24/7): Intercepted '$pkg'! Dismissing to Home and re-hiding...")
                performGlobalAction(GLOBAL_ACTION_HOME)
                Thread {
                    runCatching { PolicyEnforcer.enforcePermanentlyBlockedApps(applicationContext) }
                }.start()
                mainHandler.post {
                    Toast.makeText(
                        applicationContext,
                        "Focus Kiosk: This app is permanently blocked 24/7.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            return
        }

        // 0.5. PureGuard 24/7 Embedded Adult & Explicit-Search Shield
        // Runs 24/7 even when Focus Lock is OFF, during Upload Window, or during Emergency Unlock.
        if (pkg !in PUREGUARD_IGNORED_PACKAGES) {
            if (checkPureGuard24x7(event, pkg)) {
                return
            }
        }

        // 1. Zero-Tolerance Blocked App Trap: Blocks access via notification taps, deep links, or recents
        if (pkg != PolicyEnforcer.OUTREACH_ENGINE_PACKAGE &&
            SecureStorage.getBoolean(applicationContext, SecureStorage.KEY_LOCK_ACTIVE, false)) {
            val blockedPkgs = SecureStorage.getBlockedPackages(applicationContext)
            // The upload window unlocks everything, so nothing is trapped while it is open.
            val isWorkWindow = com.focuskiosk.policy.WorkWindowScheduler.isWindowActive(applicationContext)
            if (pkg in blockedPkgs && !isWorkWindow) {
                val now = System.currentTimeMillis()
                if (now - lastActionTimestamp > 400L) {
                    lastActionTimestamp = now
                    Log.w(TAG, "BLOCKED APP TRAP: Intercepted unauthorized launch for '$pkg'! Dismissing to Home...")
                    performGlobalAction(GLOBAL_ACTION_HOME)
                    runCatching {
                        PolicyEnforcer.suspendPackages(applicationContext, arrayOf(pkg))
                    }
                    FocusNotificationService.clearBlockedNotifications(applicationContext)
                    mainHandler.post {
                        Toast.makeText(
                            applicationContext,
                            "Focus Kiosk: Notifications & access for this app are blocked during Focus Mode.",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
                return
            }
        }

        val isSocialApp = pkg == "com.facebook.orca" || pkg == "com.facebook.katana" ||
                          pkg == "com.facebook.lite" || pkg == "com.facebook.mlite" ||
                          pkg == "com.instagram.android"
        val isBrowserApp = pkg in BROWSER_PACKAGES

        if (isSocialApp || isBrowserApp) {
            // If inside active scheduled upload window, allow social & browser apps for video uploading
            if (com.focuskiosk.policy.WorkWindowScheduler.isWindowActive(applicationContext)) {
                return
            }

            val isBrowserActivity = className.contains("BrowserLiteActivity", ignoreCase = true) ||
                                    className.contains("BrowserLite", ignoreCase = true) ||
                                    className.contains("InAppBrowser", ignoreCase = true) ||
                                    className.contains("ChromeTab", ignoreCase = true) ||
                                    className.contains("CustomTab", ignoreCase = true) ||
                                    isBrowserApp

            if (isBrowserActivity || event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                checkAndDismissIfProhibited(pkg, className)
            }
        }
    }

    private fun checkAndDismissIfProhibited(pkg: String, className: String) {
        val rootNode = rootInActiveWindow ?: return
        try {
            var matchedDomain: String? = null

            // 1. Direct search by prohibited domain strings
            for (domain in PROHIBITED_DOMAINS) {
                val nodes = rootNode.findAccessibilityNodeInfosByText(domain)
                if (!nodes.isNullOrEmpty()) {
                    matchedDomain = domain
                    nodes.forEach { runCatching { it.recycle() } }
                    break
                }
            }

            // 2. If inside BrowserLiteActivity with Facebook branding (e.g. "Reels" + "Open app")
            if (matchedDomain == null && className.contains("BrowserLite", ignoreCase = true)) {
                val reelsNodes = rootNode.findAccessibilityNodeInfosByText("Reels")
                val openAppNodes = rootNode.findAccessibilityNodeInfosByText("Open app")
                val fbNodes = rootNode.findAccessibilityNodeInfosByText("Facebook")
                if (!reelsNodes.isNullOrEmpty() && (!openAppNodes.isNullOrEmpty() || !fbNodes.isNullOrEmpty())) {
                    matchedDomain = "facebook.com/reel"
                }
                reelsNodes?.forEach { runCatching { it.recycle() } }
                openAppNodes?.forEach { runCatching { it.recycle() } }
                fbNodes?.forEach { runCatching { it.recycle() } }
            }

            if (matchedDomain != null) {
                val now = System.currentTimeMillis()
                if (now - lastActionTimestamp > 900L) {
                    lastActionTimestamp = now
                    Log.w(TAG, "BLOCKED in-app browser escape to '$matchedDomain' in $pkg ($className)!")
                    
                    // Instantly close the in-app browser and return to chat
                    performGlobalAction(GLOBAL_ACTION_BACK)

                    mainHandler.post {
                        Toast.makeText(
                            applicationContext,
                            "Focus Kiosk: Facebook web access is blocked.",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        } finally {
            runCatching { rootNode.recycle() }
        }
    }

    /**
     * 24/7 PureGuard real-time protection across all browsers, search bars, and apps.
     * Returns true if explicit content/search was intercepted and dismissed.
     */
    private fun checkPureGuard24x7(event: AccessibilityEvent, pkg: String): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastPureGuardBlockTimestamp < 900L) return false

        // A. Fast path: inspect text being typed right now (any search box / URL bar in any app)
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) {
            val typed = event.text?.joinToString(" ") ?: ""
            if (typed.length >= 3) {
                val hit = PureGuardEngine.inspect(typed)
                if (hit.blocked) {
                    triggerPureGuardBlock(pkg, hit.reason)
                    return true
                }
            }
        }

        // B. Window/content scan for browsers, search apps, and in-app webviews (throttled to 250ms)
        val isMonitoredApp = pkg in BROWSER_PACKAGES || pkg in PUREGUARD_SEARCH_APPS ||
            pkg.contains("browser", ignoreCase = true) || pkg.contains("chrome", ignoreCase = true) ||
            pkg.contains("search", ignoreCase = true) ||
            (event.className?.toString()?.contains("WebView", ignoreCase = true) == true) ||
            (event.className?.toString()?.contains("Browser", ignoreCase = true) == true)

        if (!isMonitoredApp) return false
        if (now - lastPureGuardScanTimestamp < 250L) return false
        lastPureGuardScanTimestamp = now

        val rootNode = rootInActiveWindow ?: return false
        return try {
            val hitReason = scanNodeTreeForPureGuard(rootNode, maxNodes = 80)
            if (hitReason != null) {
                triggerPureGuardBlock(pkg, hitReason)
                true
            } else {
                false
            }
        } finally {
            runCatching { rootNode.recycle() }
        }
    }

    private fun scanNodeTreeForPureGuard(root: AccessibilityNodeInfo, maxNodes: Int): String? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0

        while (queue.isNotEmpty() && visited < maxNodes) {
            val node = queue.removeFirst()
            visited++
            try {
                val text = node.text?.toString()
                if (!text.isNullOrBlank() && text.length in 3..500) {
                    val res = PureGuardEngine.inspect(text)
                    if (res.blocked) return res.reason
                }
                val desc = node.contentDescription?.toString()
                if (!desc.isNullOrBlank() && desc.length in 3..500) {
                    val res = PureGuardEngine.inspect(desc)
                    if (res.blocked) return res.reason
                }
                val childCount = node.childCount
                for (i in 0 until childCount) {
                    if (visited + queue.size >= maxNodes) break
                    node.getChild(i)?.let { queue.add(it) }
                }
            } finally {
                if (node !== root) runCatching { node.recycle() }
            }
        }
        while (queue.isNotEmpty()) {
            val leftover = queue.removeFirst()
            if (leftover !== root) runCatching { leftover.recycle() }
        }
        return null
    }

    private fun triggerPureGuardBlock(pkg: String, reason: String) {
        lastPureGuardBlockTimestamp = System.currentTimeMillis()
        Log.w(TAG, "PUREGUARD BLOCKED [$reason] in $pkg")
        performGlobalAction(GLOBAL_ACTION_BACK)
        performGlobalAction(GLOBAL_ACTION_HOME)
        mainHandler.post {
            runCatching {
                val intent = Intent(applicationContext, PureGuardBlockActivity::class.java).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                    )
                }
                startActivity(intent)
            }.onFailure {
                Toast.makeText(
                    applicationContext,
                    "PureGuard: এই কন্টেন্ট ব্লক করা হয়েছে।",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    override fun onInterrupt() {
        Log.w(TAG, "FocusAccessibilityService interrupted.")
    }
}
