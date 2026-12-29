package com.focuskiosk.policy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FullDeactivationManagerTest {

    @Test
    fun durationIsExactly24Hours() {
        assertEquals(24L * 60L * 60L * 1000L, FullDeactivationManager.DURATION_MS)
    }

    @Test
    fun oneTimeGrantIdIsNonEmpty() {
        assertTrue(FullDeactivationManager.ONE_TIME_GRANT_ID.isNotBlank())
    }

    @Test
    fun permanentEndIsMaxValue() {
        assertEquals(Long.MAX_VALUE, FullDeactivationManager.PERMANENT_END_MS)
    }
}
