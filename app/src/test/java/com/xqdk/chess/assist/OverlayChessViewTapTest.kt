package com.xqdk.chess.assist

import android.os.SystemClock
import android.view.MotionEvent
import com.xqdk.chess.assist.ui.OverlayChessView
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 小棋盘点击手势契约（2026-11-16 三连击三变；2026-11-20 用户拍板窗口收紧 1s→0.7s
 * ——慢速切候选节奏不再误触）：0.7s 窗口内连点三下：前两下 = 候选切换（1 路默认
 * 下无候选可切，无副作用），第三下 = 触发单次三变；触发后计数归零——四连点 =
 * 切换×2 → 三变 → 切换，不连发三变；窗口过期重起新串；手动模式点格两条手势
 * 回调都不走。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OverlayChessViewTapTest {

    private fun tap(view: OverlayChessView) {
        val down = MotionEvent.obtain(0, SystemClock.uptimeMillis(), MotionEvent.ACTION_DOWN, 10f, 10f, 0)
        val up = MotionEvent.obtain(0, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, 10f, 10f, 0)
        view.dispatchTouchEvent(down)
        view.dispatchTouchEvent(up)
        down.recycle()
        up.recycle()
    }

    @Test
    fun `三连击窗口内=切换切换三变 触发后计数归零`() {
        val chess = OverlayChessView(RuntimeEnvironment.getApplication())
        var cycles = 0
        var triples = 0
        chess.onNextCandidate = { cycles++ }
        chess.onTripleAnalysis = { triples++ }

        tap(chess)
        assertEquals(1 to 0, cycles to triples) // 首下 = 候选切换
        tap(chess)
        assertEquals(2 to 0, cycles to triples) // 第二下仍候选切换
        tap(chess)
        assertEquals(2 to 1, cycles to triples) // 1s 窗口内第三下 = 触发三变
        tap(chess)
        assertEquals(3 to 1, cycles to triples) // 触发后归零，第四下重起新串首下
    }

    /** 窗口过期（>0.7s）重起新串：三次间隔点击恒为候选切换，不触发三变 */
    @Test
    fun `窗口过期重起新串_间隔点击不触发三变`() {
        val chess = OverlayChessView(RuntimeEnvironment.getApplication())
        var cycles = 0
        var triples = 0
        chess.onNextCandidate = { cycles++ }
        chess.onTripleAnalysis = { triples++ }

        tap(chess)
        SystemClock.sleep(1200) // Robolectric 假时钟推进 elapsedRealtime
        tap(chess)
        SystemClock.sleep(1200)
        tap(chess)
        assertEquals(3 to 0, cycles to triples)
    }

    /** 回归锁（2026-11-20 窗口收紧 1s→0.7s）：间隔 800ms——在旧 1s 窗口内、
     *  新 0.7s 窗口外——第三下必须重起新串（候选切换），不得触发三变 */
    @Test
    fun `窗口收紧0点7秒_间隔800ms第三下不触发`() {
        val chess = OverlayChessView(RuntimeEnvironment.getApplication())
        var cycles = 0
        var triples = 0
        chess.onNextCandidate = { cycles++ }
        chess.onTripleAnalysis = { triples++ }

        tap(chess)
        SystemClock.sleep(800) // <1000（旧窗口会续串）但 >700（新窗口过期）
        tap(chess)
        SystemClock.sleep(800)
        tap(chess)
        assertEquals(3 to 0, cycles to triples)
    }

    @Test
    fun `手动模式两条手势回调都不走`() {
        val chess = OverlayChessView(RuntimeEnvironment.getApplication())
        chess.manualMode = true
        var fired = 0
        chess.onNextCandidate = { fired++ }
        chess.onTripleAnalysis = { fired++ }
        tap(chess)
        tap(chess)
        tap(chess)
        assertEquals(0, fired)
    }
}
