package com.example.ui.motion

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Shared reusable tokens for Penguin Plus+ Signature Spring Motion:
 * combines responsive iOS-grade spring physics with Material 3 expressive motion.
 */
object SignatureMotionTokens {
    // Launch coordinated contraction -> spring expansion
    const val LAUNCH_CONTRACTED_SCALE: Float = 0.945f
    const val LAUNCH_CONTRACTION_DURATION_MS: Int = 90
    const val LAUNCH_GROUP_STAGGER_STEP_MS: Long = 16L
    const val LAUNCH_INWARD_X_DP: Float = 5f
    const val LAUNCH_INWARD_Y_DP: Float = 4f

    val LaunchContractionSpec: AnimationSpec<Float> = tween(
        durationMillis = LAUNCH_CONTRACTION_DURATION_MS,
        easing = FastOutSlowInEasing
    )

    val LaunchExpandSpring: AnimationSpec<Float> = spring(
        dampingRatio = 0.58f,
        stiffness = 380f,
        visibilityThreshold = 0.0005f
    )

    // Touch press contraction -> controlled spring expansion
    const val TOUCH_PRESSED_SCALE: Float = 0.96f
    const val TOUCH_QUICK_TAP_PULSE_MS: Int = 45
    const val DUPLICATE_CLICK_GUARD_MS: Long = 250L

    val TouchPressSpring: AnimationSpec<Float> = spring(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = 720f,
        visibilityThreshold = 0.0005f
    )

    val TouchQuickPulseSpec: AnimationSpec<Float> = tween(
        durationMillis = TOUCH_QUICK_TAP_PULSE_MS,
        easing = FastOutSlowInEasing
    )

    val TouchReleaseSpring: AnimationSpec<Float> = spring(
        dampingRatio = 0.56f,
        stiffness = 460f,
        visibilityThreshold = 0.0005f
    )

    val TouchCancelSpring: AnimationSpec<Float> = spring(
        dampingRatio = 0.82f,
        stiffness = 480f,
        visibilityThreshold = 0.0005f
    )
}

val SignatureMotionScaleKey = SemanticsPropertyKey<Float>("SignatureMotionScale")
val SignatureMotionTranslationXKey = SemanticsPropertyKey<Float>("SignatureMotionTranslationX")
val SignatureMotionTranslationYKey = SemanticsPropertyKey<Float>("SignatureMotionTranslationY")
val SignatureLaunchAnimatedKey = SemanticsPropertyKey<Boolean>("SignatureLaunchAnimated")

/**
 * Observes Android's system animation scale setting (`Settings.Global.ANIMATOR_DURATION_SCALE`).
 * When set to 0f ("Remove animations" / Reduce Motion), animations snap cleanly to resting state.
 */
@Composable
fun rememberReducedMotionEnabled(): Boolean {
    val context = LocalContext.current
    var reducedMotion by remember(context) {
        mutableStateOf(isSystemReduceMotionEnabled(context))
    }

    DisposableEffect(context) {
        val resolver = context.contentResolver
        val uri = Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE)
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                reducedMotion = isSystemReduceMotionEnabled(context)
            }
        }
        runCatching {
            if (uri != null) {
                resolver.registerContentObserver(uri, false, observer)
            }
        }
        reducedMotion = isSystemReduceMotionEnabled(context)
        onDispose {
            runCatching { resolver.unregisterContentObserver(observer) }
        }
    }

    return reducedMotion
}

internal fun isSystemReduceMotionEnabled(context: Context): Boolean {
    return runCatching {
        val scale = Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1.0f
        )
        scale <= 0f
    }.getOrDefault(false)
}

@Stable
class SignatureLaunchCardState internal constructor(
    internal val horizontalBias: Int,
    internal val verticalBias: Int,
    internal val groupOrder: Int
) {
    internal val scaleAnim = Animatable(1.0f)
    internal val inwardFactorAnim = Animatable(0.0f)

    @Volatile
    internal var boundsInWindow: Rect = Rect.Zero

    @Volatile
    internal var hasAnimatedOnLaunch: Boolean = false

    val scale: Float get() = scaleAnim.value
    val inwardFactor: Float get() = inwardFactorAnim.value

    internal fun updateCoordinates(coordinates: LayoutCoordinates) {
        if (coordinates.isAttached) {
            boundsInWindow = coordinates.boundsInWindow()
        }
    }

    internal fun isVisibleWithin(viewport: Rect): Boolean {
        val cardBounds = boundsInWindow
        if (cardBounds.isEmpty) return false
        if (viewport.isEmpty) return true
        return cardBounds.overlaps(viewport)
    }

    internal suspend fun snapToRest() {
        scaleAnim.snapTo(1.0f)
        inwardFactorAnim.snapTo(0.0f)
    }
}

@Stable
class SignatureLaunchGroupController internal constructor(
    private val reducedMotion: Boolean
) {
    @Volatile
    private var viewportBounds: Rect = Rect.Zero

    @Volatile
    internal var hasStartedLaunch: Boolean = false

    private val slots = mutableMapOf<String, SignatureLaunchCardState>()

    internal fun updateViewport(coordinates: LayoutCoordinates) {
        if (coordinates.isAttached) {
            viewportBounds = coordinates.boundsInWindow()
        }
    }

    internal fun slotFor(
        key: String,
        horizontalBias: Int,
        verticalBias: Int,
        groupOrder: Int
    ): SignatureLaunchCardState {
        return slots.getOrPut(key) {
            SignatureLaunchCardState(
                horizontalBias = horizontalBias,
                verticalBias = verticalBias,
                groupOrder = groupOrder
            )
        }
    }

    internal suspend fun playCoordinatedLaunch() {
        if (reducedMotion) {
            slots.values.forEach { it.snapToRest() }
            return
        }

        // Wait for layout pass so card and viewport bounds are finalized
        withFrameNanos { }
        withFrameNanos { }

        val visibleCards = slots.values
            .filter { it.isVisibleWithin(viewportBounds) }
            .sortedBy { it.groupOrder }

        if (visibleCards.isEmpty()) return

        try {
            withContext(kotlinx.coroutines.CoroutineName("SignatureLaunchGroup")) {
                kotlinx.coroutines.coroutineScope {
                    visibleCards.forEachIndexed { visualIndex, card ->
                        launch {
                            val staggerDelay = (visualIndex * SignatureMotionTokens.LAUNCH_GROUP_STAGGER_STEP_MS)
                                .coerceAtMost(80L)
                            if (staggerDelay > 0L) {
                                delay(staggerDelay)
                            }
                            card.hasAnimatedOnLaunch = true

                            // 1. Subtle inward contraction toward center
                            kotlinx.coroutines.coroutineScope {
                                launch {
                                    card.scaleAnim.animateTo(
                                        targetValue = SignatureMotionTokens.LAUNCH_CONTRACTED_SCALE,
                                        animationSpec = SignatureMotionTokens.LaunchContractionSpec
                                    )
                                }
                                launch {
                                    card.inwardFactorAnim.animateTo(
                                        targetValue = 1.0f,
                                        animationSpec = SignatureMotionTokens.LaunchContractionSpec
                                    )
                                }
                            }

                            // 2. Refined spring expansion with subtle controlled bounce and natural settle
                            kotlinx.coroutines.coroutineScope {
                                launch {
                                    card.scaleAnim.animateTo(
                                        targetValue = 1.0f,
                                        animationSpec = SignatureMotionTokens.LaunchExpandSpring
                                    )
                                }
                                launch {
                                    card.inwardFactorAnim.animateTo(
                                        targetValue = 0.0f,
                                        animationSpec = SignatureMotionTokens.LaunchExpandSpring
                                    )
                                }
                            }
                        }
                    }
                }
            }
        } catch (ce: CancellationException) {
            withContext(NonCancellable) {
                visibleCards.forEach { it.snapToRest() }
            }
            throw ce
        }
    }
}

@Composable
fun rememberSignatureLaunchController(
    isReadyToAnimate: Boolean,
    hasAlreadyPlayed: Boolean,
    onAnimationFinishedOrStarted: () -> Unit,
    reducedMotion: Boolean = rememberReducedMotionEnabled()
): SignatureLaunchGroupController {
    val controller = remember(reducedMotion) {
        SignatureLaunchGroupController(reducedMotion = reducedMotion)
    }
    val onMarkedPlayed by rememberUpdatedState(onAnimationFinishedOrStarted)
    val alreadyPlayed by rememberUpdatedState(hasAlreadyPlayed)

    LaunchedEffect(controller, isReadyToAnimate, reducedMotion) {
        if (!isReadyToAnimate) return@LaunchedEffect
        if (controller.hasStartedLaunch || alreadyPlayed) return@LaunchedEffect
        controller.hasStartedLaunch = true
        onMarkedPlayed()
        controller.playCoordinatedLaunch()
    }

    return controller
}

@Stable
class SignatureTouchMotionState internal constructor(
    internal val scaleAnim: Animatable<Float, *>,
    internal val interactionSource: MutableInteractionSource,
    private val scope: CoroutineScope,
    internal val reducedMotion: Boolean
) {
    private var activeJob: Job? = null

    @Volatile
    internal var pointerGestureActive: Boolean = false

    val scale: Float get() = scaleAnim.value

    internal fun onPressDown() {
        if (reducedMotion) return
        activeJob?.cancel()
        activeJob = scope.launch {
            scaleAnim.animateTo(
                targetValue = SignatureMotionTokens.TOUCH_PRESSED_SCALE,
                animationSpec = SignatureMotionTokens.TouchPressSpring
            )
        }
    }

    internal fun onRelease() {
        if (reducedMotion) return
        activeJob?.cancel()
        activeJob = scope.launch {
            if (scaleAnim.value > 0.975f) {
                scaleAnim.animateTo(
                    targetValue = SignatureMotionTokens.TOUCH_PRESSED_SCALE,
                    animationSpec = SignatureMotionTokens.TouchQuickPulseSpec
                )
            }
            scaleAnim.animateTo(
                targetValue = 1.0f,
                animationSpec = SignatureMotionTokens.TouchReleaseSpring
            )
        }
    }

    internal fun onCancel() {
        if (reducedMotion) return
        activeJob?.cancel()
        activeJob = scope.launch {
            scaleAnim.animateTo(
                targetValue = 1.0f,
                animationSpec = SignatureMotionTokens.TouchCancelSpring
            )
        }
    }
}

@Composable
fun rememberSignatureTouchMotion(
    interactionSource: MutableInteractionSource = remember { MutableInteractionSource() },
    reducedMotion: Boolean = rememberReducedMotionEnabled()
): SignatureTouchMotionState {
    val scaleAnim = remember { Animatable(1.0f) }
    val scope = rememberCoroutineScope()
    val state = remember(scaleAnim, interactionSource, scope, reducedMotion) {
        SignatureTouchMotionState(
            scaleAnim = scaleAnim,
            interactionSource = interactionSource,
            scope = scope,
            reducedMotion = reducedMotion
        )
    }

    LaunchedEffect(state, interactionSource, reducedMotion) {
        if (reducedMotion) {
            scaleAnim.snapTo(1.0f)
        }

        interactionSource.interactions.collect { interaction ->
            if (reducedMotion) {
                if (scaleAnim.value != 1.0f) {
                    scaleAnim.snapTo(1.0f)
                }
                return@collect
            }
            if (state.pointerGestureActive) {
                return@collect
            }

            when (interaction) {
                is PressInteraction.Press -> state.onPressDown()
                is PressInteraction.Release -> state.onRelease()
                is PressInteraction.Cancel -> state.onCancel()
            }
        }
    }

    return state
}

/**
 * Returns a click lambda guarded against accidental rapid double-taps on the same card
 * without introducing any delay on the primary tap.
 */
@Composable
fun rememberGuardedCardClick(
    cooldownMs: Long = SignatureMotionTokens.DUPLICATE_CLICK_GUARD_MS,
    onClick: () -> Unit
): () -> Unit {
    val latestOnClick by rememberUpdatedState(onClick)
    val lastClickUptimeMs = remember { longArrayOf(-1L) }
    return remember(cooldownMs) {
        {
            val now = SystemClock.uptimeMillis()
            val last = lastClickUptimeMs[0]
            val elapsed = now - last
            if (last < 0L || elapsed >= cooldownMs || elapsed < 0L) {
                lastClickUptimeMs[0] = now
                latestOnClick()
            }
        }
    }
}

/**
 * Hardware-accelerated outer transform combining Signature Touch Spring and Launch Group Spring
 * without causing measure, layout recalculations, or per-frame recompositions.
 */
fun Modifier.signatureCardMotionLayer(
    touchState: SignatureTouchMotionState,
    launchState: SignatureLaunchCardState? = null
): Modifier = composed {
    val density = LocalDensity.current
    val inwardXPx = with(density) { SignatureMotionTokens.LAUNCH_INWARD_X_DP.dp.toPx() }
    val inwardYPx = with(density) { SignatureMotionTokens.LAUNCH_INWARD_Y_DP.dp.toPx() }

    this
        .then(
            if (launchState != null) {
                Modifier.onGloballyPositioned { coords ->
                    launchState.updateCoordinates(coords)
                }
            } else {
                Modifier
            }
        )
        .semantics {
            val combinedScale = touchState.scale * (launchState?.scale ?: 1.0f)
            val inwardProgress = launchState?.inwardFactor ?: 0.0f
            val tx = if (launchState != null) inwardProgress * launchState.horizontalBias * inwardXPx else 0f
            val ty = if (launchState != null) inwardProgress * launchState.verticalBias * inwardYPx else 0f
            this[SignatureMotionScaleKey] = combinedScale
            this[SignatureMotionTranslationXKey] = tx
            this[SignatureMotionTranslationYKey] = ty
            if (launchState != null) {
                this[SignatureLaunchAnimatedKey] = launchState.hasAnimatedOnLaunch
            }
        }
        .graphicsLayer {
            val combinedScale = touchState.scale * (launchState?.scale ?: 1.0f)
            val inwardProgress = launchState?.inwardFactor ?: 0.0f
            val tx = if (launchState != null) inwardProgress * launchState.horizontalBias * inwardXPx else 0f
            val ty = if (launchState != null) inwardProgress * launchState.verticalBias * inwardYPx else 0f
            scaleX = combinedScale
            scaleY = combinedScale
            translationX = tx
            translationY = ty
            transformOrigin = TransformOrigin.Center
        }
}

/**
 * Standard clickable hook bound to SignatureTouchMotionState so ripple, touch contraction,
 * cancellation, and duplicate-navigation protection stay synchronized.
 */
fun Modifier.signatureCardClickable(
    touchState: SignatureTouchMotionState,
    enabled: Boolean = true,
    onClick: () -> Unit
): Modifier = composed {
    val guardedOnClick = rememberGuardedCardClick(onClick = onClick)
    this
        .pointerInput(touchState, enabled) {
            if (!enabled || touchState.reducedMotion) return@pointerInput
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false)
                touchState.pointerGestureActive = true
                touchState.onPressDown()
                try {
                    val up = waitForUpOrCancellation()
                    if (up != null) {
                        touchState.onRelease()
                    } else {
                        touchState.onCancel()
                    }
                } finally {
                    touchState.pointerGestureActive = false
                }
            }
        }
        .clickable(
            interactionSource = touchState.interactionSource,
            indication = LocalIndication.current,
            enabled = enabled,
            onClick = guardedOnClick
        )
}
