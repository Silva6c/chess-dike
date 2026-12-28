package com.xqdk.chess.assist

import android.os.Looper
import com.xqdk.chess.assist.ui.OverlayAction
import com.xqdk.chess.gamelogic.Piece
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
 * 特征测试（#7 拆分前锁定现状）：悬浮窗面板动作——悔棋与紧急手动模式。
 *
 * `onOverlayAction` 经反射调用（分发方法仍留在壳里），`onManualCellTap` 直接调
 * `service.boardSession.onManualCellTap`（生产环境两者都经 workerHandler 投递到 worker 线程），
 * 逐条锁定当前实际行为。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OverlayActionManualUndoTest {

    private class Svc(val controller: ServiceController<ScreenAssistService>, val service: ScreenAssistService)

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

    private fun tap(service: ScreenAssistService, x: Int, y: Int) {
        service.boardSession.onManualCellTap(x, y)
    }

    /** 进入手动模式的捷径（面板 MANUAL 动作） */
    private fun enterManual(s: Svc) = action(s.service, OverlayAction.MANUAL)

    private fun currentFen(s: Svc): String = s.service.sessionState.currentFen

    private fun canonical(s: Svc): Array<IntArray> = s.service.sessionState.currentCanonical!!

    private fun manualMode(s: Svc): Boolean = s.service.sessionState.manualMode

    private fun manualSelected(s: Svc): Pair<Int, Int>? =
        s.service.sessionState.manualSelected

    private fun paused(s: Svc): Boolean = s.service.sessionState.paused

    private fun setPaused(s: Svc, value: Boolean) {
        s.service.sessionState.paused = value
    }

    private fun historySize(s: Svc): Int = s.service.sessionState.history.size

    private fun redGo(s: Svc): Boolean = s.service.sessionState.tracker.redGo

    private fun statusText(s: Svc): String = s.service.overlayState.lastStatusText

    /**
     * onCreate 的 initEngine 会把 ONNX 模型加载丢到后台线程；单测宿主 JVM 无 native
     * 推理库，加载必然失败并回退 YOLO，同时由后台线程写一条状态文案。不等待它落定，
     * 这条后台 setStatus 可能在断言前覆盖被测分支写入的 lastStatusText。后台线程先
     * 置 engineName 再 setStatus，两步依次等待。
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

    /**
     * 置位 openBookFailed，让 worker 线程的 scheduleAnalysis 查询开局库时直接降级
     * 返回 null：进入/编辑手动局面会触发 scheduleAnalysis，若真去初始化开局库，
     * 首次会在单测里解包 71MB 桔库资产——与本题断言的悔棋/手动编辑行为无关的异步副作用。
     */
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
    fun `历史不足时悔棋只提示`() {
        val s = newService()
        assertEquals("前提：初始历史为空", 0, historySize(s))

        action(s.service, OverlayAction.UNDO)

        val status = statusText(s)
        assertTrue("历史不足时悔棋应提示没有可悔的局面，实际：$status", status.contains("没有可悔的局面"))
        assertEquals("历史不足时悔棋不得改动 currentFen", "", currentFen(s))
        settle(s)
    }

    @Test
    fun `进入手动模式从起始局面开始`() {
        val s = newService()

        enterManual(s)

        assertTrue("MANUAL 应进入手动模式", manualMode(s))
        assertEquals(
            "无确认盘面时手动模式应从起始局面起算（走子方取 tracker.redGo）",
            AssistBoard.toFen(AssistBoard.canonicalStart(), redGo(s)),
            currentFen(s),
        )
        assertEquals("进入手动模式应把种子局面压入历史栈", 1, historySize(s))
        settle(s)
    }

    @Test
    fun `退出手动模式恢复自动识别`() {
        val s = newService()
        setPaused(s, true)

        enterManual(s)
        assertTrue("前提：第一次 MANUAL 进入手动模式", manualMode(s))
        enterManual(s)

        assertFalse("再次 MANUAL 应退出", manualMode(s))
        assertFalse("退出手动模式应复位 paused，恢复自动识别", paused(s))
        settle(s)
    }

    @Test
    fun `手动模式选中再点一次删子`() {
        val s = newService()
        enterManual(s)

        tap(s.service, 0, 6)
        assertEquals("点 (0,6) 红兵应选中该格", 0 to 6, manualSelected(s))

        tap(s.service, 0, 6)
        assertEquals("再点一次已选中格应删子", Piece.EMPTY, canonical(s)[6][0])
        assertNull("删子后应清空选中", manualSelected(s))
        settle(s)
    }

    @Test
    fun `手动模式帅不可删除`() {
        val s = newService()
        enterManual(s)

        tap(s.service, 4, 9)
        assertEquals("点 (4,9) 红帅应选中", 4 to 9, manualSelected(s))

        tap(s.service, 4, 9)
        assertEquals("红帅不可被删除，仍留在原格", Piece.WSHUAI, canonical(s)[9][4])
        val status = statusText(s)
        assertTrue("删帅应被拒并提示帅/将不可删除，实际：$status", status.contains("帅/将不可删除"))
        settle(s)
    }

    @Test
    fun `目标格是己方子时拒绝走子`() {
        val s = newService()
        enterManual(s)
        val before = AssistBoard.clone(canonical(s))

        tap(s.service, 1, 9)
        assertEquals("点 (1,9) 红马应选中", 1 to 9, manualSelected(s))

        tap(s.service, 3, 9)

        assertTrue("目标格为己方子时局面应保持不变", AssistBoard.equal(before, canonical(s)))
        assertNull("拒绝走后应清空选中", manualSelected(s))
        val status = statusText(s)
        assertTrue("目标格为己方子应被拒并提示，实际：$status", status.contains("目标格是己方子"))
        settle(s)
    }

    @Test
    fun `手动走子后悔棋回到上一局面`() {
        val s = newService()
        enterManual(s)
        val fenA = currentFen(s)

        tap(s.service, 0, 6)
        assertEquals("点 (0,6) 红兵应选中", 0 to 6, manualSelected(s))
        tap(s.service, 0, 5)

        assertNotEquals("走子后局面应变化", fenA, currentFen(s))
        assertEquals("走子后起点应为空", Piece.EMPTY, canonical(s)[6][0])
        assertEquals("走子后目标格应为红兵", Piece.WBING, canonical(s)[5][0])

        action(s.service, OverlayAction.UNDO)

        assertEquals("悔棋应回到走子前的手动局面（FEN A）", fenA, currentFen(s))
        assertEquals("悔棋后起点应恢复红兵", Piece.WBING, canonical(s)[6][0])
        assertEquals("悔棋后目标格应恢复为空", Piece.EMPTY, canonical(s)[5][0])
        settle(s)
    }

    @Test
    fun `非手动模式下点格无操作`() {
        val s = newService()
        assertFalse("前提：未进入手动模式", manualMode(s))

        tap(s.service, 0, 6)

        assertNull("非手动模式下点格不得选中", manualSelected(s))
        settle(s)
    }
}
