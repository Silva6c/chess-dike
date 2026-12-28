package com.xqdk.chess.assist

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 回归（2026-12-21 红队终轮复核）：探针帧的"已探签名"必须取放行瞬间的副本。
 * 图像回调与帧任务同在 worker 队列——探针帧的任务执行前后到的帧的回调可能已把
 * frameSig 改写；此前在任务里现取 frameSig，会把"没探过的那一帧"记成已探，它此
 * 后被判为重复漂移而一直丢弃（走子动画结束后的最终画面正是这样的帧，建议会停
 * 在动画中间的旧盘面）。放行与完成之间换了帧（预算代际已变）则整笔作废。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ProbeSignatureRaceTest {

    private fun field(owner: Any, name: String) =
        owner.javaClass.getDeclaredField(name).apply { isAccessible = true }

    private fun finishProbe(service: ScreenAssistService, signature: IntArray?, generation: Int) {
        service.pipeline.finishProbe(signature, generation)
    }

    private fun probesUsed(service: ScreenAssistService): Int {
        val admission = service.pipelineState.slowAdmission
        return field(admission, "probesUsed").getInt(admission)
    }

    @Test
    fun `探针帧放行后 frameSig 被后到的帧改写，已探签名仍记放行瞬间的帧`() {
        val controller = Robolectric.buildService(ScreenAssistService::class.java).create()
        val service = controller.get()
        val probeFrame = IntArray(64) { it }
        val captured = probeFrame.copyOf() // onImageAvailable 在放行瞬间取的副本
        service.pipelineState.frameSig = captured
        val budget = service.pipelineState.replayBudget
        val gen = budget.generation
        // 探针帧的任务执行前，后到的帧 B 的回调先跑：frameSig 已被改写为 B
        val later = captured.copyOf().also { it[7] = 99 }
        service.pipelineState.frameSig = later

        finishProbe(service, captured, gen)

        val probed = service.pipelineState.probeSig
        assertArrayEquals("已探签名须是真正探过的那一帧，而不是任务执行时的 frameSig", captured, probed)
        assertEquals("后到的帧相对已探签名仍有差异：仍算新的漂移，可被下一次探针放行",
            1f / 64, signatureDrift(later, probed), 1e-7f)
        assertEquals(1, probesUsed(service))
        controller.destroy()
    }

    @Test
    fun `探针任务执行前换了帧，这笔探针不扣新代际的额度也不留已探签名`() {
        val controller = Robolectric.buildService(ScreenAssistService::class.java).create()
        val service = controller.get()
        val budget = service.pipelineState.replayBudget
        val gen = budget.generation
        budget.reset() // 放行与完成之间发生真实画面变化：预算进入新代际

        finishProbe(service, IntArray(64) { 1 }, gen)

        assertEquals("旧代际的探针不得占用新代际的探针额度", 0, probesUsed(service))
        assertNull("旧帧的签名不得留作新代际的已探画面", service.pipelineState.probeSig)
        controller.destroy()
    }

    @Test
    fun `正常路径：探针推理完成后计一次数并登记已探签名`() {
        val controller = Robolectric.buildService(ScreenAssistService::class.java).create()
        val service = controller.get()
        val sig = IntArray(64) { it * 3 }
        val gen = service.pipelineState.replayBudget.generation

        finishProbe(service, sig, gen)

        assertEquals(1, probesUsed(service))
        assertArrayEquals(sig, service.pipelineState.probeSig!!)
        controller.destroy()
    }
}
