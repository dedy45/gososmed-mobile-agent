package com.gososmed.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PowerLeaseControllerTest {

    @Test
    fun `idle starts unlocked for both cpu and wifi`() {
        val controller = PowerLeaseController(idleGraceMs = 30_000L)
        val t0 = 1_000L
        assertFalse(controller.shouldHoldCpuLock(t0))
        assertFalse(controller.shouldHoldWifiLock(t0))
        assertFalse(controller.isActive(t0))
        assertEquals(0L, controller.nextExpiryDelayMs(t0))
    }

    @Test
    fun `operation acquires both locks and releases them after idle grace`() {
        val controller = PowerLeaseController(idleGraceMs = 30_000L)
        controller.beginOperation(nowMs = 1_000L)
        assertTrue(controller.shouldHoldCpuLock(1_500L))
        assertTrue(controller.shouldHoldWifiLock(1_500L))
        assertEquals(-1L, controller.nextExpiryDelayMs(1_500L))

        controller.endOperation(nowMs = 2_000L)
        assertTrue(controller.shouldHoldCpuLock(10_000L))
        assertTrue(controller.shouldHoldWifiLock(10_000L))
        assertEquals(22_000L, controller.nextExpiryDelayMs(10_000L))

        assertFalse(controller.shouldHoldCpuLock(32_000L))
        assertFalse(controller.shouldHoldWifiLock(32_000L))
        assertFalse(controller.isActive(32_000L))
        assertEquals(0L, controller.nextExpiryDelayMs(32_000L))
    }

    @Test
    fun `server mode pins cpu while still releasing wifi lock when idle`() {
        val controller = PowerLeaseController(idleGraceMs = 30_000L)
        controller.setServerModePinned(true)
        assertTrue(controller.shouldHoldCpuLock(1_000L))
        assertFalse(controller.shouldHoldWifiLock(1_000L))

        controller.bumpActivity(nowMs = 1_000L)
        assertTrue(controller.shouldHoldWifiLock(10_000L))
        assertFalse(controller.shouldHoldWifiLock(31_000L))
        assertTrue(controller.shouldHoldCpuLock(31_000L))
    }

    @Test
    fun `concurrent operations stay locked until final operation completes and grace elapses`() {
        val controller = PowerLeaseController(idleGraceMs = 10_000L)
        controller.beginOperation(nowMs = 1_000L)
        controller.beginOperation(nowMs = 2_000L)

        controller.endOperation(nowMs = 3_000L)
        // One operation still active, so locks remain active past grace period.
        assertTrue(controller.shouldHoldCpuLock(50_000L))
        assertTrue(controller.shouldHoldWifiLock(50_000L))
        assertEquals(-1L, controller.nextExpiryDelayMs(50_000L))

        controller.endOperation(nowMs = 51_000L)
        assertTrue(controller.shouldHoldCpuLock(60_999L))
        assertFalse(controller.shouldHoldCpuLock(61_000L))
        assertFalse(controller.shouldHoldWifiLock(61_000L))
    }
}
