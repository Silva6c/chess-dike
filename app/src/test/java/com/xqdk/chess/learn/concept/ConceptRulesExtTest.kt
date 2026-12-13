package com.xqdk.chess.learn.concept

import com.xqdk.chess.gamelogic.Board
import com.xqdk.chess.gamelogic.Piece
import com.xqdk.chess.gamelogic.Position
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 概念特征扩展锚点测试（2026-11-15 C 档：炮架/载弹炮/马腿/攻击将——每个概念
 * 用构造局面锁死判定边界；与研究仓 scripts/concepts.py 的 Python 复现构成复现
 * 门槛配对，本类锚点值即门槛比对基准）。坐标 canonical 同 ConceptRulesTest。
 *
 * 【快照溯源】自研究仓 xiangqi-xai ConceptRulesExtTest.kt（commit 18c16bb）迁移，
 * 仅改包名；略去依赖研究仓 StandardPositions 的 S1/S1b 快照例（该基础设施不在
 * 产品仓，其余 12 例自洽保留）。
 */
class ConceptRulesExtTest {

    /** 摆子 DSL：vararg 三元组 (x, y, piece) */
    private fun boardOf(vararg pieces: Triple<Int, Int, Int>): Board {
        val b = Board().apply { clear() }
        for ((x, y, p) in pieces) b.setPieceByPosition(Position(x, y), p)
        return b
    }

    // ==== 炮架（第一阻挡子，敌我均计） ====

    @Test
    fun `炮架_沿方向第一子计数_敌我均计`() {
        val b = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 0, Piece.BJIANG),
            Triple(4, 7, Piece.WPAO), Triple(4, 5, Piece.WBING), Triple(4, 3, Piece.BJU),
        )
        // 红炮 (4,7)：下方向第一子=兵(4,5)、上方向第一子=帅(4,9)、左右空 → 2
        assertEquals(2, ConceptRules.cannonScreens(b, true))
    }

    @Test
    fun `炮架_无阻挡方向不计`() {
        val b = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 0, Piece.BJIANG),
            Triple(0, 7, Piece.WPAO),
        )
        assertEquals(0, ConceptRules.cannonScreens(b, true))
    }

    // ==== 载弹炮（架后第一子为对方子才计，纯几何） ====

    @Test
    fun `载弹炮_架后敌子计一`() {
        val b = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 0, Piece.BJIANG),
            Triple(4, 7, Piece.WPAO), Triple(4, 5, Piece.WBING), Triple(4, 3, Piece.BJU),
        )
        assertEquals(1, ConceptRules.loadedCannons(b, true)) // 下方向 兵(架)→车(敌)
    }

    @Test
    fun `载弹炮_架后己子不计`() {
        val b = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 0, Piece.BJIANG),
            Triple(4, 7, Piece.WPAO), Triple(4, 5, Piece.WBING), Triple(4, 3, Piece.WMA),
        )
        assertEquals(0, ConceptRules.loadedCannons(b, true))
        assertEquals(2, ConceptRules.cannonScreens(b, true)) // 架仍在（结构口径）：下=兵、上=帅
    }

    @Test
    fun `载弹炮_无架不计`() {
        val b = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 0, Piece.BJIANG),
            Triple(4, 7, Piece.WPAO), Triple(4, 3, Piece.BJU), // 中间全空：无架
        )
        assertEquals(0, ConceptRules.loadedCannons(b, true))
    }

    // ==== 马腿（界内跳点的腿位占位） ====

    @Test
    fun `马腿_腿位占位计数`() {
        val b = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 0, Piece.BJIANG),
            Triple(4, 3, Piece.BMA), Triple(4, 4, Piece.WBING), Triple(3, 3, Piece.BSHI),
        )
        // 马 (4,3) 8 跳点全界内：腿 (4,4) 蹩 Δ(1,2)/(−1,2) 两跳、腿 (3,3) 蹩 Δ(−2,1)/(−2,−1) 两跳 → 4
        assertEquals(4, ConceptRules.horseLegsBlocked(b, false))
    }

    @Test
    fun `马腿_全空计零`() {
        val b = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 0, Piece.BJIANG),
            Triple(4, 3, Piece.BMA),
        )
        assertEquals(0, ConceptRules.horseLegsBlocked(b, false))
    }

    // ==== 攻击将（替身法：将格换对方车后数 attackTargets 命中，含送将过滤） ====

    @Test
    fun `攻击将_直瞄车计一_黑方视角对称`() {
        val b1 = boardOf(Triple(4, 9, Piece.WSHUAI), Triple(4, 0, Piece.BJIANG), Triple(4, 5, Piece.WJU))
        assertEquals(1, ConceptRules.attackersOnKing(b1, true))
        assertEquals(0, ConceptRules.attackersOnKing(b1, false))
        val b2 = boardOf(Triple(4, 9, Piece.WSHUAI), Triple(4, 0, Piece.BJIANG), Triple(4, 5, Piece.BJU))
        assertEquals(1, ConceptRules.attackersOnKing(b2, false))
        assertEquals(0, ConceptRules.attackersOnKing(b2, true))
    }

    @Test
    fun `攻击将_车被蹩计零_炮得架计一`() {
        val b2 = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 0, Piece.BJIANG),
            Triple(4, 5, Piece.WJU), Triple(4, 2, Piece.BZU),
        )
        assertEquals(0, ConceptRules.attackersOnKing(b2, true)) // 车第一子=黑卒，构不成攻将
        val b3 = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 0, Piece.BJIANG),
            Triple(4, 7, Piece.WPAO), Triple(4, 2, Piece.BZU),
        )
        assertEquals(1, ConceptRules.attackersOnKing(b3, true)) // 炮隔卒(架)打将
    }

    // ==== 双车同牵一子：去重锚点（Position 无 hashCode——distinct 须按坐标对） ====

    @Test
    fun `牵制_双车同牵一子_去重计一`() {
        val b = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 0, Piece.BJIANG),
            Triple(4, 5, Piece.WJU),  // 纵向绝对牵制黑马（马-将共线）
            Triple(2, 3, Piece.WJU),  // 横向相对牵制同一黑马（M 后黑车 900>400）
            Triple(4, 3, Piece.BMA), Triple(6, 3, Piece.BJU),
        )
        val pins = ConceptRules.pinnedPieces(b, byRed = true)
        assertEquals(1, pins.size)
        assertEquals(Position(4, 3), pins[0])
    }

    // ==== M8 悬挂价值（伪攻击口径：不管占据者颜色/无送将过滤/无照面） ====

    @Test
    fun `悬挂_无防守兵被敌车伪攻击计价值_有防守归零`() {
        // 红兵 (4,4) 过河，黑车 (4,0) 沿文件伪攻击（(4,1)..(4,3) 空）→ 兵悬挂
        val noDef = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 0, Piece.BJIANG),
            Triple(4, 4, Piece.WBING), Triple(4, 0, Piece.BJU),
        )
        // 兵：黑车伪攻击 1、己方伪防守 0（帅宫步 (4,8) 不达）→ 悬挂 → 红=100
        // 黑车：红兵伪攻击 (4,3)/(3,4)/(5,4) 不含 (4,0)，帅不达 → 黑=0
        assertEquals(100 to 0, ConceptRules.hangingValues(noDef))
        // 加红车 (4,8)：沿文件伪攻击兵（(4,7)..(4,5) 空）→ 兵有防守 → 红=0
        val defended = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 0, Piece.BJIANG),
            Triple(4, 4, Piece.WBING), Triple(4, 0, Piece.BJU), Triple(4, 8, Piece.WJU),
        )
        assertEquals(0 to 0, ConceptRules.hangingValues(defended))
    }

    @Test
    fun `悬挂_炮隔架伪攻击计入_兵前向与过河横计入`() {
        // 红炮 (4,7) 隔兵 (4,4) 伪攻击黑车 (4,1)（炮口径=架后下一占据格）
        // 将置 (3,0)：宫步伪攻击 (3,1)/(4,0)/(2,0) 不含 (4,1)——若置 (4,0) 则王
        // 伪防守 (4,1) 使车不悬挂（首版期望错在此，已修正）
        val b = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 0, Piece.BJIANG),
            Triple(4, 7, Piece.WPAO), Triple(4, 4, Piece.WBING), Triple(4, 1, Piece.BJU),
            Triple(3, 9, Piece.WSHI),
        )
        // 黑车 (4,1)：红炮伪攻击 1（隔兵架），黑将/黑士均不伪攻击 (4,1) → 悬挂 → 黑=900
        // 红兵 (4,4)：黑车沿文件上扫 (4,2),(4,3) 空 → (4,4) 伪攻击 1；红士/帅不达 → 兵悬挂 → 红=100
        assertEquals(100 to 900, ConceptRules.hangingValues(b))
    }
}
