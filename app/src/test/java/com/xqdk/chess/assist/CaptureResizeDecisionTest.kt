package com.xqdk.chess.assist

import android.hardware.display.DisplayManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 回归（2026-12-20 采集尺寸变化不重建修复）：整屏镜像的虚拟屏尺寸在创建时固定，
 * 旋转/折叠/改分辨率后内容被缩放或补黑边塞进旧尺寸。本测试锁住重建判定纯函数，
 * 以及无会话/过期代际下的重建入口幂等不抛（重建本身需真机）。
 */
class CaptureResizeDecisionTest {

    @Test
    fun `同尺寸不重建`() {
        assertFalse(shouldRebuildCapture(1080, 2280, 1080, 2280))
    }

    @Test
    fun `宽或高变化即重建`() {
        assertTrue("旋转（宽高互换）", shouldRebuildCapture(1080, 2280, 2280, 1080))
        assertTrue("仅宽变", shouldRebuildCapture(1080, 2280, 1440, 2280))
        assertTrue("仅高变", shouldRebuildCapture(1080, 2280, 1080, 2400))
    }

    @Test
    fun `零或负尺寸一律拒绝`() {
        assertFalse(shouldRebuildCapture(1080, 2280, 0, 1080))
        assertFalse(shouldRebuildCapture(1080, 2280, 2280, 0))
        assertFalse(shouldRebuildCapture(1080, 2280, -1, 1080))
        assertFalse(shouldRebuildCapture(1080, 2280, 0, 0))
    }

    @Test
    fun `旧值为零（首帧）视为需要重建`() {
        assertTrue(shouldRebuildCapture(0, 0, 1080, 2280))
    }
}

/**
 * 重建入口与几何重建登记的会话代际守卫（Robolectric）。代际守卫必须是判定链里
 * 起作用的那一环：虚拟屏由 Robolectric 的 DisplayManager 真实建出，守卫被删时
 * "过期代际"用例会因重建真的发生而失败（此前无虚拟屏时先行短路，用例恒真）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AssistCaptureResizeTest {

    /** 给服务种一块真实虚拟屏（未 startCapture，会话代际为 0） */
    private fun serviceWithVirtualDisplay(): Pair<org.robolectric.android.controller.ServiceController<ScreenAssistService>, ScreenAssistService> {
        val controller = Robolectric.buildService(ScreenAssistService::class.java).create()
        val service = controller.get()
        val dm = RuntimeEnvironment.getApplication().getSystemService(DisplayManager::class.java)
        val vd = dm.createVirtualDisplay("test-capture", 1080, 2280, 440, null, 0)
        service.captureState.virtualDisplay = vd
        service.captureState.captureW = 1080
        service.captureState.captureH = 2280
        return controller to service
    }

    @Test
    fun `无采集会话时重建入口安全返回`() {
        val controller = Robolectric.buildService(ScreenAssistService::class.java).create()
        val service = controller.get()

        val rebuilt = service.capture.applyCapturedContentResize(0, 2280, 1080)

        assertFalse("无录屏会话不得重建", rebuilt)
        assertFalse(service.isCapturing())
        controller.destroy()
    }

    @Test
    fun `会话代际不符的在途重建请求被丢弃`() {
        val (controller, service) = serviceWithVirtualDisplay()

        val rebuilt = service.capture.applyCapturedContentResize(7, 2280, 1080, fromContentCallback = true)

        assertFalse(rebuilt)
        assertEquals("过期代际不得把内容尺寸记到当前会话", 0, service.captureState.contentW)
        assertEquals("过期代际不得动当前采集尺寸", 1080, service.captureState.captureW)
        controller.destroy()
    }

    @Test
    fun `会话代际相符时重建请求正常进入`() {
        val (controller, service) = serviceWithVirtualDisplay()

        val rebuilt = service.capture.applyCapturedContentResize(0, 2280, 1080, fromContentCallback = true)

        // Robolectric 下表面切换本身可能不被支持（失败则回滚返回 false），但只要过了
        // 代际守卫，权威内容尺寸就已登记——这正是上一例要证明"被守住"的那一步
        assertEquals(2280, service.captureState.contentW)
        assertEquals(1080, service.captureState.contentH)
        if (rebuilt) assertEquals(2280, service.captureState.captureW)
        controller.destroy()
    }

    @Test
    fun `旧会话迟到的内容尺寸回调在登记时即被丢弃`() {
        val controller = Robolectric.buildService(ScreenAssistService::class.java).create()
        val service = controller.get() // 代际 0；旧会话的回调带着代际 3

        service.capture.scheduleGeometryRebuild(authoritative = true, w = 2280, h = 1080, session = 3)

        assertFalse("旧会话的尺寸不得登记为待办", service.captureState.resizePending)
        controller.destroy()
    }

    @Test
    fun `当前会话的内容尺寸回调正常登记并防抖`() {
        val controller = Robolectric.buildService(ScreenAssistService::class.java).create()
        val service = controller.get() // 代际 0

        service.capture.scheduleGeometryRebuild(authoritative = true, w = 2280, h = 1080, session = 0)

        assertTrue(service.captureState.resizePending)
        assertTrue("权威登记不得被降级", service.captureState.pendingResizeAuthoritative)
        assertEquals("防抖到期前不得提前应用", 0, service.captureState.contentW)
        controller.destroy()
    }
}

/** 慢路径非真实变化帧的放行决策（2026-12-20 模拟器实测残留 + 红队复核） */
class SlowPathFrameAdmissionTest {

    @Test
    fun `额度有余额时非真实变化帧按同画面补帧放行`() {
        val a = SlowPathAdmission()
        assertEquals(FrameAdmission.REPLAY, a.decide(drifted = false, replayAvailable = true))
        assertEquals(FrameAdmission.REPLAY, a.decide(drifted = true, replayAvailable = true))
    }

    @Test
    fun `额度耗尽后零星漂移最多放行有限次探针`() {
        val a = SlowPathAdmission()
        repeat(SlowPathAdmission.SUB_THRESHOLD_PROBE_MAX) {
            assertEquals("第 ${it + 1} 次探针应放行", FrameAdmission.PROBE,
                a.decide(drifted = true, replayAvailable = false))
            a.onProbeConsumed()
        }
        assertEquals("探针用尽后漂移帧不再放行（常驻闪烁源最多触发这么几次）", FrameAdmission.DROP,
            a.decide(drifted = true, replayAvailable = false))
    }

    @Test
    fun `节拍器未就绪时探针帧直接丢弃，不扣额度`() {
        val a = SlowPathAdmission()
        // 退避期的探针帧即便放行也只会被闸口拦下（未推理）：不如不转帧，也不扣额度
        repeat(SlowPathAdmission.SUB_THRESHOLD_PROBE_MAX + 5) {
            assertEquals(FrameAdmission.DROP, a.decide(drifted = true, replayAvailable = false, probeReady = false))
        }
        repeat(SlowPathAdmission.SUB_THRESHOLD_PROBE_MAX) {
            assertEquals(FrameAdmission.PROBE, a.decide(drifted = true, replayAvailable = false))
            a.onProbeConsumed()
        }
        assertEquals(FrameAdmission.DROP, a.decide(drifted = true, replayAvailable = false))
    }

    @Test
    fun `与上次探过的画面逐位相同的帧不再重复探`() {
        // "零星漂移"由调用方判定 = 相对基线有变化 且 相对上次探过的画面有变化
        val a = SlowPathAdmission()
        assertEquals(FrameAdmission.PROBE, a.decide(drifted = true, replayAvailable = false))
        a.onProbeConsumed()
        assertEquals("同一次走字的后续帧（与探过的画面相同）不再探", FrameAdmission.DROP,
            a.decide(drifted = false, replayAvailable = false))
        assertEquals("下一次零星变化仍可探", FrameAdmission.PROBE,
            a.decide(drifted = true, replayAvailable = false))
    }

    @Test
    fun `额度耗尽后与基线逐位相同的帧直接丢弃`() {
        val a = SlowPathAdmission()
        assertEquals("静止画面不得再触发推理", FrameAdmission.DROP, a.decide(drifted = false, replayAvailable = false))
        repeat(SlowPathAdmission.SUB_THRESHOLD_PROBE_MAX) { a.decide(drifted = true, replayAvailable = false) }
        assertEquals(FrameAdmission.DROP, a.decide(drifted = false, replayAvailable = false))
    }

    @Test
    fun `真实画面变化后探针计数复位`() {
        val a = SlowPathAdmission()
        repeat(SlowPathAdmission.SUB_THRESHOLD_PROBE_MAX) {
            a.decide(drifted = true, replayAvailable = false)
            a.onProbeConsumed()
        }
        assertEquals(FrameAdmission.DROP, a.decide(drifted = true, replayAvailable = false))

        a.reset() // 真实画面变化

        assertEquals(FrameAdmission.PROBE, a.decide(drifted = true, replayAvailable = false))
    }

    @Test
    fun `与预算类联动：识别失败额度耗尽后静止帧被拒，真实变化后重新放行`() {
        val budget = ReplayBudget.forConfirmCount(3)
        val a = SlowPathAdmission()
        var admitted = 0
        while (true) {
            if (a.decide(drifted = false, replayAvailable = budget.canReplay()) == FrameAdmission.DROP) break
            budget.record(ReplayBudget.Kind.MISS)
            admitted++
        }
        assertEquals(3 + ReplayBudget.MARGIN, admitted)
        assertEquals("耗尽后静止帧不再放行", FrameAdmission.DROP, a.decide(drifted = false, replayAvailable = budget.canReplay()))

        budget.reset() // 真实画面变化
        a.reset()

        assertEquals(FrameAdmission.REPLAY, a.decide(drifted = false, replayAvailable = budget.canReplay()))
    }
}

/** 帧差漂移基线（2026-12-20 红队复核：只逐帧比较会漏掉平滑动画与小棋子落子） */
class SignatureDriftTest {

    private val n = 10_000
    private val min = 0.002f // 与 ScreenAssistService.CHANGE_RATIO_MIN 同值

    private fun frameAt(vararg on: Int): IntArray = IntArray(n).also { f -> on.forEach { f[it] = 1 } }

    @Test
    fun `基线缺失或采样区尺寸变化视为全新画面`() {
        assertEquals(1f, signatureDrift(IntArray(n), null), 0f)
        assertEquals(1f, signatureDrift(IntArray(n), IntArray(n - 1)), 0f)
    }

    @Test
    fun `漂移 = 与基线不同的采样点占比`() {
        val base = frameAt(5, 9)
        assertEquals(0f, signatureDrift(frameAt(5, 9), base), 0f)
        assertEquals(2f / n, signatureDrift(frameAt(5, 7), base), 1e-7f)
        assertTrue("差异达阈值", signatureDrift(IntArray(20) { 1 }, IntArray(n)) >= min)
        assertTrue("零星漂移（时钟数字级）低于阈值", signatureDrift(frameAt(3), base) in 0f..min)
    }

    @Test
    fun `逐帧不足阈值的走子动画相对动画前的基线达阈值`() {
        // 棋子占 12 个采样点；每帧挪一格：相对上一帧只有 2 个采样点不同（远低于阈值）。
        // 动画结束的静止帧与 16ms 前的中间帧几乎无差，只逐帧比较永远判不出"新画面"
        val baseline = pieceAt(0)
        var prev = baseline
        repeat(20) { i ->
            val cur = pieceAt(i + 1)
            assertTrue("单帧增量须低于阈值（否则本例测不到逐帧比较的盲区）", signatureDrift(cur, prev) < min)
            prev = cur
        }

        // 相对动画前的基线 = 起点腾空 + 终点落子，与无动画落子等价
        assertTrue(signatureDrift(prev, baseline) >= min)
    }

    @Test
    fun `同一次零星变化只算一次漂移，新的零星变化才算新漂移`() {
        val baseline = frameAt(5, 9)
        val tick1 = frameAt(5, 9, 40) // 时钟走了一格：相对基线有 1 个采样点不同
        val probed = tick1.copyOf()
        assertTrue("相对基线有零星变化：可探一次", signatureDrift(tick1, baseline) > 0f)
        assertEquals("同一画面的后续帧（与探过的画面相同）不再探", 0f,
            signatureDrift(frameAt(5, 9, 40), probed), 0f)
        val tick2 = frameAt(5, 9, 40, 41) // 又走了一格
        assertTrue(signatureDrift(tick2, baseline) > 0f && signatureDrift(tick2, probed) > 0f)
    }

    /** 一枚占 12 个采样点的棋子，左端在 [offset] */
    private fun pieceAt(offset: Int) = IntArray(n).also { f -> for (i in offset until offset + 12) f[i] = 1 }
}
