package com.spop.poverlay.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FitnessMachineServiceControlPolicyTest {

    @Test
    fun `ble clients are blocked from BikeControl and silently ACKed as no-ops`() {
        val expectedFlags = (1 shl 2) or (1 shl 3) or (1 shl 13)
        assertEquals(expectedFlags, FitnessMachineService.computeFtmsTargetFlags(canControl = true, allowBleControl = false))
        assertEquals(0, FitnessMachineService.computeFtmsTargetFlags(canControl = false, allowBleControl = false))
        assertFalse(FitnessMachineService.isFtmsControlAllowed(canControl = true, allowBleControl = false, client = "ble:AA:BB:CC"))

        // Lifecycle + Resistance (0x04) + ERG Power (0x05) + Simulation hill grade (0x11)
        // all ACK 1 (Success) as silent no-ops so Kinomap stays connected without moving Bike+ motor.
        assertEquals(1, FitnessMachineService.disallowedFtmsControlResult(byteArrayOf(0x00)))
        assertEquals(1, FitnessMachineService.disallowedFtmsControlResult(byteArrayOf(0x01)))
        assertEquals(1, FitnessMachineService.disallowedFtmsControlResult(byteArrayOf(0x07)))
        assertEquals(1, FitnessMachineService.disallowedFtmsControlResult(byteArrayOf(0x08, 0x01)))
        assertEquals(1, FitnessMachineService.disallowedFtmsControlResult(byteArrayOf(0x08, 0x02)))
        assertEquals(1, FitnessMachineService.disallowedFtmsControlResult(byteArrayOf(0x04, 0x90.toByte(), 0x01)))
        assertEquals(1, FitnessMachineService.disallowedFtmsControlResult(byteArrayOf(0x05, 0xAA.toByte(), 0x00)))
        assertEquals(1, FitnessMachineService.disallowedFtmsControlResult(byteArrayOf(0x11, 0x00, 0x00, 0xF4.toByte(), 0x01, 0x28, 0x33)))

        // Unknown opcodes still return 2 (OpCode Not Supported)
        assertEquals(2, FitnessMachineService.disallowedFtmsControlResult(byteArrayOf(0x99.toByte())))
    }

    @Test
    fun `dircon clients still retain full BikeControl ERG access`() {
        assertTrue(FitnessMachineService.isFtmsControlAllowed(canControl = true, allowBleControl = false, client = "dircon:1"))
        assertFalse(FitnessMachineService.isFtmsControlAllowed(canControl = false, allowBleControl = false, client = "dircon:1"))
    }
}
