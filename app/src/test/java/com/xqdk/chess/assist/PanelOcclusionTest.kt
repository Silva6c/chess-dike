package com.xqdk.chess.assist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 遮挡黄字几何判据回归锁（2026-11-20 误报根治，移植 Cabinet d5cc48ad 口径）：
 * 相交面积/面板面积 ≥1/4 才算挡——旧"任意 1px 相交即报"判据的擦边误报由本组
 * 用例锁死不再回退；未知棋盘框/帧尺寸非法一律静默。
 */
class PanelOcclusionTest {

    /**
     * 帧尺寸 1080×2280，棋盘外接框 = (40,640)-(1040,1740)（宽 1000、高 1100 px）。
     * 面板与 cabinet 同级：本样例沿用 392×197dp ≈ 1078×542px（440dpi），面积
     * 584276 px²；现面板标准档为 392×222dp、显示大小档可缩放，阈值算法与尺寸无关。
     * 面板置于棋盘底边上方压入：相交高 h = 1740 - panelY，相交宽恒 1000（面板
     * 右缘 1118 超出棋盘右缘 1040 被截断），占比 = 1000h/584276。
     */
    private fun grid() = BoardGrid.fromPxCorners(40.0, 640.0, 1040.0, 1740.0, 1080, 2280)
    private val pw = 1078
    private val ph = 542

    @Test
    fun `不相交_返回false`() {
        // 面板底边恰贴棋盘底边之上的空档：py1 == 棋盘顶边，零面积相交
        assertFalse(BoardGrid.panelOccludesBoard(100, 0, pw, 640, grid(), 1080, 2280))
    }

    @Test
    fun `擦边_占比不足四分之一_不报`() {
        // 压入 100px：100×1000/584276 ≈ 17.1% <1/4
        assertFalse(BoardGrid.panelOccludesBoard(40, 1740 - 100, pw, ph, grid(), 1080, 2280))
    }

    @Test
    fun `真压住_占比超过四分之一_报`() {
        // 压入 300px：300×1000/584276 ≈ 51.3% ≥1/4
        assertTrue(BoardGrid.panelOccludesBoard(40, 1740 - 300, pw, ph, grid(), 1080, 2280))
    }

    @Test
    fun `面板完全在棋盘内_全占_报`() {
        // 面板整块落在棋盘中央
        assertTrue(BoardGrid.panelOccludesBoard(300, 1000, pw, ph, grid(), 1080, 2280))
    }

    @Test
    fun `棋盘框未知或帧尺寸非法_静默不报`() {
        assertFalse(BoardGrid.panelOccludesBoard(40, 640, pw, ph, null, 1080, 2280))
        assertFalse(BoardGrid.panelOccludesBoard(40, 640, pw, ph, grid(), 0, 2280))
        assertFalse(BoardGrid.panelOccludesBoard(40, 640, pw, ph, grid(), 1080, 0))
    }

    @Test
    fun `面板未attach或空尺寸_静默不报`() {
        assertFalse(BoardGrid.panelOccludesBoard(40, 640, 0, ph, grid(), 1080, 2280))
        assertFalse(BoardGrid.panelOccludesBoard(40, 640, pw, 0, grid(), 1080, 2280))
    }

    /** 阈值语义锚定：1/4 面积对应精确相交高 146.069px——round 后 146（占比
     *  24.99%）恰低于阈值不报，147（25.16%）过线报，锚定 ≥ 判据 */
    @Test
    fun `阈值锚定_恰四分之一为界`() {
        val h = Math.round(0.25 * pw * ph / 1000.0)
        assertEquals(146L, h)
        assertFalse(BoardGrid.panelOccludesBoard(40, 1740 - h.toInt(), pw, ph, grid(), 1080, 2280))
        assertTrue(BoardGrid.panelOccludesBoard(40, 1740 - (h.toInt() + 1), pw, ph, grid(), 1080, 2280))
    }
}
