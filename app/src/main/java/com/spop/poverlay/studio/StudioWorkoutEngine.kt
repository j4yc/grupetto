package com.spop.poverlay.studio

import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class StudioRider(val label: String, val key: String) {
    Jason("Jason", "jason"),
    Mason("Mason", "mason")
}

enum class StudioWorkoutMode {
    Manual,
    Zone2,
    Norwegian4x4
}

data class IntervalPhase(
    val label: String,
    val durationSec: Int,
    val isWork: Boolean,
    val isRecovery: Boolean = false
)

data class StudioWorkoutState(
    val rider: StudioRider = StudioRider.Jason,
    val riderManuallySelected: Boolean = false,
    val mode: StudioWorkoutMode = StudioWorkoutMode.Manual,
    val targetWatts: Int = 165,
    val z2Watts: Int = 165,
    val z2DurationMin: Int = 45,
    val z2GuardrailEnabled: Boolean = true,
    val z2HrCeiling: Int = 138,
    val hiitWorkWatts: Int = 225,
    val hiitRecoveryWatts: Int = 95,
    val phaseLabel: String = "Manual",
    val phaseRemainingSec: Int = 0,
    val totalElapsedSec: Int = 0,
    val guardrailNotice: String? = null,
    val isWorkPhase: Boolean = false,
    val isRecoveryPhase: Boolean = false
)

/**
 * Pure state machine driving Zone 2 Hybrid ERG (power-lock + slow HR/DFA alpha-1 ceiling guardrail)
 * and Norwegian 4x4 VO2max ERG intervals in-process against BikeControl.
 */
class StudioWorkoutEngine(
    private val prefs: SharedPreferences? = null,
    private val onApplyErg: (Int) -> Boolean,
    private val onReleaseManual: () -> Unit,
    private val onWorkoutTagChanged: (String) -> Unit = {},
    private val onStartWorkoutMode: (StudioWorkoutMode, Int) -> Unit = { _, w -> onApplyErg(w) },
    private val onTargetChanged: (Int, Boolean) -> Unit = { w, _ -> onApplyErg(w) }
) {
    private val _state = MutableStateFlow(loadProfileState(StudioRider.Jason))
    val state: StateFlow<StudioWorkoutState> = _state.asStateFlow()

    private var phases: List<IntervalPhase> = emptyList()
    private var phaseIndex = 0
    private var phaseElapsedSec = 0
    private var aboveCeilingConsecutiveSec = 0
    private var lastGuardrailStepAtSec = -999
    private val recentManualWatts = ArrayDeque<Float>()

    private fun defaultZ2(rider: StudioRider) = if (rider == StudioRider.Jason) 165 else 115
    private fun defaultHiitWork(rider: StudioRider) = if (rider == StudioRider.Jason) 225 else 165
    private fun defaultHiitRec(rider: StudioRider) = if (rider == StudioRider.Jason) 95 else 75
    private fun defaultHrCeiling(rider: StudioRider) = if (rider == StudioRider.Jason) 138 else 145
    private fun defaultGuardrail(rider: StudioRider) = rider == StudioRider.Jason

    private fun loadProfileState(rider: StudioRider): StudioWorkoutState {
        val p = rider.key
        val z2 = prefs?.getInt("studio_${p}_z2_w", defaultZ2(rider)) ?: defaultZ2(rider)
        val hw = prefs?.getInt("studio_${p}_4x4_w", defaultHiitWork(rider)) ?: defaultHiitWork(rider)
        val hr = prefs?.getInt("studio_${p}_4x4_rec_w", defaultHiitRec(rider)) ?: defaultHiitRec(rider)
        val ceil = prefs?.getInt("studio_${p}_hr_ceil", defaultHrCeiling(rider)) ?: defaultHrCeiling(rider)
        val guard = prefs?.getBoolean("studio_${p}_guard", defaultGuardrail(rider)) ?: defaultGuardrail(rider)
        return StudioWorkoutState(
            rider = rider,
            z2Watts = z2,
            targetWatts = z2,
            hiitWorkWatts = hw,
            hiitRecoveryWatts = hr,
            z2HrCeiling = ceil,
            z2GuardrailEnabled = guard
        )
    }

    private fun persistCurrentRider(s: StudioWorkoutState) {
        val p = s.rider.key
        prefs?.edit()
            ?.putInt("studio_${p}_z2_w", s.z2Watts)
            ?.putInt("studio_${p}_4x4_w", s.hiitWorkWatts)
            ?.putInt("studio_${p}_4x4_rec_w", s.hiitRecoveryWatts)
            ?.putInt("studio_${p}_hr_ceil", s.z2HrCeiling)
            ?.putBoolean("studio_${p}_guard", s.z2GuardrailEnabled)
            ?.apply()
    }

    fun selectRider(rider: StudioRider, manual: Boolean = true) {
        val cur = _state.value
        if (cur.rider == rider && (!manual || cur.riderManuallySelected)) return
        if (cur.mode != StudioWorkoutMode.Manual) return // don't swap mid-workout
        _state.value = loadProfileState(rider).copy(riderManuallySelected = manual)
    }

    fun toggleGuardrail() {
        val cur = _state.value
        val next = cur.copy(z2GuardrailEnabled = !cur.z2GuardrailEnabled)
        _state.value = next
        persistCurrentRider(next)
    }

    fun startZone2() {
        val cur = _state.value
        phases = listOf(IntervalPhase("Zone 2", cur.z2DurationMin * 60, isWork = false))
        phaseIndex = 0
        phaseElapsedSec = 0
        aboveCeilingConsecutiveSec = 0
        lastGuardrailStepAtSec = -999
        val w = cur.z2Watts.coerceIn(60, 450)
        onStartWorkoutMode(StudioWorkoutMode.Zone2, w)
        onWorkoutTagChanged("cardio_z2")
        _state.value = cur.copy(
            mode = StudioWorkoutMode.Zone2,
            targetWatts = w,
            phaseLabel = "Zone 2",
            phaseRemainingSec = cur.z2DurationMin * 60,
            totalElapsedSec = 0,
            guardrailNotice = null,
            isWorkPhase = false,
            isRecoveryPhase = false
        )
    }

    fun startNorwegian4x4() {
        val cur = _state.value
        phases = buildList {
            add(IntervalPhase("Warmup", 8 * 60, isWork = false, isRecovery = true))
            for (i in 1..4) {
                add(IntervalPhase("Interval $i/4", 4 * 60, isWork = true, isRecovery = false))
                if (i < 4) {
                    add(IntervalPhase("Recovery $i/3", 3 * 60, isWork = false, isRecovery = true))
                }
            }
            add(IntervalPhase("Cooldown", 5 * 60, isWork = false, isRecovery = true))
        }
        phaseIndex = 0
        phaseElapsedSec = 0
        val warmupW = cur.hiitRecoveryWatts.coerceIn(60, 200)
        onStartWorkoutMode(StudioWorkoutMode.Norwegian4x4, warmupW)
        onWorkoutTagChanged("hiit_vo2")
        _state.value = cur.copy(
            mode = StudioWorkoutMode.Norwegian4x4,
            targetWatts = warmupW,
            phaseLabel = phases[0].label,
            phaseRemainingSec = phases[0].durationSec,
            totalElapsedSec = 0,
            guardrailNotice = null,
            isWorkPhase = false,
            isRecoveryPhase = true
        )
    }

    fun stopWorkout() {
        phases = emptyList()
        phaseIndex = 0
        phaseElapsedSec = 0
        onReleaseManual()
        onWorkoutTagChanged("manual")
        val cur = _state.value
        _state.value = cur.copy(
            mode = StudioWorkoutMode.Manual,
            phaseLabel = "Manual",
            phaseRemainingSec = 0,
            totalElapsedSec = 0,
            guardrailNotice = null,
            isWorkPhase = false,
            isRecoveryPhase = false
        )
    }

    fun skipPhase() {
        val cur = _state.value
        if (cur.mode != StudioWorkoutMode.Norwegian4x4 || phases.isEmpty()) return
        advancePhase()
    }

    fun nudgeWatts(delta: Int) {
        val cur = _state.value
        when (cur.mode) {
            StudioWorkoutMode.Manual -> {
                val nextZ2 = (cur.z2Watts + delta).coerceIn(60, 400)
                val next = cur.copy(z2Watts = nextZ2, targetWatts = nextZ2)
                _state.value = next
                persistCurrentRider(next)
            }
            StudioWorkoutMode.Zone2 -> {
                val nextW = (cur.targetWatts + delta).coerceIn(60, 400)
                onTargetChanged(nextW, false)
                val next = cur.copy(targetWatts = nextW, z2Watts = nextW, guardrailNotice = null)
                _state.value = next
                persistCurrentRider(next)
            }
            StudioWorkoutMode.Norwegian4x4 -> {
                val phase = phases.getOrNull(phaseIndex) ?: return
                val nextW = (cur.targetWatts + delta).coerceIn(60, 500)
                onTargetChanged(nextW, false)
                val next = if (phase.isWork) {
                    cur.copy(targetWatts = nextW, hiitWorkWatts = nextW)
                } else {
                    cur.copy(targetWatts = nextW, hiitRecoveryWatts = nextW)
                }
                _state.value = next
                persistCurrentRider(next)
            }
        }
    }

    /** Session-only temporary target update from physical Peloton knob (never overwrites saved defaults). */
    fun applySessionKnobNudge(newWatts: Int) {
        val cur = _state.value
        if (cur.mode == StudioWorkoutMode.Manual) return
        _state.value = cur.copy(targetWatts = newWatts.coerceIn(50, 500))
    }

    fun nudgeHiitWorkWatts(delta: Int) {
        val cur = _state.value
        val nextW = (cur.hiitWorkWatts + delta).coerceIn(80, 500)
        val next = cur.copy(hiitWorkWatts = nextW)
        _state.value = next
        persistCurrentRider(next)
    }

    /** Called once per second with live Mac telemetry and live Bike+ watts. */
    fun tick(telemetry: MacTelemetry, livePowerW: Float = 0f) {
        val cur = _state.value

        // Auto-detect rider while in Manual mode (unless manually overridden):
        // 1. Instant certainty: Jason's locked HRM200:732002 strap streaming -> Jason
        // 2. Cycling profile heuristic: 15s rolling active power average (>=140W -> Jason, 55..110W -> Wife)
        if (cur.mode == StudioWorkoutMode.Manual && !cur.riderManuallySelected) {
            if (telemetry.hrConnected) {
                if (cur.rider != StudioRider.Jason) selectRider(StudioRider.Jason, manual = false)
                return
            }
            if (livePowerW >= 40f) {
                recentManualWatts.addLast(livePowerW)
                while (recentManualWatts.size > 15) recentManualWatts.removeFirst()
                if (recentManualWatts.size >= 15) {
                    val avgW = recentManualWatts.average()
                    if (avgW >= 140.0 && cur.rider != StudioRider.Jason) {
                        selectRider(StudioRider.Jason, manual = false)
                    } else if (avgW in 55.0..110.0 && cur.rider != StudioRider.Mason) {
                        selectRider(StudioRider.Mason, manual = false)
                    }
                }
            } else if (livePowerW < 10f && recentManualWatts.isNotEmpty()) {
                recentManualWatts.clear()
            }
            return
        }
        if (cur.mode == StudioWorkoutMode.Manual || phases.isEmpty()) return

        val totalSec = cur.totalElapsedSec + 1
        phaseElapsedSec += 1
        val phase = phases[phaseIndex]
        val remaining = (phase.durationSec - phaseElapsedSec).coerceAtLeast(0)

        var nextTarget = cur.targetWatts
        var notice = cur.guardrailNotice

        // Zone 2 Hybrid Guardrail: step down -5W (at most once every 120s) if HR > ceiling or DFA a1 < 0.75 for 60s
        if (cur.mode == StudioWorkoutMode.Zone2 && cur.z2GuardrailEnabled && telemetry.hrConnected && telemetry.hrBpm > 40) {
            val overHr = telemetry.hrBpm > cur.z2HrCeiling
            val overDfa = telemetry.dfaAlpha1 != null && telemetry.dfaAlpha1 < 0.75
            if (overHr || overDfa) {
                aboveCeilingConsecutiveSec += 1
                if (aboveCeilingConsecutiveSec >= 60 && (totalSec - lastGuardrailStepAtSec) >= 120 && nextTarget > 80) {
                    nextTarget = (nextTarget - 5).coerceAtLeast(80)
                    lastGuardrailStepAtSec = totalSec
                    aboveCeilingConsecutiveSec = 0
                    onTargetChanged(nextTarget, false)
                    notice = if (overDfa) "LT1 guardrail −5W (α1)" else "HR guardrail −5W"
                }
            } else {
                aboveCeilingConsecutiveSec = 0
            }
        }

        if (remaining == 0) {
            advancePhase(totalSec)
        } else {
            _state.value = cur.copy(
                targetWatts = nextTarget,
                phaseRemainingSec = remaining,
                totalElapsedSec = totalSec,
                guardrailNotice = notice
            )
        }
    }

    private fun advancePhase(elapsedOverride: Int? = null) {
        val cur = _state.value
        phaseIndex += 1
        phaseElapsedSec = 0
        if (phaseIndex >= phases.size) {
            stopWorkout()
            return
        }
        val nextPhase = phases[phaseIndex]
        val nextW = if (nextPhase.isWork) cur.hiitWorkWatts else cur.hiitRecoveryWatts
        onTargetChanged(nextW, true)
        _state.value = cur.copy(
            targetWatts = nextW,
            phaseLabel = nextPhase.label,
            phaseRemainingSec = nextPhase.durationSec,
            totalElapsedSec = elapsedOverride ?: cur.totalElapsedSec,
            isWorkPhase = nextPhase.isWork,
            isRecoveryPhase = nextPhase.isRecovery
        )
    }
}
