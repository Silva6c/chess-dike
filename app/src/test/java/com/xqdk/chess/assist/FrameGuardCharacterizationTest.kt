/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess.assist

import android.os.Handler
import android.os.Looper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config

/**
 * 特征测试（#7 拆分前锁定现状）：帧处理入口 `handleFrame` 的各道守卫，以及兜底
 * tick `frameTick` 的静默条件。
 *
 * 线程归属：`handleFrame` 与 `frameTick` 在生产环境都是 worker 线程（assist-worker
 * HandlerThread）串行执行的逻辑；本测试经 `service.pipeline` 直接同步调用并断言
 * 同步可见的状态，不依赖 worker 队列的异步执行结果。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FrameGuardCharacterizationTest {

    private class Svc(val controller: ServiceController<ScreenAssistService>, val service: ScreenAssistService)

    private fun newService(): Svc {
        val controller = Robolectric.buildService(ScreenAssistService::class.java).create()
        val service = controller.get()
        awaitStartupSettled(service)
        muteOpenBook(service)
        return Svc(controller, service)
    }

    // ==================== 私有成员访问（集中于此） ====================

    private fun field(name: String) =
        ScreenAssistService::class.java.getDeclaredField(name).apply { isAccessible = true }

    /** 调用 handleFrame，返回 FrameOutcome 的名字（SKIPPED / MISS / TRACKED） */
    private fun handleFrame(service: ScreenAssistService, frame: Frame): String =
        service.pipeline.handleFrame(frame).name

    /** 取帧管线控制器的 frameTick（匿名 Runnable） */
    private fun frameTick(service: ScreenAssistService): Runnable =
        service.pipeline.frameTick

    /**
     * 装好"尺寸相符、画面静止、YOLO 引擎但无检测器"的帧处理前置状态：除被测守卫外，
     * 其余环节均不会拦下 4×4 帧，且不会触发任何识别/保存之外的重活。
     */
    private fun prepareStaticYoloFrame(s: Svc, lastMotionTs: Long = 0L) {
        s.service.captureState.captureW = 4
        s.service.captureState.captureH = 4
        s.service.pipelineState.lastMotionTs = lastMotionTs
        s.service.pipelineState.motionWaitStart = 0L
        s.service.analysisState.engineName = ScreenAssistService.ENGINE_YOLO
        s.service.analysisState.yoloDetector = null
        s.service.sessionState.recMissStreak = 0
    }

    /**
     * onCreate 的 initEngine 会把 ONNX 模型加载丢到后台线程；单测宿主 JVM 无 native
     * 推理库，加载必然失败并回退 YOLO，同时由后台线程写一条状态文案。不等待它落定，
     * 后台 setStatus/engineName 回退可能在断言前覆盖状态。后台线程先置 engineName
     * 再 setStatus，两步依次等待（上限 10 秒）。
     */
    private fun awaitStartupSettled(service: ScreenAssistService) {
        val deadline = System.currentTimeMillis() + 10_000
        while (service.analysisState.engineName == "onnx" && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        while (service.overlayState.lastStatusText == "未启动" && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
    }

    /** 置位 openBookFailed，让 worker 线程的 scheduleAnalysis 查询开局库时直接降级返回 null */
    private fun muteOpenBook(service: ScreenAssistService) {
        service.analysisState.openBookFailed = true
    }

    /** 让主线程队列跑完再销毁 */
    private fun settle(s: Svc) {
        shadowOf(Looper.getMainLooper()).idle()
        s.controller.destroy()
    }

    // ==================== 测试用例 ====================

    @Test
    fun `暂停时丢帧`() {
        val s = newService()
        prepareStaticYoloFrame(s)
        s.service.sessionState.paused = true

        val outcome = handleFrame(s.service, Frame(4, 4, IntArray(16)))

        assertEquals("暂停时 handleFrame 必须直接返回 SKIPPED", "SKIPPED", outcome)
        assertNull("暂停早退未走到保存那一步，lastFrame 仍应为 null", s.service.pipelineState.lastFrame)
        settle(s)
    }

    @Test
    fun `手动模式丢帧`() {
        val s = newService()
        prepareStaticYoloFrame(s)
        s.service.sessionState.manualMode = true

        val outcome = handleFrame(s.service, Frame(4, 4, IntArray(16)))

        assertEquals("手动模式下 handleFrame 必须直接返回 SKIPPED", "SKIPPED", outcome)
        assertNull("手动模式早退不得保存 lastFrame", s.service.pipelineState.lastFrame)
        settle(s)
    }

    @Test
    fun `尺寸相符的帧会先存为补帧帧`() {
        val s = newService()
        prepareStaticYoloFrame(s)
        val frame = Frame(4, 4, IntArray(16))

        val outcome = handleFrame(s.service, frame)

        assertEquals("无 YOLO 检测器时返回 SKIPPED", "SKIPPED", outcome)
        val saved = s.service.pipelineState.lastFrame
        assertNotNull("保存 lastFrame 发生在检测器缺失判断之前，应已存下该帧", saved)
        assertEquals("存下的补帧帧宽度应为 4", 4, saved!!.width)
        assertEquals("存下的补帧帧高度应为 4", 4, saved.height)
        assertSame("lastFrame 保存的应是传入的这一帧引用", frame, saved)
        settle(s)
    }

    @Test
    fun `画面仍在运动时丢帧并开始等待`() {
        val s = newService()
        prepareStaticYoloFrame(s, lastMotionTs = System.currentTimeMillis())

        val outcome = handleFrame(s.service, Frame(4, 4, IntArray(16)))

        assertEquals("画面刚运动过（未达停稳门槛）时返回 SKIPPED", "SKIPPED", outcome)
        assertTrue(
            "首次进入停稳等待应记录 motionWaitStart",
            s.service.pipelineState.motionWaitStart != 0L,
        )
        assertNull("运动中的帧不得写入 lastFrame", s.service.pipelineState.lastFrame)
        settle(s)
    }

    @Test
    fun `无 YOLO 检测器时丢帧并累计失败`() {
        val s = newService()
        prepareStaticYoloFrame(s)
        assertEquals("前提：识别失败计数从 0 起", 0, s.service.sessionState.recMissStreak)

        val outcome = handleFrame(s.service, Frame(4, 4, IntArray(16)))

        assertEquals("无检测器时返回 SKIPPED", "SKIPPED", outcome)
        assertEquals("缺 YOLO 检测器应累计一次识别失败", 1, s.service.sessionState.recMissStreak)
        settle(s)
    }

    @Test
    fun `帧 tick 在无录屏时静默`() {
        val s = newService()
        assertNull("前提：未开始录屏，mediaProjection 为 null", s.service.captureState.mediaProjection)
        assertFalse("前提：无待处理帧", s.service.pipelineState.pendingFrame)

        val tick = frameTick(s.service)
        tick.run()

        assertNull("无录屏时 tick 直接返回，不改动 mediaProjection", s.service.captureState.mediaProjection)
        assertFalse("无录屏时 tick 不得置 pendingFrame", s.service.pipelineState.pendingFrame)
        // 给 worker 的 Looper 一个执行机会：排一条栅栏任务并等待它跑完，确认 tick 未抛异常打死线程
        val handler = field("workerHandler").get(s.service) as Handler
        val latch = CountDownLatch(1)
        handler.post { latch.countDown() }
        assertTrue("worker 线程应仍能处理后续任务", latch.await(5, TimeUnit.SECONDS))
        assertNull("tick 之后仍无录屏会话", s.service.captureState.mediaProjection)
        assertFalse("tick 之后仍无待处理帧", s.service.pipelineState.pendingFrame)
        settle(s)
    }

    @Test
    fun `待切换引擎先于暂停守卫应用`() {
        val s = newService()
        // 注意：启动收尾会令 engineName 从 "onnx" 回退，必须在收尾之后再读当前引擎
        val current = s.service.analysisState.engineName
        val other = if (current == ScreenAssistService.ENGINE_ONNX) {
            ScreenAssistService.ENGINE_YOLO
        } else {
            ScreenAssistService.ENGINE_ONNX
        }
        s.service.sessionState.paused = true
        s.service.analysisState.pendingEngine = other
        assertEquals("前提：切换请求已挂起", other, s.service.analysisState.pendingEngine)

        val outcome = handleFrame(s.service, Frame(4, 4, IntArray(16)))

        assertEquals("暂停仍应跳过本帧识别", "SKIPPED", outcome)
        assertNull(
            "切换请求在 paused/manualMode 早退之前被消费：pendingEngine 应已清空",
            s.service.analysisState.pendingEngine,
        )
        settle(s)
    }
}
