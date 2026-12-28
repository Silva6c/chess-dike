package com.xqdk.chess.assist

import com.xqdk.chess.gamelogic.Board
import com.xqdk.chess.gamelogic.Move
import com.xqdk.chess.gamelogic.Piece
import com.xqdk.chess.gamelogic.Position
import org.junit.Assert.assertEquals
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.util.Locale

/**
 * 回归（2026-12-20 默认 Locale 残留修复）：String.format("%d") 在阿拉伯语/波斯语等
 * 默认 Locale 下产出本地数字（U+0661…/U+06F1…），UCI 着法串会损坏、引擎与开局库
 * 都不认。修复 = Move.java 全部 %d 钉 Locale.US；本测试在真实切默认 Locale 的条件下
 * 锁住 ASCII 输出。
 *
 * 【雷区】Locale.setDefault 是进程级状态——每个用例 setUp 保存、tearDown 恢复；
 * Gradle 默认单 fork 串行跑测试类，不会与其它测试类并发互扰。
 */
class MoveLocaleTest {

    private lateinit var savedLocale: Locale

    @Before
    fun saveLocale() {
        savedLocale = Locale.getDefault()
    }

    @After
    fun restoreLocale() {
        Locale.setDefault(savedLocale)
    }

    /** (1,2)→(1,4)：内部坐标 b7 → b5（x=1 是 b 列，行号 = 9 - y） */
    private fun cannonMove() = Move(Position(1, 2), Position(1, 4))

    @Test
    fun `阿拉伯语默认 Locale 下 UCCI 串仍为 ASCII`() {
        Locale.setDefault(Locale.forLanguageTag("ar-EG"))
        assertEquals("b7b5", cannonMove().getUCCIString())
    }

    @Test
    fun `波斯语默认 Locale 下 UCCI 串仍为 ASCII`() {
        Locale.setDefault(Locale.forLanguageTag("fa-IR"))
        assertEquals("b7b5", cannonMove().getUCCIString())
    }

    @Test
    fun `阿拉伯语默认 Locale 下黑方着法数字仍为 ASCII`() {
        Locale.setDefault(Locale.forLanguageTag("ar-EG"))
        // 开局黑炮 (1,2)→(1,4)：黑方纵坐标增大为"进"，阿拉伯数字记谱
        assertEquals("炮2进2", Move(Position(1, 2), Position(1, 4), Board()).getChsString())
    }

    @Test
    fun `阿拉伯语默认 Locale 下多卒同线的序号仍为 ASCII`() {
        Locale.setDefault(Locale.forLanguageTag("ar-EG"))
        // 一条纵线 ≥4 个黑卒走"序号"分支（Move.findPiecesOnSameVLine 末尾的 %d）：
        // 黑方记谱序号前置——自黑方底线向下数第 3 个卒退一步 → "3卒退1"
        val board = Board()
        board.clear()
        for (y in intArrayOf(8, 7, 6, 5)) board.setPieceByPosition(0, y, Piece.BZU)
        assertEquals("3卒退1", Move(Position(0, 6), Position(0, 5), board).getChsString())
    }

    @Test
    fun `中文 Locale 下输出不变`() {
        Locale.setDefault(Locale.forLanguageTag("zh-CN"))
        assertEquals("b7b5", cannonMove().getUCCIString())
        assertEquals("炮2进2", Move(Position(1, 2), Position(1, 4), Board()).getChsString())
    }
}
