package com.dayue.xdownloader

// X下载器 v2.0 fallback switch (FitPop v2.1.7 LiquidSwitch), rebuilt to match Dayue's
// reference recording frame by frame.
//
// What the reference actually does (extracted frames):
//  - At rest: a plain track (grey off / vivid blue on) with
//    a solid light circular thumb INSIDE the track.
//  - On press/drag: the thumb inflates into a big
//    TRANSPARENT glass lens capsule, taller than the track
//    and overflowing it top and bottom. Inside the lens the
//    track underneath is magnified (~1.8x) and brighter
//    cyan-blue, with green/blue chromatic fringe at the
//    lower/right rim and a dark outline + top specular.
//  - On release it slides, settles, and deflates back to
//    the solid circle.
// v2.1.2 shipped a permanent big blue capsule thumb, which
// is why Dayue said it was not what he wanted. This version
// is a self-contained AGSL shader (API 33+) that renders
// the track as a scene and refracts that scene through
// the lens; Canvas fallback mirrors the same shapes.

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import android.view.MotionEvent
import android.view.View
import android.view.animation.OvershootInterpolator
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class LiquidSwitchView(context: Context) : View(context) {

    var onCheckedChange: ((Boolean) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private var pos = 0f
    private var press = 0f
    private var stretch = 1f
    private var checkedState = false
    private var suppressPressRelease = false

    var isChecked: Boolean
        get() = checkedState
        set(value) {
            if (checkedState == value && pos == if (value) 1f else 0f) return
            checkedState = value
            animatePos(if (value) 1f else 0f, notify = false)
        }

    fun setCheckedSilent(value: Boolean) {
        checkedState = value
        pos = if (value) 1f else 0f
        press = 0f
        stretch = 1f
        invalidate()
    }

    private var posAnim: ValueAnimator? = null
    private var pressAnim: ValueAnimator? = null

    private fun animatePos(
        target: Float,
        notify: Boolean,
        releasePressAfter: Boolean = false
    ) {
        posAnim?.cancel()
        val from = pos
        if (from == target) {
            if (releasePressAfter && !suppressPressRelease) animatePress(0f)
            if (notify) onCheckedChange?.invoke(checkedState)
            invalidate()
            return
        }
        posAnim = ValueAnimator.ofFloat(from, target).apply {
            duration = 460
            interpolator = OvershootInterpolator(1.35f)
            addUpdateListener {
                pos = it.animatedValue as Float
                val t = it.animatedFraction
                stretch = 1f + 0.38f *
                    kotlin.math.sin(t * Math.PI).toFloat() *
                    abs(target - from)
                invalidate()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: android.animation.Animator) {
                    stretch = 1f
                    pos = target
                    invalidate()
                    if (releasePressAfter && !suppressPressRelease) {
                        animatePress(0f)
                    }
                    if (notify) onCheckedChange?.invoke(checkedState)
                }
            })
            start()
        }
    }

    private fun animatePress(target: Float) {
        pressAnim?.cancel()
        val from = press
        pressAnim = ValueAnimator.ofFloat(from, target).apply {
            duration = if (target > from) 300 else 340
            interpolator = OvershootInterpolator(1.9f)
            addUpdateListener {
                press = (it.animatedValue as Float).coerceIn(0f, 1.18f)
                invalidate()
            }
            start()
        }
    }

    // ---- touch: drag follows finger, tap toggles ----
    private var downX = 0f
    private var downPos = 0f
    private var dragging = false
    private var lastX = 0f
    private var lastT = 0L

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (!isEnabled) return false
        val travel = max(1f, dp(32f))
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                downX = ev.x; lastX = ev.x
                downPos = pos
                dragging = false
                lastT = ev.eventTime
                suppressPressRelease = true
                posAnim?.cancel()
                suppressPressRelease = false
                animatePress(1f)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = ev.x - downX
                if (abs(dx) > dp(4f)) dragging = true
                if (dragging) {
                    pos = (downPos + dx / travel).coerceIn(0f, 1f)
                    val dt = max(1L, ev.eventTime - lastT)
                    val vel = abs(ev.x - lastX) / dt
                    stretch = 1f + min(0.45f, vel * 0.55f)
                    lastX = ev.x; lastT = ev.eventTime
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                val targetChecked = if (!dragging) !checkedState
                    else pos > 0.5f
                val changed = targetChecked != checkedState
                checkedState = targetChecked
                // lens stays inflated while it slides home,
                // then deflates back to the solid circle
                animatePos(
                    if (targetChecked) 1f else 0f,
                    notify = changed,
                    releasePressAfter = true
                )
                if (changed) performClick()
                return true
            }
        }
        return super.onTouchEvent(ev)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onMeasure(wSpec: Int, hSpec: Int) {
        setMeasuredDimension(dp(72f).toInt(), dp(46f).toInt())
    }

    // ---- AGSL shader ----
    private var shader: RuntimeShader? = null
    private var shaderDead = Build.VERSION.SDK_INT < 33
    private val shaderPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private fun ensureShader(): RuntimeShader? {
        if (shaderDead) return null
        shader?.let { return it }
        return try {
            RuntimeShader(AGSL).also { shader = it }
        } catch (t: Throwable) {
            shaderDead = true
            null
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val sh = ensureShader()
        if (sh != null) {
            try {
                sh.setFloatUniform("iResolution", w, h)
                sh.setFloatUniform("uPos", pos)
                sh.setFloatUniform("uPress", press)
                sh.setFloatUniform("uStretch", stretch)
                sh.setFloatUniform("uDensity", density)
                shaderPaint.shader = sh
                canvas.drawRect(0f, 0f, w, h, shaderPaint)
                return
            } catch (t: Throwable) {
                shaderDead = true
                shader = null
            }
        }
        drawCanvasFallback(canvas, w, h)
    }

    private fun drawCanvasFallback(canvas: Canvas, w: Float, h: Float) {
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        val cy = h / 2f
        val trackR = dp(15f)
        val leftCx = dp(20f)
        val travel = dp(32f)
        val pc = pos.coerceIn(0f, 1f)
        val thumbX = leftCx + pc * travel
        // track
        val track = RectF(
            leftCx - trackR, cy - trackR,
            leftCx + travel + trackR, cy + trackR
        )
        val off = Color.rgb(168, 173, 184)
        val on = Color.rgb(10, 122, 255)
        val trackColor = blend(off, on, pc)
        p.shader = LinearGradient(
            0f, track.top, 0f, track.bottom,
            intArrayOf(lighten(trackColor, 0.22f), trackColor,
                darken(trackColor, 0.10f)),
            null, Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(track, trackR, trackR, p)
        p.shader = null
        val pr = press.coerceIn(0f, 1f)
        if (pr > 0.02f) {
            // inflated transparent lens overflowing the track
            val lensR = dp(13f + 7.5f * pr)
            val halfLen = dp(13f) * pr + dp(10f) * (stretch - 1f)
            val lens = RectF(
                thumbX - halfLen - lensR, cy - lensR,
                thumbX + halfLen + lensR, cy + lensR
            )
            // magnified track colour inside the lens
            val inner = blend(
                Color.argb(200, 196, 200, 208),
                Color.argb(235, 64, 170, 255), pc
            )
            p.color = inner
            p.alpha = (pr * 255).toInt()
            canvas.drawRoundRect(lens, lensR, lensR, p)
            p.alpha = 255
            // chromatic fringe lower/right
            p.style = Paint.Style.STROKE
            p.strokeWidth = dp(2.2f)
            p.color = Color.argb((170 * pr).toInt(), 40, 220, 120)
            canvas.drawArc(lens, 25f, 95f, false, p)
            p.color = Color.argb((190 * pr).toInt(), 40, 80, 255)
            canvas.drawArc(lens, -35f, 80f, false, p)
            // dark rim + top specular
            p.strokeWidth = dp(1.4f)
            p.color = Color.argb((120 * pr).toInt(), 30, 34, 44)
            canvas.drawRoundRect(lens, lensR, lensR, p)
            p.color = Color.argb((230 * pr).toInt(), 255, 255, 255)
            canvas.drawArc(lens, 180f, 110f, false, p)
            p.style = Paint.Style.FILL
        }
        if (pr < 0.98f) {
            // solid resting circle, fades as the lens inflates
            val r = dp(13f)
            p.color = Color.argb(70, 20, 26, 40)
            canvas.drawCircle(thumbX, cy + dp(1.6f), r, p)
            p.shader = RadialGradient(
                thumbX - r * 0.35f, cy - r * 0.4f, r * 1.6f,
                intArrayOf(Color.WHITE, Color.rgb(238, 240, 244),
                    Color.rgb(214, 218, 226)),
                floatArrayOf(0f, 0.6f, 1f), Shader.TileMode.CLAMP
            )
            p.alpha = ((1f - pr) * 255).toInt()
            canvas.drawCircle(thumbX, cy, r, p)
            p.alpha = 255
            p.shader = null
            p.style = Paint.Style.STROKE
            p.strokeWidth = dp(1f)
            p.color = Color.argb(((1f - pr) * 90).toInt(), 90, 96, 110)
            canvas.drawCircle(thumbX, cy, r - dp(0.5f), p)
            p.style = Paint.Style.FILL
        }
    }

    private fun blend(a: Int, b: Int, t: Float): Int {
        fun ch(ca: Int, cb: Int) = (ca + (cb - ca) * t).toInt()
        return Color.argb(
            ch(Color.alpha(a), Color.alpha(b)),
            ch(Color.red(a), Color.red(b)),
            ch(Color.green(a), Color.green(b)),
            ch(Color.blue(a), Color.blue(b))
        )
    }

    private fun lighten(c: Int, f: Float) = blend(c, Color.WHITE, f)
        .let { Color.argb(Color.alpha(c), Color.red(it), Color.green(it), Color.blue(it)) }

    private fun darken(c: Int, f: Float) = blend(c, Color.BLACK, f)
        .let { Color.argb(Color.alpha(c), Color.red(it), Color.green(it), Color.blue(it)) }

    companion object {
        private const val AGSL = """
            uniform float2 iResolution;
            uniform float uPos;
            uniform float uPress;
            uniform float uStretch;
            uniform float uDensity;

            float sdCapsule(float2 p, float2 a, float2 b, float r) {
                float2 pa = p - a;
                float2 ba = b - a;
                float h = clamp(dot(pa, ba) / dot(ba, ba), 0.0, 1.0);
                return length(pa - ba * h) - r;
            }

            // the scene under the lens: just the track
            // (grey off -> vivid blue on), transparent outside
            float4 scene(float2 p, float d, float pos, float cy) {
                float trackR = 15.0 * d;
                float dTrack = sdCapsule(p,
                    float2(20.0 * d, cy),
                    float2(52.0 * d, cy), trackR);
                float mask = smoothstep(1.2, -1.2, dTrack);
                float vy = clamp((p.y - (cy - trackR)) / (2.0 * trackR),
                    0.0, 1.0);
                float3 offCol = mix(float3(0.72, 0.74, 0.79),
                    float3(0.60, 0.63, 0.69), vy);
                float3 onCol = mix(float3(0.10, 0.55, 1.0),
                    float3(0.0, 0.42, 0.98), vy);
                float3 col = mix(offCol, onCol, pos);
                // inner top shadow of the track well
                col *= 0.92 + 0.14 * vy;
                return float4(col, mask);
            }

            half4 main(float2 fragCoord) {
                float d = uDensity;
                float cy = iResolution.y * 0.5;
                float pos = clamp(uPos, -0.08, 1.08);
                float pc = clamp(uPos, 0.0, 1.0);
                float press = clamp(uPress, 0.0, 1.18);
                float pr = clamp(press, 0.0, 1.0);
                float thumbX = (20.0 + 32.0 * pos) * d;
                float2 thumbC = float2(thumbX, cy);

                float4 base = scene(fragCoord, d, pc, cy);
                float3 col = base.rgb;
                float alpha = base.a;

                // lens geometry: circle at rest inflating to a
                // capsule taller than the track when pressed
                float lensR = (13.0 + 7.5 * press) * d;
                float halfLen = (13.0 * pr +
                    11.0 * (uStretch - 1.0)) * d;
                float dLens = sdCapsule(fragCoord,
                    thumbC - float2(halfLen, 0.0),
                    thumbC + float2(halfLen, 0.0), lensR);
                float lensMask = smoothstep(1.2, -1.2, dLens);

                if (pr > 0.01 && lensMask > 0.001) {
                    float2 tp = fragCoord - thumbC;
                    float2 n = tp / max(length(tp), 0.001);
                    float edge = smoothstep(0.35, 1.0,
                        clamp(1.0 + dLens / (lensR * 0.85), 0.0, 1.0));
                    // convex magnification: sample the scene
                    // compressed toward the lens centre, plus
                    // extra inward bend near the rim
                    float2 q = thumbC + tp * mix(1.0, 0.50, pr)
                        - n * edge * edge * 7.0 * d * pr;
                    float disp = (0.6 + 2.4 * edge) * d * pr;
                    float4 sr = scene(q + n * disp, d, pc, cy);
                    float4 sg = scene(q, d, pc, cy);
                    float4 sb = scene(q - n * disp, d, pc, cy);
                    float3 refr = float3(sr.r, sg.g, sb.b);
                    float refrA = max(sr.a, max(sg.a, sb.a));
                    // brighter, more saturated inside the lens
                    refr = mix(refr, refr * float3(0.85, 1.12, 1.25),
                        pc * 0.8);
                    refr += 0.10 * pr;
                    // outside the track the lens shows pale glass
                    float3 glassTint = float3(0.92, 0.95, 1.0);
                    float3 lensCol = mix(glassTint, refr, refrA);
                    float lensAlpha = mix(0.34, 0.97, refrA);
                    // top specular sweep
                    float spec = smoothstep(0.85, 0.0,
                        length(tp / float2(lensR * 1.9, lensR)
                            - float2(-0.18, -0.62)));
                    lensCol += spec * 0.38 * pr;
                    float rimSpec = pow(max(0.0,
                        dot(n, normalize(float2(-0.35, -0.94)))), 2.5)
                        * edge;
                    lensCol += rimSpec * 0.55 * pr;
                    // chromatic fringe, strongest lower/right
                    float fringe = edge * pr *
                        smoothstep(-0.2, 0.9, n.y * 0.7 + n.x * 0.5);
                    lensCol += fringe * float3(-0.25, 0.55, 0.15);
                    lensCol += edge * pr * smoothstep(0.3, 1.0, n.x)
                        * float3(-0.3, -0.1, 0.65);
                    // dark outline at the very rim
                    float outline = smoothstep(2.8 * d, 0.4 * d,
                        abs(dLens + 0.8 * d));
                    lensCol = mix(lensCol, float3(0.16, 0.18, 0.24),
                        outline * 0.45 * pr);
                    float m = lensMask * pr;
                    col = mix(col, lensCol, m * lensAlpha);
                    alpha = max(alpha, m * lensAlpha);
                    // lens shadow cast on the track below
                    float dShadow = sdCapsule(fragCoord,
                        thumbC - float2(halfLen, 0.0)
                            + float2(0.0, 4.0 * d),
                        thumbC + float2(halfLen, 0.0)
                            + float2(0.0, 4.0 * d), lensR);
                    float shadow = smoothstep(6.0 * d, -2.0 * d, dShadow)
                        * (1.0 - lensMask) * pr;
                    col *= 1.0 - shadow * 0.18;
                    alpha = max(alpha, shadow * 0.35);
                }

                // solid resting circle, fades out as lens inflates
                if (pr < 0.99) {
                    float r = 13.0 * d;
                    float dCirc = length(fragCoord - thumbC) - r;
                    float circMask = smoothstep(1.2, -1.2, dCirc);
                    float2 tp = fragCoord - thumbC;
                    float vy = clamp(tp.y / (2.0 * r) + 0.5, 0.0, 1.0);
                    float3 circCol = mix(float3(1.0, 1.0, 1.0),
                        float3(0.86, 0.88, 0.92), vy);
                    float spec = smoothstep(0.8, 0.0,
                        length(tp / r - float2(-0.35, -0.45)));
                    circCol += spec * 0.10;
                    float rim = smoothstep(2.2 * d, 0.0,
                        abs(dCirc + 0.9 * d));
                    circCol = mix(circCol, float3(0.62, 0.65, 0.71),
                        rim * 0.5);
                    float m = circMask * (1.0 - pr);
                    // soft shadow under the circle
                    float dSh = length(fragCoord - thumbC
                        - float2(0.0, 1.8 * d)) - r;
                    float sh = smoothstep(4.0 * d, -1.0 * d, dSh)
                        * (1.0 - circMask) * (1.0 - pr);
                    col *= 1.0 - sh * 0.20;
                    alpha = max(alpha, sh * 0.30);
                    col = mix(col, circCol, m);
                    alpha = max(alpha, m);
                }

                return half4(half3(col), half(clamp(alpha, 0.0, 1.0)));
            }
        """
    }
}
