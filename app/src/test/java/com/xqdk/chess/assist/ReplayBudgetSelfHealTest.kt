package com.xqdk.chess.assist

import com.xqdk.chess.gamelogic.Piece
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 重放预算与跟踪器自愈链的对齐（2026-12-20 红队验收发现的缺口）：已确认局面过时后，
 * 新局面被子数跳变门限连续拒收，只能靠 frameTick 对同一帧补帧推进——补帧额度必须
 * 容得下"连续 12 帧未确认 → 丢弃旧确认 → 再连续 confirmCount 帧一致"这条链；
 * 否则静止画面上会卡死在额度耗尽，比修复前的无限重放更糟。
 *
 * 用法与 ScreenAssistService.frameTick 一致：首帧推理不占补帧额度，之后每次补帧
 * 先 canReplay 再按去向 record。
 */
class ReplayBudgetSelfHealTest {

    /** 棋盘直接当识别结果（合法局面：无 issues） */
    private fun res(board: Array<IntArray>) = RecognitionResult(
        board, board, Orientation.STANDARD, emptyList(), 0,
        board.sumOf { row -> row.count { it != Piece.EMPTY } }, 0.9)

    /** 子数与开局相差很大的中残局（非开局：不会走"重开检测"） */
    private val endgame: Array<IntArray> by lazy {
        AssistBoard.piecesFromFen("3k5/9/9/9/9/9/9/9/4K4/9 w - - 0 1")
    }

    @Test
    fun `已确认局面过时后跟踪路上的补帧足够走完自愈链`() {
        val stale = res(AssistBoard.canonicalStart())
        val fresh = res(endgame)
        assertTrue("子数差须超过跳变门限，否则测不到自愈路径", stale.recognizedPieces - fresh.recognizedPieces > 3)

        for (confirmCount in 1..8) {
            val tracker = BoardTracker(confirmCount)
            val budget = ReplayBudget.forConfirmCount(confirmCount)
            repeat(confirmCount) { tracker.onFrame(stale) }
            assertTrue(tracker.confirmed != null)

            // 画面换成新局面：首帧推理（不占补帧额度）被门限拒收
            assertEquals(BoardTracker.Event.UNSTABLE, tracker.onFrame(fresh))
            // 之后全靠对同一帧补帧重放推进
            var replays = 0
            var event = BoardTracker.Event.UNSTABLE
            while (event != BoardTracker.Event.NEW_BOARD) {
                assertTrue(
                    "确认帧数 $confirmCount：补帧额度先用尽，自愈链走不完（第 ${replays + 1} 次被拒）",
                    budget.canReplay())
                val gen = budget.generation
                budget.record(ReplayBudget.Kind.TRACKED, gen)
                replays++
                event = tracker.onFrame(fresh)
            }
            assertTrue(tracker.confirmed!!.canonical.contentEquals(fresh.canonical))
            // 自愈门限 + 重新连续确认 = 链长；余量只多不少
            assertTrue(replays >= BoardTracker.SELF_HEAL_UNSTABLE_FRAMES + confirmCount - 1)
        }
    }

    @Test
    fun `旧单上限（确认帧数加 3）容不下自愈链——即被修复的缺口`() {
        val stale = res(AssistBoard.canonicalStart())
        val fresh = res(endgame)
        val confirmCount = 3
        val tracker = BoardTracker(confirmCount)
        // 修复前的口径：不分路，上限 = 确认帧数 + 3
        val budget = ReplayBudget(missMax = 6, trackMax = 6)
        repeat(confirmCount) { tracker.onFrame(stale) }
        assertEquals(BoardTracker.Event.UNSTABLE, tracker.onFrame(fresh))
        var event = BoardTracker.Event.UNSTABLE
        var exhausted = false
        while (event != BoardTracker.Event.NEW_BOARD) {
            if (!budget.canReplay()) { exhausted = true; break }
            budget.record(ReplayBudget.Kind.TRACKED)
            event = tracker.onFrame(fresh)
        }
        assertTrue("旧上限下自愈链应在走完前耗尽额度（否则本测试失去意义）", exhausted)
        assertTrue("自愈门限未到，旧确认仍在", tracker.confirmed!!.canonical.contentEquals(stale.canonical))
    }

    @Test
    fun `识别失败路上补帧有界且确定性停止`() {
        for (confirmCount in 1..8) {
            val budget = ReplayBudget.forConfirmCount(confirmCount)
            var n = 0
            while (budget.canReplay()) { budget.record(ReplayBudget.Kind.MISS); n++ }
            assertEquals(confirmCount + ReplayBudget.MARGIN, n)
            // 连续失败后不可能自行翻盘：一直拒绝，直到新帧
            repeat(50) { assertFalse(budget.canReplay()) }
        }
    }

    @Test
    fun `非法局面的自愈门限与合法局面拒收共用同一条计数`() {
        // 说明性断言：门限常量就是跟踪器实际使用的那个（防止两处各写各的而漂移）
        val tracker = BoardTracker(3)
        val bad = RecognitionResult(endgame, endgame, Orientation.STANDARD, listOf("模拟坏帧"), 0, 2, 0.0)
        repeat(BoardTracker.SELF_HEAL_UNSTABLE_FRAMES) { tracker.onFrame(bad) }
        assertEquals(BoardTracker.SELF_HEAL_UNSTABLE_FRAMES, tracker.unstableStreak)
        tracker.onFrame(bad)
        assertEquals("到达门限后计数应被自愈清零", 1, tracker.unstableStreak)
    }
}
