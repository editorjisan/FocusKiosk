package com.focuskiosk.notifications

import java.util.Locale

/**
 * NotificationRuleEngine
 * ──────────────────────
 * Pure, deterministic notification classification and decision engine (zero Android framework
 * dependencies so every rule and edge case can be verified with fast JVM unit tests).
 *
 * Priority order:
 *  1. Whole-app permanent OS mute → BLOCK (never bypassed)
 *  2. Master Smart Filter paused → ALLOW
 *  3. Custom Allow Keywords (per-app or global) → ALLOW
 *  4. OTP / Bank / Direct-Reply Safety Shield → ALLOW (even if sender is muted!)
 *  5. Explicit per-app Sender Override (Always Allow / Muted by user)
 *  6. Custom Block Keywords (per-app or global) → BLOCK (eligible for auto-learn)
 *  7. Auto-Learned Promo Sender → BLOCK
 *  8. Smart Auto-Promo Detection (Email / SMS / General app promos) → BLOCK (eligible for auto-learn)
 *  9. Default → ALLOW
 */
object NotificationRuleEngine {

    val EMAIL_PACKAGES: Set<String> = setOf(
        "com.google.android.gm",
        "com.zoho.mail",
        "com.microsoft.office.outlook",
        "com.yahoo.mobile.client.android.mail",
        "com.samsung.android.email.provider",
        "com.android.email",
        "com.fsck.k9",
        "ch.protonmail.android",
        "com.readdle.spark",
        "com.fastmail.app",
        "me.bluemail.mail"
    )

    val MESSAGING_PACKAGES: Set<String> = setOf(
        "com.google.android.apps.messaging",
        "com.samsung.android.messaging",
        "com.android.mms",
        "com.android.messaging",
        "com.miui.mms",
        "com.oplus.mms",
        "com.coloros.mms",
        "com.transsion.mms"
    )

    val PROTECTED_NEVER_MUTE_PACKAGES: Set<String> = setOf(
        "com.focuskiosk",
        "com.focuskiosk.debug",
        "com.editorjisan.outreach_engine",
        "com.android.dialer",
        "com.google.android.dialer",
        "com.samsung.android.dialer",
        "com.android.server.telecom",
        "com.android.phone",
        "com.android.deskclock",
        "com.google.android.deskclock",
        "com.sec.android.app.clockpackage",
        "com.transsion.deskclock"
    )

    /** Kept unmuted by 1-tap "Block All Non-Essential Apps". */
    private val ESSENTIAL_PACKAGES: Set<String> = PROTECTED_NEVER_MUTE_PACKAGES +
        EMAIL_PACKAGES +
        MESSAGING_PACKAGES +
        setOf(
            "com.whatsapp",
            "com.whatsapp.w4b",
            "org.telegram.messenger",
            "com.bKash.customerapp",
            "com.konasl.nagad",
            "com.dbbl.nexus.pay",
            "com.dbbl.mbs.apps.main",
            "com.upay.customer",
            "com.payoneer.android",
            "com.transferwise.android",
            "com.google.android.calendar",
            "com.android.calendar",
            "com.google.android.contacts",
            "com.android.contacts",
            "com.android.calculator2",
            "com.google.android.calculator"
        )

    private val ESSENTIAL_PKG_TOKENS = listOf(
        "dialer", "telecom", "deskclock", "clock", "alarm",
        "bkash", "nagad", "nexus", "rocket", "upay", "cellfin",
        "bank", "citytouch", "ebl", "brac", "ibbl", "payoneer", "wise",
        "whatsapp", "messaging", "mms", "mail", "gmail"
    )

    val DEFAULT_GLOBAL_BLOCK_KEYWORDS: Set<String> = linkedSetOf(
        // English promos / offers / newsletters
        "unsubscribe",
        "% off",
        "flash sale",
        "mega sale",
        "limited time offer",
        "limited offer",
        "special offer",
        "exclusive offer",
        "exclusive deal",
        "promo code",
        "coupon code",
        "voucher",
        "cashback",
        "cash back",
        "discount",
        "free shipping",
        "free delivery",
        "shop now",
        "buy now",
        "order now",
        "claim now",
        "redeem now",
        "hot deal",
        "deal of the day",
        "eid sale",
        "eid offer",
        "bundle offer",
        "data pack",
        "internet pack",
        "minute pack",
        "recharge offer",
        "bonus gb",
        "free gb",
        "spin & win",
        "lucky draw",
        "newsletter",
        "weekly digest",
        "daily digest",
        "sponsored",
        "upgrade to pro",
        "try premium",
        "don't miss out",
        "last chance",
        "ending soon",
        "save up to",
        "price drop",
        "your cart",
        // Bangla promos
        "অফার",
        "ডিসকাউন্ট",
        "ক্যাশব্যাক",
        "ক্যাশ ব্যাক",
        "বান্ডেল",
        "বোনাস",
        "ফ্রি এমবি",
        "ফ্রি জিবি",
        "মেগা সেল",
        "ধামাকা",
        "বিশেষ ছাড়",
        "কুপন",
        "ভাউচার",
        "রিচার্জ অফার",
        "ইন্টারনেট প্যাক",
        "মিনিট প্যাক",
        "জিতে নিন",
        "প্রমো"
    )

    val DEFAULT_GLOBAL_ALLOW_KEYWORDS: Set<String> = linkedSetOf(
        "invoice",
        "contract",
        "payment received",
        "wire transfer"
    )

    // ── Safety Shield (OTP, 2FA, Bank/Mobile-money Transactions, Direct Human Replies) ──

    private val PROMO_CODE_FALSE_POSITIVE = Regex(
        "(promo|coupon|voucher|discount|referral|offer|gift)\\s+code",
        RegexOption.IGNORE_CASE
    )

    private val SAFE_OTP_BODY = Regex(
        "\\botp\\b|one[- ]time\\s*(pass(word|code)?|pin|code)|verification\\s*code|verify\\s+your|" +
            "confirmation\\s*code|security\\s*code|login\\s*code|sign[- ]in\\s*code|auth(entication)?\\s*code|" +
            "reset\\s*code|your\\s+(verification\\s+)?code\\s+(is|:)|passcode|2fa|two[- ]factor|" +
            "security\\s+alert|new\\s+sign[- ]in|suspicious\\s+login|login\\s+alert|" +
            "ওটিপি|ভেরিফিকেশন|লগইন\\s*কোড|নিরাপত্তা\\s*কোড|গোপন\\s*কোড",
        RegexOption.IGNORE_CASE
    )

    private val SAFE_OTP_DIGITS = Regex(
        "(\\b(otp|verify|verification|passcode|login|sign[- ]in|pin|security|confirm)\\b.{0,28}\\b\\d{4,8}\\b)|" +
            "(\\b\\d{4,8}\\b.{0,28}\\b(otp|verify|verification|passcode|login|sign[- ]in|security|confirm)\\b)",
        RegexOption.IGNORE_CASE
    )

    private val SAFE_TRANSACTION_BODY = Regex(
        "\\bcredited\\b|\\bdebited\\b|\\bwithdrawn\\b|cash\\s*out|cash\\s*in|send\\s+money|" +
            "received\\s+(tk|bdt|\\$|usd|sgd)\\.?\\s*\\d|sent\\s+(tk|bdt|\\$|usd|sgd)\\.?\\s*\\d|" +
            "paid\\s+(tk|bdt|\\$|usd|sgd)\\.?\\s*\\d|(tk|bdt|\\$|usd|sgd)\\.?\\s*\\d[\\d,.]*\\s*(received|credited|debited|sent|paid|deposited)|" +
            "payment\\s+(received|sent|successful|confirmed|completed|failed|declined)|" +
            "transaction\\s*(id|successful|completed|failed|declined|alert)|\\btrxid\\b|\\btxnid\\b|" +
            "current\\s+balance|available\\s+balance|new\\s+balance|account\\s+balance|balance\\s+(is|:)\\s*(tk|bdt|\\$)|" +
            "wire\\s+transfer|transfer\\s+successful|bank\\s+transfer|direct\\s+deposit|" +
            "জমা\\s+হয়েছে|ক্রেডিট|ডেবিট|ট্রানজ্যাকশন|লেনদেন|ক্যাশ\\s*আউট|ক্যাশ\\s*ইন|টাকা\\s+পাঠানো|টাকা\\s+পেয়েছেন|ব্যালেন্স",
        RegexOption.IGNORE_CASE
    )

    private val DIRECT_REPLY_PREFIX = Regex("(^|\\n)\\s*(re|fwd|fw)\\s*:", RegexOption.IGNORE_CASE)

    private val HARD_BULK_MAIL_MARKER = Regex(
        "unsubscribe|view\\s+in\\s+browser|email\\s+preferences|manage\\s+subscriptions|opt\\s*out",
        RegexOption.IGNORE_CASE
    )

    // ── Smart Promo Signals ──

    private val SMS_PROMO_SENDER = Regex(
        "^(gp|mygp|my gp|robi|myrobi|banglalink|bl |airtel|teletalk|btrc|flexiload|my usage)|" +
            "gp ?\\d|rc\\d+tk|\\d+gb|bundle|offer|special|1poisha|90min|320min|promo|udvash|rapid ?net|" +
            "^(1213|21283|12\\d\\d|2\\d{4})$",
        RegexOption.IGNORE_CASE
    )

    private val EMAIL_PROMO_SENDER = Regex(
        "no[-_.]?reply|newsletter|marketing|promotions?|\\boffers?\\b|\\bdeals?\\b|digest|mailer|campaign|updates@|news@|promo@|sales@|store@",
        RegexOption.IGNORE_CASE
    )

    private val EMAIL_PROMO_CONTENT = Regex(
        "unsubscribe|view\\s+in\\s+browser|email\\s+preferences|manage\\s+preferences|opt\\s*out|" +
            "\\b\\d{1,2}%\\s*off\\b|up\\s+to\\s+\\d{1,2}%|flat\\s+\\d+|save\\s+\\$|save\\s+tk|" +
            "sale\\s+ends|new\\s+arrivals|recommended\\s+for\\s+you|top\\s+picks|trending\\s+now|" +
            "we\\s+miss\\s+you|come\\s+back|abandoned\\s+cart|back\\s+in\\s+stock|free\\s+trial|" +
            "webinar|black\\s+friday|cyber\\s+monday|limited\\s+spots|early\\s+bird|" +
            "weekly\\s+roundup|monthly\\s+update|product\\s+update|introducing\\s+our\\s+new",
        RegexOption.IGNORE_CASE
    )

    private val GENERAL_PROMO_REGEX = Regex(
        "\\b\\d{1,2}%\\s*(off|cashback|discount|bonus)\\b|" +
            "up\\s+to\\s+\\d{1,2}%|flat\\s+(tk|bdt|\\$)?\\s*\\d+\\s*(off|cashback|discount)|" +
            "win\\s+(up\\s+to|free|big|exciting)|claim\\s+your\\s+(free|bonus|reward|offer|gift)|" +
            "get\\s+\\d+\\s*(gb|mb|min|tk|bdt)\\s*(free|bonus|offer|at)|" +
            "recharge\\s+\\d+\\s*tk|dial\\s*\\*\\d+.*#|\\bpromo\\s*code\\b|\\bcoupon\\s*code\\b",
        RegexOption.IGNORE_CASE
    )

    /** Mixed-utility senders (banks, mobile wallets, tech accounts) can send both promos and real alerts. */
    private val MIXED_UTILITY_SENDER = Regex(
        "bkash|nagad|rocket|upay|nexus|google|facebook|meta|instagram|whatsapp|telegram|apple|microsoft|" +
            "amazon|paypal|wise|payoneer|binance|stripe|bank|ucb|brac|dbbl|city|ific|ebl|mtb|sonali|islami|" +
            "zoho|cloudflare|github|nid|nbr|govt|grameenphone care",
        RegexOption.IGNORE_CASE
    )

    /** Generic summary/placeholder notification titles that must never be auto-learned as a blocked sender. */
    private val GENERIC_SUMMARY_SENDER = Regex(
        "^(\\d+\\s+new\\s+(messages?|emails?|mails?|notifications?|chats?)|new\\s+(messages?|emails?)|messages?|gmail|inbox|notifications?)$",
        RegexOption.IGNORE_CASE
    )

    data class AppPolicy(
        val autoPromoEnabled: Boolean = true,
        val mutedSenders: Set<String> = emptySet(),
        val allowedSenders: Set<String> = emptySet(),
        val autoMutedSenders: Set<String> = emptySet(),
        val blockKeywords: Set<String> = emptySet(),
        val allowKeywords: Set<String> = emptySet()
    )

    data class GlobalPolicy(
        val masterFilterEnabled: Boolean = true,
        val otpSafetyShieldEnabled: Boolean = true,
        val autoLearnEnabled: Boolean = true,
        val permanentlyMutedApps: Set<String> = emptySet(),
        val globalBlockKeywords: Set<String> = DEFAULT_GLOBAL_BLOCK_KEYWORDS,
        val globalAllowKeywords: Set<String> = DEFAULT_GLOBAL_ALLOW_KEYWORDS
    )

    data class IncomingNotification(
        val packageName: String,
        val sender: String,
        val body: String,
        val subText: String = "",
        val channelId: String = ""
    )

    data class Decision(
        val block: Boolean,
        val reason: String,
        val learnPromoSender: Boolean = false
    )

    fun normalize(raw: String): String =
        raw.trim().replace(Regex("\\s+"), " ").lowercase(Locale.ROOT)

    fun isEmailApp(packageName: String): Boolean = packageName in EMAIL_PACKAGES

    fun isMessagingApp(packageName: String): Boolean = packageName in MESSAGING_PACKAGES

    fun isProtectedApp(packageName: String): Boolean = packageName in PROTECTED_NEVER_MUTE_PACKAGES

    fun isEssentialApp(packageName: String): Boolean {
        if (packageName in ESSENTIAL_PACKAGES) return true
        val lower = packageName.lowercase(Locale.ROOT)
        return ESSENTIAL_PKG_TOKENS.any { lower.contains(it) }
    }

    fun isMixedUtilitySender(sender: String): Boolean =
        MIXED_UTILITY_SENDER.containsMatchIn(sender.trim())

    fun isGenericSummaryTitle(sender: String): Boolean =
        sender.isBlank() || GENERIC_SUMMARY_SENDER.matches(sender.trim())

    fun canAutoLearnSender(sender: String): Boolean =
        !isGenericSummaryTitle(sender) && !isMixedUtilitySender(sender)

    /**
     * Returns true if this notification carries an OTP, verification/login code, bank/mobile-money
     * transaction, or a direct human email reply ("Re:" / "Fwd:").
     */
    fun isSafeImportant(packageName: String, sender: String, body: String): Boolean {
        val combined = "$sender\n$body"
        val cleaned = PROMO_CODE_FALSE_POSITIVE.replace(combined, " ")

        if (SAFE_OTP_BODY.containsMatchIn(cleaned)) return true
        if (SAFE_OTP_DIGITS.containsMatchIn(cleaned)) return true
        if (SAFE_TRANSACTION_BODY.containsMatchIn(cleaned)) return true

        if (isEmailApp(packageName) &&
            DIRECT_REPLY_PREFIX.containsMatchIn(body) &&
            !HARD_BULK_MAIL_MARKER.containsMatchIn(body)
        ) {
            return true
        }
        return false
    }

    /**
     * Returns a short human-readable promo reason if this notification looks promotional, or null.
     */
    fun detectPromoReason(
        packageName: String,
        sender: String,
        body: String,
        channelId: String = "",
        globalBlockKeywords: Set<String> = DEFAULT_GLOBAL_BLOCK_KEYWORDS
    ): String? {
        val normSender = normalize(sender)
        val normBody = normalize(body)
        val normChannel = normalize(channelId)
        val combined = "$normSender $normBody"

        // 1. Channel hints (e.g., Gmail/app explicit promotions/marketing channel)
        if (normChannel.contains("promo") || normChannel.contains("marketing") || normChannel.contains("offer")) {
            return "Promo channel"
        }

        // 2. SMS promotional sender (unless mixed-utility sender)
        if (isMessagingApp(packageName) && !isMixedUtilitySender(sender) && SMS_PROMO_SENDER.containsMatchIn(sender.trim())) {
            return "Promo SMS sender"
        }

        // 3. Explicit regex promotional patterns (% off, cashback, bundle, dial *121#)
        GENERAL_PROMO_REGEX.find(combined)?.let {
            return "Promo: ${it.value.trim().take(24)}"
        }

        // 4. Email-specific marketing signals
        if (isEmailApp(packageName)) {
            EMAIL_PROMO_CONTENT.find(combined)?.let {
                return "Promo email: ${it.value.trim().take(24)}"
            }
            if (EMAIL_PROMO_SENDER.containsMatchIn(sender) && !isMixedUtilitySender(sender)) {
                return "Marketing sender"
            }
        }

        // 5. Global default/custom block keywords
        for (kw in globalBlockKeywords) {
            val k = kw.trim().lowercase(Locale.ROOT)
            if (k.length >= 2 && combined.contains(k)) {
                return "Promo: $k"
            }
        }

        return null
    }

    /**
     * Evaluates an incoming notification against global + per-app rules.
     */
    fun evaluate(
        notif: IncomingNotification,
        global: GlobalPolicy,
        app: AppPolicy
    ): Decision {
        // 1. Whole-app permanent OS mute (highest priority, never bypassed)
        if (notif.packageName in global.permanentlyMutedApps) {
            return Decision(block = true, reason = "App muted in OS")
        }

        // 2. Master Smart Filter paused
        if (!global.masterFilterEnabled) {
            return Decision(block = false, reason = "Filter paused")
        }

        val normSender = normalize(notif.sender)
        val combined = normalize("${notif.sender} ${notif.body} ${notif.subText}")

        // 3. Custom Allow Keywords (per-app first, then global)
        findMatchingKeyword(combined, app.allowKeywords)?.let {
            return Decision(block = false, reason = "Allow keyword: $it")
        }
        findMatchingKeyword(combined, global.globalAllowKeywords)?.let {
            return Decision(block = false, reason = "Allow keyword: $it")
        }

        // 4. OTP / Bank / Direct-Reply Safety Shield (always passes, even if sender is muted!)
        if (global.otpSafetyShieldEnabled && isSafeImportant(notif.packageName, notif.sender, notif.body)) {
            return Decision(block = false, reason = "OTP / Safety Shield")
        }

        // 5. Explicit user per-sender override
        if (normSender.isNotEmpty()) {
            if (normSender in app.allowedSenders) {
                return Decision(block = false, reason = "Sender allowed")
            }
            if (normSender in app.mutedSenders) {
                return Decision(block = true, reason = "Sender muted")
            }
        }

        // 6. Per-app custom block keywords
        findMatchingKeyword(combined, app.blockKeywords)?.let {
            return Decision(
                block = true,
                reason = "Keyword: $it",
                learnPromoSender = global.autoLearnEnabled && canAutoLearnSender(notif.sender)
            )
        }

        // 7. Auto-learned promotional sender
        if (global.autoLearnEnabled && normSender.isNotEmpty() && normSender in app.autoMutedSenders) {
            return Decision(block = true, reason = "Auto-learned promo")
        }

        // 8. Smart Auto-Promo Filter (global keywords + Email/SMS/general promo rules)
        if (app.autoPromoEnabled) {
            val promoReason = detectPromoReason(
                packageName = notif.packageName,
                sender = notif.sender,
                body = notif.body,
                channelId = notif.channelId,
                globalBlockKeywords = global.globalBlockKeywords
            )
            if (promoReason != null) {
                return Decision(
                    block = true,
                    reason = promoReason,
                    learnPromoSender = global.autoLearnEnabled && canAutoLearnSender(notif.sender)
                )
            }
        }

        return Decision(block = false, reason = "Allowed")
    }

    /**
     * How many promo hits trigger auto-learning for a sender:
     *  - Email & SMS: 1 confirmed promo hit immediately teaches the filter.
     *  - Other apps (WhatsApp, Chrome, etc.): 2 promo hits to avoid accidental one-off false blocks.
     */
    fun autoLearnThreshold(packageName: String): Int =
        if (isEmailApp(packageName) || isMessagingApp(packageName)) 1 else 2

    private fun findMatchingKeyword(normalizedText: String, keywords: Set<String>): String? {
        for (raw in keywords) {
            val k = raw.trim().lowercase(Locale.ROOT)
            if (k.length >= 2 && normalizedText.contains(k)) return k
        }
        return null
    }
}
