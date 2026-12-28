package com.xqdk.chess.assist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 回归（2026-12-20 AnalysisEngine 顶层 catch(Throwable)）：引擎线程循环内各处只
 * catch(Exception)，Error（OOM / NoClassDefFoundError，以及自愈回调自身再抛）会绕过
 * 自愈直接打死 analysis-engine 线程，且 started 闩不复位——UI 永远停在"预热中/
 * 思考中"。两例覆盖：致命出口直测、真实线程路径（JVM 无 pikafish 原生库，启动必败；
 * 监听器在失败回调上再抛 Error，旧代码此处线程静默死亡）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AnalysisEngineFatalTest {

    private open class RecordingListener : AnalysisEngine.Listener {
        val errors = ArrayList<String>()
        override fun onEngineReady() = Unit
        override fun onSearchUpdate(result: AnalysisResult) = Unit
        override fun onSearchDone(result: AnalysisResult) = Unit
        override fun onEngineError(message: String) {
            errors.add(message)
        }
    }

    /** 首次收到任何引擎错误即抛 Error：模拟自愈回调链自身再抛（catch(Exception) 接不住） */
    private class ExplodingListener : RecordingListener() {
        var exploded = false
        override fun onEngineError(message: String) {
            super.onEngineError(message)
            if (!exploded) {
                exploded = true
                throw AssertionError("fatal-test")
            }
        }
    }

    @Test
    fun `handleFatalThrowable 走 onEngineError 而不是静默死亡`() {
        val listener = RecordingListener()
        val engine = AnalysisEngine(RuntimeEnvironment.getApplication(), listener)

        engine.handleFatalThrowable(OutOfMemoryError("test"))

        assertEquals(listOf("分析线程异常（OutOfMemoryError），请重新连线"), listener.errors)
        assertFalse("致命异常后引擎不得处于就绪态", engine.isReadyForTest())
        engine.shutdown()
    }

    @Test
    fun `引擎线程遇 Error 后上报分析线程异常并复位启动闩`() {
        val listener = ExplodingListener()
        val engine = AnalysisEngine(RuntimeEnvironment.getApplication(), listener)

        engine.start()
        // 旧代码：线程被 Error 打死且 started 恒为 true（本断言超时失败即复现）
        val deadline = System.currentTimeMillis() + 20_000
        while (engine.isStartedForTest() && System.currentTimeMillis() < deadline) {
            Thread.sleep(50)
        }

        assertFalse("引擎线程应已退出（started 闩复位）", engine.isStartedForTest())
        assertTrue(
            "应上报分析线程异常，实际收到的错误: ${listener.errors}",
            listener.errors.any { it.startsWith("分析线程异常（") },
        )
        engine.shutdown()
    }
}
