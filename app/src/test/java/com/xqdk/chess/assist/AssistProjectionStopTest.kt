package com.xqdk.chess.assist

import android.content.Context
import android.media.projection.MediaProjection
import android.os.Binder
import android.widget.TextView
import com.xqdk.chess.R
import com.xqdk.chess.assist.ui.AssistActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger

/**
 * 回归（2026-12-20 系统停止录屏后旧盘面残留修复）：录屏被系统停止时只停采集 + 改
 * 文案，面板带着旧盘面/旧建议留在屏上，且连线页只显示"已就绪"看不到停止原因。
 * 修复 = handleProjectionStopped 按关窗同口径收场（带会话代际）+ 连线页透出停止原因。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AssistProjectionStopTest {

    @Test
    fun `录屏被系统停止后收面板标志、清盘面并记录停止原因`() {
        val controller = Robolectric.buildService(ScreenAssistService::class.java).create()
        val service = controller.get()
        service.sessionState.currentPieces = IntArray(90)

        service.handleProjectionStopped(0) // 测试未 startCapture，会话代际初值 0

        assertTrue("应置收场标志（挡住在途渲染/通知）", service.overlayState.overlayClosed)
        assertNull("旧盘面不得留到下一次会话", service.sessionState.currentPieces)
        assertFalse(service.isCapturing())
        assertTrue(service.isProjectionStoppedBySystem())
        assertTrue("服务应退回 bind-only（stopSelf）", shadowOf(service).isStoppedBySelf)
        controller.destroy()
    }

    @Test
    fun `会话代际不符的迟到回调被丢弃`() {
        val controller = Robolectric.buildService(ScreenAssistService::class.java).create()
        val service = controller.get()

        service.handleProjectionStopped(7) // 期间已重新授权：旧回调代际不符

        assertFalse("不得把新会话收掉", service.overlayState.overlayClosed)
        assertFalse(service.isProjectionStoppedBySystem())
        controller.destroy()
    }

    @Test
    fun `用户主动关闭复位系统停止标记`() {
        val controller = Robolectric.buildService(ScreenAssistService::class.java).create()
        val service = controller.get()
        service.handleProjectionStopped(0)
        assertTrue(service.isProjectionStoppedBySystem())

        service.stopGuidance()

        assertFalse("用户关闭后连线页回到常规口径", service.isProjectionStoppedBySystem())
        controller.destroy()
    }

    @Test
    fun `连线页在录屏被系统停止后显示停止原因`() {
        val stopped = Robolectric.buildService(ScreenAssistService::class.java).create()
        stopped.get().handleProjectionStopped(0)
        val fresh = Robolectric.buildService(ScreenAssistService::class.java).create()
        // Robolectric 的 bindService 只登记 intent 不回调，页面 service 引用须显式注入
        val serviceField = AssistActivity::class.java.getDeclaredField("service")
            .apply { isAccessible = true }
        val refresh = AssistActivity::class.java.getDeclaredMethod("refreshStatus")
            .apply { isAccessible = true }
        val activity = Robolectric.buildActivity(AssistActivity::class.java).setup().get()
        val tvStatus = activity.findViewById<TextView>(R.id.tv_auto_status)

        serviceField.set(activity, fresh.get())
        refresh.invoke(activity)
        val normal = tvStatus.text.toString()
        assertNotEquals("未被系统停止时不得显示停止原因", "录屏已停止，请重新开始", normal)

        serviceField.set(activity, stopped.get())
        refresh.invoke(activity)
        assertEquals("停止原因必须可见，此前只显示已就绪", "录屏已停止，请重新开始", tvStatus.text.toString())

        stopped.destroy()
        fresh.destroy()
    }

    /** 造一个只会计数的 MediaProjection：IMediaProjection 是隐藏接口，只能反射 + 动态代理 */
    private fun countingProjection(stopCalls: AtomicInteger): Any {
        val iface = Class.forName("android.media.projection.IMediaProjection")
        val binder = Binder()
        val impl = Proxy.newProxyInstance(iface.classLoader, arrayOf(iface)) { _, method, args ->
            when (method.name) {
                "asBinder" -> binder
                "stop" -> { stopCalls.incrementAndGet(); null }
                // 其余按返回类型兜底：boolean 回 true，int 原样带回，引用类型回 null
                else -> when (method.returnType.name) {
                    "boolean" -> true
                    "int" -> args?.firstOrNull() ?: 0
                    else -> null
                }
            }
        }
        return Class.forName("android.media.projection.MediaProjection")
            .getConstructor(Context::class.java, iface)
            .newInstance(RuntimeEnvironment.getApplication(), impl)
    }

    @Test
    fun `录屏已被系统停止后不再对已失效的投影调 stop`() {
        val controller = Robolectric.buildService(ScreenAssistService::class.java).create()
        val service = controller.get()
        val stopCalls = AtomicInteger()
        service.captureState.mediaProjection = countingProjection(stopCalls) as MediaProjection

        service.handleProjectionStopped(0)

        assertEquals("投影在系统侧已失效，再 stop 只会让系统记一条警告", 0, stopCalls.get())
        assertNull("投影引用必须摘掉", service.captureState.mediaProjection)
        controller.destroy()
    }

    @Test
    fun `用户主动关闭仍停止自己持有的投影`() {
        val controller = Robolectric.buildService(ScreenAssistService::class.java).create()
        val service = controller.get()
        val stopCalls = AtomicInteger()
        service.captureState.mediaProjection = countingProjection(stopCalls) as MediaProjection

        service.stopGuidance()

        assertEquals("用户关闭：录屏仍有效，必须显式 stop（否则通知栏录屏标记不撤）", 1, stopCalls.get())
        assertNull(service.captureState.mediaProjection)
        controller.destroy()
    }
}
