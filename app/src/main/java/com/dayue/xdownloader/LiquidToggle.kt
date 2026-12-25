package com.dayue.xdownloader

// X下载器 v2.0: liquid-glass switch (FitPop v2.1.7), ported from the mature
// open-source implementation instead of hand-rolled AGSL.
//
// Source: Kyant0/AndroidLiquidGlass catalog component
// LiquidToggle (Apache-2.0), the same library whose
// Backdrop engine powers the bottom tabs since v2.1.0.
// Recipe (official parameters kept verbatim):
//  - track 64x28dp capsule, grey off / accent on, recorded
//    as its own layer backdrop;
//  - thumb 40x24dp capsule, solid white at rest;
//  - on press the thumb scales to 1.5x, its white surface
//    fades out (alpha = 1 - pressProgress) and it becomes
//    a transparent lens refracting the combined backdrop
//    (canvas + track scaled 2/3->0.75), lens 5/10dp *
//    progress with chromatic aberration, blur
//    8dp * (1 - progress), ambient highlight, inner shadow;
//  - damped spring drag with velocity squash; tap toggles,
//    drag past halfway settles on release.
// Only changes vs upstream: accent is the reference blue
// (0xFF0088FF, matching Dayue's recording / FlClash)
// instead of iOS green, and each switch is hosted in its
// own ComposeView with a local canvas backdrop (the same
// pattern as the catalog's ToggleContent second example),
// because the switches live inside the View pages.
// Any Compose setup failure falls back to the previous
// LiquidSwitchView so settings never break.

import android.content.Context
import android.view.View
import android.widget.FrameLayout
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastCoerceIn
import androidx.compose.ui.util.lerp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberBackdrop
import com.kyant.backdrop.backdrops.rememberCanvasBackdrop
import com.kyant.backdrop.backdrops.rememberCombinedBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.shadow.InnerShadow
import com.kyant.backdrop.shadow.Shadow
import com.kyant.shapes.Capsule
import kotlinx.coroutines.flow.collectLatest

@Composable
private fun LiquidToggle(
    selected: () -> Boolean,
    onSelect: (Boolean) -> Unit,
    backdrop: Backdrop,
    modifier: Modifier = Modifier
) {
    // reference blue instead of upstream iOS green
    val accentColor = Color(0xFF0088FF)
    val trackColor = Color(0xFF787878).copy(0.2f)

    val density = LocalDensity.current
    val isLtr = LocalLayoutDirection.current == LayoutDirection.Ltr
    val dragWidth = with(density) { 20f.dp.toPx() }
    val animationScope = rememberCoroutineScope()
    var didDrag by remember { mutableStateOf(false) }
    var fraction by remember {
        mutableFloatStateOf(if (selected()) 1f else 0f)
    }
    val dampedDragAnimation = remember(animationScope) {
        DampedDragAnimation(
            animationScope = animationScope,
            initialValue = fraction,
            valueRange = 0f..1f,
            visibilityThreshold = 0.001f,
            initialScale = 1f,
            pressedScale = 1.5f,
            onDragStarted = {},
            onDragStopped = {
                if (didDrag) {
                    fraction = if (targetValue >= 0.5f) 1f else 0f
                    onSelect(fraction == 1f)
                    didDrag = false
                } else {
                    fraction = if (selected()) 0f else 1f
                    onSelect(fraction == 1f)
                }
            },
            onDrag = { _, dragAmount ->
                if (!didDrag) {
                    didDrag = dragAmount.x != 0f
                }
                val delta = dragAmount.x / dragWidth
                fraction =
                    if (isLtr) (fraction + delta).fastCoerceIn(0f, 1f)
                    else (fraction - delta).fastCoerceIn(0f, 1f)
            }
        )
    }
    LaunchedEffect(dampedDragAnimation) {
        snapshotFlow { fraction }
            .collectLatest { fraction ->
                dampedDragAnimation.updateValue(fraction)
            }
    }
    LaunchedEffect(selected) {
        snapshotFlow { selected() }
            .collectLatest { isSelected ->
                val target = if (isSelected) 1f else 0f
                if (target != fraction) {
                    fraction = target
                    dampedDragAnimation.animateToValue(target)
                }
            }
    }

    val trackBackdrop = rememberLayerBackdrop()

    Box(
        modifier,
        contentAlignment = Alignment.CenterStart
    ) {
        Box(
            Modifier
                .layerBackdrop(trackBackdrop)
                .clip(Capsule())
                .drawBehind {
                    val fraction = dampedDragAnimation.value
                    drawRect(lerp(trackColor, accentColor, fraction))
                }
                .size(64f.dp, 28f.dp)
        )

        Box(
            Modifier
                .graphicsLayer {
                    val fraction = dampedDragAnimation.value
                    val padding = 2f.dp.toPx()
                    translationX =
                        if (isLtr) lerp(padding, padding + dragWidth, fraction)
                        else lerp(-padding, -(padding + dragWidth), fraction)
                }
                .semantics {
                    role = Role.Switch
                }
                .then(dampedDragAnimation.modifier)
                .drawBackdrop(
                    backdrop = rememberCombinedBackdrop(
                        backdrop,
                        rememberBackdrop(trackBackdrop) { drawBackdrop ->
                            val progress = dampedDragAnimation.pressProgress
                            val scaleX = lerp(2f / 3f, 0.75f, progress)
                            val scaleY = lerp(0f, 0.75f, progress)
                            scale(scaleX, scaleY) {
                                drawBackdrop()
                            }
                        }
                    ),
                    shape = { Capsule() },
                    effects = {
                        val progress = dampedDragAnimation.pressProgress
                        blur(10f.dp.toPx() * (1f - progress))
                        lens(
                            7f.dp.toPx() * progress,
                            14f.dp.toPx() * progress,
                            chromaticAberration = true
                        )
                    },
                    highlight = {
                        val progress = dampedDragAnimation.pressProgress
                        Highlight.Ambient.copy(
                            width = Highlight.Ambient.width / 1.5f,
                            blurRadius = Highlight.Ambient.blurRadius / 1.5f,
                            alpha = progress
                        )
                    },
                    shadow = {
                        Shadow(
                            radius = 4f.dp,
                            color = Color.Black.copy(alpha = 0.05f)
                        )
                    },
                    innerShadow = {
                        val progress = dampedDragAnimation.pressProgress
                        InnerShadow(
                            radius = 4f.dp * progress,
                            alpha = progress
                        )
                    },
                    layerBlock = {
                        scaleX = dampedDragAnimation.scaleX
                        scaleY = dampedDragAnimation.scaleY
                        val velocity = dampedDragAnimation.velocity / 50f
                        scaleX /= 1f - (velocity * 0.95f)
                            .fastCoerceIn(-0.28f, 0.28f)
                        scaleY *= 1f - (velocity * 0.35f)
                            .fastCoerceIn(-0.28f, 0.28f)
                    },
                    onDrawSurface = {
                        val progress = dampedDragAnimation.pressProgress
                        drawRect(Color.White.copy(alpha = 1f - progress))
                    }
                )
                .size(40f.dp, 24f.dp)
        )
    }
}

/**
 * View host so the existing View pages can drop the Compose
 * LiquidToggle in place of the old switch. Same API as
 * LiquidSwitchView: isChecked / setCheckedSilent /
 * onCheckedChange. Extra room around the 64x28 track so
 * the 1.5x pressed thumb lens is not clipped.
 */
class LiquidToggleHostView(context: Context) : FrameLayout(context) {

    var onCheckedChange: ((Boolean) -> Unit)? = null

    private val state = mutableStateOf(false)
    private var fallback: LiquidSwitchView? = null

    var isChecked: Boolean
        get() = fallback?.isChecked ?: state.value
        set(value) {
            val fb = fallback
            if (fb != null) fb.isChecked = value
            else state.value = value
        }

    fun setCheckedSilent(value: Boolean) {
        val fb = fallback
        if (fb != null) fb.setCheckedSilent(value)
        else state.value = value
    }

    init {
        val d = resources.displayMetrics.density
        minimumWidth = (80 * d).toInt()
        minimumHeight = (48 * d).toInt()
        try {
            val composeView = ComposeView(context).apply {
                setViewCompositionStrategy(
                    ViewCompositionStrategy.DisposeOnDetachedFromWindow
                )
                setContent {
                    Box(
                        Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        // local canvas backdrop, same pattern as
                        // the catalog ToggleContent example; the
                        // thumb mainly refracts the track layer
                        val backdrop = rememberCanvasBackdrop {
                            drawRect(Color(0xFFF2F5FB))
                        }
                        LiquidToggle(
                            selected = { state.value },
                            onSelect = { checked ->
                                state.value = checked
                                onCheckedChange?.invoke(checked)
                            },
                            backdrop = backdrop
                        )
                    }
                }
            }
            addView(
                composeView,
                LayoutParams(
                    LayoutParams.MATCH_PARENT,
                    LayoutParams.MATCH_PARENT
                )
            )
        } catch (t: Throwable) {
            // never break settings: previous switch as fallback
            val fb = LiquidSwitchView(context)
            fb.onCheckedChange = { checked ->
                onCheckedChange?.invoke(checked)
            }
            fallback = fb
            addView(
                fb,
                LayoutParams(
                    LayoutParams.WRAP_CONTENT,
                    LayoutParams.WRAP_CONTENT,
                    android.view.Gravity.CENTER
                )
            )
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val d = resources.displayMetrics.density
        val w = resolveSize((80 * d).toInt(), widthMeasureSpec)
        val h = resolveSize((48 * d).toInt(), heightMeasureSpec)
        super.onMeasure(
            MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY)
        )
    }
}
