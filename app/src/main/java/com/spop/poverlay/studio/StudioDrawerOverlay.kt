package com.spop.poverlay.studio

import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.spop.poverlay.sensor.interfaces.SensorInterface
import com.spop.poverlay.util.disableAnimations
import kotlinx.coroutines.flow.StateFlow
import timber.log.Timber
import kotlin.math.roundToInt

private val BgSurface = Color(0xEC0F141D)
private val BgTile = Color(0xFF1A2230)
private val BorderSubtle = Color(0x33FFFFFF)
private val TextPrimary = Color(0xFFF8FAFC)
private val TextSecondary = Color(0xFF94A3B8)
private val Emerald = Color(0xFF10B981)
private val Amber = Color(0xFFF59E0B)
private val Coral = Color(0xFFEF4444)
private val Sky = Color(0xFF38BDF8)

/**
 * Slim left-edge swipeable Android overlay (<= 1 cm when collapsed) docked vertically centered
 * on the Peloton Bike+ screen. Displays live Mac StudioCardioLab telemetry (ECG HR, DFA a1, Pw:Hr)
 * and drives Zone 2 / Norwegian 4x4 ERG directly via BikeControl with zero Mac desktop clutter.
 */
class StudioDrawerOverlay(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val savedStateOwner: SavedStateRegistryOwner,
    private val sensorInterface: SensorInterface,
    private val telemetryFlow: StateFlow<MacTelemetry>,
    private val engine: StudioWorkoutEngine
) {
    private var windowManager: WindowManager? = null
    private var composeView: ComposeView? = null

    fun attach() {
        if (composeView != null) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(context)) {
            Timber.w("StudioDrawerOverlay skipped: SYSTEM_ALERT_WINDOW not granted")
            return
        }
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val layoutFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            LayoutParams.TYPE_SYSTEM_ALERT
        }
        val params = LayoutParams(
            LayoutParams.WRAP_CONTENT,
            LayoutParams.WRAP_CONTENT,
            layoutFlag,
            LayoutParams.FLAG_NOT_TOUCH_MODAL or
                LayoutParams.FLAG_NOT_FOCUSABLE or
                LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            x = 0
            y = 0
            disableAnimations()
        }

        val view = ComposeView(context).apply {
            setViewTreeLifecycleOwner(lifecycleOwner)
            setViewTreeSavedStateRegistryOwner(savedStateOwner)
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnLifecycleDestroyed(lifecycleOwner))
            setContent {
                StudioDrawerRoot(
                    sensorInterface = sensorInterface,
                    telemetryFlow = telemetryFlow,
                    engine = engine
                )
            }
        }
        runCatching {
            wm.addView(view, params)
            windowManager = wm
            composeView = view
            Timber.i("StudioDrawerOverlay attached to left edge")
        }.onFailure {
            Timber.e(it, "Failed to attach StudioDrawerOverlay")
        }
    }

    fun detach() {
        val wm = windowManager
        val v = composeView
        if (wm != null && v != null) {
            runCatching { wm.removeViewImmediate(v) }
                .onFailure { Timber.w(it, "Failed to remove StudioDrawerOverlay") }
        }
        composeView = null
        windowManager = null
    }
}

@Composable
private fun StudioDrawerRoot(
    sensorInterface: SensorInterface,
    telemetryFlow: StateFlow<MacTelemetry>,
    engine: StudioWorkoutEngine
) {
    var expanded by remember { mutableStateOf(false) }
    val telemetry by telemetryFlow.collectAsState()
    val workout by engine.state.collectAsState()
    val power by sensorInterface.power.collectAsState(initial = 0f)
    val cadence by sensorInterface.cadence.collectAsState(initial = 0f)
    val resistance by sensorInterface.resistance.collectAsState(initial = 0f)

    val accentColor by animateColorAsState(
        targetValue = when {
            workout.mode == StudioWorkoutMode.Zone2 -> Emerald
            workout.mode == StudioWorkoutMode.Norwegian4x4 && workout.isWorkPhase -> Coral
            workout.mode == StudioWorkoutMode.Norwegian4x4 -> Sky
            telemetry.hrConnected -> Emerald.copy(alpha = 0.7f)
            else -> Color(0xFF64748B)
        },
        label = "accent"
    )

    if (!expanded) {
        // Slim <= 1 cm left-edge swipe handle (26dp wide x 136dp tall)
        var dragAccum by remember { mutableFloatStateOf(0f) }
        Box(
            modifier = Modifier
                .width(26.dp)
                .height(136.dp)
                .clip(RoundedCornerShape(topEnd = 14.dp, bottomEnd = 14.dp))
                .background(Color(0xD90F141D))
                .border(1.dp, BorderSubtle, RoundedCornerShape(topEnd = 14.dp, bottomEnd = 14.dp))
                .clickable { expanded = true }
                .pointerInput(Unit) {
                    detectHorizontalDragGestures(
                        onDragStart = { dragAccum = 0f },
                        onHorizontalDrag = { _, dragAmount ->
                            dragAccum += dragAmount
                            if (dragAccum > 24f) {
                                expanded = true
                            }
                        }
                    )
                },
            contentAlignment = Alignment.Center
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Box(
                    modifier = Modifier
                        .width(4.dp)
                        .height(52.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(accentColor)
                )
                Text(
                    text = "›",
                    color = TextSecondary,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    } else {
        var dragAccum by remember { mutableFloatStateOf(0f) }
        Column(
            modifier = Modifier
                .width(356.dp)
                .clip(RoundedCornerShape(topEnd = 20.dp, bottomEnd = 20.dp))
                .background(BgSurface)
                .border(1.dp, BorderSubtle, RoundedCornerShape(topEnd = 20.dp, bottomEnd = 20.dp))
                .pointerInput(Unit) {
                    detectHorizontalDragGestures(
                        onDragStart = { dragAccum = 0f },
                        onHorizontalDrag = { _, dragAmount ->
                            dragAccum += dragAmount
                            if (dragAccum < -40f) {
                                expanded = false
                            }
                        }
                    )
                }
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Header + connection dots + collapse button
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(accentColor)
                    )
                    Text(
                        text = "STUDIO LAB",
                        color = TextPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.sp
                    )
                    StatusPill("Mac", telemetry.macConnected)
                    StatusPill("HRM", telemetry.hrConnected)
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(BgTile)
                        .clickable { expanded = false }
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text("‹", color = TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                }
            }

            // Live Telemetry Grid (2x2)
            val dfaColor = when {
                telemetry.dfaAlpha1 == null -> TextSecondary
                telemetry.dfaAlpha1!! >= 0.75 -> Emerald
                telemetry.dfaAlpha1!! >= 0.65 -> Amber
                else -> Coral
            }
            val dfaText = telemetry.dfaAlpha1?.let { String.format("%.2f", it) } ?: "—"
            val hrText = if (telemetry.hrBpm > 0) "${telemetry.hrBpm}" else "—"
            val decoupSub = telemetry.pwHrDecouplingPct?.let { String.format("Pw:Hr %.1f%%", it) }
                ?: "Res ${resistance.roundToInt()}"

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                MetricTile(
                    label = "ECG HR",
                    value = hrText,
                    unit = "bpm",
                    valueColor = if (telemetry.hrBpm > 0) TextPrimary else TextSecondary,
                    modifier = Modifier.weight(1f)
                )
                MetricTile(
                    label = "DFA α1",
                    value = dfaText,
                    unit = when {
                        telemetry.dfaAlpha1 == null -> "2m win"
                        telemetry.dfaAlpha1!! >= 0.75 -> "Z2 ✓"
                        telemetry.dfaAlpha1!! >= 0.65 -> "LT1"
                        else -> "HIIT"
                    },
                    valueColor = dfaColor,
                    modifier = Modifier.weight(1f)
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                MetricTile(
                    label = "POWER",
                    value = "${power.roundToInt()}",
                    unit = if (workout.mode != StudioWorkoutMode.Manual) "W / ${workout.targetWatts}W" else "W",
                    valueColor = TextPrimary,
                    modifier = Modifier.weight(1f)
                )
                MetricTile(
                    label = "CADENCE",
                    value = "${cadence.roundToInt()}",
                    unit = "rpm · $decoupSub",
                    valueColor = TextPrimary,
                    modifier = Modifier.weight(1f)
                )
            }

            // Rider Switcher
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                StudioRider.values().forEach { rider ->
                    val selected = workout.rider == rider
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (selected) accentColor.copy(alpha = 0.24f) else BgTile)
                            .border(
                                1.dp,
                                if (selected) accentColor else BorderSubtle,
                                RoundedCornerShape(10.dp)
                            )
                            .clickable(enabled = workout.mode == StudioWorkoutMode.Manual) {
                                engine.selectRider(rider, manual = true)
                            }
                            .padding(vertical = 8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = rider.label,
                            color = if (selected) TextPrimary else TextSecondary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }

            if (workout.mode == StudioWorkoutMode.Manual) {
                // Zone 2 Card
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(BgTile)
                        .border(1.dp, Emerald.copy(alpha = 0.35f), RoundedCornerShape(14.dp))
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Zone 2 · ${workout.z2DurationMin}m", color = TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (workout.z2GuardrailEnabled) Emerald.copy(alpha = 0.22f) else Color(0xFF283244))
                                .clickable { engine.toggleGuardrail() }
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                        ) {
                            Text(
                                text = if (workout.z2GuardrailEnabled) "LT1 Guard ON" else "Guard OFF",
                                color = if (workout.z2GuardrailEnabled) Emerald else TextSecondary,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        NudgeButton("−5W") { engine.nudgeWatts(-5) }
                        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
                            Text("${workout.z2Watts} W", color = TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                        }
                        NudgeButton("+5W") { engine.nudgeWatts(+5) }
                    }
                    ActionButton("Start Zone 2 ERG", Emerald) { engine.startZone2() }
                }

                // Norwegian 4x4 Card
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(BgTile)
                        .border(1.dp, Coral.copy(alpha = 0.35f), RoundedCornerShape(14.dp))
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Norwegian 4×4", color = TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                        Text("4×(4m / 3m)", color = TextSecondary, fontSize = 12.sp)
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        NudgeButton("−5W") { engine.nudgeHiitWorkWatts(-5) }
                        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
                            Text("${workout.hiitWorkWatts} W work", color = TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                        }
                        NudgeButton("+5W") { engine.nudgeHiitWorkWatts(+5) }
                    }
                    ActionButton("Start 4×4 ERG", Coral) { engine.startNorwegian4x4() }
                }
            } else {
                // Active Workout Panel
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(accentColor.copy(alpha = 0.16f))
                        .border(1.dp, accentColor, RoundedCornerShape(14.dp))
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = workout.phaseLabel.uppercase(),
                            color = accentColor,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.ExtraBold,
                            letterSpacing = 0.8.sp
                        )
                        Text(
                            text = formatMmSs(workout.phaseRemainingSec),
                            color = TextPrimary,
                            fontSize = 26.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    workout.guardrailNotice?.let {
                        Text(it, color = Amber, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        NudgeButton("−5W") { engine.nudgeWatts(-5) }
                        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
                            Text(
                                text = "${workout.targetWatts} W ERG",
                                color = TextPrimary,
                                fontSize = 20.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        NudgeButton("+5W") { engine.nudgeWatts(+5) }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (workout.mode == StudioWorkoutMode.Norwegian4x4) {
                            Box(modifier = Modifier.weight(1f)) {
                                ActionButton("Skip ›", Color(0xFF334155)) { engine.skipPhase() }
                            }
                        }
                        Box(modifier = Modifier.weight(1f)) {
                            ActionButton("End · Manual", Color(0xFF475569)) { engine.stopWorkout() }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusPill(label: String, ok: Boolean) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(BgTile)
            .padding(horizontal = 6.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(if (ok) Emerald else Color(0xFF475569))
        )
        Text(label, color = TextSecondary, fontSize = 11.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun MetricTile(
    label: String,
    value: String,
    unit: String,
    valueColor: Color,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(BgTile)
            .padding(horizontal = 12.dp, vertical = 10.dp)
    ) {
        Text(label, color = TextSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(2.dp))
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(value, color = valueColor, fontSize = 24.sp, fontWeight = FontWeight.Bold)
            Text(unit, color = TextSecondary, fontSize = 11.sp, modifier = Modifier.padding(bottom = 3.dp))
        }
    }
}

@Composable
private fun NudgeButton(label: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(Color(0xFF283244))
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(label, color = TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun ActionButton(label: String, bg: Color, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(bg)
            .clickable(onClick = onClick)
            .padding(vertical = 11.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(label, color = TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Bold)
    }
}

private fun formatMmSs(totalSec: Int): String {
    val s = totalSec.coerceAtLeast(0)
    return String.format("%02d:%02d", s / 60, s % 60)
}
