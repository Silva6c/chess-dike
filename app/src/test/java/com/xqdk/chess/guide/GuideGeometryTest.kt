/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess.guide

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 引导蒙层的几何（纯函数）：说明卡落位四分支、卡宽上限、挖洞外扩与钳制、手指翻转 */
class GuideGeometryTest {

    private val vpW = 1000
    private val vpH = 2000
    private val edge = 12
    private val gap = 14

    @Test
    fun `卡宽取上限与视口宽减两侧边距的较小者`() {
        assertEquals(360, GuideGeometry.cardWidth(1000, 360, 12))
        assertEquals(276, GuideGeometry.cardWidth(300, 360, 12))
        assertEquals(0, GuideGeometry.cardWidth(10, 360, 12))
    }

    @Test
    fun `目标下方放得下就落下方，水平对齐目标中心`() {
        val p = GuideGeometry.placeCard(vpW, vpH, 360, 300, GuideRect(300, 500, 700, 600), edge, gap)
        assertEquals(320, p.left)
        assertEquals(614, p.top)
        assertTrue(p.belowAnchor)
    }

    @Test
    fun `下方放不下翻到上方`() {
        val p = GuideGeometry.placeCard(vpW, vpH, 360, 300, GuideRect(300, 1700, 700, 1800), edge, gap)
        assertEquals(320, p.left)
        assertEquals(1700 - gap - 300, p.top)
        assertFalse(p.belowAnchor)
    }

    @Test
    fun `两边都放不下：落空间大的一侧并钳在屏内`() {
        // 目标在屏中偏下：上方空间大 → 翻到上方，但顶到上边距为止
        val up = GuideGeometry.placeCard(vpW, vpH, 360, 1000, GuideRect(300, 1000, 700, 1100), edge, gap)
        assertFalse(up.belowAnchor)
        assertEquals(edge, up.top)
        assertTrue(up.top + 1000 <= vpH - edge)

        // 目标在屏顶：下方空间大 → 留在下方（放得下，正常落位）
        val down = GuideGeometry.placeCard(vpW, vpH, 360, 1000, GuideRect(300, 100, 700, 200), edge, gap)
        assertTrue(down.belowAnchor)
        assertEquals(200 + gap, down.top)
    }

    @Test
    fun `水平方向钳在边距内`() {
        val p = GuideGeometry.placeCard(vpW, vpH, 360, 300, GuideRect(0, 500, 100, 600), edge, gap)
        assertEquals(edge, p.left)
        val q = GuideGeometry.placeCard(vpW, vpH, 360, 300, GuideRect(900, 500, 1000, 600), edge, gap)
        assertEquals(vpW - edge - 360, q.left)
    }

    @Test
    fun `卡片高度正好占满目标下方剩余空间：仍落在目标下方（按钮说明列表卡）`() {
        // 舞台 132..719，卡片高 = 视口 − 下边距 − (舞台底 + 间距)，一寸不多
        val cardH = vpH - edge - (719 + gap)
        val p = GuideGeometry.placeCard(vpW, vpH, 360, cardH, GuideRect(0, 132, 1000, 719), edge, gap)
        assertTrue(p.belowAnchor)
        assertEquals(719 + gap, p.top)
        assertTrue(p.top + cardH <= vpH - edge)
    }

    @Test
    fun `无目标：水平居中、落在约 62% 高度`() {
        val p = GuideGeometry.placeCard(vpW, vpH, 360, 300, null, edge, gap)
        assertEquals(320, p.left)
        assertEquals((vpH * 0.62f - 150f).toInt(), p.top)
        assertTrue(p.belowAnchor)
    }

    @Test
    fun `洞：外扩 pad 并钳进视口；太小不挖`() {
        assertEquals(GuideRect(0, 0, 14, 14), GuideGeometry.hole(GuideRect(0, 0, 10, 10), 4, vpW, vpH))
        assertEquals(
            GuideRect(986, 1986, 1000, 2000),
            GuideGeometry.hole(GuideRect(990, 1990, 1000, 2000), 4, vpW, vpH),
        )
        assertNull(GuideGeometry.hole(GuideRect(0, 0, 1, 1), 0, vpW, vpH))
        assertNull(GuideRect(0, 0, 10, 10).let { GuideGeometry.hole(it, 0, 0, 0) })
    }

    @Test
    fun `手指：默认在目标下方偏右朝上指；下方放不下翻到上方朝下指`() {
        val below = GuideGeometry.finger(GuideRect(400, 500, 600, 560), 40, vpW, vpH, 6)
        assertEquals(486, below.left)
        assertEquals(562, below.top)
        assertTrue(below.pointsUp)

        val above = GuideGeometry.finger(GuideRect(400, 1950, 600, 1990), 40, vpW, vpH, 6)
        assertEquals(1908, above.top)
        assertFalse(above.pointsUp)

        assertEquals(6, GuideGeometry.finger(GuideRect(10, 500, 30, 560), 40, vpW, vpH, 6).left)
        assertEquals(0, GuideGeometry.finger(GuideRect(0, 500, 10, 560), 40, vpW, vpH, 6).left)
    }
}
