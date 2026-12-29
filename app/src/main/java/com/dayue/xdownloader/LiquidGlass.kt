package com.dayue.xdownloader

// X下载器 v2.1.0 true liquid glass shell (adapted from FitPop v2.1.7).
//
// Engine: Kyant0/AndroidLiquidGlass "Backdrop" 2.0.2
// (io.github.kyant0:backdrop, Apache-2.0) — real-time AGSL
// refraction of the recorded backdrop: vibrancy + blur +
// lens (edge bending + chromatic dispersion), the same
// technique iOS 26 / FlClash use. The bottom-tabs structure
// (glass capsule + tinted duplicate tab layer recorded as a
// second backdrop + pill refracting the combined backdrop,
// damped drag with velocity squash) is adapted from the
// library's Apache-2.0 catalog example LiquidBottomTabs,
// with stronger always-on lens parameters so the pill
// visibly magnifies/bends the labels under it at rest,
// not only while pressed.
//
// The existing View pages are hosted via AndroidView inside
// the backdrop layer; the animated colour-blob background is
// Compose-drawn so the glass always has vivid content to
// refract. If anything here throws during setup, MainActivity
// falls back to the plain View UI with a fallback bottom bar.

import android.view.View
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.EaseOut
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.MutatorMutex
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.fastCoerceIn
import androidx.compose.ui.util.fastFirstOrNull
import androidx.compose.ui.util.fastRoundToInt
import androidx.compose.ui.util.lerp
import androidx.compose.ui.viewinterop.AndroidView
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberCombinedBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.effects.vibrancy
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.shadow.InnerShadow
import com.kyant.backdrop.shadow.Shadow
import com.kyant.shapes.Capsule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sign
import kotlin.math.sin

private val Accent = Color(0xFF0088FF)
private val Ink = Color(0xFF141824)
private val Muted = Color(0xFF6B7280)

@Composable
fun XLiquidShell(
    content: View,
    tabs: List<Pair<String, String>>,
    selected: State<Int>,
    onSelect: (Int) -> Unit
) {
    val backdrop = rememberLayerBackdrop()
    // v2.1.0 adaptive glass quality (same self-implemented
    // approach as FitPop v2.2.0): sustained long frames step
    // blur/lens strength down (glass stays, cheaper), ~3s of
    // smooth frames step it back up. Never removes glass.
    var glassQuality by remember {
        androidx.compose.runtime.mutableFloatStateOf(1f)
    }
    LaunchedEffect(Unit) {
        var last = 0L
        var slow = 0
        var smoothSince = 0L
        while (true) {
            androidx.compose.runtime.withFrameNanos { now ->
                if (last != 0L) {
                    val ms = (now - last) / 1_000_000f
                    when {
                        ms > 26f -> {
                            slow++; smoothSince = 0L
                            if (slow >= 8 && glassQuality > 0.45f) {
                                glassQuality = (glassQuality * 0.75f)
                                    .coerceAtLeast(0.45f); slow = 0
                            }
                        }
                        ms < 18f -> {
                            slow = 0
                            if (smoothSince == 0L) smoothSince = now
                            if (glassQuality < 1f &&
                                now - smoothSince > 3_000_000_000L) {
                                glassQuality = (glassQuality / 0.75f)
                                    .coerceAtMost(1f); smoothSince = now
                            }
                        }
                        else -> { slow = 0; smoothSince = 0L }
                    }
                }
                last = now
            }
        }
    }
    Box(
        Modifier
            .fillMaxSize()
            .background(Color(0xFFF5F7FC))
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .layerBackdrop(backdrop)
        ) {
            ColourBlobs()
            AndroidView(
                factory = { content },
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
            )
        }
        LiquidBottomTabs(
            selectedTabIndex = { selected.value },
            onTabSelected = onSelect,
            backdrop = backdrop,
            tabsCount = tabs.size,
            glassQuality = glassQuality,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(horizontal = 18.dp)
                .padding(bottom = 16.dp)
        ) {
            tabs.forEachIndexed { i, (icon, label) ->
                LiquidTab(icon, label, i, onSelect)
            }
        }
    }
}

/** Vivid slowly-drifting colour field for the glass to refract. */
@Composable
private fun ColourBlobs() {
    // v2.1.1: phase advances in ~80ms steps (~12fps). The blobs
    // live inside the recorded backdrop layer; animating them
    // every frame forced a full page re-record per frame and
    // stole the bottom-nav drag frame budget. 12fps drift is
    // visually identical for a 42s cycle.
    var t by remember { androidx.compose.runtime.mutableFloatStateOf(0f) }
    LaunchedEffect(Unit) {
        val start = System.currentTimeMillis()
        while (true) {
            val elapsed = (System.currentTimeMillis() - start) % 42000L
            t = (elapsed / 42000f * Math.PI * 2).toFloat()
            kotlinx.coroutines.delay(80)
        }
    }
    Canvas(Modifier.fillMaxSize()) {
        drawRect(Color(0xFFF5F7FC))
        val w = size.width
        val h = size.height
        fun blob(cx: Float, cy: Float, r: Float, color: Color) {
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(color, color.copy(alpha = 0f)),
                    center = Offset(cx, cy),
                    radius = r
                ),
                radius = r,
                center = Offset(cx, cy)
            )
        }
        blob(
            w * (0.18f + 0.05f * sin(t)),
            h * (0.10f + 0.03f * cos(t * 0.8f)),
            w * 0.62f, Color(0xFF5B8CFF).copy(alpha = 0.98f)
        )
        blob(
            w * (0.88f + 0.04f * cos(t * 0.7f)),
            h * (0.22f + 0.04f * sin(t * 0.9f)),
            w * 0.55f, Color(0xFFFF7AC6).copy(alpha = 0.93f)
        )
        blob(
            w * (0.75f + 0.05f * sin(t * 0.6f + 1.7f)),
            h * (0.58f + 0.03f * cos(t * 0.75f)),
            w * 0.60f, Color(0xFF8B5CF6).copy(alpha = 0.88f)
        )
        blob(
            w * (0.12f + 0.04f * cos(t * 0.85f + 3.1f)),
            h * (0.72f + 0.03f * sin(t * 0.65f)),
            w * 0.58f, Color(0xFF22D3EE).copy(alpha = 0.91f)
        )
        blob(
            w * (0.55f + 0.06f * sin(t * 0.5f + 4.4f)),
            h * (0.96f + 0.02f * cos(t)),
            w * 0.66f, Color(0xFFFFB35C).copy(alpha = 0.95f)
        )
        blob(
            w * (0.30f + 0.05f * cos(t * 0.55f + 2.2f)),
            h * (0.42f + 0.04f * sin(t * 0.7f)),
            w * 0.42f, Color(0xFF34D399).copy(alpha = 0.82f)
        )
    }
}

@Composable
private fun RowScope.LiquidTab(
    icon: String,
    label: String,
    index: Int,
    onSelect: (Int) -> Unit
) {
    Column(
        modifier = Modifier
            .weight(1f)
            .height(56.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        BasicText(
            text = icon,
            style = TextStyle(color = Ink, fontSize = 19.sp)
        )
        BasicText(
            text = label,
            style = TextStyle(
                color = Muted,
                fontSize = 10.5.sp,
                fontWeight = FontWeight.Bold
            )
        )
    }
}

@Composable
private fun LiquidBottomTabs(
    selectedTabIndex: () -> Int,
    onTabSelected: (index: Int) -> Unit,
    backdrop: Backdrop,
    tabsCount: Int,
    glassQuality: Float = 1f,
    modifier: Modifier = Modifier,
    content: @Composable RowScope.() -> Unit
) {
    val containerColor = Color(0xFFFAFAFA).copy(0.10f)
    val tabsBackdrop = rememberLayerBackdrop()

    BoxWithConstraints(modifier.fillMaxWidth().height(64f.dp), contentAlignment = Alignment.CenterStart) {
        val density = LocalDensity.current
        val tabWidth = with(density) {
            (constraints.maxWidth.toFloat() - 8f.dp.toPx()) / tabsCount
        }
        var panelOffsetPx by remember {
            androidx.compose.runtime.mutableFloatStateOf(0f)
        }
        val panelOffset by remember(density) {
            derivedStateOf {
                val fraction = (panelOffsetPx / constraints.maxWidth)
                    .fastCoerceIn(-1f, 1f)
                with(density) {
                    6f.dp.toPx() * fraction.sign * EaseOut.transform(abs(fraction))
                }
            }
        }
        val animationScope = rememberCoroutineScope()
        var currentIndex by remember {
            mutableIntStateOf(selectedTabIndex())
        }
        // v2.1.3: track the FINGER, not the animation.
        // v2.1.2 rounded Animatable.targetValue on release;
        // on a quick tap the lerp follow had barely moved,
        // so it rounded back to the old tab and taps never
        // switched pages (only drags worked). Now: tap =
        // small movement + short press -> select the tab
        // under the finger; drag = round the finger value.
        val gesture = remember {
            object {
                var downX = 0f
                var downTime = 0L
                var moved = 0f
                var finger = 0f
            }
        }
        val dampedDragAnimation = remember(animationScope) {
            DampedDragAnimation(
                animationScope = animationScope,
                initialValue = selectedTabIndex().toFloat(),
                valueRange = 0f..(tabsCount - 1).toFloat(),
                visibilityThreshold = 0.001f,
                initialScale = 1f,
                pressedScale = 92f / 56f,
                onDragStarted = { position ->
                    // press anywhere in the capsule and the
                    // pill glides to the finger, then follows
                    val target = ((position.x - with(density) { 4f.dp.toPx() }) /
                        tabWidth - 0.5f)
                        .fastCoerceIn(0f, (tabsCount - 1).toFloat())
                    gesture.downX = position.x
                    gesture.downTime = System.currentTimeMillis()
                    gesture.moved = 0f
                    gesture.finger = target
                    updateValue(target)
                },
                onDragStopped = {
                    val isTap = gesture.moved <
                        with(density) { 14f.dp.toPx() } &&
                        System.currentTimeMillis() - gesture.downTime < 450L
                    val targetIndex = if (isTap) {
                        // tap: select the tab under the finger
                        kotlin.math.floor(
                            (gesture.downX -
                                with(density) { 4f.dp.toPx() }) / tabWidth
                        ).toInt().fastCoerceIn(0, tabsCount - 1)
                    } else {
                        // v2.1.0 fling: project the release
                        // velocity so a fast flick lands on the
                        // next tab even before halfway.
                        (gesture.finger + velocity * 0.22f)
                            .fastRoundToInt()
                            .fastCoerceIn(0, tabsCount - 1)
                    }
                    gesture.finger = targetIndex.toFloat()
                    if (targetIndex != currentIndex) {
                        // flow below animates + notifies
                        currentIndex = targetIndex
                    } else {
                        animateToValue(targetIndex.toFloat())
                        onTabSelected(targetIndex)
                    }
                    animationScope.launch {
                        Animatable(panelOffsetPx).animateTo(
                            0f, spring(0.85f, 320f, 0.5f)
                        ) { panelOffsetPx = value }
                    }
                },
                onDrag = { _, dragAmount ->
                    gesture.moved += abs(dragAmount.x)
                    gesture.finger =
                        (gesture.finger + dragAmount.x / tabWidth)
                            .fastCoerceIn(0f, (tabsCount - 1).toFloat())
                    updateValue(gesture.finger)
                    // direct state write: no coroutine per move
                    panelOffsetPx += dragAmount.x
                }
            )
        }
        LaunchedEffect(selectedTabIndex) {
            snapshotFlow { selectedTabIndex() }
                .collectLatest { index -> currentIndex = index }
        }
        LaunchedEffect(dampedDragAnimation) {
            snapshotFlow { currentIndex }
                .drop(1)
                .collectLatest { index ->
                    dampedDragAnimation.animateToValue(index.toFloat())
                    onTabSelected(index)
                }
        }

        // glass capsule refracting the page backdrop
        Row(
            Modifier
                .graphicsLayer { translationX = panelOffset }
                .drawBackdrop(
                    backdrop = backdrop,
                    shape = { Capsule() },
                    effects = {
                        vibrancy()
                        blur((7f + 7f * glassQuality).dp.toPx())
                        lens(
                            (40f + 20f * glassQuality).dp.toPx(),
                            (52f + 24f * glassQuality).dp.toPx(),
                            depthEffect = true, chromaticAberration = true)
                    },
                    highlight = { Highlight.Default.copy(alpha = 0.9f) },
                    layerBlock = {
                        val progress = dampedDragAnimation.pressProgress
                        val scale = lerp(
                            1f, 1f + 16f.dp.toPx() / size.width, progress
                        )
                        scaleX = scale
                        scaleY = scale
                    },
                    onDrawSurface = { drawRect(containerColor) }
                )
                .height(64f.dp)
                .fillMaxWidth()
                .padding(4f.dp),
            verticalAlignment = Alignment.CenterVertically,
            content = content
        )

        // tinted duplicate of the tabs, recorded as a second
        // backdrop so the pill can refract the labels themselves
        Row(
            Modifier
                .clearAndSetSemantics {}
                .alpha(0f)
                .layerBackdrop(tabsBackdrop)
                .graphicsLayer { translationX = panelOffset }
                .drawBackdrop(
                    backdrop = backdrop,
                    shape = { Capsule() },
                    effects = {
                        val progress = dampedDragAnimation.pressProgress
                        vibrancy()
                        blur(8f.dp.toPx())
                        lens(
                            32f.dp.toPx() * progress,
                            40f.dp.toPx() * progress
                        )
                    },
                    highlight = {
                        val progress = dampedDragAnimation.pressProgress
                        Highlight.Default.copy(alpha = progress)
                    },
                    onDrawSurface = { drawRect(containerColor) }
                )
                .height(56f.dp)
                .fillMaxWidth()
                .padding(horizontal = 4f.dp)
                .graphicsLayer(colorFilter = ColorFilter.tint(Accent)),
            verticalAlignment = Alignment.CenterVertically,
            content = content
        )

        // the liquid pill: always-on strong lens over the
        // combined backdrop (page + tinted labels), chromatic
        // dispersion, velocity squash while sliding
        Box(
            Modifier
                .padding(horizontal = 4f.dp)
                .graphicsLayer {
                    translationX = dampedDragAnimation.value * tabWidth + panelOffset
                }
                .drawBackdrop(
                    backdrop = rememberCombinedBackdrop(backdrop, tabsBackdrop),
                    shape = { Capsule() },
                    effects = {
                        val progress = dampedDragAnimation.pressProgress
                        val q = 0.72f + 0.28f * glassQuality
                        lens(
                            (38f + 30f * progress).dp.toPx() * q,
                            (60f + 40f * progress).dp.toPx() * q,
                            depthEffect = true,
                            chromaticAberration = true
                        )
                    },
                    highlight = {
                        val progress = dampedDragAnimation.pressProgress
                        Highlight.Default.copy(alpha = 1f)
                    },
                    shadow = {
                        val progress = dampedDragAnimation.pressProgress
                        Shadow(alpha = 0.35f + 0.65f * progress)
                    },
                    innerShadow = {
                        val progress = dampedDragAnimation.pressProgress
                        InnerShadow(
                            radius = (4f + 6f * progress).dp,
                            alpha = 0.4f + 0.6f * progress
                        )
                    },
                    layerBlock = {
                        scaleX = dampedDragAnimation.scaleX
                        scaleY = dampedDragAnimation.scaleY
                        val velocity = dampedDragAnimation.velocity / 10f
                        scaleX /= 1f - (velocity * 1.15f)
                            .fastCoerceIn(-0.38f, 0.38f)
                        scaleY *= 1f - (velocity * 0.45f)
                            .fastCoerceIn(-0.34f, 0.34f)
                    },
                    onDrawSurface = {
                        val progress = dampedDragAnimation.pressProgress
                        drawRect(
                            Color.Black.copy(0.08f),
                            alpha = 1f - progress
                        )
                        drawRect(Color.Black.copy(alpha = 0.03f * progress))
                        // specular rim: bright top edge fading
                        // down, stronger while pressed (lifted)
                        drawRect(
                            brush = Brush.verticalGradient(
                                colors = listOf(
                                    Color.White.copy(
                                        alpha = 0.55f + 0.35f * progress),
                                    Color.White.copy(alpha = 0f),
                                    Color(0xFFFF7AC6).copy(
                                        alpha = 0.10f + 0.12f * progress)
                                )
                            )
                        )
                    }
                )
                .height(56f.dp)
                .fillMaxWidth(1f / tabsCount)
        )

        // v2.1.2: transparent gesture layer over the WHOLE
        // capsule: press/drag anywhere starts sliding the
        // pill; a tap selects the tab under the finger
        // (pill glides there on down, rounds on release).
        Box(
            Modifier
                .fillMaxWidth()
                .height(64f.dp)
                .then(dampedDragAnimation.modifier)
        )
    }
}

// Adapted from Kyant0/AndroidLiquidGlass catalog utils
// (Apache-2.0): damped spring drag with press scale and
// velocity tracking for the liquid squash.
internal class DampedDragAnimation(
    private val animationScope: CoroutineScope,
    val initialValue: Float,
    val valueRange: ClosedRange<Float>,
    val visibilityThreshold: Float,
    val initialScale: Float,
    val pressedScale: Float,
    val onDragStarted: DampedDragAnimation.(position: Offset) -> Unit,
    val onDragStopped: DampedDragAnimation.() -> Unit,
    val onDrag: DampedDragAnimation.(size: IntSize, dragAmount: Offset) -> Unit
) {
    private val valueAnimationSpec = spring(0.78f, 560f, visibilityThreshold)
    private val velocityAnimationSpec =
        spring(0.5f, 300f, visibilityThreshold * 10f)
    private val pressProgressAnimationSpec = spring(0.85f, 760f, 0.001f)
    private val scaleXAnimationSpec = spring(0.55f, 380f, 0.001f)
    private val scaleYAnimationSpec = spring(0.66f, 380f, 0.001f)

    private val valueAnimation = Animatable(initialValue, visibilityThreshold)
    private val velocityAnimation = Animatable(0f, 5f)
    private val pressProgressAnimation = Animatable(0f, 0.001f)
    private val scaleXAnimation = Animatable(initialScale, 0.001f)
    private val scaleYAnimation = Animatable(initialScale, 0.001f)

    private val mutatorMutex = MutatorMutex()
    private val velocityTracker = VelocityTracker()

    val value: Float get() = valueAnimation.value
    val targetValue: Float get() = valueAnimation.targetValue
    val pressProgress: Float get() = pressProgressAnimation.value
    val scaleX: Float get() = scaleXAnimation.value
    val scaleY: Float get() = scaleYAnimation.value
    val velocity: Float get() = velocityAnimation.value

    val modifier: Modifier = Modifier.pointerInput(Unit) {
        inspectDragGestures(
            onDragStart = { down ->
                onDragStarted(down.position)
                press()
            },
            onDragEnd = {
                onDragStopped()
                release()
            },
            onDragCancel = {
                onDragStopped()
                release()
            }
        ) { change, dragAmount ->
            onDrag(size, dragAmount)
        }
    }

    fun press() {
        velocityTracker.resetTracking()
        animationScope.launch {
            launch {
                pressProgressAnimation.animateTo(1f, pressProgressAnimationSpec)
            }
            launch { scaleXAnimation.animateTo(pressedScale, scaleXAnimationSpec) }
            launch { scaleYAnimation.animateTo(pressedScale, scaleYAnimationSpec) }
        }
    }

    fun release() {
        animationScope.launch {
            androidx.compose.runtime.withFrameNanos { }
            if (value != targetValue) {
                val threshold =
                    (valueRange.endInclusive - valueRange.start) * 0.025f
                snapshotFlow { valueAnimation.value }
                    .filter { abs(it - valueAnimation.targetValue) < threshold }
                    .first()
            }
            launch {
                pressProgressAnimation.animateTo(0f, pressProgressAnimationSpec)
            }
            launch {
                scaleXAnimation.animateTo(initialScale, scaleXAnimationSpec)
            }
            launch {
                scaleYAnimation.animateTo(initialScale, scaleYAnimationSpec)
            }
        }
    }

    private var dragJob: kotlinx.coroutines.Job? = null
    fun updateValue(value: Float) {
        val targetValue = value.coerceIn(valueRange)
        dragJob?.cancel()
        dragJob = animationScope.launch {
            // damped 1:1 follow: lerp toward the finger each
            // frame instead of restarting a spring per move
            // event (coroutine churn + fighting animations).
            while (abs(valueAnimation.value - targetValue) > 0.0005f) {
                val next = valueAnimation.value +
                    (targetValue - valueAnimation.value) * 0.45f
                valueAnimation.snapTo(next)
                updateVelocity()
                androidx.compose.runtime.withFrameNanos { }
            }
            valueAnimation.snapTo(targetValue)
        }
    }

    fun animateToValue(value: Float) {
        dragJob?.cancel()
        animationScope.launch {
            mutatorMutex.mutate {
                press()
                val targetValue = value.coerceIn(valueRange)
                launch { valueAnimation.animateTo(targetValue, valueAnimationSpec) }
                if (velocity != 0f) {
                    launch {
                        velocityAnimation.animateTo(0f, velocityAnimationSpec)
                    }
                }
                release()
            }
        }
    }

    private fun updateVelocity() {
        velocityTracker.addPosition(
            System.currentTimeMillis(),
            Offset(value, 0f)
        )
        val targetVelocity = velocityTracker.calculateVelocity().x /
            (valueRange.endInclusive - valueRange.start)
        animationScope.launch {
            velocityAnimation.animateTo(targetVelocity, velocityAnimationSpec)
        }
    }
}

private suspend fun PointerInputScope.inspectDragGestures(
    onDragStart: (down: PointerInputChange) -> Unit = {},
    onDragEnd: (change: PointerInputChange) -> Unit = {},
    onDragCancel: () -> Unit = {},
    onDrag: (change: PointerInputChange, dragAmount: Offset) -> Unit
) {
    awaitEachGesture {
        val initialDown = awaitFirstDown(false, PointerEventPass.Initial)
        val down = awaitFirstDown(false)
        onDragStart(down)
        onDrag(initialDown, Offset.Zero)
        val upEvent = drag(
            pointerId = initialDown.id,
            onDrag = { onDrag(it, it.positionChange()) }
        )
        if (upEvent == null) onDragCancel() else onDragEnd(upEvent)
    }
}

private suspend inline fun AwaitPointerEventScope.drag(
    pointerId: PointerId,
    onDrag: (PointerInputChange) -> Unit
): PointerInputChange? {
    val isPointerUp =
        currentEvent.changes.fastFirstOrNull { it.id == pointerId }
            ?.pressed != true
    if (isPointerUp) return null
    var pointer = pointerId
    while (true) {
        val change = awaitDragOrUp(pointer) ?: return null
        if (change.isConsumed) return null
        if (change.changedToUpIgnoreConsumed()) return change
        onDrag(change)
        pointer = change.id
    }
}

private suspend inline fun AwaitPointerEventScope.awaitDragOrUp(
    pointerId: PointerId
): PointerInputChange? {
    var pointer = pointerId
    while (true) {
        val event = awaitPointerEvent()
        val dragEvent =
            event.changes.fastFirstOrNull { it.id == pointer } ?: return null
        if (dragEvent.changedToUpIgnoreConsumed()) {
            val otherDown = event.changes.fastFirstOrNull { it.pressed }
            if (otherDown == null) return dragEvent
            pointer = otherDown.id
        } else if (dragEvent.previousPosition != dragEvent.position) {
            return dragEvent
        }
    }
}
