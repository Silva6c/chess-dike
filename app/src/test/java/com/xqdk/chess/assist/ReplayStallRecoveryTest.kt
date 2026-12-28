package com.xqdk.chess.assist

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 回归（2026-12-20 红队复核）：卡帧标记（replayStalled）此前只置不清——识别失败路
 * 额度耗尽置位后，漂移探针/后续补帧把同一帧送进了跟踪路（跟踪路尚有余额、重放可
 * 继续），标记却要等下一次真实画面变化才随预算复位撤销，期间 recHealthy 一直把
 * 建议当"识别不可信"藏着。现在额度一旦又有余额即撤销标记。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReplayStallRecoveryTest {

    private fun markReplayStalledIfExhausted(service: ScreenAssistService) {
        service.pipeline.markReplayStalledIfExhausted()
    }

    @Test
    fun `识别失败路耗尽置卡帧后，补帧翻盘进跟踪路即撤销卡帧标记`() {
        val controller = Robolectric.buildService(ScreenAssistService::class.java).create()
        val service = controller.get()
        val budget = service.pipelineState.replayBudget
        service.pipelineState.screenChangedSinceRec = true
        repeat(3 + ReplayBudget.MARGIN) { budget.record(ReplayBudget.Kind.MISS) }

        markReplayStalledIfExhausted(service)
        assertTrue("识别失败路耗尽且重放条件仍在：应置卡帧", service.pipelineState.replayStalled)

        // 漂移探针/后续补帧把同一帧送进了跟踪器：跟踪路尚有余额
        budget.record(ReplayBudget.Kind.TRACKED)
        markReplayStalledIfExhausted(service)

        assertFalse("跟踪路有余额即不再卡帧，旧建议隐藏标记须撤销", service.pipelineState.replayStalled)
        controller.destroy()
    }
}
