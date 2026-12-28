package com.xqdk.chess.assist

import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 引擎会话锁与 ONNX 角点复位锁回归（2026-12-27，#7 拆分后并发审查）：
 * - 分析引擎安装必须持 engineStateLock 并校验采集会话代际，防止建屏后立即系统停止
 *   时主线程仍启动一个无人回收的孤儿引擎；
 * - 系统停止按会话代际摘引擎，不误停期间重新授权建起的新会话引擎；
 * - 几何复位使 ONNX 角点缓存失效时必须持 onnxEngineLock，不得绕锁做复合操作。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AssistEngineLockTest {

    private class NoopListener : AnalysisEngine.Listener {
        override fun onEngineReady() = Unit
        override fun onSearchUpdate(result: AnalysisResult) = Unit
        override fun onSearchDone(result: AnalysisResult) = Unit
        override fun onEngineError(message: String) = Unit
    }

    private fun engineShutdown(engine: AnalysisEngine): Boolean =
        AnalysisEngine::class.java.getDeclaredField("shuttingDown").apply { isAccessible = true }
            .getBoolean(engine)

    @Test
    fun `会话已失效时安装引擎被拒绝且不启动`() {
        val controller = Robolectric.buildService(ScreenAssistService::class.java).create()
        val service = controller.get()
        val engine = AnalysisEngine(service, NoopListener())
        service.captureState.captureSession = 3

        val installed = service.analysis.installAnalysisEngine(engine, session = 2)

        assertFalse("代际不符的会话不得安装引擎", installed)
        assertNull("引擎引用不得被无效会话占据", service.analysisState.analysisEngine)
        assertEquals("engineSession 不得写入", -1, service.analysisState.engineSession)
        assertFalse("被拒绝的引擎不得启动（不产生引擎线程）", engine.isStartedForTest())
        assertTrue("被拒绝的引擎必须 shutdown 释放执行器", engineShutdown(engine))
        controller.destroy()
    }

    @Test
    fun `会话匹配时安装引擎成功并可按会话摘除`() {
        val controller = Robolectric.buildService(ScreenAssistService::class.java).create()
        val service = controller.get()
        val engine = AnalysisEngine(service, NoopListener())
        service.captureState.captureSession = 4

        assertTrue(service.analysis.installAnalysisEngine(engine, session = 4))
        assertSame(engine, service.analysisState.analysisEngine)
        assertEquals(4, service.analysisState.engineSession)
        assertTrue("安装成功应启动引擎", engine.isStartedForTest())

        val taken = service.analysis.takeAnalysisEngineForSession(4)
        assertSame("按会话摘除应拿到同一引擎实例", engine, taken)
        assertNull(service.analysisState.analysisEngine)
        assertEquals("摘除后 engineSession 必须复位", -1, service.analysisState.engineSession)
        service.analysis.shutdownEngine(taken)
        controller.destroy()
    }

    @Test
    fun `系统停止按会话代际停引擎`() {
        val controller = Robolectric.buildService(ScreenAssistService::class.java).create()
        val service = controller.get()
        val old = AnalysisEngine(service, NoopListener())
        service.captureState.captureSession = 0
        service.analysisState.analysisEngine = old
        service.analysisState.engineSession = 0

        service.handleProjectionStopped(0)

        assertNull("本会话引擎引用必须摘下", service.analysisState.analysisEngine)
        assertEquals(-1, service.analysisState.engineSession)
        assertTrue("本会话引擎必须停机", engineShutdown(old))
        controller.destroy()
    }

    @Test
    fun `迟到的旧会话停止不得摘停新会话引擎`() {
        val controller = Robolectric.buildService(ScreenAssistService::class.java).create()
        val service = controller.get()
        val fresh = AnalysisEngine(service, NoopListener())
        service.captureState.captureSession = 2
        service.analysisState.analysisEngine = fresh
        service.analysisState.engineSession = 2

        // 旧会话（代际 1）的摘除与收场回调都不得波及代际 2 的引擎
        assertNull(service.analysis.takeAnalysisEngineForSession(1))
        service.handleProjectionStopped(1)

        assertSame("新会话引擎不得被摘走", fresh, service.analysisState.analysisEngine)
        assertEquals(2, service.analysisState.engineSession)
        assertFalse("新会话引擎不得被旧回调停机", engineShutdown(fresh))
        controller.destroy()
    }

    @Test
    fun `旧引擎迟到回调不得污染新会话状态`() {
        val controller = Robolectric.buildService(ScreenAssistService::class.java).create()
        val service = controller.get()
        service.overlayState.overlayClosed = false
        val oldEngine = AnalysisEngine(service, NoopListener())
        val oldListener = service.analysis.newSessionListener(1)
        oldListener.bind(oldEngine)
        val newEngine = AnalysisEngine(service, NoopListener())
        service.captureState.captureSession = 2
        service.analysisState.engineSession = 2
        service.analysisState.analysisEngine = newEngine
        service.analysisState.engineReady = false
        service.analysisState.engineErrorText = null

        oldListener.onEngineReady()
        oldListener.onEngineError("旧会话错误")

        assertFalse("旧引擎 onEngineReady 不得置新会话 engineReady", service.analysisState.engineReady)
        assertNull("旧引擎 onEngineError 不得写新会话错误文案", service.analysisState.engineErrorText)

        val newListener = service.analysis.newSessionListener(2)
        newListener.bind(newEngine)
        newListener.onEngineError("新会话错误")
        assertTrue(
            "当前引擎回调必须放行",
            service.analysisState.engineErrorText?.contains("新会话错误") == true,
        )
        service.analysis.shutdownEngine(newEngine)
        controller.destroy()
    }

    @Test
    fun `旧引擎回调校验与新会话安装互斥`() {
        val controller = Robolectric.buildService(ScreenAssistService::class.java).create()
        val service = controller.get()
        val oldEngine = AnalysisEngine(service, NoopListener())
        val oldListener = service.analysis.newSessionListener(1)
        oldListener.bind(oldEngine)
        val newEngine = AnalysisEngine(service, NoopListener())
        service.analysisState.engineSession = 1
        service.analysisState.analysisEngine = oldEngine
        service.analysisState.engineReady = false
        service.analysisState.engineErrorText = null

        val lock = service.analysisState.engineStateLock
        val locked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val swapper = Thread {
            synchronized(lock) {
                locked.countDown()
                assertTrue("前置：等待放行", release.await(5, TimeUnit.SECONDS))
                // 持引擎锁完成会话切换：回调若与安装并行会绕过校验
                service.analysisState.engineSession = 2
                service.analysisState.analysisEngine = newEngine
            }
        }.apply { start() }
        assertTrue("前置：engineStateLock 已持有", locked.await(2, TimeUnit.SECONDS))

        val callbackStarted = CountDownLatch(1)
        val callback = Thread {
            callbackStarted.countDown()
            oldListener.onEngineReady()
        }.apply { start() }
        assertTrue(callbackStarted.await(2, TimeUnit.SECONDS))

        var blocked = false
        val deadline = System.currentTimeMillis() + 2_000
        while (System.currentTimeMillis() < deadline) {
            if (callback.state == Thread.State.BLOCKED) {
                blocked = true
                break
            }
            Thread.sleep(5)
        }
        assertTrue("回调校验与转发必须在 engineStateLock 内串行（不得与安装并行）", blocked)

        release.countDown()
        callback.join(2_000)
        swapper.join(2_000)
        assertFalse("旧回调不得在新会话安装后污染 engineReady", service.analysisState.engineReady)
        assertNull("旧回调不得污染新会话错误文案", service.analysisState.engineErrorText)
        controller.destroy()
    }

    @Test
    fun `几何复位使 ONNX 角点失效时持 onnxEngineLock`() {
        val controller = Robolectric.buildService(ScreenAssistService::class.java).create()
        val service = controller.get()
        // 等 onCreate 的 ONNX 后台加载落定（单测环境无模型/native，必失败回退 YOLO），
        // 否则加载线程的收尾赋值会覆盖下面注入的识别器实例
        val deadline = System.currentTimeMillis() + 5_000
        while (service.analysisState.engineName == "onnx" && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertTrue("ONNX 加载线程必须在等待窗口内落定", service.analysisState.engineName != "onnx")
        val recognizer = OnnxBoardRecognizer(RuntimeEnvironment.getApplication().assets)
        val cornersField = OnnxBoardRecognizer::class.java.getDeclaredField("cachedCorners")
            .apply { isAccessible = true }
        cornersField.set(recognizer, floatArrayOf(1f, 2f, 3f, 4f))
        service.analysisState.onnxEngine = recognizer

        val lockHeld = CountDownLatch(1)
        val releaseLock = CountDownLatch(1)
        val holder = Thread {
            synchronized(service.analysisState.onnxEngineLock) {
                lockHeld.countDown()
                releaseLock.await(5, TimeUnit.SECONDS)
            }
        }.apply { start() }
        assertTrue("前置：onnxEngineLock 已持有", lockHeld.await(2, TimeUnit.SECONDS))

        val aboutToInvoke = CountDownLatch(1)
        val resetDone = CountDownLatch(1)
        val worker = Thread {
            aboutToInvoke.countDown()
            ScreenAssistService::class.java.getDeclaredMethod("resetRecognitionForGeometryChange")
                .apply { isAccessible = true }
                .invoke(service)
            resetDone.countDown()
        }.apply { start() }
        assertTrue("前置：几何复位线程已准备调用", aboutToInvoke.await(2, TimeUnit.SECONDS))

        var blocked = false
        val blockedDeadline = System.currentTimeMillis() + 2_000
        while (System.currentTimeMillis() < blockedDeadline) {
            if (resetDone.count == 0L) break
            if (worker.state == Thread.State.BLOCKED) {
                blocked = true
                break
            }
            Thread.sleep(5)
        }
        assertTrue("几何复位线程必须阻塞在 onnxEngineLock 上", blocked)
        assertFalse("持锁期间几何复位不得完成", resetDone.await(50, TimeUnit.MILLISECONDS))
        assertEquals(
            "持锁期间角点缓存不得被清",
            1f, (cornersField.get(recognizer) as FloatArray)[0], 0f,
        )

        releaseLock.countDown()
        assertTrue("解锁后几何复位应完成", resetDone.await(5, TimeUnit.SECONDS))
        assertNull("解锁后角点缓存必须已失效", cornersField.get(recognizer))
        holder.join(5_000)
        worker.join(5_000)
        shadowOf(Looper.getMainLooper()).idle()
        controller.destroy()
    }
}
