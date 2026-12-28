package com.xqdk.chess.assist

import android.app.NotificationManager
import android.content.Context
import android.os.Looper
import android.view.WindowManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
import java.time.Duration

/**
 * 特征测试（#7 拆分前锁定现状）：状态文本与通知门闩（setStatus /
 * notifyStatusChanged）、悬浮窗与教练窗建窗守卫（ensureOverlay /
 * ensureCoachWindow）、渲染请求（postRender / throttledPostRender）。
 *
 * 断言的是 ScreenAssistService 当前的实际行为，拆分后不得变化。对私有成员的
 * 反射访问全部集中在文件顶部的辅助函数里，拆分后整体替换即可。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StatusAndOverlayGuardTest {

    private class Svc(val controller: ServiceController<ScreenAssistService>, val service: ScreenAssistService)

    private fun newService(): Svc {
        val controller = Robolectric.buildService(ScreenAssistService::class.java).create()
        val service = controller.get()
        awaitStartupSettled(service)
        muteOpenBook(service)
        // 放干启动期后台线程 setStatus 投递到主线程的渲染与覆盖清理消息
        repeat(5) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        shadowOf(Looper.getMainLooper()).idle()
        return Svc(controller, service)
    }

    // ==================== 私有成员反射访问（集中于此，拆分后整体替换） ====================

    private fun setStatus(service: ScreenAssistService, text: String) {
        service.overlay.setStatus(text)
    }

    private fun statusText(s: Svc): String = s.service.overlayState.lastStatusText

    private fun statusOverride(s: Svc): String? = s.service.overlayState.statusOverrideText

    private fun lastNotified(s: Svc): String? = s.service.overlayState.lastNotifiedText

    private fun setForegroundActive(s: Svc, value: Boolean) {
        s.service.overlayState.foregroundActive = value
    }

    private fun setOverlayClosed(s: Svc, value: Boolean) {
        s.service.overlayState.overlayClosed = value
    }

    private fun ensureOverlay(s: Svc): Any? = s.service.overlay.ensureOverlay()

    private fun ensureCoachWindow(s: Svc): Any? = s.service.coach.ensureCoachWindow()

    private fun postRender(s: Svc) {
        s.service.overlay.postRender()
    }

    private fun throttledPostRender(s: Svc) {
        s.service.overlay.throttledPostRender()
    }

    private fun renderPending(s: Svc): Boolean = s.service.overlayState.renderPending

    private fun renderThrottlePending(s: Svc): Boolean =
        s.service.overlayState.renderThrottlePending

    private fun lastRenderAt(s: Svc): Long = s.service.overlayState.lastRenderAt

    private fun setLastRenderAt(s: Svc, value: Long) {
        s.service.overlayState.lastRenderAt = value
    }

    /**
     * onCreate 的 initEngine 会把 ONNX 模型加载丢到后台线程；单测宿主 JVM 无 native
     * 推理库，加载必然失败并回退 YOLO，同时由后台线程写一条状态文案。不等待它落定，
     * 这条后台 setStatus 可能在断言前覆盖被测分支写入的 lastStatusText。后台线程先
     * 置 engineName 再 setStatus，两步依次等待（上限 10 秒）。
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

    /**
     * 置位 openBookFailed，让 worker 线程的 scheduleAnalysis 查询开局库时直接降级
     * 返回 null（避免测试里解包 71MB 桔库资产拖慢全量）。本类路径未必触发，
     * 统一静音以防万一。
     */
    private fun muteOpenBook(service: ScreenAssistService) {
        service.analysisState.openBookFailed = true
    }

    /** 当前 WindowManager 的窗口列表（Robolectric 记录 addView 过的窗口） */
    private fun overlayWindowViews(): List<Any> {
        val app = RuntimeEnvironment.getApplication()
        val wm = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return (shadowOf(wm) as ShadowWindowManagerImpl).views
    }

    private fun notificationManager(): NotificationManager =
        RuntimeEnvironment.getApplication().getSystemService(NotificationManager::class.java)

    /** 让主线程队列跑完再销毁 */
    private fun settle(s: Svc) {
        shadowOf(Looper.getMainLooper()).idle()
        s.controller.destroy()
    }

    // ==================== 测试用例 ====================

    @Test
    fun `状态文本更新并只覆盖一次渲染`() {
        val s = newService()

        setStatus(s.service, "甲")

        assertEquals("setStatus 应更新 lastStatusText", "甲", statusText(s))
        assertEquals("setStatus 应同时写入瞬时覆盖文案", "甲", statusOverride(s))

        shadowOf(Looper.getMainLooper()).idle()

        assertNull("主线程消费一次渲染后覆盖文案应失效", statusOverride(s))
        assertEquals("覆盖失效后 lastStatusText 仍保留状态文本", "甲", statusText(s))
        settle(s)
    }

    @Test
    fun `非前台不推送通知`() {
        val s = newService()
        assertFalse("前提：默认非前台", s.service.overlayState.foregroundActive)

        setStatus(s.service, "乙")

        assertNull("非前台时 setStatus 不得写 lastNotifiedText", lastNotified(s))
        assertEquals("非前台时通知栏不得出现通知", 0, shadowOf(notificationManager()).size())
        settle(s)
    }

    @Test
    fun `前台且未收场时推送通知`() {
        val s = newService()
        setForegroundActive(s, true)

        setStatus(s.service, "丙")

        assertEquals("前台时 setStatus 应记录已推送文本", "丙", lastNotified(s))
        val nm = notificationManager()
        assertEquals("前台时 setStatus 应推送一条通知", 1, shadowOf(nm).size())
        assertTrue("通知应以 NOTIF_ID(1001) 登记", shadowOf(nm).getNotification(1001) != null)
        settle(s)
    }

    @Test
    fun `无录屏会话时不建悬浮窗`() {
        val s = newService()

        val panel = ensureOverlay(s)

        assertNull("无录屏会话时 ensureOverlay 应返回 null", panel)
        assertTrue("无录屏会话时不得有悬浮窗窗口，实际=${overlayWindowViews().size}", overlayWindowViews().isEmpty())
        settle(s)
    }

    @Test
    fun `收场后渲染为空操作`() {
        val s = newService()
        setOverlayClosed(s, true)

        postRender(s)
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue("收场后 postRender 不得建窗，实际=${overlayWindowViews().size}", overlayWindowViews().isEmpty())
        assertFalse("收场后渲染待办应已在主线程消费完毕", renderPending(s))
        settle(s)
    }

    @Test
    fun `收场后不建教练窗`() {
        val s = newService()
        setOverlayClosed(s, true)

        val coach = ensureCoachWindow(s)

        assertNull("收场后 ensureCoachWindow 应返回 null", coach)
        assertTrue("收场后不得有教练窗窗口，实际=${overlayWindowViews().size}", overlayWindowViews().isEmpty())
        settle(s)
    }

    @Test
    fun `渲染节流`() {
        val s = newService()
        assertEquals("前提：lastRenderAt 初值为 0", 0L, lastRenderAt(s))

        // 窗口外（距上次渲染 >= 120ms）：立即更新 lastRenderAt 并 postRender
        throttledPostRender(s)
        val firstAt = lastRenderAt(s)
        assertTrue("窗口外调用应更新 lastRenderAt，实际=$firstAt", firstAt > 0L)
        assertTrue("窗口外调用应直接排队渲染", renderPending(s))
        assertFalse("窗口外调用不应进入补绘挂起", renderThrottlePending(s))
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse("主线程处理后渲染待办已清空", renderPending(s))

        // 窗口内（距上次渲染 < 120ms）：不立即 postRender，改为登记一次延迟补绘
        val oldAt = System.currentTimeMillis() - 60
        setLastRenderAt(s, oldAt)
        throttledPostRender(s)
        assertTrue("窗口内调用应挂起补绘", renderThrottlePending(s))
        assertFalse("窗口内调用不得立即排队渲染", renderPending(s))
        assertEquals("窗口内调用不得改写 lastRenderAt", oldAt, lastRenderAt(s))

        // 推进主线程时钟越过剩余节流窗口：补绘落定，lastRenderAt 刷新
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
        assertFalse("补绘执行后应清除挂起标记", renderThrottlePending(s))
        assertTrue(
            "补绘执行后应刷新 lastRenderAt，原值=$oldAt 新值=${lastRenderAt(s)}",
            lastRenderAt(s) > oldAt,
        )
        settle(s)
    }
}
