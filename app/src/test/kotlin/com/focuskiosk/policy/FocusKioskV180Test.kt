package com.focuskiosk.policy

import com.focuskiosk.alarm.AlarmStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class FocusKioskV180Test {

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
