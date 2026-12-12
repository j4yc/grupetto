package com.spop.poverlay.studio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioWorkoutEngineTest {

    @Test
    fun `zone2 guardrail steps down 5W after 60s above LT1 and respects 120s cooldown`() {
        val ergCalls = mutableListOf<Int>()
        var released = false
        val tags = mutableListOf<String>()
        val engine = StudioWorkoutEngine(
            prefs = null,
            onApplyErg = { ergCalls.add(it); true },
            onReleaseManual = { released = true },
            onWorkoutTagChanged = { tags.add(it) }
        )

        engine.startZone2()
        assertEquals(StudioWorkoutMode.Zone2, engine.state.value.mode)
        assertEquals(165, engine.state.value.targetWatts)
        assertEquals(listOf(165), ergCalls)
        assertEquals(listOf("cardio_z2"), tags)

        // 59s above DFA a1 threshold -> no step-down yet
        val hotTelemetry = MacTelemetry(macConnected = true, hrConnected = true, hrBpm = 140, dfaAlpha1 = 0.70)
        repeat(59) { engine.tick(hotTelemetry) }
        assertEquals(165, engine.state.value.targetWatts)

        // 60th second -> steps down -5W to 160W
        engine.tick(hotTelemetry)
        assertEquals(160, engine.state.value.targetWatts)
        assertEquals(listOf(165, 160), ergCalls)

        // Another 60s immediately after -> blocked by 120s cooldown
        repeat(60) { engine.tick(hotTelemetry) }
        assertEquals(160, engine.state.value.targetWatts)

        // Stop releases back to manual
        engine.stopWorkout()
        assertTrue(released)
        assertEquals(StudioWorkoutMode.Manual, engine.state.value.mode)
    }

    @Test
    fun `norwegian 4x4 skips cleanly through warmup, work, recovery, and cooldown`() {
        val ergCalls = mutableListOf<Int>()
        val engine = StudioWorkoutEngine(
            prefs = null,
            onApplyErg = { ergCalls.add(it); true },
            onReleaseManual = {}
        )

        engine.startNorwegian4x4()
        assertEquals("Warmup", engine.state.value.phaseLabel)
        assertEquals(95, engine.state.value.targetWatts)

        engine.skipPhase()
        assertEquals("Interval 1/4", engine.state.value.phaseLabel)
        assertTrue(engine.state.value.isWorkPhase)
        assertEquals(225, engine.state.value.targetWatts)

        engine.skipPhase()
        assertEquals("Recovery 1/3", engine.state.value.phaseLabel)
        assertFalse(engine.state.value.isWorkPhase)
        assertEquals(95, engine.state.value.targetWatts)
    }

    @Test
    fun `passive cycling power profile auto-detects rider even without HRM`() {
        val engine = StudioWorkoutEngine(
            prefs = null,
            onApplyErg = { true },
            onReleaseManual = {}
        )
        val noHrm = MacTelemetry(macConnected = false, hrConnected = false)

        // 15s at ~90W without HRM -> auto-selects Mason profile (115W Z2)
        repeat(15) { engine.tick(noHrm, livePowerW = 90f) }
        assertEquals(StudioRider.Mason, engine.state.value.rider)
        assertEquals(115, engine.state.value.z2Watts)

        // 15s at ~165W without HRM -> auto-selects Jason profile (165W Z2)
        repeat(15) { engine.tick(noHrm, livePowerW = 165f) }
        assertEquals(StudioRider.Jason, engine.state.value.rider)
        assertEquals(165, engine.state.value.z2Watts)
    }
}
