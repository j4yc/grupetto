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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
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

private val BgSurface = Color(0xE00D1117)
private val BgControl = Color(0x22FFFFFF)
private val BorderHairline = Color(0x24FFFFFF)
private val TextPrimary = Color(0xFFF8FAFC)
private val TextMuted = Color(0xFF94A3B8)
private val Emerald = Color(0xFF10B981)
private val Amber = Color(0xFFF59E0B)
private val Coral = Color(0xFFEF4444)
private val Sky = Color(0xFF38BDF8)

/**
 * Ultra-minimalist left-edge swipeable Android overlay (<= 1 cm collapsed) docked vertically
 * centered on the Peloton Bike+ screen. Works identically with or without a Bluetooth HRM;
 * quietly reveals live HR / DFA a1 only when present.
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
                MinimalStudioDrawer(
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
private fun MinimalStudioDrawer(
    telemetryFlow: StateFlow<MacTelemetry>,
    engine: StudioWorkoutEngine
) {
    var expanded by remember { mutableStateOf(false) }
    val telemetry by telemetryFlow.collectAsState()
    val workout by engine.state.collectAsState()

    val accentColor by animateColorAsState(
        targetValue = when {
            workout.mode == StudioWorkoutMode.Zone2 -> Emerald
            workout.mode == StudioWorkoutMode.Norwegian4x4 && workout.isWorkPhase -> Coral
            workout.mode == StudioWorkoutMode.Norwegian4x4 -> Sky
            else -> Color(0xFF64748B)
        },
        label = "accent"
    )

    if (!expanded) {
        // Slim <= 1 cm left-edge handle (24dp wide x 116dp tall, ~7 mm on Bike+ 24" screen)
        var dragAccum by remember { mutableFloatStateOf(0f) }
        val handleShape = RoundedCornerShape(topEnd = 12.dp, bottomEnd = 12.dp)
        Box(
            modifier = Modifier
                .width(24.dp)
                .height(116.dp)
                .clip(handleShape)
                .background(BgSurface)
                .border(1.dp, BorderHairline, handleShape)
                .clickable { expanded = true }
                .pointerInput(Unit) {
                    detectHorizontalDragGestures(
                        onDragStart = { dragAccum = 0f },
                        onHorizontalDrag = { _, dragAmount ->
                            dragAccum += dragAmount
                            if (dragAccum > 20f) expanded = true
                        }
                    )
                },
            contentAlignment = Alignment.Center
        ) {
            Box(
                modifier = Modifier
                    .width(3.dp)
                    .height(44.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(accentColor)
            )
        }
    } else {
        // Compact, minimalist contextual drawer (244dp wide, swipe left or tap ‹ to close)
        var dragAccum by remember { mutableFloatStateOf(0f) }
        val drawerShape = RoundedCornerShape(topEnd = 16.dp, bottomEnd = 16.dp)
        Column(
            modifier = Modifier
                .width(244.dp)
                .clip(drawerShape)
                .background(BgSurface)
                .border(1.dp, BorderHairline, drawerShape)
                .pointerInput(Unit) {
                    detectHorizontalDragGestures(
                        onDragStart = { dragAccum = 0f },
                        onHorizontalDrag = { _, dragAmount ->
                            dragAccum += dragAmount
                            if (dragAccum < -36f) expanded = false
                        }
                    )
                }
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Minimal header: auto-detected rider (tap to switch when idle) + collapse
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = workout.rider.label,
                    color = TextMuted,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable(enabled = workout.mode == StudioWorkoutMode.Manual) {
                            val next = if (workout.rider == StudioRider.Jason) StudioRider.Mason else StudioRider.Jason
                            engine.selectRider(next, manual = true)
                        }
                        .padding(horizontal = 4.dp, vertical = 2.dp)
                )
                Text(
                    text = "‹",
                    color = TextMuted,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { expanded = false }
                        .padding(horizontal = 8.dp, vertical = 2.dp)
                )
            }

            if (workout.mode == StudioWorkoutMode.Manual) {
                MinimalWorkoutRow(
                    title = "Zone 2",
                    watts = workout.z2Watts,
                    accent = Emerald,
                    onMinus = { engine.nudgeWatts(-5) },
                    onPlus = { engine.nudgeWatts(+5) },
                    onStart = { engine.startZone2() }
                )
                MinimalWorkoutRow(
                    title = "4×4",
                    watts = workout.hiitWorkWatts,
                    accent = Coral,
                    onMinus = { engine.nudgeHiitWorkWatts(-5) },
                    onPlus = { engine.nudgeHiitWorkWatts(+5) },
                    onStart = { engine.startNorwegian4x4() }
                )
            } else {
                // Active mode: phase + timer, wattage nudge, optional live HR/a1 line only if available
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = workout.phaseLabel,
                        color = accentColor,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = formatMmSs(workout.phaseRemainingSec),
                        color = TextPrimary,
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Bold
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    MinimalStepButton("−") { engine.nudgeWatts(-5) }
                    Text(
                        text = "${workout.targetWatts} W",
                        color = TextPrimary,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold
                    )
                    MinimalStepButton("+") { engine.nudgeWatts(+5) }
                }

                // Contextual physiology line ONLY when live HRM/DFA data is actually streaming
                val hasHr = telemetry.hrBpm > 0
                val dfa = telemetry.dfaAlpha1
                if (hasHr || dfa != null) {
                    val dfaColor = when {
                        dfa == null -> TextMuted
                        dfa >= 0.75 -> Emerald
                        dfa >= 0.65 -> Amber
                        else -> Coral
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (hasHr) "${telemetry.hrBpm} bpm" else "",
                            color = TextMuted,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium
                        )
                        if (dfa != null) {
                            Text(
                                text = String.format("α1 %.2f", dfa),
                                color = dfaColor,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (workout.mode == StudioWorkoutMode.Norwegian4x4) {
                        MinimalActionPill("Skip", BgControl, TextPrimary, Modifier.weight(1f)) {
                            engine.skipPhase()
                        }
                    }
                    MinimalActionPill("Stop", BgControl, TextPrimary, Modifier.weight(1f)) {
                        engine.stopWorkout()
                    }
                }
            }
        }
    }
}

@Composable
private fun MinimalWorkoutRow(
    title: String,
    watts: Int,
    accent: Color,
    onMinus: () -> Unit,
    onPlus: () -> Unit,
    onStart: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(title, color = TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(accent)
                    .clickable(onClick = onStart)
                    .padding(horizontal = 14.dp, vertical = 5.dp)
            ) {
                Text("Start", color = TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            MinimalStepButton("−", onMinus)
            Text("$watts W", color = TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            MinimalStepButton("+", onPlus)
        }
    }
}

@Composable
private fun MinimalStepButton(label: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .width(44.dp)
            .height(34.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(BgControl)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(label, color = TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun MinimalActionPill(
    label: String,
    bg: Color,
    fg: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(label, color = fg, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
    }
}

private fun formatMmSs(totalSec: Int): String {
    val s = totalSec.coerceAtLeast(0)
    return String.format("%02d:%02d", s / 60, s % 60)
}
