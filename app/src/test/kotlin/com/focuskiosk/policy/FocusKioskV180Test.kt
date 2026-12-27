package com.focuskiosk.policy

import com.focuskiosk.alarm.AlarmStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class FocusKioskV180Test {

    @Test
    fun allMajorAndOemBrowsersArePermanentlyBlocked24x7() {
        val requiredBrowsers = listOf(
            "com.android.chrome",
            "com.chrome.beta",
            "com.google.android.apps.chrome",
            "com.transsion.phoenix",
            "com.sec.android.app.sbrowser",
            "org.mozilla.firefox",
            "org.mozilla.focus",
            "com.brave.browser",
            "com.microsoft.emmx",
            "com.opera.browser",
            "com.opera.mini.native",
            "com.opera.gx",
            "com.duckduckgo.mobile.android",
            "com.vivaldi.browser",
            "com.kiwibrowser.browser",
            "com.UCMobile.intl",
            "com.yandex.browser",
            "com.mi.globalbrowser",
            "org.torproject.torbrowser"
        )
        requiredBrowsers.forEach { pkg ->
            assertTrue("Expected browser $pkg to be permanently blocked", pkg in PolicyEnforcer.PERMANENTLY_BLOCKED_PACKAGES)
            assertTrue("Expected browser $pkg in browser block set", pkg in PolicyEnforcer.PERMANENTLY_BLOCKED_BROWSER_PACKAGES)
        }
        // System WebView must NEVER be blocked (needed by banking & system apps)
        assertFalse("com.google.android.webview" in PolicyEnforcer.PERMANENTLY_BLOCKED_PACKAGES)
        assertFalse("com.android.webview" in PolicyEnforcer.PERMANENTLY_BLOCKED_PACKAGES)
        // YouTube Music remains permanently blocked
        assertTrue("com.google.android.apps.youtube.music" in PolicyEnforcer.PERMANENTLY_BLOCKED_PACKAGES)
    }

    @Test
    fun antigravityInstallGateOnlyAuthorizesGoogleAntigravity() {
        assertEquals("com.google.android.apps.antigravity", AntigravityInstallGate.ANTIGRAVITY_PACKAGE)
        assertEquals(10 * 60_000L, AntigravityInstallGate.DURATION_MS)
        assertTrue(AntigravityInstallGate.isAuthorizedPackage("com.google.android.apps.antigravity"))
        assertFalse(AntigravityInstallGate.isAuthorizedPackage("com.android.chrome"))
        assertFalse(AntigravityInstallGate.isAuthorizedPackage("com.bKash.customerapp"))
        assertFalse(AntigravityInstallGate.isAuthorizedPackage("com.instagram.android"))
        assertFalse(AntigravityInstallGate.isAuthorizedPackage(null))
    }

    @Test
    fun emergencyUnlockHardcodedLimits() {
        assertEquals(5 * 60_000L, EmergencyUnlockManager.DURATION_MS)
    }

    @Test
    fun emergencyUnlockTodayKeyChangesAtMidnight() {
        val dhaka = ZoneId.of("Asia/Dhaka")
        val beforeMidnight = ZonedDateTime.of(2026, 12, 10, 23, 59, 59, 0, dhaka).toInstant().toEpochMilli()
        val afterMidnight = ZonedDateTime.of(2026, 12, 11, 0, 0, 1, 0, dhaka).toInstant().toEpochMilli()
        assertEquals("2026-12-10", EmergencyUnlockManager.todayKey(beforeMidnight, dhaka))
        assertEquals("2026-12-11", EmergencyUnlockManager.todayKey(afterMidnight, dhaka))
        assertNotEquals(
            EmergencyUnlockManager.todayKey(beforeMidnight, dhaka),
            EmergencyUnlockManager.todayKey(afterMidnight, dhaka)
        )
    }

    @Test
    fun alarmDefaultVolumeIs50Percent() {
        assertEquals(50, AlarmStore.DEFAULT_VOLUME_PERCENT)
        assertEquals(20, AlarmStore.MIN_VOLUME_PERCENT)
        assertEquals(100, AlarmStore.MAX_VOLUME_PERCENT)
    }
}
