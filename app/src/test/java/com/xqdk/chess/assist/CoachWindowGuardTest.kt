package com.xqdk.chess.assist

import android.content.Context
import android.media.projection.MediaProjection
import android.os.Binder
import android.provider.Settings
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSettings
import java.lang.reflect.Proxy

/**
 * 教练窗建窗守卫回归（2026-12-27，#7 拆分后并发审查）：
 * 教练窗与主面板同属录屏会话生命周期，bind-only（无录屏会话）服务不得新建教练窗，
 * 即使悬浮窗权限已授予。此前 ensureCoachWindow 只查 overlayClosed 与权限，缺
 * mediaProjection 守卫。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CoachWindowGuardTest {

    /** 构造仅用于非空判定的 MediaProjection 替身（真实绑定回调在测试中不会被调用） */
    private fun fakeProjection(): MediaProjection {
        val iface = Class.forName("android.media.projection.IMediaProjection")
        val binder = Binder()
        val impl = Proxy.newProxyInstance(iface.classLoader, arrayOf(iface)) { _, method, args ->
            when (method.name) {
                "asBinder" -> binder
                else -> when (method.returnType.name) {
                    "boolean" -> true
                    "int" -> args?.firstOrNull() ?: 0
                    else -> null
                }
            }
        }
        return Class.forName("android.media.projection.MediaProjection")
            .getConstructor(Context::class.java, iface)
            .newInstance(RuntimeEnvironment.getApplication(), impl) as MediaProjection
    }

    @Test
    fun `无录屏会话时不建教练窗`() {
        ShadowSettings.setCanDrawOverlays(true)
        try {
            assertTrue(
                "前置：Robolectric 悬浮窗权限应已授予",
                Settings.canDrawOverlays(RuntimeEnvironment.getApplication()),
            )
            val controller = Robolectric.buildService(ScreenAssistService::class.java).create()
            val service = controller.get()

            val coach = service.coach.ensureCoachWindow()

            assertNull("无录屏会话时 ensureCoachWindow 必须返回 null", coach)
            assertNull("无录屏会话时不得建出教练窗", service.coachState.coachView)
            controller.destroy()
        } finally {
            ShadowSettings.setCanDrawOverlays(false)
        }
    }

    @Test
    fun `有录屏会话且已授权时正常建教练窗并登记窗口管理器`() {
        ShadowSettings.setCanDrawOverlays(true)
        try {
            val controller = Robolectric.buildService(ScreenAssistService::class.java).create()
            val service = controller.get()
            service.captureState.mediaProjection = fakeProjection()

            val coach = service.coach.ensureCoachWindow()

            assertNotNull("有录屏会话且已授权时必须建出教练窗", coach)
            assertSame("coachView 应登记刚建出的教练窗", coach, service.coachState.coachView)
            assertNotNull(
                "建窗后必须登记 windowManager 供 removeCoachWindow 使用",
                service.overlayState.windowManager,
            )
            service.coach.removeCoachWindow()
            assertNull("移除后 coachView 必须清空", service.coachState.coachView)
            controller.destroy()
        } finally {
            ShadowSettings.setCanDrawOverlays(false)
        }
    }
}
