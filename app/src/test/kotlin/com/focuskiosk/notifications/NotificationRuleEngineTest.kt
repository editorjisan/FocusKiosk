package com.focuskiosk.notifications

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationRuleEngineTest {

    private val defaultGlobal = NotificationRuleEngine.GlobalPolicy()
    private val defaultApp = NotificationRuleEngine.AppPolicy()

    @Test
    fun wholeAppPermanentMuteBlocksEverything() {
        val global = defaultGlobal.copy(permanentlyMutedApps = setOf("com.daraz.android"))
        val res = NotificationRuleEngine.evaluate(
            NotificationRuleEngine.IncomingNotification(
                packageName = "com.daraz.android",
                sender = "Daraz",
                body = "Your verification code is 123456"
            ),
            global = global,
            app = defaultApp
        )
        assertTrue(res.block)
        assertEquals("App muted in OS", res.reason)
    }

    @Test
    fun gmailPromotionalEmailIsBlockedAndLearned() {
        val res = NotificationRuleEngine.evaluate(
            NotificationRuleEngine.IncomingNotification(
                packageName = "com.google.android.gm",
                sender = "Daraz Bangladesh",
                body = "Eid Mega Sale! Flat 50% off today — Unsubscribe",
                subText = "editorjisan26@gmail.com"
            ),
            global = defaultGlobal,
            app = defaultApp
        )
        assertTrue(res.block)
        assertTrue(res.learnPromoSender)
    }

    @Test
    fun promoCodeDoesNotFalselyTriggerOtpSafetyShield() {
        val res = NotificationRuleEngine.evaluate(
            NotificationRuleEngine.IncomingNotification(
                packageName = "com.google.android.gm",
                sender = "Foodpanda Deals",
                body = "Use promo code SAVE50 for 50% off your next order!"
            ),
            global = defaultGlobal,
            app = defaultApp
        )
        assertTrue(res.block)
        assertTrue(res.learnPromoSender)
    }

    @Test
    fun gmailClientReplyAlwaysPassesSafetyShieldEvenIfMuted() {
        val app = defaultApp.copy(mutedSenders = setOf("noel wong"))
        val res = NotificationRuleEngine.evaluate(
            NotificationRuleEngine.IncomingNotification(
                packageName = "com.google.android.gm",
                sender = "Noel Wong",
                body = "Re: Singapore Condo Reel Cut v2\nLooks great, let's adjust the intro pacing."
            ),
            global = defaultGlobal,
            app = app
        )
        assertFalse(res.block)
        assertEquals("OTP / Safety Shield", res.reason)
    }

    @Test
    fun smsBanglaAndEnglishPromosAreBlocked() {
        val gp = NotificationRuleEngine.evaluate(
            NotificationRuleEngine.IncomingNotification(
                packageName = "com.google.android.apps.messaging",
                sender = "GP Offer",
                body = "Get 10GB internet pack at 199Tk, dial *121*5#"
            ),
            global = defaultGlobal,
            app = defaultApp
        )
        assertTrue(gp.block)
        assertTrue(gp.learnPromoSender)

        val robi = NotificationRuleEngine.evaluate(
            NotificationRuleEngine.IncomingNotification(
                packageName = "com.google.android.apps.messaging",
                sender = "21283",
                body = "বিশেষ ছাড়! রিচার্জ অফার ও ক্যাশব্যাক জিতে নিন"
            ),
            global = defaultGlobal,
            app = defaultApp
        )
        assertTrue(robi.block)
        assertTrue(robi.learnPromoSender)
    }

    @Test
    fun mixedSenderBkashBlocksPromoWithoutAutoMutingSenderAndAllowsRealPayment() {
        val promo = NotificationRuleEngine.evaluate(
            NotificationRuleEngine.IncomingNotification(
                packageName = "com.bKash.customerapp",
                sender = "bKash",
                body = "Get 20% instant cashback on Daraz shopping today!"
            ),
            global = defaultGlobal,
            app = defaultApp
        )
        assertTrue(promo.block)
        assertFalse("Mixed utility sender bKash must NOT be blindly auto-muted", promo.learnPromoSender)

        // Even if the user muted bKash as a sender, OTP & real transactions still pass Safety Shield
        val mutedBkashApp = defaultApp.copy(mutedSenders = setOf("bkash"))
        val payment = NotificationRuleEngine.evaluate(
            NotificationRuleEngine.IncomingNotification(
                packageName = "com.bKash.customerapp",
                sender = "bKash",
                body = "You have received Tk 5,000.00 from 01712345678. TrxID 9AB12345"
            ),
            global = defaultGlobal,
            app = mutedBkashApp
        )
        assertFalse(payment.block)
        assertEquals("OTP / Safety Shield", payment.reason)

        val otp = NotificationRuleEngine.evaluate(
            NotificationRuleEngine.IncomingNotification(
                packageName = "com.google.android.apps.messaging",
                sender = "bKash",
                body = "Your bKash verification code is 482910. Do not share."
            ),
            global = defaultGlobal,
            app = mutedBkashApp
        )
        assertFalse(otp.block)
        assertEquals("OTP / Safety Shield", otp.reason)
    }

    @Test
    fun explicitAlwaysAllowOverridesAutoPromoAndAutoLearn() {
        val app = defaultApp.copy(
            allowedSenders = setOf("udemy"),
            autoMutedSenders = setOf("udemy")
        )
        val res = NotificationRuleEngine.evaluate(
            NotificationRuleEngine.IncomingNotification(
                packageName = "com.google.android.gm",
                sender = "Udemy",
                body = "Flash sale 80% off DaVinci Resolve course!"
            ),
            global = defaultGlobal,
            app = app
        )
        assertFalse(res.block)
        assertEquals("Sender allowed", res.reason)
    }

    @Test
    fun autoLearnedPromoSenderBlocksSubsequentSneakyMessage() {
        val app = defaultApp.copy(autoMutedSenders = setOf("shein"))
        val res = NotificationRuleEngine.evaluate(
            NotificationRuleEngine.IncomingNotification(
                packageName = "com.google.android.gm",
                sender = "SHEIN",
                body = "Hey Jisan, check out what just landed for you!"
            ),
            global = defaultGlobal,
            app = app
        )
        assertTrue(res.block)
        assertEquals("Auto-learned promo", res.reason)
    }

    @Test
    fun customKeywordsAllowOverridesBlock() {
        val app = defaultApp.copy(
            blockKeywords = setOf("webinar"),
            allowKeywords = setOf("davinci")
        )
        val blocked = NotificationRuleEngine.evaluate(
            NotificationRuleEngine.IncomingNotification(
                packageName = "com.whatsapp",
                sender = "Marketing Group",
                body = "Join our free webinar tonight"
            ),
            global = defaultGlobal,
            app = app
        )
        assertTrue(blocked.block)

        val allowed = NotificationRuleEngine.evaluate(
            NotificationRuleEngine.IncomingNotification(
                packageName = "com.whatsapp",
                sender = "Marketing Group",
                body = "Join our DaVinci color grading webinar tonight"
            ),
            global = defaultGlobal,
            app = app
        )
        assertFalse(allowed.block)
    }

    @Test
    fun masterFilterPauseAllowsOpenAppsButKeepsWholeAppMute() {
        val paused = defaultGlobal.copy(
            masterFilterEnabled = false,
            permanentlyMutedApps = setOf("com.game.spam")
        )
        val openPromo = NotificationRuleEngine.evaluate(
            NotificationRuleEngine.IncomingNotification(
                packageName = "com.google.android.gm",
                sender = "Daraz",
                body = "50% off flash sale"
            ),
            global = paused,
            app = defaultApp
        )
        assertFalse(openPromo.block)

        val mutedApp = NotificationRuleEngine.evaluate(
            NotificationRuleEngine.IncomingNotification(
                packageName = "com.game.spam",
                sender = "Game",
                body = "Play now"
            ),
            global = paused,
            app = defaultApp
        )
        assertTrue(mutedApp.block)
    }

    @Test
    fun protectedAndEssentialAppsArePreserved() {
        assertTrue(NotificationRuleEngine.isProtectedApp("com.focuskiosk"))
        assertTrue(NotificationRuleEngine.isProtectedApp("com.editorjisan.outreach_engine"))
        assertTrue(NotificationRuleEngine.isEssentialApp("com.google.android.gm"))
        assertTrue(NotificationRuleEngine.isEssentialApp("com.google.android.apps.messaging"))
        assertTrue(NotificationRuleEngine.isEssentialApp("com.whatsapp"))
        assertTrue(NotificationRuleEngine.isEssentialApp("com.bKash.customerapp"))
        assertFalse(NotificationRuleEngine.isEssentialApp("com.daraz.android"))
        assertFalse(NotificationRuleEngine.isEssentialApp("com.zhiliaoapp.musically"))
    }
}
