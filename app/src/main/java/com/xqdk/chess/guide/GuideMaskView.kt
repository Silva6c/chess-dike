/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess.guide

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import androidx.core.content.ContextCompat
import com.xqdk.chess.R
import kotlin.math.min

/**
 * 目标环画笔（蒙层内与预览舞台上方共用）：每个洞沿画 2dp 朱砂描边；带脉冲的
 * 那一圈额外向外扩散 12dp 并淡出（呼吸感来自皮卡鱼 first-guide__ring.is-pulse
 * 的 box-shadow 脉冲）。画笔与矩形复用，onDraw 零分配。
 */
internal class GuideRingPainter(context: Context) {

    private val density = context.resources.displayMetrics.density
    private val stroke = 2f * density
    private val radius = 10f * density
    private val pulseReach = 12f * density
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = stroke
        color = ContextCompat.getColor(context, R.color.xq_zhu)
    }
    private val pulsePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = stroke
        color = ContextCompat.getColor(context, R.color.xq_zhu)
    }
    private val rect = RectF()

    /**
     * @param holes 目标矩形（洞的外沿）
     * @param pulseIndex 需要脉冲的洞下标（-1=都不脉冲）
     * @param pulseProgress 脉冲进度 0..1
     */
    fun draw(canvas: Canvas, holes: List<GuideRect>, pulseIndex: Int, pulseProgress: Float) {
        holes.forEachIndexed { i, hole ->
            val r = min(radius, min(hole.width, hole.height) / 2f)
            // 描边画在洞的内沿（居中于洞边会有一半压在被遮罩的页面上，显得发虚）
            val inset = stroke / 2f
            rect.set(hole.left + inset, hole.top + inset, hole.right - inset, hole.bottom - inset)
            canvas.drawRoundRect(rect, r, r, ringPaint)
            if (i == pulseIndex && pulseProgress > 0f) {
                val grow = pulseReach * pulseProgress
                rect.set(
                    hole.left - grow, hole.top - grow,
                    hole.right + grow, hole.bottom + grow,
                )
                pulsePaint.alpha = ((1f - pulseProgress) * 0.75f * 255f).toInt().coerceIn(0, 255)
                canvas.drawRoundRect(rect, r + grow, r + grow, pulsePaint)
            }
        }
    }
}

/**
 * 引导蒙层：整面暖黑半透明遮罩，在每个目标处挖圆角洞露出下层真控件
 * （Path 奇偶填充，移植皮卡鱼 i0 的蒙层路径），洞沿叠目标环。
 * 纯绘制、不消费触摸、不进无障碍树——触摸由外层 GuideOverlayView 统一分发。
 */
internal class GuideMaskView(context: Context) : View(context) {

    private val density = context.resources.displayMetrics.density
    private val scrim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.xq_scrim)
    }
    private val path = Path().apply { fillType = Path.FillType.EVEN_ODD }
    private val painter = GuideRingPainter(context)
    private val rect = RectF()

    private var holes: List<GuideRect> = emptyList()
    private var pathDirty = true

    /** 需要脉冲的洞下标（-1=都不脉冲） */
    private var pulseIndex = -1
    private var pulseProgress = 0f

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /** 更新洞与脉冲设置；与当前状态相同则不重画 */
    fun setHoles(holes: List<GuideRect>, pulseIndex: Int, pulseProgress: Float) {
        val same = this.holes == holes && this.pulseIndex == pulseIndex &&
            (pulseIndex < 0 || this.pulseProgress == pulseProgress)
        this.holes = holes
        this.pulseIndex = pulseIndex
        this.pulseProgress = pulseProgress
        if (same) return
        pathDirty = true
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        pathDirty = true
    }

    override fun onDraw(canvas: Canvas) {
        if (pathDirty) {
            pathDirty = false
            path.reset()
            path.addRect(0f, 0f, width.toFloat(), height.toFloat(), Path.Direction.CW)
            for (hole in holes) {
                val r = min(10f * density, min(hole.width, hole.height) / 2f)
                rect.set(hole.left.toFloat(), hole.top.toFloat(), hole.right.toFloat(), hole.bottom.toFloat())
                path.addRoundRect(rect, r, r, Path.Direction.CW)
            }
        }
        canvas.drawPath(path, scrim)
        painter.draw(canvas, holes, pulseIndex, pulseProgress)
    }
}

/**
 * 预览舞台上方的目标环层：悬浮窗预览整体浮在蒙层之上不压暗，当前讲解部位
 * 只靠这一层的朱砂环标出。
 */
internal class GuideRingView(context: Context) : View(context) {
    private val painter = GuideRingPainter(context)
    private var rings: List<GuideRect> = emptyList()
    private var pulseIndex = -1
    private var pulseProgress = 0f

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun setRings(rings: List<GuideRect>, pulseIndex: Int, pulseProgress: Float) {
        val same = this.rings == rings && this.pulseIndex == pulseIndex &&
            (pulseIndex < 0 || this.pulseProgress == pulseProgress)
        this.rings = rings
        this.pulseIndex = pulseIndex
        this.pulseProgress = pulseProgress
        if (!same) invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        painter.draw(canvas, rings, pulseIndex, pulseProgress)
    }
}
