package com.xqdk.chess.learn.concept

import com.xqdk.chess.gamelogic.Board
import com.xqdk.chess.gamelogic.Piece
import com.xqdk.chess.gamelogic.Position
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 位置形态族判定纯 JVM 单测（2026-11-28 研究仓 J-Q/S/G/F 系列授权消费）：
 * 九形态几何锚点逐形锁定 + 黑方 y 镜像 + 非形态位否定。
 * 坐标系：x 0-8 列 / y 0-9 行，红底线 y9；判据数字见映射表（量级不上屏）。
 */
class PositionPatternsTest {

    private fun boardOf(pieces: List<Triple<Int, Int, Int>>): Board =
        Board().apply { clear() }.also { b ->
            pieces.forEach { (x, y, p) -> b.setPieceByPosition(Position(x, y), p) }
        }

    private fun has(b: Board, myRed: Boolean, p: PositionPatterns.Pattern): Boolean =
        p in PositionPatterns.activePatterns(b, myRed)

    @Test
    fun `边马_马在边线成立_中线不成立`() {
        val b = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(0, 7, Piece.WMA), Triple(4, 0, Piece.BJIANG)))
        assertTrue(has(b, true, PositionPatterns.Pattern.HORSE_EDGE))
        // 非边线马：把边马移到 (1,7)
        val b2 = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(1, 7, Piece.WMA), Triple(4, 0, Piece.BJIANG)))
        assertFalse(has(b2, true, PositionPatterns.Pattern.HORSE_EDGE))
    }

    @Test
    fun `高将_帅离底线成立_底线不成立_黑方镜像`() {
        // 红帅 (4,9) 底线 → 无；前出 (4,8) → 有
        val bottom = boardOf(listOf(Triple(4, 9, Piece.WSHUAI), Triple(4, 0, Piece.BJIANG)))
        assertFalse(has(bottom, true, PositionPatterns.Pattern.KING_FORWARD))
        val forward = boardOf(listOf(Triple(4, 8, Piece.WSHUAI), Triple(4, 0, Piece.BJIANG)))
        assertTrue(has(forward, true, PositionPatterns.Pattern.KING_FORWARD))
        // 黑方镜像（myRed=false）：黑将 (4,0) 底线无、(4,1) 前出有
        val bBlack = boardOf(listOf(Triple(4, 9, Piece.WSHUAI), Triple(4, 1, Piece.BJIANG)))
        assertTrue(has(bBlack, false, PositionPatterns.Pattern.KING_FORWARD))
    }

    @Test
    fun `空头炮_零屏同线成立_有屏或异列不成立`() {
        // 红炮 (4,7) 与黑将 (4,0) 同列且中间全空 → 空头炮
        val b = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 7, Piece.WPAO), Triple(4, 0, Piece.BJIANG)))
        assertTrue(has(b, true, PositionPatterns.Pattern.ZERO_SCREEN))
        // 中间加一子（有屏=将军域，非零屏形态）
        val b2 = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 7, Piece.WPAO),
            Triple(4, 5, Piece.BSHI), Triple(4, 0, Piece.BJIANG)))
        assertFalse(has(b2, true, PositionPatterns.Pattern.ZERO_SCREEN))
        // 异列：黑将 (3,0)
        val b3 = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 7, Piece.WPAO), Triple(3, 0, Piece.BJIANG)))
        assertFalse(has(b3, true, PositionPatterns.Pattern.ZERO_SCREEN))
    }

    @Test
    fun `窝心车_宫心成立_宫内非宫心不成立_黑方镜像`() {
        val b = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 8, Piece.WJU), Triple(4, 0, Piece.BJIANG)))
        assertTrue(has(b, true, PositionPatterns.Pattern.ROOK_CENTER))
        val b2 = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 7, Piece.WJU), Triple(4, 0, Piece.BJIANG)))
        assertFalse(has(b2, true, PositionPatterns.Pattern.ROOK_CENTER))
        // 黑方镜像：黑车 (4,1)=黑宫心
        val b3 = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 1, Piece.BJU), Triple(4, 0, Piece.BJIANG)))
        assertTrue(has(b3, false, PositionPatterns.Pattern.ROOK_CENTER))
    }

    @Test
    fun `花心士_宫心士成立_底士不成立`() {
        val b = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 8, Piece.WSHI), Triple(4, 0, Piece.BJIANG)))
        assertTrue(has(b, true, PositionPatterns.Pattern.ADVISOR_CENTER))
        val b2 = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 9, Piece.WSHI), Triple(4, 0, Piece.BJIANG)))
        assertFalse(has(b2, true, PositionPatterns.Pattern.ADVISOR_CENTER))
    }

    @Test
    fun `羊角士_双士前角成立_单士不成形`() {
        val b = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 7, Piece.WSHI), Triple(5, 7, Piece.WSHI),
            Triple(4, 0, Piece.BJIANG)))
        assertTrue(has(b, true, PositionPatterns.Pattern.GOAT_ADVISORS))
        // 单士前角+另一士宫心 → 编队不成立
        val b2 = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 7, Piece.WSHI), Triple(4, 8, Piece.WSHI),
            Triple(4, 0, Piece.BJIANG)))
        assertFalse(has(b2, true, PositionPatterns.Pattern.GOAT_ADVISORS))
    }

    @Test
    fun `沉底炮_对方底线成立_次线不成立`() {
        // 红炮 (4,0)=黑底线；黑将异列 (3,2) 防止零屏混淆
        val b = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 0, Piece.WPAO), Triple(3, 2, Piece.BJIANG)))
        assertTrue(has(b, true, PositionPatterns.Pattern.CANNON_BOTTOM))
        val b2 = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 1, Piece.WPAO), Triple(3, 2, Piece.BJIANG)))
        assertFalse(has(b2, true, PositionPatterns.Pattern.CANNON_BOTTOM))
    }

    @Test
    fun `过河兵_宫区深入九宫_边翼列不深入`() {
        // 兵 (4,3)：过河但未进宫（y=3）→ 只有 PAWN_CROSSED
        val b = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 3, Piece.WBING), Triple(4, 0, Piece.BJIANG)))
        assertTrue(has(b, true, PositionPatterns.Pattern.PAWN_CROSSED))
        assertFalse(has(b, true, PositionPatterns.Pattern.PAWN_PALACE))
        // 兵 (4,2)：过河+宫区宫内列 → 两形态在场
        val b2 = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 2, Piece.WBING), Triple(3, 0, Piece.BJIANG)))
        assertTrue(has(b2, true, PositionPatterns.Pattern.PAWN_CROSSED))
        assertTrue(has(b2, true, PositionPatterns.Pattern.PAWN_PALACE))
        // 未过河 (4,5) → 无；过河边翼列 (0,1) → 过河无九宫
        val b3 = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 5, Piece.WBING), Triple(4, 0, Piece.BJIANG)))
        assertFalse(has(b3, true, PositionPatterns.Pattern.PAWN_CROSSED))
        val b4 = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(0, 1, Piece.WBING), Triple(4, 0, Piece.BJIANG)))
        assertTrue(has(b4, true, PositionPatterns.Pattern.PAWN_CROSSED))
        assertFalse(has(b4, true, PositionPatterns.Pattern.PAWN_PALACE))
    }

    @Test
    fun `黑方镜像_过河卒与窝心车`() {
        // myRed=false 视角：黑卒 (4,5)=过河线（镜像 y≥5）、黑车 (4,1)=黑宫心
        val b = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 5, Piece.BZU),
            Triple(4, 1, Piece.BJU), Triple(4, 0, Piece.BJIANG)))
        assertTrue(has(b, false, PositionPatterns.Pattern.PAWN_CROSSED))
        assertTrue(has(b, false, PositionPatterns.Pattern.ROOK_CENTER))
    }

    @Test
    fun `窝心马_宫心成立_宫内非宫心不成立_黑方镜像`() {
        // 红马 (4,8)=己方宫心（J-Q19 拍板消费）
        val b = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 8, Piece.WMA), Triple(4, 0, Piece.BJIANG)))
        assertTrue(has(b, true, PositionPatterns.Pattern.HORSE_CENTER))
        // 宫内非宫心：(3,8) 旁位（x=3 非边线非宫心，两形态都不成立）
        val b2 = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 8, Piece.WMA), Triple(4, 0, Piece.BJIANG)))
        assertFalse(has(b2, true, PositionPatterns.Pattern.HORSE_CENTER))
        assertFalse(has(b2, true, PositionPatterns.Pattern.HORSE_EDGE))
        // 黑方镜像：黑马 (4,1)=黑宫心
        val b3 = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 1, Piece.BMA), Triple(4, 0, Piece.BJIANG)))
        assertTrue(has(b3, false, PositionPatterns.Pattern.HORSE_CENTER))
    }
}
