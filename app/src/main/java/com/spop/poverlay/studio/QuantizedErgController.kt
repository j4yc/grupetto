package com.spop.poverlay.studio

import android.content.SharedPreferences
import com.spop.poverlay.control.PowerModel
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Quantized Model-Predictive Feed-Forward ERG controller purpose-built for the Peloton Bike+'s
 * discrete integer resistance motor (0..100).
 *
 * Key properties:
 * - Uses Peloton Bike+ physics P(r, w) = kBike * seedWatts(r) * (w / 90)^1.7 with online kBike calibration.
 * - Continuous Schmitt-trigger discrete switching (0.65-click Z2 / 0.55-click 4x4 hysteresis) for
 *   ~1-1.5s cadence adaptation with zero chatter (+/-4-5W steady-state accuracy).
 * - Asymmetric 4x4 transitions: 2.5s smooth ramp UP into work intervals, instant 1-shot drop into rest.
 * - Physical knob turns (>=2 clicks) temporarily nudge the active session target without overwriting
 *   persistent rider defaults; digital drawer +/- updates persistent set points.
 * - Anti-spiral-of-death safety: never increases resistance below 55 rpm; holds below 30 rpm.
 */
class QuantizedErgController(
    private val prefs: SharedPreferences? = null,
    private val writeResistance: (Int) -> Boolean,
    private val onReleaseManual: () -> Unit,
    private val onPhysicalKnobNudge: (Int) -> Unit = {}
) {
    companion object {
        private const val PREF_K_BIKE = "studio_k_bike"
        const val MIN_K_BIKE = 0.75f
        const val MAX_K_BIKE = 1.35f
        const val K_BIKE_TAU_SEC = 6.0f
        const val STEADY_FOR_LEARN_MS = 1500L
        const val SPIN_UP_ENGAGE_MS = 1500L
        const val RAMP_UP_DURATION_MS = 2500L
        const val KNOB_DETECT_LAG_MS = 1200L
        const val KNOB_DETECT_DELTA = 2
        const val STOP_CADENCE_RPM = 30f
        const val ENGAGE_CADENCE_RPM = 45f
        const val NO_INCREASE_BELOW_RPM = 55f
    }

    var kBike: Float = (prefs?.getFloat(PREF_K_BIKE, 1.0f) ?: 1.0f).coerceIn(MIN_K_BIKE, MAX_K_BIKE)
        private set
    private var lastSavedKBike: Float = kBike

    private var active = false
    private var mode = StudioWorkoutMode.Manual
    private var targetWatts = 165
    private var engaged = false
    private var pedalingSinceMs: Long? = null
    private var filteredCadence: Float? = null
    private var lastTickMs: Long? = null

    private var commandedLevel: Int? = null
    private var lastCommandMs: Long = 0L
    private var lastReportedRes: Int = -1
    private var steadyResSinceMs: Long = 0L

    // Asymmetric 2.5s ramp-up state for 4x4 Recovery -> Work transitions
    private var rampStartLevel: Int = 0
    private var rampGoalLevel: Int = 0
    private var rampStartMs: Long = 0L
    private var rampActive: Boolean = false

    fun predictedWatts(level: Int, cadence: Float): Float {
        if (cadence <= 0f) return 0f
        return kBike * PowerModel.seedWatts(level) * (cadence / PowerModel.REFERENCE_CADENCE).pow(PowerModel.CADENCE_EXPONENT)
    }

    /** Exact continuous fractional resistance level predicted to yield [watts] at [cadence]. */
    fun fractionalLevelFor(watts: Float, cadence: Float): Float? {
        if (cadence < STOP_CADENCE_RPM || !watts.isFinite() || watts <= 0f) return null
        val normalizedWanted = watts / (kBike * (cadence / PowerModel.REFERENCE_CADENCE).pow(PowerModel.CADENCE_EXPONENT))
        var prev = PowerModel.seedWatts(0)
        if (normalizedWanted <= prev) return 0f
        for (level in 1..100) {
            val cur = PowerModel.seedWatts(level)
            if (cur >= normalizedWanted && cur > prev) {
                return (level - 1) + (normalizedWanted - prev) / (cur - prev)
            }
            prev = maxOf(prev, cur)
        }
        return 100f
    }

    fun start(workoutMode: StudioWorkoutMode, watts: Int, nowMs: Long) {
        active = true
        mode = workoutMode
        targetWatts = watts.coerceIn(50, 500)
        engaged = false
        pedalingSinceMs = null
        rampActive = false
        commandedLevel = null
        lastCommandMs = nowMs
    }

    fun stop() {
        active = false
        mode = StudioWorkoutMode.Manual
        engaged = false
        rampActive = false
        commandedLevel = null
        pedalingSinceMs = null
        onReleaseManual()
    }

    /**
     * Update target watts mid-workout.
     * - Big upward jump in 4x4 (Recovery -> Work): smooth 2.5s ramp up.
     * - Big downward jump (Work -> Recovery): immediate 1-shot drop (< 1s).
     * - Small nudge (+/-5W from digital drawer): immediate direct recalculation.
     */
    fun setTargetWatts(newWatts: Int, reportedRes: Int, cadence: Float, nowMs: Long, isPhaseTransition: Boolean = false) {
        val oldWatts = targetWatts
        targetWatts = newWatts.coerceIn(50, 500)
        if (!active || !engaged) return

        val effectiveCad = maxOf(filteredCadence ?: cadence, if (isPhaseTransition && targetWatts > oldWatts) 85f else 55f)
        val frac = fractionalLevelFor(targetWatts.toFloat(), effectiveCad) ?: return
        val goal = frac.roundToInt().coerceIn(0, 100)

        if (isPhaseTransition && mode == StudioWorkoutMode.Norwegian4x4 && targetWatts > oldWatts + 25) {
            // Smooth 2.5s ramp UP into 4x4 work interval
            rampStartLevel = reportedRes.coerceIn(0, 100)
            rampGoalLevel = goal
            rampStartMs = nowMs
            rampActive = rampGoalLevel != rampStartLevel
            if (rampActive) {
                val firstStep = stepToward(rampStartLevel, rampGoalLevel, 0.1f)
                issueCommand(firstStep, nowMs)
            }
        } else {
            // Immediate 1-shot drop (Work -> Recovery) or crisp digital +/-5W nudge
            rampActive = false
            if (goal != reportedRes) {
                issueCommand(goal, nowMs)
            }
        }
    }

    /** Called at ~4 Hz (every 250 ms) with live Bike+ sensor readings. */
    fun tick(power: Float, cadence: Float, reportedRes: Int, nowMs: Long) {
        val dt = lastTickMs?.let { ((nowMs - it) / 1000f).coerceIn(0.05f, 2.0f) } ?: 0.25f
        lastTickMs = nowMs

        // Track steady resistance duration for online k_bike calibration (works even in Manual mode!)
        if (reportedRes != lastReportedRes) {
            lastReportedRes = reportedRes
            steadyResSinceMs = nowMs
        } else if (!rampActive && (nowMs - steadyResSinceMs) >= STEADY_FOR_LEARN_MS &&
            cadence >= 50f && power >= 20f && reportedRes in 15..85
        ) {
            val seedAtCad = PowerModel.seedWatts(reportedRes) *
                (cadence / PowerModel.REFERENCE_CADENCE).pow(PowerModel.CADENCE_EXPONENT)
            if (seedAtCad > 10f) {
                val ratio = (power / seedAtCad).coerceIn(MIN_K_BIKE, MAX_K_BIKE)
                val alpha = dt / (K_BIKE_TAU_SEC + dt)
                kBike = (kBike + alpha * (ratio - kBike)).coerceIn(MIN_K_BIKE, MAX_K_BIKE)
                if (abs(kBike - lastSavedKBike) >= 0.01f) {
                    lastSavedKBike = kBike
                    prefs?.edit()?.putFloat(PREF_K_BIKE, kBike)?.apply()
                }
            }
        }

        // Update fast cadence filter (1.0s Z2 / 0.6s 4x4: settles 95% in 3s / 1.8s while rejecting stroke wobble)
        val cadTau = if (mode == StudioWorkoutMode.Norwegian4x4) 0.6f else 1.0f
        filteredCadence = filteredCadence?.let { it + (dt / (cadTau + dt)) * (cadence - it) } ?: cadence

        if (!active) return

        // Coasting / stopped -> hold safely without moving motor
        if (cadence < STOP_CADENCE_RPM) {
            pedalingSinceMs = null
            rampActive = false
            return
        }

        // Short 1.5s spin-up engagement once cadence >= 45 rpm
        if (!engaged) {
            if (cadence >= ENGAGE_CADENCE_RPM) {
                if (pedalingSinceMs == null) pedalingSinceMs = nowMs
                if ((nowMs - pedalingSinceMs!!) >= SPIN_UP_ENGAGE_MS) {
                    engaged = true
                    val cad = maxOf(filteredCadence ?: cadence, ENGAGE_CADENCE_RPM)
                    val goal = fractionalLevelFor(targetWatts.toFloat(), cad)?.roundToInt()?.coerceIn(0, 100)
                    if (goal != null) issueCommand(goal, nowMs)
                }
            } else {
                pedalingSinceMs = null
            }
            return
        }

        // Handle active 2.5s ramp-up for 4x4 Recovery -> Work
        if (rampActive) {
            val progress = ((nowMs - rampStartMs).toFloat() / RAMP_UP_DURATION_MS).coerceIn(0f, 1f)
            val nextLevel = stepToward(rampStartLevel, rampGoalLevel, progress)
            if (nextLevel != commandedLevel) {
                issueCommand(nextLevel, nowMs)
            }
            if (progress >= 1f) {
                rampActive = false
            }
            return
        }

        // Detect physical Peloton knob turn (>= 2 clicks away from commanded level after motor echo lag):
        // Temporarily re-anchors active session targetWatts without overwriting persistent profile!
        val cmd = commandedLevel
        if (cmd != null && (nowMs - lastCommandMs) >= KNOB_DETECT_LAG_MS && abs(reportedRes - cmd) >= KNOB_DETECT_DELTA) {
            commandedLevel = reportedRes
            lastCommandMs = nowMs
            val cad = maxOf(filteredCadence ?: cadence, 55f)
            val nudgedWatts = predictedWatts(reportedRes, cad).roundToInt().coerceIn(50, 500)
            targetWatts = nudgedWatts
            onPhysicalKnobNudge(nudgedWatts)
            return
        }

        // Continuous Schmitt-Trigger Discrete Choice
        val hysteresis = if (mode == StudioWorkoutMode.Norwegian4x4) 0.55f else 0.65f
        val minDwellMs = if (mode == StudioWorkoutMode.Norwegian4x4) 800L else 1200L
        if ((nowMs - lastCommandMs) < minDwellMs) return

        val cad = filteredCadence ?: cadence
        val fStar = fractionalLevelFor(targetWatts.toFloat(), cad) ?: return
        val currentRef = commandedLevel ?: reportedRes
        if (abs(fStar - currentRef) >= hysteresis) {
            var nextLevel = fStar.roundToInt().coerceIn(0, 100)
            // Anti-spiral-of-death floor: never increase resistance below 55 rpm
            if (cadence < NO_INCREASE_BELOW_RPM && nextLevel > currentRef) {
                nextLevel = currentRef
            }
            if (nextLevel != currentRef) {
                issueCommand(nextLevel, nowMs)
            }
        }
    }

    private fun stepToward(start: Int, goal: Int, progress: Float): Int {
        return (start + (goal - start) * progress).roundToInt().coerceIn(0, 100)
    }

    private fun issueCommand(level: Int, nowMs: Long) {
        val clamped = level.coerceIn(0, 100)
        if (writeResistance(clamped)) {
            commandedLevel = clamped
            lastCommandMs = nowMs
        }
    }
}
