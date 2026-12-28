package com.focuskiosk.service

import android.app.Notification
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.focuskiosk.notifications.NotificationControlStore
import com.focuskiosk.notifications.NotificationRuleEngine
import com.focuskiosk.policy.PolicyEnforcer
import com.focuskiosk.storage.SecureStorage

/**
 * FocusNotificationService
 * ────────────────────────
 * Real-time 24/7 notification sentinel & smart promotional filter.
 *
 * Capabilities:
 *  • Enforces permanent OS-level muted apps (also backed by DPM POST_NOTIFICATIONS denial + AppOps).
 *  • Evaluates open-app notifications (Gmail/Email, Messages/SMS, WhatsApp, bKash, Chrome, etc.)
 *    through NotificationControlStore + NotificationRuleEngine:
 *      - Auto-blocks promotional emails, SMS offers, cashback/discount spam
 *      - Auto-learns repeat promotional senders
 *      - Applies per-sender ON/OFF toggles & custom block/allow keywords
 *      - Always preserves OTP, verification codes, bank/mobile-money transactions & Re: replies
 *      - Logs 7-day Blocked & Recent activity for 1-tap Allow/Block review
 *  • Suppresses notifications from Focus-locked apps during active Focus Lock.
 */
class FocusNotificationService : NotificationListenerService() {

    companion object {
        private const val TAG = "FocusNotification"

        @Volatile
        var instance: FocusNotificationService? = null
            private set

        fun clearBlockedNotifications(context: Context) {
            instance?.dismissBlockedNotifications()
        }

        fun purgePackages(packages: Collection<String>) {
            if (packages.isEmpty()) return
            instance?.purgePackagesInternal(packages.toSet())
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        Log.i(TAG, "FocusNotificationService connected.")
        PolicyEnforcer.reassertPermanentNotificationMutes(applicationContext)
        dismissBlockedNotifications()
        com.focuskiosk.policy.EngineGuardian.kick(applicationContext)
    }

    /** The engine's "running" notification vanished → it was killed (or stopped); bring it back now. */
    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn?.packageName == PolicyEnforcer.OUTREACH_ENGINE_PACKAGE && sbn.isOngoing) {
            com.focuskiosk.policy.EngineGuardian.revive(applicationContext, "engine notification removed")
        }
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        if (instance === this) {
            instance = null
        }
        Log.i(TAG, "FocusNotificationService disconnected.")
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        if (com.focuskiosk.policy.FullDeactivationManager.isActive(applicationContext)) return
        val pkg = sbn.packageName ?: return
        if (pkg == applicationContext.packageName || pkg == PolicyEnforcer.OUTREACH_ENGINE_PACKAGE) return

        val notification = sbn.notification ?: return

        // 1. Focus Lock strict app block (suppresses everything from Focus-locked apps)
        if (PolicyEnforcer.shouldEnforceStrictLock(applicationContext)) {
            val focusBlocked = SecureStorage.getBlockedPackages(applicationContext)
            if (pkg in focusBlocked) {
                Log.w(TAG, "FOCUS SUPPRESSION: Cancelled notification for locked package '$pkg'")
                cancelNotification(sbn.key)
                return
            }
        }

        // 2. Permanent OS-level muted app backup sweep
        if (NotificationControlStore.isAppPermanentlyMuted(applicationContext, pkg)) {
            Log.i(TAG, "PERM MUTE SUPPRESSION: Cancelled notification for muted package '$pkg'")
            cancelNotification(sbn.key)
            return
        }

        // 3. Never filter protected system/call/alarm/navigation ongoing notifications
        if (NotificationRuleEngine.isProtectedApp(pkg)) return
        val cat = notification.category
        if (cat == Notification.CATEGORY_CALL ||
            cat == Notification.CATEGORY_ALARM ||
            cat == Notification.CATEGORY_NAVIGATION ||
            cat == Notification.CATEGORY_TRANSPORT ||
            cat == Notification.CATEGORY_PROGRESS
        ) {
            return
        }

        // Skip silent group-summary shells (real child notifications carry the sender/content)
        val isGroupSummary = (notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0
        if (isGroupSummary) return

        // Skip ongoing foreground service indicators (e.g. VPN, Music, Downloads) unless email/SMS
        if (sbn.isOngoing && !NotificationRuleEngine.isEmailApp(pkg) && !NotificationRuleEngine.isMessagingApp(pkg)) {
            return
        }

        // 4. Extract rich sender & content fields (handles Gmail, SMS, MessagingStyle, BigText, InboxStyle)
        val extras = notification.extras ?: Bundle.EMPTY
        val extracted = extractNotificationContent(extras)
        val appLabel = resolveAppLabel(pkg)
        val sender = extracted.sender.ifBlank { appLabel }
        val channelId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            notification.channelId.orEmpty()
        } else {
            ""
        }

        val decision = NotificationControlStore.processIncomingNotification(
            context = applicationContext,
            packageName = pkg,
            appLabel = appLabel,
            sender = sender,
            body = extracted.body,
            subText = extracted.subText,
            channelId = channelId,
            recordActivity = true
        )

        if (decision.block) {
            Log.i(TAG, "SMART FILTER BLOCKED [$pkg] sender='$sender' reason='${decision.reason}'")
            cancelNotification(sbn.key)
        }
    }

    /**
     * Dismisses all currently active notifications for permanently muted apps and Focus-locked apps.
     */
    fun dismissBlockedNotifications() {
        val toPurge = LinkedHashSet<String>()
        toPurge.addAll(NotificationControlStore.getPermanentlyMutedApps(applicationContext))

        if (PolicyEnforcer.shouldEnforceStrictLock(applicationContext)) {
            toPurge.addAll(SecureStorage.getBlockedPackages(applicationContext))
        }
        if (toPurge.isEmpty()) return
        purgePackagesInternal(toPurge)
    }

    private fun purgePackagesInternal(packages: Set<String>) {
        runCatching {
            val active = activeNotifications ?: return
            var purged = 0
            for (sbn in active) {
                val pkg = sbn.packageName ?: continue
                if (pkg == applicationContext.packageName || pkg == PolicyEnforcer.OUTREACH_ENGINE_PACKAGE) continue
                if (pkg in packages) {
                    cancelNotification(sbn.key)
                    purged++
                }
            }
            if (purged > 0) {
                Log.i(TAG, "Purged $purged active notifications from shade.")
            }
        }.onFailure { Log.w(TAG, "Failed purging active notifications: ${it.message}") }
    }

    private data class ExtractedContent(
        val sender: String,
        val body: String,
        val subText: String
    )

    private fun extractNotificationContent(extras: Bundle): ExtractedContent {
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val titleBig = extras.getCharSequence(Notification.EXTRA_TITLE_BIG)?.toString()?.trim().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim().orEmpty()
        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim().orEmpty()
        val summaryText = extras.getCharSequence(Notification.EXTRA_SUMMARY_TEXT)?.toString()?.trim().orEmpty()
        val textLines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
            ?.mapNotNull { it?.toString()?.trim()?.takeIf { s -> s.isNotEmpty() } }
            ?.joinToString("\n")
            .orEmpty()

        // Extract latest message from Notification.MessagingStyle if present
        var msgSender = ""
        var msgText = ""
        runCatching {
            @Suppress("DEPRECATION")
            val messages = extras.getParcelableArray(Notification.EXTRA_MESSAGES)
            val lastBundle = messages?.lastOrNull() as? Bundle
            if (lastBundle != null) {
                msgText = lastBundle.getCharSequence("text")?.toString()?.trim().orEmpty()
                msgSender = lastBundle.getCharSequence("sender")?.toString()?.trim().orEmpty()
                if (msgSender.isEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    val person = lastBundle.getParcelable<android.app.Person>("sender_person")
                    msgSender = person?.name?.toString()?.trim().orEmpty()
                }
            }
        }

        val sender = when {
            title.isNotEmpty() && !NotificationRuleEngine.isGenericSummaryTitle(title) -> title
            msgSender.isNotEmpty() -> msgSender
            titleBig.isNotEmpty() -> titleBig
            else -> title
        }

        val bodyParts = linkedSetOf<String>()
        if (bigText.isNotEmpty()) bodyParts.add(bigText)
        if (text.isNotEmpty() && !bigText.contains(text)) bodyParts.add(text)
        if (msgText.isNotEmpty() && bodyParts.none { it.contains(msgText) }) bodyParts.add(msgText)
        if (textLines.isNotEmpty() && bodyParts.none { it.contains(textLines) }) bodyParts.add(textLines)
        if (summaryText.isNotEmpty() && bodyParts.isEmpty()) bodyParts.add(summaryText)

        return ExtractedContent(
            sender = sender,
            body = bodyParts.joinToString("\n"),
            subText = subText
        )
    }

    private fun resolveAppLabel(pkg: String): String = runCatching {
        val pm = applicationContext.packageManager
        val info = pm.getApplicationInfo(pkg, 0)
        pm.getApplicationLabel(info).toString()
    }.getOrDefault(pkg)
}
