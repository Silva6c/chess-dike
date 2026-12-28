package com.xqdk.chess.assist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 回归（2026-12-20 引擎/开局库释放修复）：此前 AnalysisEngine.shutdown 与
 * openBook.close 只挂在 onDestroy；用户关窗后服务仍被连线页绑定（按 Home 去下棋
 * 不销毁本页），onDestroy 不执行——pikafish 进程与 SQLite 句柄一直空转到页面销毁。
 * 修复 = 会话收场前移到 stopGuidance，并清空旧盘面/建议（重开后不得渲染上一局）。
 *
 * worker 是真实 HandlerThread（非 Robolectric 受控 Looper），收场任务经队列异步
 * 执行，断言用轮询等待。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AssistSessionReleaseTest {

    private class NoopListener : AnalysisEngine.Listener {
        override fun onEngineReady() = Unit
        override fun onSearchUpdate(result: AnalysisResult) = Unit
        override fun onSearchDone(result: AnalysisResult) = Unit
        override fun onEngineError(message: String) = Unit
    }

    private fun engineShutdown(engine: AnalysisEngine): Boolean =
        AnalysisEngine::class.java.getDeclaredField("shuttingDown").apply { isAccessible = true }
            .getBoolean(engine)

    /** 轮询等待条件成立（worker 队列任务异步执行） */
    private fun await(what: String, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!cond() && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertTrue("等待超时：$what", cond())
    }

    @Test
    fun `停止指导即释放引擎，二次调用幂等`() {
        val controller = Robolectric.buildService(ScreenAssistService::class.java).create()
        val service = controller.get()
        val engine = AnalysisEngine(service, NoopListener())
        service.analysisState.analysisEngine = engine
        assertTrue(service.analysisState.analysisEngine != null)

        service.stopGuidance()
        service.stopGuidance()

        assertFalse("关窗后不得残留引擎引用（此前要等 onDestroy）", service.analysisState.analysisEngine != null)
        // 真正的停机在 worker 队列里做（主线程只摘引用，不被 shutDown 的等待轮询卡住）
        await("引擎停机") { engineShutdown(engine) }
        assertTrue("引擎实例应已 shutdown", engineShutdown(engine))
        assertFalse(service.isCapturing())
        controller.destroy()
    }

    @Test
    fun `关窗后立即重开：被摘下的旧引擎停机，不波及新引擎`() {
        val controller = Robolectric.buildService(ScreenAssistService::class.java).create()
        val service = controller.get()
        val old = AnalysisEngine(service, NoopListener())
        val fresh = AnalysisEngine(service, NoopListener())
        service.analysisState.analysisEngine = old

        service.stopGuidance()
        // 主线程在 worker 尚未处理停机任务时就建起了新引擎（快速关→开的时序）
        service.analysisState.analysisEngine = fresh

        await("旧引擎停机") { engineShutdown(old) }
        assertTrue("新引擎不得被旧会话的停机任务顺带关掉", !engineShutdown(fresh))
        assertTrue(service.analysisState.analysisEngine != null)
        controller.destroy()
    }

    @Test
    fun `停止指导后旧盘面与建议被清空`() {
        val controller = Robolectric.buildService(ScreenAssistService::class.java).create()
        val service = controller.get()
        service.sessionState.currentPieces = IntArray(90)
        service.sessionState.currentFen = "9/9/9/9/9/9/9/9/9/9 w"

        service.stopGuidance()

        await("盘面清空") { service.sessionState.currentPieces == null }
        assertNull("上一局棋子不得留到下一次会话", service.sessionState.currentPieces)
        assertEquals("", service.sessionState.currentFen)
        controller.destroy()
    }

    @Test
    fun `bind-only 空转时停止指导同样安全`() {
        val controller = Robolectric.buildService(ScreenAssistService::class.java).create()
        val service = controller.get()

        service.stopGuidance()

        assertFalse(service.analysisState.analysisEngine != null)
        assertFalse(service.analysisState.openBook != null)
        controller.destroy()
    }
}
