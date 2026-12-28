package com.xqdk.chess.assist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 单帧重放预算单测（2026-12-20 frameTick 无限重放修复；红队验收后改两路计账）：
 * 识别失败/跟踪两路各自的上限、按上一次去向查余额、耗尽告警去重、新帧清零、
 * 未推理不记账、换帧后的迟到记账作废。
 */
class ReplayBudgetTest {

    @Test
    fun `识别失败补帧在上限后拒绝`() {
        val b = ReplayBudget(missMax = 4, trackMax = 10)
        repeat(4) {
            assertTrue(b.canReplay())
            b.record(ReplayBudget.Kind.MISS)
        }
        assertFalse("识别失败第 5 次应被拒", b.canReplay())
        assertTrue(b.isExhausted())
    }

    @Test
    fun `跟踪补帧在上限后拒绝`() {
        val b = ReplayBudget(missMax = 4, trackMax = 5)
        repeat(5) {
            assertTrue(b.canReplay())
            b.record(ReplayBudget.Kind.TRACKED)
        }
        assertFalse("跟踪第 6 次应被拒", b.canReplay())
    }

    @Test
    fun `耗尽告警只在第一次为 true`() {
        val b = ReplayBudget(missMax = 4, trackMax = 10)
        repeat(4) { b.record(ReplayBudget.Kind.MISS) }
        assertFalse(b.canReplay())
        assertTrue(b.consumeExhaustedNotice())
        assertFalse("同一帧不得重复告警", b.consumeExhaustedNotice())
    }

    @Test
    fun `未耗尽时不告警`() {
        val b = ReplayBudget(missMax = 4, trackMax = 10)
        b.record(ReplayBudget.Kind.MISS)
        assertFalse(b.consumeExhaustedNotice())
    }

    @Test
    fun `新帧到达后重新放行`() {
        val b = ReplayBudget(missMax = 4, trackMax = 10)
        repeat(4) { b.record(ReplayBudget.Kind.MISS) }
        assertFalse(b.canReplay())
        b.reset()
        assertFalse("新帧后不应仍处于耗尽态", b.isExhausted())
        assertTrue(b.canReplay())
        assertTrue(b.canReplay())
    }

    @Test
    fun `新帧到达后耗尽告警重新有效`() {
        val b = ReplayBudget(missMax = 4, trackMax = 10)
        repeat(4) { b.record(ReplayBudget.Kind.MISS) }
        assertTrue(b.consumeExhaustedNotice())
        b.reset()
        repeat(4) { b.record(ReplayBudget.Kind.MISS) }
        assertTrue("新帧的耗尽告警不应被上一帧的去重吃掉", b.consumeExhaustedNotice())
    }

    @Test
    fun `未真正推理的补帧不占额度`() {
        val b = ReplayBudget(missMax = 4, trackMax = 10)
        repeat(20) { assertTrue("模型加载中被跳过的补帧不得耗额度", b.canReplay()) }
        assertTrue(b.canReplay())
        assertFalse(b.isExhausted())
    }

    @Test
    fun `识别失败自愈后换到跟踪路，跟踪额度未被占用`() {
        val b = ReplayBudget(missMax = 4, trackMax = 12)
        // 连续 3 次失败 → 服务端清角点缓存回全屏；第 4 次补帧才可能翻盘，不得被拦
        repeat(ReplayBudget.MISS_SELF_HEAL_STREAK) { b.record(ReplayBudget.Kind.MISS) }
        assertTrue("自愈后的那一次补帧必须放行", b.canReplay())
        // 自愈后同一帧重放拿到了合法棋盘：此后走跟踪路，余量须是完整的
        repeat(12) {
            assertTrue("跟踪路第 ${it + 1} 次补帧应放行", b.canReplay())
            b.record(ReplayBudget.Kind.TRACKED)
        }
        assertFalse(b.canReplay())
    }

    @Test
    fun `换了帧之后的迟到记账作废`() {
        val b = ReplayBudget(missMax = 4, trackMax = 10)
        val gen = b.generation
        assertTrue(b.canReplay()) // 放行
        b.reset()                 // 补帧在途时新帧到达
        assertEquals(gen + 1, b.generation)
        b.record(ReplayBudget.Kind.MISS, gen) // 旧帧的补帧结果回到新帧：不计入
        repeat(4) { assertTrue(b.canReplay()); b.record(ReplayBudget.Kind.MISS) }
        assertFalse(b.canReplay())
    }

    @Test
    fun `默认代际记账生效`() {
        val b = ReplayBudget(missMax = 4, trackMax = 10)
        repeat(4) { b.record(ReplayBudget.Kind.MISS) }
        assertFalse(b.canReplay())
    }

    @Test(expected = IllegalArgumentException::class)
    fun `跟踪上限小于识别失败上限时拒绝构造`() {
        ReplayBudget(missMax = 5, trackMax = 4)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `识别失败上限容不下自愈后的补帧时拒绝构造`() {
        // 上限 = 自愈门限：第 3 次失败触发自愈，第 4 次（唯一可能翻盘的一次）却被拦
        ReplayBudget(missMax = ReplayBudget.MISS_SELF_HEAL_STREAK, trackMax = 4)
    }

    @Test
    fun `按确认帧数接线：识别失败上限 = 确认帧数 + 余量`() {
        for (c in 1..8) {
            val b = ReplayBudget.forConfirmCount(c)
            var n = 0
            while (b.canReplay()) { b.record(ReplayBudget.Kind.MISS); n++ }
            assertEquals("确认帧数 $c", c + ReplayBudget.MARGIN, n)
            assertTrue("确认帧数 $c：识别失败上限须容得下自愈后的补帧",
                n >= ReplayBudget.MISS_SELF_HEAL_STREAK + 1)
        }
    }

    @Test
    fun `按确认帧数接线：跟踪上限容得下自愈链`() {
        for (c in 1..8) {
            val b = ReplayBudget.forConfirmCount(c)
            var n = 0
            while (b.canReplay()) { b.record(ReplayBudget.Kind.TRACKED); n++ }
            // 自愈丢弃旧确认（SELF_HEAL 帧）后还要连续 c 帧一致才重新确认
            assertTrue("确认帧数 $c：跟踪上限 $n 不足", n >= BoardTracker.SELF_HEAL_UNSTABLE_FRAMES + c)
            assertEquals(BoardTracker.SELF_HEAL_UNSTABLE_FRAMES + c + ReplayBudget.MARGIN, n)
        }
    }
}
