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
 * 回归（2026-12-20 红队验收意见）：
 * 1. 几何变化（旋转/折叠/改分辨率）后的识别复位不得清掉手动模式录入的盘面与暂停态
 *    正在看的局面——此前无条件清盘面又不退出手动模式，手动局面一旋转就没了，而
 *    识别又被 manualMode 拦着永不接手。
 * 2. 几何变化前已入队的旧尺寸帧不得再进识别（会回写 lastFrame 并用旧画面确认盘面）。
 *
 * 复位函数仍是壳里的私有 worker 侧逻辑（经反射直接调用），识别入口改为直接调
 * `service.pipeline.handleFrame`；Robolectric 下无真实录屏，断言状态。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AssistGeometryResetTest {

    private lateinit var controller: org.robolectric.android.controller.ServiceController<ScreenAssistService>
    private lateinit var service: ScreenAssistService

    @org.junit.Before
    fun setUp() {
        controller = Robolectric.buildService(ScreenAssistService::class.java).create()
        service = controller.get()
    }

    @org.junit.After
    fun tearDown() {
        controller.destroy()
    }

    private fun callNoArg(name: String) {
        ScreenAssistService::class.java.getDeclaredMethod(name).apply { isAccessible = true }
            .invoke(service)
    }

    private fun handleFrame(frame: Frame): Any? = service.pipeline.handleFrame(frame)

    /** 给服务种一块盘面（模拟已确认/手动录入的局面） */
    private fun seedBoard() {
        val start = AssistBoard.canonicalStart()
        service.sessionState.currentPieces = IntArray(90)
        service.sessionState.currentCanonical = start
        service.sessionState.currentFen = AssistBoard.toFen(start, true)
    }

    @Test
    fun `手动模式下几何变化保留手动盘面`() {
        seedBoard()
        service.sessionState.manualMode = true

        callNoArg("resetRecognitionForGeometryChange")

        val pieces = service.sessionState.currentPieces
        assertTrue("手动录入的局面不得因旋转而丢失", pieces is IntArray)
        assertEquals(AssistBoard.toFen(AssistBoard.canonicalStart(), true), service.sessionState.currentFen)
        assertTrue("仍处于手动模式（未擅自退出）", service.sessionState.manualMode)
    }

    @Test
    fun `暂停态下几何变化保留盘面`() {
        seedBoard()
        service.sessionState.paused = true

        callNoArg("resetRecognitionForGeometryChange")

        assertTrue("暂停时正在看的局面（如刚悔棋）不得因旋转被清", service.sessionState.currentPieces is IntArray)
        assertFalse(service.sessionState.currentFen.isEmpty())
        assertTrue(service.sessionState.paused)
    }

    @Test
    fun `自动识别态下几何变化清盘面并提示重新识别`() {
        seedBoard()

        callNoArg("resetRecognitionForGeometryChange")

        assertNull("自动识别态的旧盘面必须下屏（坐标随旧帧失效）", service.sessionState.currentPieces)
        assertEquals("", service.sessionState.currentFen)
        assertTrue(service.getStatusText().contains("显示尺寸变化"))
    }

    @Test
    fun `保留盘面时旧网格与补帧帧仍作废`() {
        seedBoard()
        service.sessionState.manualMode = true
        val frame = Frame(4, 4, IntArray(16))
        service.pipelineState.lastFrame = frame
        val oldGrid = BoardGrid.fromPxCorners(10.0, 10.0, 90.0, 90.0, 100, 200)
        service.sessionState.sessionGrid = oldGrid

        callNoArg("resetRecognitionForGeometryChange")

        assertNull("旧帧坐标的网格不得保留", service.sessionState.sessionGrid)
        assertNull("补帧帧不得保留（尺寸已变）", service.pipelineState.lastFrame)
    }

    @Test
    fun `几何变化前的旧尺寸帧被丢弃`() {
        service.captureState.captureW = 100
        service.captureState.captureH = 200
        val stale = Frame(100, 150, IntArray(100 * 150)) // 上一采集尺寸

        val outcome = handleFrame(stale)

        assertEquals("SKIPPED", outcome.toString())
        assertNull("旧尺寸帧不得回写为补帧帧", service.pipelineState.lastFrame)
        // 丢弃不占补帧额度
        val budget = service.pipelineState.replayBudget
        assertFalse(budget.isExhausted())
        assertFalse("丢弃不得置卡帧标记", service.pipelineState.replayStalled)
    }

    @Test
    fun `暂停与手动之外的早退不受影响`() {
        // 未配置采集尺寸（captureW/H=0）时任何帧都算旧尺寸帧：会话未起就不该识别
        val outcome = handleFrame(Frame(8, 8, IntArray(64)))
        assertEquals("SKIPPED", outcome.toString())
    }
}
