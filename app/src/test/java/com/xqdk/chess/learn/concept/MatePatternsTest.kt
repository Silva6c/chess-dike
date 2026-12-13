package com.xqdk.chess.learn.concept

import com.xqdk.chess.gamelogic.Board
import com.xqdk.chess.gamelogic.Piece
import com.xqdk.chess.gamelogic.Position
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 招式棋形判定纯 JVM 单测（2026-11-23 招式命名层马类四形）：几何锚点逐形锁定。
 * 坐标系：x 0-8 列 / y 0-9 行，红底线 y9；对黑宫形位以红方子摆盘验证。
 */
class MatePatternsTest {

    private fun boardOf(pieces: List<Triple<Int, Int, Int>>): Board =
        Board().apply { clear() }.also { b ->
            pieces.forEach { (x, y, p) -> b.setPieceByPosition(Position(x, y), p) }
        }

    @Test
    fun `挂角马_宫角将军成立`() {
        // 红马 (3,2)（黑宫角点）攻 (4,0) 黑将（腿 (3,1) 空）→ 将军 + 角点 = 挂角
        val b = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 2, Piece.WMA), Triple(4, 0, Piece.BJIANG)))
        assertEquals(MatePatterns.Pattern.CORNER, MatePatterns.at(b, Position(3, 2), true))
        // 对红宫镜像：黑马 (3,7) 攻 (4,9) 红帅 → 挂角（myRed=false 视角）
        val b2 = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 7, Piece.BMA), Triple(4, 0, Piece.BJIANG)))
        assertEquals(MatePatterns.Pattern.CORNER, MatePatterns.at(b2, Position(3, 7), false))
    }

    @Test
    fun `挂角马_宫角无将军不成形`() {
        // 红马在角点 (5,2) 但黑将 (4,0) 不在其攻击线（(5,2) 攻 (4,0) 腿 (5,1)？
        // dx=-1,dy=-2 腿=(5,1) 空 → 会将军！换将位 (3,0)：(5,2) 攻 (3,0)? dx=-2,dy=-2 非日字）
        val b = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(5, 2, Piece.WMA), Triple(3, 0, Piece.BJIANG)))
        assertNull(MatePatterns.at(b, Position(5, 2), true))
    }

    @Test
    fun `卧槽马_纯位置命名_不要求将军`() {
        // 红马 (2,2)（卧槽位）——黑将 (4,0) 不在其攻击线（(2,2) 攻 (3,0)(4,1)(0,1)…
        // (4,0) 非攻击点）→ 无将军仍命名
        val b = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(2, 2, Piece.WMA), Triple(4, 0, Piece.BJIANG)))
        assertEquals(MatePatterns.Pattern.ELBOW, MatePatterns.at(b, Position(2, 2), true))
    }

    @Test
    fun `钓鱼马_宫内双攻成立`() {
        // 红马 (2,1)（钓鱼位）同时攻击宫内黑将 (4,0)（腿 (3,1)）与黑象 (4,2)（腿 (3,1)）
        val b = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(2, 1, Piece.WMA),
            Triple(4, 0, Piece.BJIANG), Triple(4, 2, Piece.BXIANG)))
        assertEquals(MatePatterns.Pattern.FISHING, MatePatterns.at(b, Position(2, 1), true))
    }

    @Test
    fun `钓鱼马_宫内单攻不足成形`() {
        // 同位但黑象移走 → 宫内目标只剩黑将 1 个 → 不成形
        val b = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(2, 1, Piece.WMA), Triple(4, 0, Piece.BJIANG)))
        assertNull(MatePatterns.at(b, Position(2, 1), true))
    }

    @Test
    fun `宫心马_占宫心成立`() {
        // 红马 (4,1)（黑宫心）——马跳日出宫，不攻击宫内点 → 黑将 (3,0) 安全
        val b = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 1, Piece.WMA), Triple(3, 0, Piece.BJIANG)))
        assertEquals(MatePatterns.Pattern.PALACE, MatePatterns.at(b, Position(4, 1), true))
    }

    @Test
    fun `非马或非形位返回null`() {
        // 炮在卧槽位不命名；马在普通位不成形
        val b = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(2, 2, Piece.WPAO),
            Triple(4, 0, Piece.BJIANG), Triple(2, 6, Piece.WMA)))
        assertNull(MatePatterns.at(b, Position(2, 2), true)) // 炮
        assertNull(MatePatterns.at(b, Position(2, 6), true)) // 普通位马
    }

    // ==== 杀法棋形第二批（2026-11-29）：炮形将军命名三形（checkForms 集合口径）====

    @Test
    fun `马后炮_己马作架将军成立_黑方镜像`() {
        // 红炮 (4,3) 红马 (4,1) 黑将 (4,0)：将—马—炮序，马作架 → 马后炮
        val b = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 3, Piece.WPAO),
            Triple(4, 1, Piece.WMA), Triple(4, 0, Piece.BJIANG)))
        assertEquals(setOf(MatePatterns.Pattern.CANNON_HORSE), MatePatterns.checkForms(b, true))
        // 黑方镜像：黑炮 (4,6) 黑马 (4,8) 红帅 (4,9)（myRed=false 视角）
        val b2 = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 6, Piece.BPAO),
            Triple(4, 8, Piece.BMA), Triple(4, 0, Piece.BJIANG)))
        assertEquals(setOf(MatePatterns.Pattern.CANNON_HORSE), MatePatterns.checkForms(b2, false))
    }

    @Test
    fun `重炮_前炮作架后炮将军`() {
        // 红后炮 (4,3) + 前炮 (4,1)（作架）黑将 (4,0) → 重炮（前炮自身零屏不将军）
        val b = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 3, Piece.WPAO),
            Triple(4, 1, Piece.WPAO), Triple(4, 0, Piece.BJIANG)))
        assertEquals(setOf(MatePatterns.Pattern.DOUBLE_CANNON), MatePatterns.checkForms(b, true))
    }

    @Test
    fun `闷宫_对方士作架将军`() {
        // 红炮 (4,3) 黑士 (4,1)（对方士作架）黑将 (4,0) → 闷宫（宽松口径：命名=
        // 架位事实，是否成杀由终局判定呈现，本句不作杀势主张）
        val b = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 3, Piece.WPAO),
            Triple(4, 1, Piece.BSHI), Triple(4, 0, Piece.BJIANG)))
        assertEquals(setOf(MatePatterns.Pattern.SMOTHERED), MatePatterns.checkForms(b, true))
    }

    @Test
    fun `炮形否定_普通架多屏零屏对方炮架无名`() {
        // 架为普通己方子（兵）→ 无名将军
        val b = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 3, Piece.WPAO),
            Triple(4, 1, Piece.WBING), Triple(4, 0, Piece.BJIANG)))
        assertEquals(emptySet<MatePatterns.Pattern>(), MatePatterns.checkForms(b, true))
        // 多屏（兵+马双架）→ 炮打不到将不将军
        val b2 = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 3, Piece.WPAO),
            Triple(4, 2, Piece.WBING), Triple(4, 1, Piece.WMA), Triple(4, 0, Piece.BJIANG)))
        assertEquals(emptySet<MatePatterns.Pattern>(), MatePatterns.checkForms(b2, true))
        // 零屏 → 空头炮域（位置形态族，非将军），无名
        val b3 = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 3, Piece.WPAO), Triple(4, 0, Piece.BJIANG)))
        assertEquals(emptySet<MatePatterns.Pattern>(), MatePatterns.checkForms(b3, true))
        // 架为对方炮 → 重炮不成立（架须己方炮）
        val b4 = boardOf(listOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 3, Piece.WPAO),
            Triple(4, 1, Piece.BPAO), Triple(4, 0, Piece.BJIANG)))
        assertEquals(emptySet<MatePatterns.Pattern>(), MatePatterns.checkForms(b4, true))
    }
}
