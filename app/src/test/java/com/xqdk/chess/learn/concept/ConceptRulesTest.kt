package com.xqdk.chess.learn.concept

import com.xqdk.chess.gamelogic.Board
import com.xqdk.chess.gamelogic.Piece
import com.xqdk.chess.gamelogic.Position
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 概念标注器锚点测试（NNUE 概念探针的地面真值生成器——标签错了探针全错，
 * 每个概念用构造局面锁死判定边界）。坐标 canonical：红恒 y=9，黑将 (4,0)、
 * 红帅 (4,9)。【雷区】残局板先 clear() 再摆子。
 *
 * 【快照溯源】11 例锚点自研究仓 xiangqi-xai ConceptRulesTest.kt（commit 18c16bb）
 * 原样迁移（仅改包名）——产品仓快照与研究仓实现的逐值一致性由本文件锁死；
 * 全量 5210 局面对齐门槛留在研究仓 replicate_gate（研究数据不入公开仓）。
 */
class ConceptRulesTest {

    /** 摆子 DSL：vararg 三元组 (x, y, piece) */
    private fun boardOf(vararg pieces: Triple<Int, Int, Int>): Board {
        val b = Board().apply { clear() }
        for ((x, y, p) in pieces) b.setPieceByPosition(Position(x, y), p)
        return b
    }

    // ==== 将军 ====

    @Test
    fun `将军_红车照黑将_中间无遮挡`() {
        val b = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 0, Piece.BJIANG),
            Triple(4, 5, Piece.WJU),
        )
        assertTrue(ConceptRules.inCheck(b, redSide = false)) // 黑方被将军
        assertFalse(ConceptRules.inCheck(b, redSide = true))
    }

    @Test
    fun `将军_中间有子遮挡则不构成`() {
        val b = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 0, Piece.BJIANG),
            Triple(4, 5, Piece.WJU), Triple(4, 3, Piece.BSHI),
        )
        assertFalse(ConceptRules.inCheck(b, redSide = false))
    }

    // ==== 车牵制 ====

    @Test
    fun `牵制_车马将共线_绝对牵制`() {
        // 红车 (4,5) → 黑马 (4,3) → 黑将 (4,0)：马动开则车照将 = 绝对牵制
        val b = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 0, Piece.BJIANG),
            Triple(4, 5, Piece.WJU), Triple(4, 3, Piece.BMA),
        )
        val pins = ConceptRules.pinnedPieces(b, byRed = true)
        assertEquals(listOf(Position(4, 3)), pins)
    }

    @Test
    fun `牵制_后方价值更高_相对牵制`() {
        // 红车 (4,5) → 黑卒 (4,3) → 黑车 (4,1)：卒后方是更高价值车 = 相对牵制
        val b = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 0, Piece.BJIANG),
            Triple(4, 5, Piece.WJU), Triple(4, 3, Piece.BZU),
            Triple(4, 1, Piece.BJU),
        )
        assertEquals(listOf(Position(4, 3)), ConceptRules.pinnedPieces(b, byRed = true))
    }

    @Test
    fun `牵制_后方价值不高于前方则不构成`() {
        // 红车 → 黑车 → 黑卒：后方价值低，卒不构成被牵制
        val b = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 0, Piece.BJIANG),
            Triple(4, 5, Piece.WJU), Triple(4, 3, Piece.BJU),
            Triple(4, 1, Piece.BZU),
        )
        assertTrue(ConceptRules.pinnedPieces(b, byRed = true).isEmpty())
    }

    @Test
    fun `牵制_黑方发动视角对称`() {
        // 黑车 (4,4) → 红兵 (4,6) → 红帅 (4,9)：红兵被黑牵制
        val b = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 0, Piece.BJIANG),
            Triple(4, 4, Piece.BJU), Triple(4, 6, Piece.WBING),
        )
        assertEquals(listOf(Position(4, 6)), ConceptRules.pinnedPieces(b, byRed = false))
    }

    // ==== 捉双 ====

    @Test
    fun `捉双_车直进同线攻双`() {
        // 红车 (4,4) 直进 (4,6) 后，沿线同时攻击黑车 (2,6) 与黑马 (6,6)。
        // 黑将摆 (3,0) 避开 4 列：若将帅同列，攻击着法离列即触发照面送将过滤
        //（构造教训入注释——攻击检测含送将过滤的口径后果）
        val b = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 0, Piece.BJIANG),
            Triple(4, 4, Piece.WJU), Triple(2, 6, Piece.BJU), Triple(6, 6, Piece.BMA),
        )
        val forks = ConceptRules.forkMoves(b, redSide = true)
        assertEquals(1, forks.size)
        val (mv, targets) = forks[0]
        assertEquals(Position(4, 4), mv.fromPosition)
        assertEquals(Position(4, 6), mv.toPosition)
        assertEquals(2, targets.size)
    }

    @Test
    fun `捉双_低价值目标不计入`() {
        // 同局面把黑马换成黑卒：车攻"车+卒"只算 1 个高价值目标 → 非捉双
        val b = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 0, Piece.BJIANG),
            Triple(4, 4, Piece.WJU), Triple(2, 6, Piece.BJU), Triple(6, 6, Piece.BZU),
        )
        assertTrue(ConceptRules.forkMoves(b, redSide = true).isEmpty())
    }

    // ==== 困子 ====

    @Test
    fun `困子_窝心马四眼全堵`() {
        // 黑马 (4,2) 窝心：四马眼 (4,3)/(4,1)/(3,2)/(5,2) 全被占 → 零着法。
        // (4,1) 黑卒前进 (4,2) 被马挡=自然困子（未过河卒只能前进，规则语义正确）
        val b = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 0, Piece.BJIANG),
            Triple(4, 2, Piece.BMA),
            Triple(4, 3, Piece.BZU), Triple(4, 1, Piece.BZU),
            Triple(3, 2, Piece.BZU), Triple(5, 2, Piece.BZU),
        )
        val trapped = ConceptRules.trappedPieces(b, redSide = false)
        assertEquals(2, trapped.size)
        assertTrue(trapped.all { (it.x == 4 && (it.y == 1 || it.y == 2)) })
        // 红方无困子
        assertTrue(ConceptRules.trappedPieces(b, redSide = true).isEmpty())
    }

    @Test
    fun `困子_任一眼空则不构成`() {
        // 堵 (4,3) 卒、(4,1) 士、(5,2) 象，留 (3,2) 空 → 马经该眼可走 (2,3)/(2,1)
        // （士/象/将自身有着法，不误入困子——将帅恒排除）
        val b = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 0, Piece.BJIANG),
            Triple(4, 2, Piece.BMA),
            Triple(4, 3, Piece.BZU), Triple(4, 1, Piece.BSHI),
            Triple(5, 2, Piece.BXIANG),
        )
        assertTrue(ConceptRules.trappedPieces(b, redSide = false).isEmpty())
    }

    // ==== 价值表锚点 ====

    @Test
    fun `价值表_教学粗值`() {
        assertEquals(10000, ConceptRules.pieceValue(Piece.WSHUAI))
        assertEquals(900, ConceptRules.pieceValue(Piece.BJU))
        assertEquals(450, ConceptRules.pieceValue(Piece.WPAO))
        assertEquals(400, ConceptRules.pieceValue(Piece.BMA))
        assertEquals(100, ConceptRules.pieceValue(Piece.WBING))
        assertEquals(0, ConceptRules.pieceValue(Piece.EMPTY))
    }
}
