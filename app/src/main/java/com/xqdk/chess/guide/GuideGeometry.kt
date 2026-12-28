/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess.guide

import kotlin.math.max
import kotlin.math.min

/** 蒙层坐标系里的整数矩形（right/bottom 为开区间边，与 android.graphics.Rect 同义） */
data class GuideRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
    val centerX: Int get() = (left + right) / 2

    fun union(other: GuideRect) = GuideRect(
        min(left, other.left), min(top, other.top), max(right, other.right), max(bottom, other.bottom),
    )

    operator fun contains(p: Pair<Float, Float>): Boolean =
        p.first >= left && p.first < right && p.second >= top && p.second < bottom
}

/** 说明卡落位：左上角 + 宽度 + 是否落在锚点下方 */
data class CardPlacement(val left: Int, val top: Int, val width: Int, val belowAnchor: Boolean)

/** 手指位置：左上角；pointsUp=true 手在目标下方朝上指，false 手在目标上方朝下指 */
data class FingerSpot(val left: Int, val top: Int, val pointsUp: Boolean)

/**
 * 引导蒙层的几何（纯函数，移植皮卡鱼象棋的 n0 / Xw / finger 落位算法）。
 */
object GuideGeometry {

    /** 卡宽 = min(上限, 视口宽 − 两侧边距) */
    fun cardWidth(viewportWidth: Int, maxWidth: Int, edge: Int): Int =
        min(maxWidth, viewportWidth - 2 * edge).coerceAtLeast(0)

    /**
     * 说明卡落位：锚点下方 → 放不下翻到上方 → 再不行落空间大的一侧并钳在屏内；
     * 无锚点时水平居中、落在视口约 62% 高度处。返回的卡片始终完整落在视口内
     * （视口本身装不下卡片时顶到上边距）。
     */
    fun placeCard(
        viewportW: Int,
        viewportH: Int,
        cardW: Int,
        cardH: Int,
        anchor: GuideRect?,
        edge: Int,
        gap: Int,
    ): CardPlacement {
        val idealLeft = if (anchor == null) (viewportW - cardW) / 2 else anchor.centerX - cardW / 2
        val left = clamp(edge, viewportW - edge - cardW, idealLeft)
        val maxTop = viewportH - edge - cardH
        if (anchor == null) {
            return CardPlacement(left, clamp(edge, maxTop, (viewportH * 0.62f - cardH / 2f).toInt()), cardW, true)
        }
        val roomBelow = viewportH - anchor.bottom - gap - edge
        val roomAbove = anchor.top - gap - edge
        return when {
            roomBelow >= cardH -> CardPlacement(left, anchor.bottom + gap, cardW, true)
            roomAbove >= cardH -> CardPlacement(left, anchor.top - gap - cardH, cardW, false)
            roomBelow >= roomAbove -> CardPlacement(left, clamp(edge, maxTop, anchor.bottom + gap), cardW, true)
            else -> CardPlacement(left, clamp(edge, maxTop, anchor.top - gap - cardH), cardW, false)
        }
    }

    /** 目标外扩 pad 并钳进视口；钳完不足 2px 视为不可高亮（返回 null） */
    fun hole(target: GuideRect, pad: Int, viewportW: Int, viewportH: Int): GuideRect? {
        val l = max(0, target.left - pad)
        val t = max(0, target.top - pad)
        val r = min(viewportW, target.right + pad)
        val b = min(viewportH, target.bottom + pad)
        if (r - l < 2 || b - t < 2) return null
        return GuideRect(l, t, r, b)
    }

    /**
     * 手指落位：默认在目标正中偏右一点、贴着目标下沿朝上指；下方放不下（手指
     * 高度 + 8px 余量超出视口）就翻到目标上方朝下指。
     */
    fun finger(target: GuideRect, size: Int, viewportW: Int, viewportH: Int, nudge: Int): FingerSpot {
        val fitsBelow = target.bottom + size + 8 <= viewportH
        val x = clamp(0, max(0, viewportW - size), target.centerX - size / 2 + nudge)
        val y = if (fitsBelow) target.bottom + 2 else target.top - size - 2
        return FingerSpot(x, max(0, y), pointsUp = fitsBelow)
    }

    private fun clamp(lo: Int, hi: Int, v: Int): Int =
        if (hi < lo) lo else min(hi, max(lo, v))
}
