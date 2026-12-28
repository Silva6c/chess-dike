package com.xqdk.chess.assist

import android.content.Context
import android.os.Looper
import android.view.View
import android.view.WindowManager
import com.xqdk.chess.assist.ui.OverlayAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowWindowManagerImpl

/**
 * 特征测试（#7 拆分前锁定现状）：悬浮窗面板动作——教练窗开关（TOGGLE_COACH）、
 * 识别引擎热切换（CYCLE_ENGINE）、关闭收场（CLOSE）。
 *
 * 直接反射调用 `ScreenAssistService.onOverlayAction`（生产环境经 workerHandler 投递
 * 到 worker 线程；CLOSE 例外，保持主线程执行），逐条锁定当前实际行为。#7 拆分后
 * 这些私有成员与分发方法会迁移，届时只需整体替换本文件顶部的反射访问辅助函数。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OverlayActionCoachEngineCloseTest {

    private class Svc(val controller: ServiceController<ScreenAssistService>, val service: ScreenAssistService)

    /**
     * 创建服务并等待 onCreate 起的 ONNX 后台加载线程收尾。
     * JVM 宿主无 onnxruntime native 库 → 加载必然失败并回退 YOLO，随后后台线程会
     * 异步 `setStatus("ONNX 引擎加载失败…")`；不等它落定，后续状态文案断言会被它
     * 偶发覆盖。等到"回退 YOLO 且回退文案已写出"或"加载成功（onnxEngine 非空）"
     * 后再放主线程队列。
     */
    private fun newService(): Svc {
        val controller = Robolectric.buildService(ScreenAssistService::class.java).create()
        val service = controller.get()
        awaitStartupSettled(service)
        muteOpenBook(service)
        return Svc(controller, service)
    }

    // ==================== 私有成员反射访问（集中于此，拆分后整体替换） ====================

    private fun action(service: ScreenAssistService, action: OverlayAction) {
        ScreenAssistService::class.java
            .getDeclaredMethod("onOverlayAction", OverlayAction::class.java)
            .apply { isAccessible = true }
            .invoke(service, action)
    }

    private fun engineName(service: ScreenAssistService): String =
        service.analysisState.engineName

    private fun pendingEngine(service: ScreenAssistService): String? =
        service.analysisState.pendingEngine

    private fun coachVisible(service: ScreenAssistService): Boolean =
        service.coachState.coachVisible

    private fun setCoachVisible(service: ScreenAssistService, value: Boolean) {
        service.coachState.coachVisible = value
    }

    private fun coachAutoShown(service: ScreenAssistService): Boolean =
        service.coachState.coachAutoShown

    private fun paused(service: ScreenAssistService): Boolean =
        service.sessionState.paused

    private fun setPaused(service: ScreenAssistService, value: Boolean) {
        service.sessionState.paused = value
    }

    private fun setProjectionStoppedBySystem(service: ScreenAssistService, value: Boolean) {
        service.captureState.projectionStoppedBySystem = value
    }

    private fun statusText(service: ScreenAssistService): String = service.getStatusText()

    /**
     * onCreate 的 initEngine 会把 ONNX 模型加载丢到后台线程；后台线程先置 engineName
     * 再 setStatus，两步依次等待（上限 10 秒，不用固定 sleep）。
     */
    private fun awaitStartupSettled(service: ScreenAssistService) {
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            val fallbackDone =
                service.analysisState.engineName != ScreenAssistService.ENGINE_ONNX &&
                    service.getStatusText().startsWith("ONNX 引擎加载失败")
            val loaded = service.analysisState.onnxEngine != null
            if (fallbackDone || loaded) break
            Thread.sleep(20)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    /**
     * 置位 openBookFailed，让 worker 线程的 scheduleAnalysis 查询开局库时直接降级
     * 返回 null（与同批特征测试一致的开局库静音，避免首次查询在单测里解包桔库资产）。
     */
    private fun muteOpenBook(service: ScreenAssistService) {
        service.analysisState.openBookFailed = true
    }

    /** 当前 WindowManager 里的窗口列表（ShadowWindowManagerImpl.getViews，静态共享登记） */
    private fun windowViews(): List<View> {
        val wm = RuntimeEnvironment.getApplication()
            .getSystemService(Context.WINDOW_SERVICE) as WindowManager
        // shadowOf(WindowManager) 静态类型是父类 ShadowWindowManager，getViews 在 Impl 子类
        return (shadowOf(wm) as ShadowWindowManagerImpl).views
    }

    /** 让主线程队列跑完再销毁 */
    private fun settle(s: Svc) {
        shadowOf(Looper.getMainLooper()).idle()
        s.controller.destroy()
    }

    // ==================== 测试用例 ====================

    @Test
    fun `教练窗开关切换`() {
        val s = newService()

        action(s.service, OverlayAction.TOGGLE_COACH)
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue("首次 TOGGLE_COACH 应打开教练窗", coachVisible(s.service))
        assertTrue("打开教练窗应置位 coachAutoShown（无棋盘时开窗门槛）", coachAutoShown(s.service))

        action(s.service, OverlayAction.TOGGLE_COACH)
        shadowOf(Looper.getMainLooper()).idle()

        assertFalse("再次 TOGGLE_COACH 应关闭教练窗", coachVisible(s.service))
        assertTrue(
            "关闭教练窗后 WindowManager 不得残留窗口，实际窗口数=${windowViews().size}",
            windowViews().isEmpty(),
        )

        s.controller.destroy()
        assertTrue(
            "服务销毁后 WindowManager 不得残留窗口，实际窗口数=${windowViews().size}",
            windowViews().isEmpty(),
        )
    }

    @Test
    fun `引擎热切换登记待切换并落盘`() {
        val s = newService()
        val current = engineName(s.service)
        assertTrue(
            "前提：当前引擎应为 ONNX 或 YOLO 之一，实际：$current",
            current == ScreenAssistService.ENGINE_ONNX || current == ScreenAssistService.ENGINE_YOLO,
        )
        val want = if (current == ScreenAssistService.ENGINE_ONNX) {
            ScreenAssistService.ENGINE_YOLO
        } else {
            ScreenAssistService.ENGINE_ONNX
        }

        action(s.service, OverlayAction.CYCLE_ENGINE)

        assertEquals("CYCLE_ENGINE 应把另一个引擎登记到 pendingEngine", want, pendingEngine(s.service))
        assertEquals(
            "热切换必须同步落盘（否则重开连线页按配置下发会静默回滚）",
            want,
            AssistConfig(s.service).recognizerEngine,
        )
        val status = statusText(s.service)
        assertTrue("状态文案应以“切换识别引擎”开头，实际：$status", status.startsWith("切换识别引擎"))
        settle(s)
    }

    @Test
    fun `关闭即收场`() {
        val s = newService()
        setPaused(s.service, false)
        setCoachVisible(s.service, true)
        // 预设系统停止标记，验证 CLOSE 路径确实把它复位（而非仅靠初值 false 巧合通过）
        setProjectionStoppedBySystem(s.service, true)
        assertFalse("前提：未暂停", paused(s.service))
        assertTrue("前提：教练窗开关已开", coachVisible(s.service))

        action(s.service, OverlayAction.CLOSE)

        assertTrue("CLOSE 应置收场标志 overlayClosed", s.service.overlayState.overlayClosed)
        assertTrue("CLOSE 应收起 paused=true", paused(s.service))
        assertFalse("CLOSE 应关闭教练窗 coachVisible=false", coachVisible(s.service))
        assertFalse("CLOSE 后不再处于采集中", s.service.isCapturing())
        assertFalse("用户主动关闭应复位系统停止标记", s.service.isProjectionStoppedBySystem())
        settle(s)
    }
}
