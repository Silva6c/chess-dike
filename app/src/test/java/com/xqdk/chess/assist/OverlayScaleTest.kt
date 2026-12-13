/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess.assist

import android.view.View
import com.xqdk.chess.assist.ui.OverlayCoachView
import com.xqdk.chess.assist.ui.OverlayPanelView
import com.xqdk.chess.assist.ui.OverlayScalable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.math.ceil

/**
 * 悬浮窗显示大小档回归锁（#20，2026-12-13）：
 * - 两窗标准档保持自然尺寸；紧凑/迷你档的测量值 = ceil(子根自然尺寸 × 档位系数)；
 * - 子根 pivot 固定左上、scaleX/Y 跟随档位（视觉左上角不漂移）；
 * - 窗口仍是 WRAP_CONTENT，拖动钳制/遮挡判定读到的 width/height 即可视尺寸。
 * - 裁边回归（2026-12-13 用户实测）：窗口可用宽高小于"自然尺寸×档位系数"时，
 *   内容必须整体等比收缩收进窗口（子根可视尺寸 ≤ 窗口），且测量状态带
 *   MEASURED_STATE_TOO_SMALL 提示系统放弃窄试测。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w440dp-h920dp-440dpi")
class OverlayScaleTest {

    private fun measureNatural(view: View): Pair<Int, Int> {
        (view as OverlayScalable).contentScale = 1f
        view.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        return view.measuredWidth to view.measuredHeight
    }

    private fun assertScale(panel: View, factor: Float) {
        val (naturalW, naturalH) = measureNatural(panel)
        (panel as OverlayScalable).contentScale = factor
        panel.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        val child = (panel as android.view.ViewGroup).getChildAt(0)
        assertEquals(ceil(naturalW * factor).toInt(), panel.measuredWidth)
        assertEquals(ceil(naturalH * factor).toInt(), panel.measuredHeight)
        assertEquals(factor, child.scaleX, 0.0001f)
        assertEquals(factor, child.scaleY, 0.0001f)
        assertEquals(0f, child.pivotX, 0.0001f)
        assertEquals(0f, child.pivotY, 0.0001f)
    }

    @Test
    fun panelCompactAndMiniShrinkMeasuredFrame() {
        val ctx = RuntimeEnvironment.getApplication()
        val panel = OverlayPanelView(ctx)
        assertScale(panel, 0.85f)
        assertScale(panel, 0.70f)
    }

    @Test
    fun coachCompactAndMiniShrinkMeasuredFrame() {
        val ctx = RuntimeEnvironment.getApplication()
        val coach = OverlayCoachView(ctx)
        assertScale(coach, 0.85f)
        assertScale(coach, 0.70f)
    }

    @Test
    fun standardFactorKeepsNaturalFrame() {
        val ctx = RuntimeEnvironment.getApplication()
        val panel = OverlayPanelView(ctx)
        val (naturalW, naturalH) = measureNatural(panel)
        panel.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        assertEquals(naturalW, panel.measuredWidth)
        assertEquals(naturalH, panel.measuredHeight)
    }

    @Test
    fun contentScaleIsClampedToSafeRange() {
        val ctx = RuntimeEnvironment.getApplication()
        val panel = OverlayPanelView(ctx)
        panel.contentScale = 0.1f
        assertEquals(0.5f, panel.contentScale, 0.0001f)
        panel.contentScale = 1.5f
        assertEquals(1.0f, panel.contentScale, 0.0001f)
    }

    /**
     * 裁边回归（2026-12-13 用户实测"会出现裁边现象，不是单纯的等比例缩小"）：
     * 窗口宽度上限比"自然宽×档位系数"小时（如标准档 392dp 面板落在更窄的可用宽度），
     * 内容必须整体等比收缩收进窗口（子根可视宽 = 自然宽×实际缩放 ≤ 测量宽），
     * 且测量状态带 MEASURED_STATE_TOO_SMALL 让系统放弃窄试测。
     */
    @Test
    fun narrowWindowShrinksContentProportionallyInsteadOfClipping() {
        val ctx = RuntimeEnvironment.getApplication()
        val panel = OverlayPanelView(ctx)
        val (naturalW, _) = measureNatural(panel)
        panel.contentScale = 1f
        val availW = naturalW - 120 // 模拟窗口可用宽小于面板自然宽
        panel.measure(
            View.MeasureSpec.makeMeasureSpec(availW, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        assertEquals("窗口宽度必须被采用", availW, panel.measuredWidth)
        assertTrue(
            "内容放不下必须回报 TOO_SMALL",
            (panel.measuredWidthAndState and View.MEASURED_STATE_TOO_SMALL) != 0,
        )
        val child = (panel as android.view.ViewGroup).getChildAt(0)
        val visibleW = child.measuredWidth * child.scaleX
        assertTrue(
            "可视宽 $visibleW 必须收进窗口 $availW（裁边回归）",
            visibleW <= availW + 0.01f,
        )
        assertEquals(
            availW.toFloat() / naturalW, child.scaleX, 0.0001f,
        )
    }

    @Test
    fun coachNarrowWindowAlsoShrinksProportionally() {
        val ctx = RuntimeEnvironment.getApplication()
        val coach = OverlayCoachView(ctx)
        val (naturalW, naturalH) = measureNatural(coach)
        coach.contentScale = 1f
        val availW = naturalW - 80
        coach.measure(
            View.MeasureSpec.makeMeasureSpec(availW, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(naturalH, View.MeasureSpec.AT_MOST),
        )
        val child = (coach as android.view.ViewGroup).getChildAt(0)
        assertTrue(child.measuredWidth * child.scaleX <= availW + 0.01f)
    }
}
