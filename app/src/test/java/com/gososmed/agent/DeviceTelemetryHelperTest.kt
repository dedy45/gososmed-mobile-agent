package com.gososmed.agent

import com.gososmed.agent.DeviceTelemetryHelper.ThermalLevel
import org.junit.Assert.assertEquals
import org.junit.Test

class DeviceTelemetryHelperTest {

    @Test
    fun `formatAgentRam displays process PSS MB separately from Java heap`() {
        assertEquals("72 MB (Heap 18 MB)", DeviceTelemetryHelper.formatAgentRam(73_728, 18))
        assertEquals("64 MB", DeviceTelemetryHelper.formatAgentRam(65_536, -1))
        assertEquals("Heap 14 MB", DeviceTelemetryHelper.formatAgentRam(-1, 14))
        assertEquals("N/A", DeviceTelemetryHelper.formatAgentRam(-1, -1))
    }

    @Test
    fun `formatSystemRam formats total OS RAM cleanly`() {
        val gb = 1024L * 1024L * 1024L
        assertEquals("6.0 / 11.0 GB (54%)", DeviceTelemetryHelper.formatSystemRam(6L * gb, 11L * gb))
        assertEquals("N/A", DeviceTelemetryHelper.formatSystemRam(-1L, 11L * gb))
    }

    @Test
    fun `classifyThermalStatus maps Android thermal codes and battery temperatures`() {
        assertEquals(ThermalLevel.NORMAL, DeviceTelemetryHelper.classifyThermalStatus(0, 33.5f))
        assertEquals(ThermalLevel.WARM, DeviceTelemetryHelper.classifyThermalStatus(0, 38.0f))
        assertEquals(ThermalLevel.HOT, DeviceTelemetryHelper.classifyThermalStatus(2, 35.0f))
        assertEquals(ThermalLevel.THROTTLING, DeviceTelemetryHelper.classifyThermalStatus(3, 35.0f))
        assertEquals(ThermalLevel.CRITICAL, DeviceTelemetryHelper.classifyThermalStatus(4, 35.0f))

        assertEquals(ThermalLevel.NORMAL, DeviceTelemetryHelper.classifyThermalStatus(null, 34.0f))
        assertEquals(ThermalLevel.WARM, DeviceTelemetryHelper.classifyThermalStatus(null, 37.5f))
        assertEquals(ThermalLevel.HOT, DeviceTelemetryHelper.classifyThermalStatus(null, 40.5f))
        assertEquals(ThermalLevel.CRITICAL, DeviceTelemetryHelper.classifyThermalStatus(null, 43.5f))
    }
}
