/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.LinearInterpolator
import android.widget.LinearLayout
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min

/**
 * 首页装饰层（2026-12-13）：三角点阵律动 + 点击局部涟漪。
 *
 * 设计约束：
 * - 点阵铺满整个页面（2026-12-13 用户反馈：不再只放屏幕底部空白带）。卡片/按钮
 *   自带不透明背景，天然盖住其下点阵（="除了按钮"）；文字为低透明度点阵直接垫底。
 * - 绘制发生在 [onDraw]（ViewGroup 绘制顺序 = 背景 → onDraw → 子 View），
 *   因此点阵天然位于全部文字/按钮之下；空白区触摸才落到本容器的 onTouchEvent，
 *   卡片/按钮仍优先消费自己的点击。
 * - 单 ValueAnimator 驱动行波与色相漂移；退后台（window/visibility 不可见）暂停，
 *   可见/attach 时恢复，onDraw 零对象分配（几何与相位预计算、单 Paint、复用 HSV 数组）。
 * - 纯装饰：importantForAccessibility=NO，不承载业务语义。
 */
class LauncherDecorLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : LinearLayout(context, attrs) {

    /** 一个点：位置、行波相位（弧度）、色相偏移（0..1） */
    private class Dot(
        val x: Float,
        val y: Float,
        val phase: Float,
        val hueOffset: Float,
    )

    /** 一次点击涟漪：圆心与起始时刻（uptimeMillis） */
    private class Ripple(val cx: Float, val cy: Float, val startMs: Long)

    private val density = resources.displayMetrics.density

    /** 水平点距 / 三角交错的行距（等边三角形：20 × sin60° ≈ 17.32dp） */
    private val dotSpacing = 20f * density
    private val rowSpacing = 17.32f * density

    /** 单点半径（2026-12-13 用户反馈"略小"由 1.8dp 加大到 2.6dp；
     *  律动时再乘 0.75~1.25，即约 2.0~3.3dp） */
    private val baseRadius = 2.6f * density

    /** 涟漪：900ms 内扩散到 120dp，环带宽度约 26dp */
    private val rippleMaxRadius = 120f * density
    private val rippleHalfWidth = 13f * density
    private val rippleDurationMs = 900L
    private val rippleCapacity = 4

    /** 行波波长（px）：决定对角方向相邻点的相位差 */
    private val waveLength = 90f * density

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val hsv = FloatArray(3)
    private val band = RectF()
    private var bandValid = false
    private var dots: Array<Dot> = emptyArray()

    private var animator: ValueAnimator? = null

    /** 外部暂停开关：新手引导蒙层挂载期间点阵在蒙层下继续重绘纯属空转 */
    private var decorPaused = false

    /** 行波相位（0..2π 循环） */
    private var wave = 0f

    /** 帧节流：全页点阵（约千点/帧）按 ~30fps 重绘即可，波形本身 3.2s 极慢 */
    private var lastFrameMs = 0L

    private val ripples = ArrayList<Ripple>(rippleCapacity)

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var moved = false

    init {
        // ViewGroup 默认跳过 onDraw，装饰绘制必须显式打开
        setWillNotDraw(false)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    // ==================== 几何 ====================

    /**
     * 点阵区域 = 整个页面（2026-12-13 用户反馈：不局限于屏幕底部）。
     * 卡片/按钮自带不透明背景天然盖住其下点阵，文字直接垫在低透明度点阵上；
     * 无子 View/未测量完成时返回 false。
     */
    private fun computeBand(): Boolean {
        if (width <= 0 || height <= 0) return false
        band.set(0f, 0f, width.toFloat(), height.toFloat())
        return true
    }

    /** 按当前页面区域重建三角点阵（交错行、按区域动态算行列数，不写死点数） */
    private fun rebuildDots() {
        bandValid = computeBand()
        if (!bandValid) {
            dots = emptyArray()
            return
        }
        val left = band.left
        val top = band.top
        val widthPx = band.width()
        val heightPx = band.height()
        val rows = max(1, ceil((heightPx - 2f * baseRadius) / rowSpacing).toInt())
        val list = ArrayList<Dot>((rows + 1) * 12)
        for (r in 0 until rows) {
            val y = top + baseRadius + r * rowSpacing
            if (y > band.bottom - baseRadius) break
            val offset = if (r % 2 == 1) dotSpacing / 2f else 0f
            val cols = max(1, ceil((widthPx - offset - 2f * baseRadius) / dotSpacing).toInt() + 1)
            for (c in 0 until cols) {
                val x = left + baseRadius + offset + c * dotSpacing
                if (x > band.right - baseRadius) break
                // 对角行波：x/y 混合成固定相位，wave 递增即产生斜向流动
                val phase = ((x - left) * 0.55f + (y - top) * 0.85f) / waveLength * TWO_PI
                val hueOffset = (r * 0.09f + c * 0.13f) % 1f
                list.add(Dot(x, y, phase, hueOffset))
            }
        }
        dots = list.toTypedArray()
    }

    // ==================== 绘制 ====================

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!bandValid || dots.isEmpty()) return
        val now = SystemClock.uptimeMillis()

        // 清理过期涟漪（原地压缩，避免每帧迭代器分配）
        var alive = 0
        for (i in ripples.indices) {
            if (now - ripples[i].startMs < rippleDurationMs) {
                ripples[alive++] = ripples[i]
            }
        }
        while (ripples.size > alive) ripples.removeAt(ripples.size - 1)

        paint.style = Paint.Style.FILL
        for (dot in dots) {
            val waveValue = 0.5f + 0.5f * cos(wave - dot.phase)
            var alpha = 0.05f + 0.13f * waveValue
            var radius = baseRadius * (0.75f + 0.5f * waveValue)

            // 涟漪环带内的点提亮、轻微放大；多点叠加有上限
            var boost = 0f
            for (ripple in ripples) {
                val progress = (now - ripple.startMs) / rippleDurationMs.toFloat()
                val ring = progress * rippleMaxRadius
                val dx = dot.x - ripple.cx
                val dy = dot.y - ripple.cy
                val dist2 = dx * dx + dy * dy
                val inner = max(0f, ring - rippleHalfWidth)
                val outer = ring + rippleHalfWidth
                if (dist2 >= inner * inner && dist2 <= outer * outer) {
                    boost = min(1f, boost + 0.55f * (1f - progress))
                }
            }
            if (boost > 0f) {
                alpha = min(0.42f, alpha + 0.24f * boost)
                radius += 1.1f * density * boost
            }

            // 色相缓慢漂移 + 每点固定偏移：粉彩、半透明、色彩缤纷（低饱和不抢正文）
            hsv[0] = ((dot.hueOffset + wave / TWO_PI * 0.08f) % 1f + 1f) % 1f * 360f
            hsv[1] = 0.45f
            hsv[2] = 0.86f
            paint.color = Color.HSVToColor((alpha * 255f).toInt().coerceIn(0, 255), hsv)
            canvas.drawCircle(dot.x, dot.y, radius, paint)
        }

        // 涟漪描边（弱提示环；涟漪本身已随上面点阵提亮表达）
        if (ripples.isNotEmpty()) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.1f * density
            for (ripple in ripples) {
                val progress = (now - ripple.startMs) / rippleDurationMs.toFloat()
                hsv[0] = (progress * 300f + 20f) % 360f
                hsv[1] = 0.5f
                hsv[2] = 0.9f
                paint.color = Color.HSVToColor(((1f - progress) * 0.14f * 255f).toInt(), hsv)
                canvas.drawCircle(ripple.cx, ripple.cy, progress * rippleMaxRadius, paint)
            }
            paint.style = Paint.Style.FILL
        }
    }

    // ==================== 动画生命周期 ====================

    private fun shouldAnimate(): Boolean =
        !decorPaused && isAttachedToWindow && visibility == VISIBLE && windowVisibility == VISIBLE

    /** 暂停/恢复律动（引导蒙层挂载期间调用；涟漪不受影响，蒙层会拦住触摸） */
    fun setDecorPaused(paused: Boolean) {
        if (decorPaused == paused) return
        decorPaused = paused
        updateAnimator()
    }

    private fun updateAnimator() {
        if (!shouldAnimate()) {
            animator?.cancel()
            return
        }
        val a = animator ?: ValueAnimator.ofFloat(0f, TWO_PI).apply {
            duration = 3200L
            interpolator = LinearInterpolator()
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener {
                wave = it.animatedValue as Float
                val now = SystemClock.uptimeMillis()
                // ~30fps 节流（全页点阵约千点/帧，60fps 无谓翻倍耗电）
                if (now - lastFrameMs >= FRAME_INTERVAL_MS) {
                    lastFrameMs = now
                    invalidate()
                }
            }
            animator = this
        }
        if (!a.isRunning) a.start()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateAnimator()
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        super.onDetachedFromWindow()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        updateAnimator()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        updateAnimator()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        rebuildDots()
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        // 布局完成后按最新尺寸重建点阵（全页铺满，尺寸随内容/滚动容器变化）
        rebuildDots()
    }

    // ==================== 点击涟漪 ====================

    /** 在点阵区内落一次涟漪；容量满时丢弃最旧的一条（无感上限，避免连点堆积） */
    private fun addRipple(x: Float, y: Float) {
        if (ripples.size >= rippleCapacity) ripples.removeAt(0)
        ripples.add(Ripple(x, y, SystemClock.uptimeMillis()))
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                moved = false
                // 空白处（含文字直下层）接管手势；卡片/按钮优先消费自己的点击
                return bandValid && band.contains(event.x, event.y)
            }
            MotionEvent.ACTION_MOVE -> {
                if (abs(event.x - downX) > touchSlop || abs(event.y - downY) > touchSlop) {
                    moved = true
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (!moved && bandValid && band.contains(event.x, event.y)) {
                    addRipple(event.x, event.y)
                    performClick()
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> return true
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    // ==================== 测试锚点 ====================

    /** 当前点阵覆盖区域（未激活返回 null）；internal 供单测锚定几何 */
    internal fun decorBandForTest(): RectF? = if (bandValid) RectF(band) else null

    /** 当前点阵点数（未激活为 0） */
    internal fun dotCountForTest(): Int = dots.size

    /** 当前存活涟漪数 */
    internal fun rippleCountForTest(): Int = ripples.size

    /** 单点基准半径（px；mdpi 下即 dp 值），供单测锁定"点不小于用户验收版" */
    internal fun baseRadiusForTest(): Float = baseRadius

    /** 律动动画是否正在运行（引导蒙层挂载期间应为 false） */
    internal fun isAnimatingForTest(): Boolean = animator?.isRunning == true

    /** 外部暂停开关当前是否生效 */
    internal fun isDecorPausedForTest(): Boolean = decorPaused

    private companion object {
        const val TWO_PI = (Math.PI * 2.0).toFloat()
        const val FRAME_INTERVAL_MS = 32L
    }
}
