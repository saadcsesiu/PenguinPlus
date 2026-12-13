package com.example.ui.motion

import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.ui.theme.GoldAccent
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Ambient motion tokens and lifecycle-aware GPU animations for:
 * 1) Subtle home-screen card floating suspension.
 * 2) Subtle translucent glass glaze sweep across Quick Magic Downloader.
 */
object HomeAmbientMotionTokens {
    const val FLOAT_AMPLITUDE_DP: Float = 4.6f
    const val FLOAT_RAMP_SECONDS: Float = 0.50f
    const val MAX_FRAME_DELTA_SECONDS: Float = 0.05f

    // Varied natural periods (seconds) and phase offsets (radians) per card slot
    val FLOAT_CARD_PERIODS_SEC: FloatArray = floatArrayOf(
        2.55f, 2.78f, 2.95f, 2.62f, 3.02f, 2.72f, 2.88f, 2.48f, 3.05f
    )
    const val FLOAT_PHASE_STEP_RAD: Float = 0.85f

    // Glass glaze sweep cycle: ~2.4s gentle glide across card + ~2.8s calm rest
    const val GLASS_CYCLE_SECONDS: Float = 5.2f
    const val GLASS_SWEEP_FRACTION: Float = 0.46f
    const val GLASS_BAND_WIDTH_RATIO: Float = 0.42f
}

val AmbientFloatActiveKey = SemanticsPropertyKey<Boolean>("AmbientFloatActive")
val AmbientFloatOffsetYKey = SemanticsPropertyKey<Float>("AmbientFloatOffsetY")
val QuickMagicGlassSheenActiveKey = SemanticsPropertyKey<Boolean>("QuickMagicGlassSheenActive")
val QuickMagicGlassSheenProgressKey = SemanticsPropertyKey<Float>("QuickMagicGlassSheenProgress")

@Composable
fun rememberLifecycleResumed(): Boolean {
    val lifecycleOwner = LocalLifecycleOwner.current
    var isResumed by remember(lifecycleOwner) {
        mutableStateOf(
            lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        )
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { source, event ->
            val nextResumed = when (event) {
                Lifecycle.Event.ON_RESUME -> true
                Lifecycle.Event.ON_PAUSE,
                Lifecycle.Event.ON_STOP,
                Lifecycle.Event.ON_DESTROY -> false
                else -> source.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            }
            Snapshot.withMutableSnapshot {
                isResumed = nextResumed
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        isResumed = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    return isResumed
}

@Stable
class HomeAmbientMotionState internal constructor() {
    internal val phaseSecondsState = mutableFloatStateOf(0f)
    internal val floatWeightState = mutableFloatStateOf(0f)
    internal val glassCycleSecondsState = mutableFloatStateOf(0f)
    internal var activeState by mutableStateOf(false)

    val isActive: Boolean get() = activeState
    val phaseSeconds: Float get() = phaseSecondsState.floatValue
    val floatWeight: Float get() = floatWeightState.floatValue

    /**
     * Normalized 0f..1f sweep progress during the active glide window, or -1f during calm rest.
     */
    val glassSweepProgress: Float
        get() {
            if (!activeState) return -1f
            val cycleFrac = (glassCycleSecondsState.floatValue % HomeAmbientMotionTokens.GLASS_CYCLE_SECONDS) /
                HomeAmbientMotionTokens.GLASS_CYCLE_SECONDS
            if (cycleFrac > HomeAmbientMotionTokens.GLASS_SWEEP_FRACTION) return -1f
            val raw = (cycleFrac / HomeAmbientMotionTokens.GLASS_SWEEP_FRACTION).coerceIn(0f, 1f)
            // Smooth cosine ease-in-out for natural glass light motion
            return (0.5f - 0.5f * cos(raw * PI)).toFloat()
        }

    internal fun offsetYPx(slotIndex: Int, amplitudePx: Float): Float {
        val weight = floatWeightState.floatValue
        if (weight <= 0f) return 0f
        val periods = HomeAmbientMotionTokens.FLOAT_CARD_PERIODS_SEC
        val period = periods[slotIndex.mod(periods.size)]
        val omega = (2.0 * PI / period).toFloat()
        val phaseOffset = slotIndex * HomeAmbientMotionTokens.FLOAT_PHASE_STEP_RAD
        return sin((phaseSecondsState.floatValue * omega + phaseOffset).toDouble()).toFloat() *
            amplitudePx *
            weight
    }

    internal fun resetToRest() {
        activeState = false
        floatWeightState.floatValue = 0f
    }
}

@Composable
fun rememberHomeAmbientMotionState(
    isHomeVisibleAndActive: Boolean,
    reducedMotion: Boolean = rememberReducedMotionEnabled()
): HomeAmbientMotionState {
    val state = remember { HomeAmbientMotionState() }
    val isLifecycleResumed = rememberLifecycleResumed()
    val shouldAnimate = isHomeVisibleAndActive && isLifecycleResumed && !reducedMotion

    LaunchedEffect(state, shouldAnimate, reducedMotion) {
        if (!shouldAnimate) {
            state.resetToRest()
            return@LaunchedEffect
        }

        state.activeState = true
        var lastFrameNanos = 0L
        while (true) {
            withInfiniteAnimationFrameNanos { frameNanos ->
                if (lastFrameNanos != 0L) {
                    val rawDt = (frameNanos - lastFrameNanos) / 1_000_000_000f
                    val dt = rawDt.coerceIn(0f, HomeAmbientMotionTokens.MAX_FRAME_DELTA_SECONDS)
                    state.phaseSecondsState.floatValue =
                        (state.phaseSecondsState.floatValue + dt) % 3600f
                    state.glassCycleSecondsState.floatValue =
                        (state.glassCycleSecondsState.floatValue + dt) %
                            (HomeAmbientMotionTokens.GLASS_CYCLE_SECONDS * 100f)
                    if (state.floatWeightState.floatValue < 1f) {
                        state.floatWeightState.floatValue = minOf(
                            1f,
                            state.floatWeightState.floatValue +
                                (dt / HomeAmbientMotionTokens.FLOAT_RAMP_SECONDS)
                        )
                    }
                }
                lastFrameNanos = frameNanos
            }
        }
    }

    return state
}

/**
 * Applies subtle hardware-accelerated vertical suspension on home-screen cards
 * without triggering layout recalculations or recompositions.
 */
fun Modifier.ambientCardFloat(
    ambientState: HomeAmbientMotionState?,
    slotIndex: Int
): Modifier = if (ambientState == null) {
    this
} else {
    composed {
        val density = LocalDensity.current
        val amplitudePx = with(density) { HomeAmbientMotionTokens.FLOAT_AMPLITUDE_DP.dp.toPx() }

        this
            .semantics {
                this[AmbientFloatActiveKey] = ambientState.isActive
                this[AmbientFloatOffsetYKey] = ambientState.offsetYPx(slotIndex, amplitudePx)
            }
            .graphicsLayer {
                translationY = ambientState.offsetYPx(slotIndex, amplitudePx)
            }
    }
}

/**
 * Draws a subtle translucent angled light sheen gliding smoothly across the surface
 * of Quick Magic Downloader behind its text, fields, and buttons.
 */
fun Modifier.quickMagicGlassGlaze(
    ambientState: HomeAmbientMotionState?
): Modifier = if (ambientState == null) {
    this
} else {
    this
        .semantics {
            this[QuickMagicGlassSheenActiveKey] = ambientState.isActive
            this[QuickMagicGlassSheenProgressKey] = ambientState.glassSweepProgress
        }
        .drawBehind {
            val progress = ambientState.glassSweepProgress
            if (progress < 0f || size.width <= 0f || size.height <= 0f) {
                return@drawBehind
            }

            val bandWidth = size.width * HomeAmbientMotionTokens.GLASS_BAND_WIDTH_RATIO
            val travelSpan = size.width + bandWidth * 2f
            val centerX = -bandWidth + travelSpan * progress
            val slant = size.height * 0.28f

            val start = Offset(x = centerX - bandWidth * 0.5f, y = 0f)
            val end = Offset(x = centerX + bandWidth * 0.5f + slant, y = size.height)

            drawRect(
                brush = Brush.linearGradient(
                    colorStops = arrayOf(
                        0.0f to Color.Transparent,
                        0.28f to Color.White.copy(alpha = 0.025f),
                        0.50f to Color.White.copy(alpha = 0.085f),
                        0.68f to GoldAccent.copy(alpha = 0.032f),
                        1.0f to Color.Transparent
                    ),
                    start = start,
                    end = end
                )
            )
        }
}
