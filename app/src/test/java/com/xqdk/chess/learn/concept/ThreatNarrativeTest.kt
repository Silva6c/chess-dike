package com.xqdk.chess.learn.concept

import com.xqdk.chess.gamelogic.Board
import com.xqdk.chess.gamelogic.Piece
import com.xqdk.chess.gamelogic.Position
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 威胁叙事单源层纯 JVM 单测（2026-11-30 见招拆招提取）：
 * - threat = 学习模式威胁句的迁移体（subject 参数化，默认"皮卡鱼"锁既有文案）；
 * - interpretOpponentMove = 连线指导态回述新入口，八分支几何锚点逐条锁定。
 * 坐标系：x 0-8 列 / y 0-9 行，红底线 y9；UCCI 数字=9−y。
 */
class ThreatNarrativeTest {

    private fun boardOf(pieces: List<Triple<Int, Int, Int>>): Board =
        Board().apply { clear() }.also { b ->
            pieces.forEach { (x, y, p) -> b.setPieceByPosition(Position(x, y), p) }
        }

    // ==================== threat（未来预告） ====================

    @Test
    fun `threat_默认主语皮卡鱼_吃无根子`() {
        // 红车 (4,7) 无根（黑车 (4,0) 同列攻击，红帅 (4,9) 只护 (4,8)）
        val b = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 7, Piece.WJU),
            Triple(4, 0, Piece.BJU), Triple(3, 0, Piece.BJIANG)))
        assertEquals("皮卡鱼接下来吃你的车", ThreatNarrative.threat(b, listOf("e9e2"), true))
    }

    @Test
    fun `threat_主语参数化_对方`() {
        val b = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 7, Piece.WJU),
            Triple(4, 0, Piece.BJU), Triple(3, 0, Piece.BJIANG)))
        assertEquals("对方接下来吃你的车",
            ThreatNarrative.threat(b, listOf("e9e2"), true, subject = ThreatNarrative.SUBJECT_OPPONENT))
    }

    @Test
    fun `threat_主语参数化_将军`() {
        // 黑车应着 (4,5)→(4,8) 后相邻直攻红帅 (4,9)
        val b = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 5, Piece.BJU), Triple(3, 0, Piece.BJIANG)))
        assertEquals("对方接下来将军",
            ThreatNarrative.threat(b, listOf("e4e1"), true, subject = ThreatNarrative.SUBJECT_OPPONENT))
    }

    // ==================== interpretOpponentMove（回述） ====================

    @Test
    fun `回述_吃无根子_白吃真损失`() {
        // before：黑车 (4,0) 瞄红车 (4,7)（无根）；after：黑车已吃 (4,7)
        val before = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 7, Piece.WJU),
            Triple(4, 0, Piece.BJU), Triple(3, 0, Piece.BJIANG)))
        val after = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 7, Piece.BJU), Triple(3, 0, Piece.BJIANG)))
        assertEquals("对方吃掉了你的车",
            ThreatNarrative.interpretOpponentMove(before, after, "e9e2", true))
    }

    @Test
    fun `回述_将军_普通车将军`() {
        val before = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 5, Piece.BJU), Triple(3, 0, Piece.BJIANG)))
        val after = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 8, Piece.BJU), Triple(3, 0, Piece.BJIANG)))
        assertEquals("对方将军",
            ThreatNarrative.interpretOpponentMove(before, after, "e4e1", true))
    }

    @Test
    fun `回述_炮形专名_马后炮跳马作架成形`() {
        // before：炮 (4,3) 与帅 (4,9) 零屏（非将军）；黑马 (3,6) 跳 (4,8) 作架
        val before = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 3, Piece.BPAO),
            Triple(3, 6, Piece.BMA), Triple(3, 0, Piece.BJIANG)))
        val after = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 3, Piece.BPAO),
            Triple(4, 8, Piece.BMA), Triple(3, 0, Piece.BJIANG)))
        assertEquals("对方摆出马后炮",
            ThreatNarrative.interpretOpponentMove(before, after, "d3e1", true))
    }

    @Test
    fun `回述_捉双_车攻高价值双目标`() {
        // 黑车 (2,3)→(2,6)：纵向攻红车 (2,8)，横向攻红炮 (6,6)（攻击=每方向第一个子）
        val before = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(2, 8, Piece.WJU), Triple(6, 6, Piece.WPAO),
            Triple(2, 3, Piece.BJU), Triple(3, 0, Piece.BJIANG)))
        val after = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(2, 8, Piece.WJU), Triple(6, 6, Piece.WPAO),
            Triple(2, 6, Piece.BJU), Triple(3, 0, Piece.BJIANG)))
        assertEquals("对方捉双",
            ThreatNarrative.interpretOpponentMove(before, after, "c6c3", true))
    }

    @Test
    fun `回述_招式棋形_卧槽马走前起点非形位`() {
        // 黑马 (4,6)→(2,7)（黑方卧槽位，攻红宫角非帅位——无将军）
        val before = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 6, Piece.BMA), Triple(3, 0, Piece.BJIANG)))
        val after = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(2, 7, Piece.BMA), Triple(3, 0, Piece.BJIANG)))
        assertEquals("对方摆出卧槽马",
            ThreatNarrative.interpretOpponentMove(before, after, "e3c2", true))
    }

    @Test
    fun `回述_空头炮_零屏差量成立`() {
        // 黑炮 (2,6)→(4,6)：走前不同线，走后与帅 (4,9) 同列零屏（打不到将非将军）
        val before = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(2, 6, Piece.BPAO), Triple(3, 0, Piece.BJIANG)))
        val after = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 6, Piece.BPAO), Triple(3, 0, Piece.BJIANG)))
        assertEquals("对方摆出空头炮",
            ThreatNarrative.interpretOpponentMove(before, after, "c3e3", true))
    }

    @Test
    fun `回述_炮瞄_隔架瞄准车`() {
        // 黑炮 (2,6)→(4,6)：走后隔红兵 (4,7) 瞄红车 (4,8)（兵车帅同列多屏非将军非空头炮）
        val before = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 7, Piece.WBING), Triple(4, 8, Piece.WJU),
            Triple(2, 6, Piece.BPAO), Triple(3, 0, Piece.BJIANG)))
        val after = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 7, Piece.WBING), Triple(4, 8, Piece.WJU),
            Triple(4, 6, Piece.BPAO), Triple(3, 0, Piece.BJIANG)))
        assertEquals("对方只是瞄准车",
            ThreatNarrative.interpretOpponentMove(before, after, "c3e3", true))
    }

    @Test
    fun `回述_平淡着法_象走田字无威胁`() {
        // 黑象 (2,0)→(4,2)：无吃子/将军/捉双/棋形/空头炮/炮瞄 → null（平淡由调用方定）
        val before = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(2, 0, Piece.BXIANG), Triple(3, 0, Piece.BJIANG)))
        val after = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 2, Piece.BXIANG), Triple(3, 0, Piece.BJIANG)))
        assertNull(ThreatNarrative.interpretOpponentMove(before, after, "b9e7", true))
    }

    @Test
    fun `回述_走前已成空头炮不重报`() {
        // before 已零屏同线（空头炮成立中），炮同线挪步仍成立 → 差量空 → null
        val before = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 6, Piece.BPAO), Triple(3, 0, Piece.BJIANG)))
        val after = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 5, Piece.BPAO), Triple(3, 0, Piece.BJIANG)))
        assertNull(ThreatNarrative.interpretOpponentMove(before, after, "e3e4", true))
    }

    @Test
    fun `回述_起点无子不发明`() {
        // 起点空盘（解析出坐标但无子）→ null（绝不发明文案）
        val before = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 0, Piece.BJIANG)))
        val after = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 0, Piece.BJIANG)))
        assertNull(ThreatNarrative.interpretOpponentMove(before, after, "e9e2", true))
    }

    // ==================== v2 扩源分支（2026-12-01 三合一） ====================

    @Test
    fun `回述_十形差量_对方马入窝心`() {
        // 黑马 (3,2)→(4,1)：走后马占黑方宫心（y1=mir(8, false)），走前不在
        // UCCI：from=d7（x3,y2→"d"+9-2），to=e8（x4,y1→"e"+9-1）
        val before = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 2, Piece.BMA), Triple(3, 0, Piece.BJIANG)))
        val after = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 1, Piece.BMA), Triple(3, 0, Piece.BJIANG)))
        assertEquals("对方马入窝心",
            ThreatNarrative.interpretOpponentMove(before, after, "d7e8", true))
    }

    @Test
    fun `回述_十形差量_对方兵已过河`() {
        // 黑卒 (4,4)→(4,5)：过河（myRed=true 时黑卒过河=y≥5）
        val before = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 4, Piece.BZU), Triple(3, 0, Piece.BJIANG)))
        val after = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 5, Piece.BZU), Triple(3, 0, Piece.BJIANG)))
        assertEquals("对方兵已过河",
            ThreatNarrative.interpretOpponentMove(before, after, "e5e4", true))
    }

    @Test
    fun `回述_十形不重报_走前已在场`() {
        // 黑卒走前已过河（y5），平移不出新形态 → 差量空 → null（平淡由调用方定）
        val before = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 5, Piece.BZU), Triple(3, 0, Piece.BJIANG)))
        val after = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 5, Piece.BZU), Triple(3, 0, Piece.BJIANG)))
        assertNull(ThreatNarrative.interpretOpponentMove(before, after, "e4d4", true))
    }

    @Test
    fun `回述_花心士不带极性不设句`() {
        // 黑士 (3,1)→(4,2)（黑方宫心 y1=mir(8)？——士居宫心是 (4,8) 镜像即黑 (4,1)；
        // 走到 (4,2) 非宫心。改：士从 (3,2) 进宫心 (4,1)）→ ADVISOR_CENTER 差量
        // 被排除（状态句不带极性拍板，对方侧同生效）→ null
        val before = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 2, Piece.BSHI), Triple(3, 0, Piece.BJIANG)))
        val after = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 1, Piece.BSHI), Triple(3, 0, Piece.BJIANG)))
        assertNull(ThreatNarrative.interpretOpponentMove(before, after, "d3e8", true))
    }

    @Test
    fun `回述_肋车_占我方肋道宫区`() {
        // 黑车 (5,8)→(3,7)：走后占红方肋道（x=3）且深入红宫区（myRed=true 时
        // 红宫区 y≥7）——UCCI：from=f1（x5,y8→"f"+9-8），to=d2（x3,y7→"d"+9-7）
        val before = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(5, 8, Piece.BJU), Triple(3, 0, Piece.BJIANG)))
        val after = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 7, Piece.BJU), Triple(3, 0, Piece.BJIANG)))
        assertEquals("对方车占肋道",
            ThreatNarrative.interpretOpponentMove(before, after, "f1d2", true))
    }

    @Test
    fun `回述_肋车_肋道不深宫不报`() {
        // 黑车 (3,5)→(3,4)：x=3 肋道但 y4 未深入红宫区（y≥7）→ null
        val before = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 5, Piece.BJU), Triple(3, 0, Piece.BJIANG)))
        val after = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 4, Piece.BJU), Triple(3, 0, Piece.BJIANG)))
        assertNull(ThreatNarrative.interpretOpponentMove(before, after, "d4d5", true))
    }

    @Test
    fun `回述_威胁分支优先于十形_将军不吃十形`() {
        // 黑车 (4,5)→(4,8) 将军（走后照红帅）；同手落点车也在红宫区肋道（x=4 非
        // 肋道）——验证将军分支优先；同时落点车占 (4,8) 不在肋道 x∈{3,5}
        val before = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 5, Piece.BJU), Triple(3, 0, Piece.BJIANG)))
        val after = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 8, Piece.BJU), Triple(3, 0, Piece.BJIANG)))
        assertEquals("对方将军",
            ThreatNarrative.interpretOpponentMove(before, after, "e4e1", true))
    }
}
