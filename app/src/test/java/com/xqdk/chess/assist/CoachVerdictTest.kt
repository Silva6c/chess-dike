package com.xqdk.chess.assist

import com.xqdk.chess.assist.ScreenAssistService.Companion.coachIsBadMove
import com.xqdk.chess.assist.ScreenAssistService.Companion.coachPlainAllowed
import com.xqdk.chess.assist.ScreenAssistService.Companion.coachQualityGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 见招拆招教练窗批评口径单测（2026-11-30）：
 * - **口径同源断言**：批评线锚点 80cp/温度 350 与学习模式
 *   LearnGameController.Companion.GOOD_LOSS_CP 常量同值（2026-11-22 胜率损失
 *   曲线口径），漂移即红灯；
 * - mate 四分支（哨兵不进差分）：我方杀局不批 / 被杀局不批 / 丢杀看让穿 / 曲线裁决；
 * - 质量闸门（interrupted + 深度容差）：挡闪电/三连击打断的浅搜噪声；
 * - 平淡句分数门槛（劣化 <0.3 兵才说话）。
 * 全部直测伴生对象纯函数（无 Android 依赖，纯 JVM）。
 */
class CoachVerdictTest {

    // ==================== 口径同源（与学习模式 2026-11-22 曲线对齐） ====================

    @Test
    fun `批评线锚点与学习模式GOOD_LOSS_CP同值`() {
        // 复述常量字面值断双锚：学习模式是授权源，教练窗是消费侧——源改值时
        // 本例红灯提醒同步评估（同源≠共享实例，注释契约锁字面值）。
        // 注意边界语义=严格大于（学习模式"下降 > GOOD_WIN_DROP 即坏棋"同式）：
        // 恰好 −80cp 时损失=线本身不触线，−81 起判批评
        assertEquals(80, com.xqdk.chess.learn.LearnGameController.Companion.GOOD_LOSS_CP)
        assertFalse(coachIsBadMove(0, null, -80, null))
        assertTrue(coachIsBadMove(0, null, -81, null))
    }

    @Test
    fun `均势小幅损失不批评`() {
        // 每手天然损失底噪 ≈ tempo 0.2~0.3 兵 + 深度噪声（学习模式 GOOD_LOSS_CP
        // 注释同源）：30cp 深度波动、45cp 稳健档内的损失均不触线
        assertFalse(coachIsBadMove(0, null, -30, null))
        assertFalse(coachIsBadMove(0, null, -45, null))
        assertFalse(coachIsBadMove(0, null, -79, null))
    }

    @Test
    fun `胜率曲线在劣势局自然收紧`() {
        // 基线 −600cp（中度劣势）：同样丢 0.8 兵相对代价变小 → 曲线收紧不批评
        // （学习模式曲线性质注释：基线 −600 时约 ≥1.9 兵才纠——数值实测
        // 180cp 仍在线内、190cp 起触线）
        assertFalse(coachIsBadMove(-600, null, -680, null))
        assertFalse(coachIsBadMove(-600, null, -780, null))
        // 丢约 2 兵（190cp+）才触线
        assertTrue(coachIsBadMove(-600, null, -790, null))
        assertTrue(coachIsBadMove(-600, null, -800, null))
    }

    @Test
    fun `濒死局无下降空间自动放行`() {
        // 基线胜率已低于拦截线（约 ≤−9.8 兵）：任何损失无下降空间 → 不批（只陪伴）
        assertFalse(coachIsBadMove(-1200, null, -1400, null))
        assertFalse(coachIsBadMove(-1500, null, -2000, null))
    }

    // ==================== mate 四分支（哨兵不进差分） ====================

    @Test
    fun `我方杀局不批评`() {
        // ourMate>0：我方有杀，丢多少子都是战术弃子 → 永不批
        assertFalse(coachIsBadMove(300, null, -500, 3))
        assertFalse(coachIsBadMove(0, null, 1000, 1))
    }

    @Test
    fun `被杀局不批评`() {
        // baselineMate<0：基线时已被将杀，死局无损失可言 → 永不批
        assertFalse(coachIsBadMove(0, -2, -1500, null))
        assertFalse(coachIsBadMove(300, -5, -2000, -3))
    }

    @Test
    fun `丢杀看是否让穿负零点八兵`() {
        // baselineMate>0（我方基线有杀）：走亏后杀局丢失，按 −80cp 让穿门槛裁决
        // 分数行语义：基线 mate 行 redScoreCp 恒 0（parseInfo 归零雷区），
        // 丢杀后 myCp < −80 → 批评
        assertTrue(coachIsBadMove(0, 2, -100, null))
        assertTrue(coachIsBadMove(0, 1, -1500, null))
        // 防守后保住优势（−80cp 线上）：不批
        assertFalse(coachIsBadMove(0, 2, -79, null))
        assertFalse(coachIsBadMove(0, 2, 0, null))
    }

    @Test
    fun `我方新杀覆盖被杀基线不批评`() {
        // 分支顺序契约：ourMate>0 优先于 baselineMate<0（组合态按第一分支放行——
        // 我方找到杀局永远是好消息，哪怕基线时被判被杀）
        assertFalse(coachIsBadMove(0, -2, 0, 1))
    }

    // ==================== 质量闸门（interrupted + 深度容差） ====================

    @Test
    fun `打断的浅结果不得裁决`() {
        // 闪电出着/对方秒落子打断预案搜索：interrupted=true 一票否决，
        // 无论深度看起来多深（红队审查：打断时 depth 字段仍在爬升、分数未收敛）
        assertFalse(coachQualityGate(interrupted = true, lineDepth = 24, baselineDepth = 20))
        assertFalse(coachQualityGate(interrupted = true, lineDepth = 40, baselineDepth = 20))
    }

    @Test
    fun `完整结果深度容差两层`() {
        // 深度制逐层收敛的正常波动：P2 比基准浅 ≤2 层放行
        assertTrue(coachQualityGate(interrupted = false, lineDepth = 20, baselineDepth = 20))
        assertTrue(coachQualityGate(interrupted = false, lineDepth = 18, baselineDepth = 20))
        // 浅 ≥3 层 = 浅搜噪声（引擎没收敛到基准水准）：拒绝裁决
        assertFalse(coachQualityGate(interrupted = false, lineDepth = 17, baselineDepth = 20))
        assertFalse(coachQualityGate(interrupted = false, lineDepth = 8, baselineDepth = 20))
    }

    // ==================== 平淡句分数门槛 ====================

    @Test
    fun `平淡句门槛零点三兵`() {
        // 对方着后我方分较基准劣化 <0.3 兵：允许说平淡句
        assertTrue(coachPlainAllowed(0, -10))
        assertTrue(coachPlainAllowed(0, -29))
        assertTrue(coachPlainAllowed(100, 90))
        // 劣化 ≥0.3 兵：主面板优势行已暴跌，说平淡句互相打脸 → 静默
        assertFalse(coachPlainAllowed(0, -30))
        assertFalse(coachPlainAllowed(50, -200))
    }
}
