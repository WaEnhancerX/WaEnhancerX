package com.waenhancer.xposed.features.conversation

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

class RevokeDialogClockTest {
    private val now = TimeUnit.DAYS.toMillis(100)

    @Test
    fun allowsMessagesUpToThreeDaysOld() {
        assertTrue(RevokeDialogClock.isWithinWindow(now - TimeUnit.DAYS.toMillis(3), now))
    }

    @Test
    fun keepsTheRealClockForOlderOrUnknownMessages() {
        assertFalse(RevokeDialogClock.isWithinWindow(now - TimeUnit.DAYS.toMillis(3) - 1, now))
        assertFalse(RevokeDialogClock.isWithinWindow(null, now))
    }
}
