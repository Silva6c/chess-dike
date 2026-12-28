package com.xqdk.chess.assist

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjection
import android.os.Binder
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
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 采集锁收敛回归（2026-12-27，#7 拆分后并发审查）：
 * 释放采集时旧 MediaProjection.stop 可能是阻塞框架调用，必须在释放 captureLock 之后执行，
 * 锁内只做会话状态推进与资源摘除。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CaptureLockReleaseTest {

    private fun projection(
        stopSawLockHeld: AtomicBoolean,
        stopCalls: AtomicInteger,
        lock: Any,
        onStop: (() -> Unit)? = null,
    ): Any {
        val iface = Class.forName("android.media.projection.IMediaProjection")
        val binder = Binder()
        val impl = Proxy.newProxyInstance(iface.classLoader, arrayOf(iface)) { _, method, args ->
            when (method.name) {
                "asBinder" -> binder
                "stop" -> {
                    stopSawLockHeld.set(Thread.holdsLock(lock))
                    stopCalls.incrementAndGet()
                    onStop?.invoke()
                    null
                }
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
    fun `释放采集时旧投影的 stop 不在 captureLock 内`() {
        val controller = Robolectric.buildService(ScreenAssistService::class.java).create()
        val service = controller.get()
        val lock = service.captureState.captureLock
        val stopSawLockHeld = AtomicBoolean(false)
        val stopCalls = AtomicInteger(0)
        service.captureState.mediaProjection =
            projection(stopSawLockHeld, stopCalls, lock) as MediaProjection

        service.capture.releaseCapture()

        assertEquals("用户关闭路径必须显式 stop 旧投影", 1, stopCalls.get())
        assertFalse("MediaProjection.stop 不得占着 captureLock 执行", stopSawLockHeld.get())
        assertNull("投影引用必须已摘除", service.captureState.mediaProjection)
        controller.destroy()
    }

    @Test
    fun `建屏授权失败时状态提示并停服且不留下采集会话`() {
        val controller = Robolectric.buildService(ScreenAssistService::class.java).create()
        val service = controller.get()
        service.overlayState.lastStatusText = "未启动"
        service.overlayState.foregroundActive = true
        service.captureState.captureSession = 3

        val ok = service.capture.establishCapture(3, Intent(), 0)

        assertFalse("无效授权数据必须建屏失败", ok)
        assertTrue(
            "授权失败必须写入可读状态提示，实际=${service.getStatusText()}",
            service.getStatusText().contains("录屏授权已失效") ||
                service.getStatusText().contains("录屏启动失败"),
        )
        assertTrue("授权失败必须调用 stopSelf 收场", shadowOf(service).isStoppedBySelf)
        assertNull("失败路径不得残留投影引用", service.captureState.mediaProjection)
        assertNull("失败路径不得残留虚拟屏", service.captureState.virtualDisplay)
        assertEquals("失败收场必须推进会话代际", 4, service.captureState.captureSession)
        assertFalse("失败收场必须复位前台门闩/移除前台通知", service.overlayState.foregroundActive)
        assertNull("失败路径不得安装分析引擎", service.analysisState.analysisEngine)
        controller.destroy()
    }

    @Test
    fun `旧投影 stop 阻塞期间 captureLock 必须已释放`() {
        val controller = Robolectric.buildService(ScreenAssistService::class.java).create()
        val service = controller.get()
        val lock = service.captureState.captureLock
        val stopEntered = CountDownLatch(1)
        val releaseStop = CountDownLatch(1)
        val releaseDone = CountDownLatch(1)
        service.captureState.mediaProjection = projection(
            AtomicBoolean(false), AtomicInteger(0), lock,
        ) {
            stopEntered.countDown()
            assertTrue("stop 应在时限内被放行", releaseStop.await(5, TimeUnit.SECONDS))
        } as MediaProjection

        val releaser = Thread {
            service.capture.releaseCapture()
            releaseDone.countDown()
        }.apply { start() }
        assertTrue("前置：已进入旧投影 stop", stopEntered.await(2, TimeUnit.SECONDS))

        val lockAcquired = CountDownLatch(1)
        Thread {
            synchronized(lock) { lockAcquired.countDown() }
        }.apply { start() }
        assertTrue(
            "旧投影 stop 阻塞时不得占着 captureLock",
            lockAcquired.await(1, TimeUnit.SECONDS),
        )

        releaseStop.countDown()
        assertTrue("释放流程应在 stop 放行后完成", releaseDone.await(2, TimeUnit.SECONDS))
        releaser.join(2_000)
        assertNull("投影引用必须已摘除", service.captureState.mediaProjection)
        controller.destroy()
    }
}
