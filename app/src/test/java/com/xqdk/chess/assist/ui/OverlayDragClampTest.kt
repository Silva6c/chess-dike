package com.xqdk.chess.assist.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 悬浮窗拖动钳制纯函数单测（2026-12-01 横向拖动失效修复）：
 * - clampX 与 clampY 同口径——四向均允许贴边停靠，任一方向保留 PARK_KEEP_DP
 *   可见条可抓回；
 * - **回归锁定**：面板宽≈屏宽（392dp 面板在 440dpi 屏上实测 ~1084px vs 1080px）
 *   时，旧"左右全留屏内"口径 `coerceIn(0, max(0, availW-width))` 退化为 0 宽
 *   区间→横移范围 0（用户实测"不能左右移动"）；新口径区间 = 宽+屏宽-2×keep，
 *   横向可拖出贴边。
 * 数值口径：440dpi → density 2.75，48dp keep = 132px。
 */
class OverlayDragClampTest {

    private val keep132 = (48 * 2.75f).toInt() // 132px

    @Test
    fun `横向_宽≈屏宽时仍可左右拖出`() {
        val availW = 1080
        val width = 1084 // 392dp 面板在 440dpi 屏上的实测上限（比屏宽 4px）
        // 旧口径等效断言：区间塌缩为 0 → 任何 x 都归一为 0（复现 bug 的前提）
        // 新口径：左可挂出（右缘留 keep），右可挂出（左缘留 keep）
        val lo = keep132 - width // -952
        val hi = availW - keep132 // 948
        assertEquals(lo, OverlayPanelView.clampX(-9999, width, availW, keep132))
        assertEquals(hi, OverlayPanelView.clampX(9999, width, availW, keep132))
        // 中间值不被吞：向左拖 100px 生效
        assertEquals(-100, OverlayPanelView.clampX(-100, width, availW, keep132))
    }

    @Test
    fun `横向_窗口窄于屏宽时也允许贴边`() {
        val width = 600
        val availW = 1080
        // 左贴边：右缘停在 keep132（左侧可见 132px）
        assertEquals(-468, OverlayPanelView.clampX(-5000, width, availW, keep132))
        // 右贴边：左缘停在 availW-keep（右侧可见 132px）
        assertEquals(948, OverlayPanelView.clampX(5000, width, availW, keep132))
    }

    @Test
    fun `横向_keep不小于宽时退化为全留屏内`() {
        // 退化保护：coerceIn 区间不倒置（旧实现的抛异常风险，clampY 同款守卫）
        assertEquals(0, OverlayPanelView.clampX(-50, 100, 1080, keep132))
        assertEquals(948, OverlayPanelView.clampX(9999, 100, 1080, keep132))
    }

    @Test
    fun `纵向_口径未回归_贴边保留可抓取条`() {
        val height = 610
        val availH = 2280
        assertEquals(keep132 - height, OverlayPanelView.clampY(-9999, height, availH, keep132))
        assertEquals(availH - keep132, OverlayPanelView.clampY(9999, height, availH, keep132))
    }
}
