package com.spop.poverlay.studio

import com.spop.poverlay.control.PowerModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.pow

class QuantizedErgControllerTest {

    private fun simulatedWatts(level: Int, cadence: Float, trueKBike: Float = 1.0f): Float {
        return trueKBike * PowerModel.seedWatts(level) * (cadence / 90f).pow(1.7f)
    }

    @Test
    fun `zone2 engages in 1_5s, tracks deliberate cadence drop quickly, and avoids chatter on small wobble`() {
        val commands = mutableListOf<Int>()
        var bikeRes = 35
        val ctrl = QuantizedErgController(
            prefs = null,
            writeResistance = { level -> commands.add(level); bikeRes = level; true },
            onReleaseManual = {}
        )

        var t = 0L
        ctrl.start(StudioWorkoutMode.Zone2, 165, t)

        // Pedal at 85 rpm for 1.75s -> engages within 1.5s and snaps to ~165W level
        repeat(8) {
            t += 250L
            ctrl.tick(simulatedWatts(bikeRes, 85f), 85f, bikeRes, t)
        }
        assertTrue("Expected immediate engagement after 1.5s", commands.isNotEmpty())
        val steady85Res = bikeRes
        val steady85Watts = simulatedWatts(steady85Res, 85f)
        assertTrue("Expected within +/-5W of 165W, got $steady85Watts", abs(steady85Watts - 165f) <= 5.5f)

        // Small +/-2 rpm wobble for 10s -> ZERO chatter commands
        val countBeforeWobble = commands.size
        repeat(40) { i ->
            t += 250L
            val cad = if (i % 4 < 2) 86.5f else 83.5f
            ctrl.tick(simulatedWatts(bikeRes, cad), cad, bikeRes, t)
        }
        assertEquals("Small cadence wobble must not chatter motor", countBeforeWobble, commands.size)

        // Deliberate cadence drop to 72 rpm -> adapts within ~2.5s (not 20s!)
        repeat(12) {
            t += 250L
            ctrl.tick(simulatedWatts(bikeRes, 72f), 72f, bikeRes, t)
        }
        assertTrue("Expected resistance to increase for lower cadence ($bikeRes > $steady85Res)", bikeRes > steady85Res)
        val newWatts = simulatedWatts(bikeRes, 72f)
        assertTrue("Expected within +/-6W of 165W at 72 rpm, got $newWatts", abs(newWatts - 165f) <= 6.5f)
    }

    @Test
    fun `online k_bike calibration learns bike offset and lands accurately on new resistance level`() {
        val trueK = 1.12f
        val ctrl = QuantizedErgController(
            prefs = null,
            writeResistance = { true },
            onReleaseManual = {}
        )
        var t = 0L
        // Warmup in Manual mode at res 38, 85 rpm for 20 seconds
        repeat(80) {
            t += 250L
            ctrl.tick(simulatedWatts(38, 85f, trueK), 85f, 38, t)
        }
        assertTrue("Expected kBike near 1.12, got ${ctrl.kBike}", abs(ctrl.kBike - trueK) < 0.03f)

        // Predict level for 225W at 90 rpm -> predicted watts with trueK should be within +/-6W
        val level = ctrl.fractionalLevelFor(225f, 90f)!!.let { kotlin.math.round(it).toInt() }
        val actualW = simulatedWatts(level, 90f, trueK)
        assertTrue("Expected calibrated 4x4 jump near 225W, got $actualW", abs(actualW - 225f) <= 7f)
    }

    @Test
    fun `norwegian 4x4 ramps smoothly up over 2_5s and drops immediately on recovery`() {
        val commands = mutableListOf<Pair<Long, Int>>()
        var bikeRes = 35
        val ctrl = QuantizedErgController(
            prefs = null,
            writeResistance = { level -> commands.add(currentT to level); bikeRes = level; true },
            onReleaseManual = {}
        )
        var t = 0L
        currentT = t
        ctrl.start(StudioWorkoutMode.Norwegian4x4, 95, t)
        repeat(8) {
            t += 250L; currentT = t
            ctrl.tick(simulatedWatts(bikeRes, 85f), 85f, bikeRes, t)
        }
        val recLevel = bikeRes
        commands.clear()

        // Transition Recovery (95W) -> Work (225W): must ramp across multiple steps over 2.5s
        ctrl.setTargetWatts(225, bikeRes, 85f, t, isPhaseTransition = true)
        repeat(11) {
            t += 250L; currentT = t
            ctrl.tick(simulatedWatts(bikeRes, 90f), 90f, bikeRes, t)
        }
        assertTrue("Expected smooth multi-step ramp UP (>=4 steps), got ${commands.size}", commands.size >= 4)
        assertTrue("Expected ramp to climb significantly above recovery ($bikeRes > $recLevel + 8)", bikeRes > recLevel + 8)

        // Transition Work (225W) -> Recovery (95W): must drop IMMEDIATELY in 1 shot!
        commands.clear()
        ctrl.setTargetWatts(95, bikeRes, 90f, t, isPhaseTransition = true)
        assertEquals("Expected immediate 1-shot drop to recovery", 1, commands.size)
        assertTrue("Expected immediate drop back near recovery level ($bikeRes <= ${recLevel + 2})", bikeRes <= recLevel + 2)
    }

    @Test
    fun `physical knob turn nudges active session without overwriting persistent rider default`() {
        var bikeRes = 40
        var engineRef: StudioWorkoutEngine? = null
        val ctrl = QuantizedErgController(
            prefs = null,
            writeResistance = { level -> bikeRes = level; true },
            onReleaseManual = {},
            onPhysicalKnobNudge = { w -> engineRef?.applySessionKnobNudge(w) }
        )
        val engine = StudioWorkoutEngine(
            prefs = null,
            onApplyErg = { true },
            onReleaseManual = { ctrl.stop() },
            onStartWorkoutMode = { mode, w -> ctrl.start(mode, w, 0L) }
        )
        engineRef = engine

        engine.startZone2() // persistent z2Watts = 165
        var t = 0L
        repeat(8) {
            t += 250L
            ctrl.tick(simulatedWatts(bikeRes, 85f), 85f, bikeRes, t)
        }
        val originalTarget = engine.state.value.targetWatts
        // Wait past 1.2s echo lag, then simulate rider physically turning knob +4 clicks
        t += 1500L
        bikeRes += 4
        ctrl.tick(simulatedWatts(bikeRes, 85f), 85f, bikeRes, t)

        assertTrue("Session target should increase after physical knob turn", engine.state.value.targetWatts > originalTarget + 15)
        assertEquals("Persistent rider z2Watts must remain untouched (165W)", 165, engine.state.value.z2Watts)
    }

    @Test
    fun `anti-spiral-of-death never increases resistance below 55 rpm`() {
        val commands = mutableListOf<Int>()
        var bikeRes = 44
        val ctrl = QuantizedErgController(
            prefs = null,
            writeResistance = { level -> commands.add(level); bikeRes = level; true },
            onReleaseManual = {}
        )
        var t = 0L
        ctrl.start(StudioWorkoutMode.Norwegian4x4, 225, t)
        repeat(8) {
            t += 250L
            ctrl.tick(simulatedWatts(bikeRes, 85f), 85f, bikeRes, t)
        }
        val peakRes = bikeRes
        commands.clear()

        // Legs fade to 48 rpm -> controller must NOT crank resistance higher!
        repeat(12) {
            t += 250L
            ctrl.tick(simulatedWatts(bikeRes, 48f), 48f, bikeRes, t)
        }
        assertTrue("Must never increase resistance below 55 rpm ($bikeRes <= $peakRes)", bikeRes <= peakRes)
    }

    private var currentT = 0L
}
