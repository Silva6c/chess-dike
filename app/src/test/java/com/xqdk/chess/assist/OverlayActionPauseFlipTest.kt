package com.xqdk.chess.assist

import android.os.Looper
import com.xqdk.chess.assist.ui.OverlayAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config

/**
 * 特征测试（#7 拆分前锁定现状）：悬浮窗面板动作——暂停/继续、翻轮次、闪电出着。
 *
 * 直接反射调用 `ScreenAssistService.onOverlayAction`（生产环境由悬浮窗动作经
 * workerHandler 投递到 worker 线程），逐条锁定当前实际行为。#7 拆分后这些私有
 * 成员与分发方法会迁移，届时只需整体替换本文件顶部的反射访问辅助函数。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OverlayActionPauseFlipTest {

    private class Svc(val controller: ServiceController<ScreenAssistService>, val service: ScreenAssistService)

    private fun newService(): Svc {
        val controller = Robolectric.buildService(ScreenAssistService::class.java).create()
        val service = controller.get()
        awaitStartupSettled(service)
        return Svc(controller, service)
    }

    // ==================== 私有成员反射访问（集中于此，拆分后整体替换） ====================

    private fun pausedOf(service: ScreenAssistService): Boolean = service.sessionState.paused

    private fun coachBaselineCpOf(service: ScreenAssistService): Int? =
        service.coachState.coachBaselineCp

    private fun setCoachBaselineCp(service: ScreenAssistService, cp: Int) {
        service.coachState.coachBaselineCp = cp
    }

    private fun trackerOf(service: ScreenAssistService): BoardTracker =
        service.sessionState.tracker

    private fun currentCanonicalOf(service: ScreenAssistService): Array<IntArray>? =
        service.sessionState.currentCanonical

    private fun setCurrentCanonical(service: ScreenAssistService, board: Array<IntArray>) {
        service.sessionState.currentCanonical = board
    }

    private fun currentFenOf(service: ScreenAssistService): String = service.sessionState.currentFen

    private fun statusTextOf(service: ScreenAssistService): String =
        service.overlayState.lastStatusText

    private fun action(service: ScreenAssistService, action: OverlayAction) {
        ScreenAssistService::class.java
            .getDeclaredMethod("onOverlayAction", OverlayAction::class.java)
            .apply { isAccessible = true }
            .invoke(service, action)
    }

    /**
     * onCreate 的 initEngine 会把 ONNX 模型加载丢到后台线程；单测宿主 JVM 无 native
     * 推理库，加载必然失败并回退 YOLO，同时由后台线程写一条状态文案（"ONNX 引擎
     * 加载失败…"）。不等待它落定，这条后台 setStatus 可能在断言前覆盖被测分支写入
     * 的 lastStatusText。后台线程先置 engineName 再 setStatus，两步依次等待。
     */
    private fun awaitStartupSettled(service: ScreenAssistService) {
        val deadline = System.currentTimeMillis() + 5_000
        while (service.analysisState.engineName == "onnx" && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        while (service.overlayState.lastStatusText == "未启动" && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
    }

    /** 让主线程队列跑完再销毁 */
    private fun settle(s: Svc) {
        shadowOf(Looper.getMainLooper()).idle()
        s.controller.destroy()
    }

    @Test
    fun `暂停再继续`() {
        val s = newService()
        action(s.service, OverlayAction.PAUSE)
        assertTrue("首次 PAUSE 应进入暂停", pausedOf(s.service))
        action(s.service, OverlayAction.PAUSE)
        assertFalse("再次 PAUSE 应恢复指导", pausedOf(s.service))
        settle(s)
    }

    @Test
    fun `暂停时教练窗基准一并清空`() {
        val s = newService()
        setCoachBaselineCp(s.service, 123)
        assertEquals("前提：基准已写入", 123, coachBaselineCpOf(s.service))

        action(s.service, OverlayAction.PAUSE)

        assertTrue("前提：已进入暂停", pausedOf(s.service))
        assertNull("暂停应清空教练窗基准 coachBaselineCp", coachBaselineCpOf(s.service))
        settle(s)
    }

    @Test
    fun `翻转轮次`() {
        val s = newService()
        val start = AssistBoard.canonicalStart()
        setCurrentCanonical(s.service, start)
        val tracker = trackerOf(s.service)
        val before = tracker.redGo

        action(s.service, OverlayAction.FLIP_TURN)

        assertEquals("FLIP_TURN 应取反走子方 redGo", !before, tracker.redGo)
        assertEquals(
            "FLIP_TURN 应按新轮次由 canonical 重建 currentFen",
            AssistBoard.toFen(start, tracker.redGo),
            currentFenOf(s.service),
        )
        settle(s)
    }

    @Test
    fun `无盘面时翻转轮次安全`() {
        val s = newService()
        assertNull("前提：currentCanonical 为 null", currentCanonicalOf(s.service))
        val tracker = trackerOf(s.service)
        val before = tracker.redGo

        action(s.service, OverlayAction.FLIP_TURN)

        assertEquals("无盘面时轮次仍按分支取反", !before, tracker.redGo)
        assertEquals("无盘面时不得重建 FEN，保持空串", "", currentFenOf(s.service))
        settle(s)
    }

    @Test
    fun `闪电出着在无引擎时提示无搜索`() {
        val s = newService()
        assertNull("前提：当前无分析引擎", s.service.analysisState.analysisEngine)

        action(s.service, OverlayAction.FLASH_STOP)

        val status = statusTextOf(s.service)
        assertTrue("无引擎时闪电出着应提示没有思考中的搜索，实际：$status", status.contains("没有思考中的搜索"))
        settle(s)
    }
}
