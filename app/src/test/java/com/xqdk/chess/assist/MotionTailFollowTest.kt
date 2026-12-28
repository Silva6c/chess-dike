package com.xqdk.chess.assist

import android.media.TestImage
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config

/**
 * 回归（2026-12-21 红队终轮复核）：走子动画的终帧必须成为兜底重放帧。
 *
 * 场景（棋盘已定位的快路径）：动画每帧增量都低于"真实画面变化"阈值，相对上次放行
 * 帧的累计漂移在动画中途跨过阈值——那一帧（过渡帧）成为新基线并存为重放帧；之后
 * 的尾帧相对新基线的残余不足阈值，被判"非真实变化"整帧丢弃。画面一停合成器不再
 * 产帧，停稳后兜底重放的就是过渡帧：识成旧盘面则这步棋丢，非法则重放到卡帧。
 * 现在同一段运动里仍在变的帧顶替已存的重放帧（见 trackMotionTail）。
 *
 * 用假 Image 直接喂真实的分流方法（节流路径 diffOnlyFrame / 采样路径 admitFrame），
 * 服务置为暂停：放行出的帧任务一律 SKIPPED，只考察存下来的重放帧是哪一帧。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MotionTailFollowTest {

    companion object {
        /** 640×1280 按 16px 步长稀疏采样 = 40×80 = 3200 点，真实变化阈值 0.2% = 6.4 点 */
        private const val W = 640
        private const val H = 1280
        /** 棋子：48×48 实心块，占 3×3 = 9 个采样点；横向每步挪 16px = 采样点失 1 列得 1 列 = 6 点 */
        private const val PIECE_Y = 320
        private const val BLACK = 0xFF000000.toInt()
    }

    /** 屏幕画面：黑底 + 一枚左上角在 ([bx], PIECE_Y) 的白块，可另加若干 16×16 的小亮点 */
    private fun screen(bx: Int, dots: Set<Int> = emptySet()): IntArray =
        IntArray(W * H) { i ->
            val x = i % W
            val y = i / W
            val onPiece = x >= bx && x < bx + 48 && y >= PIECE_Y && y < PIECE_Y + 48
            // 小亮点落在 (16k, 16m) 采样点上，编号即采样列
            val onDot = dots.any { d -> x >= d * 16 && x < d * 16 + 16 && y >= 1024 && y < 1040 }
            // 与真实解码帧同格式：带不透明 alpha
            if (onPiece || onDot) BLACK or 0xFFFFFF else BLACK
        }

    private fun lastFrame(service: ScreenAssistService): Frame? = service.pipelineState.lastFrame

    private fun feed(service: ScreenAssistService, method: String, px: IntArray, now: Long) {
        val image = TestImage(W, H, px)
        when (method) {
            "diffOnlyFrame" -> service.pipeline.diffOnlyFrame(image, now)
            "admitFrame" -> service.pipeline.admitFrame(image, now)
            else -> error("unknown method: $method")
        }
    }

    /** 已定位棋盘的服务（快路径）；网格取得极窄使裁剪区不足 64px，帧差走全屏采样 */
    private fun newService(): Pair<ServiceController<ScreenAssistService>, ScreenAssistService> {
        val controller = Robolectric.buildService(ScreenAssistService::class.java).create()
        val service = controller.get()
        service.sessionState.paused = true
        service.captureState.captureW = W
        service.captureState.captureH = H
        service.sessionState.sessionGrid = BoardGrid(0.5, 0.5, 0.51, 0.51)
        return controller to service
    }

    @Test
    fun `节流路径：动画中途跨阈值的过渡帧存为重放帧后，终帧仍顶替它`() {
        val (controller, service) = newService()
        var now = 10_000L
        feed(service, "diffOnlyFrame", screen(bx = 64), now) // 起点：首帧必为真实变化
        assertArrayEquals(screen(bx = 64), lastFrame(service)!!.argb)

        now += 1000 // 静止超过运动尾窗时长：走子动画另起一段
        feed(service, "diffOnlyFrame", screen(bx = 80), now); now += 16 // 段首，不跟进
        feed(service, "diffOnlyFrame", screen(bx = 96), now); now += 16 // 相对起点累计 12 点 ≥ 阈值：真实变化
        assertTrue("本例的前提：动画中途的过渡帧确曾成为重放帧（否则测不到丢终帧）",
            lastFrame(service)!!.argb.contentEquals(screen(bx = 96)))

        feed(service, "diffOnlyFrame", screen(bx = 112), now) // 终帧：相对新基线仅 6 点，非真实变化

        assertArrayEquals("停稳后兜底重放识别的必须是动画结束后的终帧", screen(bx = 112), lastFrame(service)!!.argb)
        controller.destroy()
    }

    @Test
    fun `采样路径：快路径非真实变化的尾帧同样顶替过渡帧`() {
        val (controller, service) = newService()
        var now = 10_000L
        feed(service, "admitFrame", screen(bx = 64), now)
        now += 1000
        feed(service, "admitFrame", screen(bx = 80), now); now += 300
        feed(service, "admitFrame", screen(bx = 96), now); now += 300
        assertTrue(lastFrame(service)!!.argb.contentEquals(screen(bx = 96)))

        feed(service, "admitFrame", screen(bx = 112), now)

        assertArrayEquals(screen(bx = 112), lastFrame(service)!!.argb)
        controller.destroy()
    }

    @Test
    fun `混合路径：过渡帧走采样路径、终帧落在节流期`() {
        val (controller, service) = newService()
        var now = 10_000L
        feed(service, "admitFrame", screen(bx = 64), now)
        now += 1000
        feed(service, "admitFrame", screen(bx = 80), now); now += 300
        feed(service, "admitFrame", screen(bx = 96), now); now += 300
        feed(service, "diffOnlyFrame", screen(bx = 112), now)
        feed(service, "diffOnlyFrame", screen(bx = 112), now) // 合成器停摆前的同画面重绘

        assertArrayEquals(screen(bx = 112), lastFrame(service)!!.argb)
        controller.destroy()
    }

    @Test
    fun `单帧跳变（走时数字）不算一段运动：重放帧不因它重新解码`() {
        val (controller, service) = newService()
        var now = 10_000L
        feed(service, "admitFrame", screen(bx = 64), now)

        // 合成器对静止画面的重绘帧密集到达（间隔远小于运动尾窗时长）：画面逐位相同，不算运动
        repeat(3) {
            now += 300
            feed(service, "admitFrame", screen(bx = 64), now)
            feed(service, "diffOnlyFrame", screen(bx = 64), now)
        }
        now = 11_000
        feed(service, "admitFrame", screen(bx = 64, dots = setOf(2)), now) // 1 个采样点跳变：新一段的首帧
        assertArrayEquals("段首帧不跟进：重放帧仍是走子前那一帧", screen(bx = 64), lastFrame(service)!!.argb)

        now += 1000 // 每秒跳一次，间隔超过运动尾窗时长
        feed(service, "admitFrame", screen(bx = 64, dots = setOf(2, 3)), now)
        assertArrayEquals("静止后的再次跳变仍是新一段的首帧", screen(bx = 64), lastFrame(service)!!.argb)
        controller.destroy()
    }

    @Test
    fun `常驻动画（单段超过硬上限）跟进一阵后停止`() {
        val (controller, service) = newService()
        var now = 10_000L
        feed(service, "admitFrame", screen(bx = 64), now)

        // 加载圈式的闪烁：两个采样点交替亮，每 100ms 一帧——相对上一帧 2 点、相对基线
        // 1 点，永远不足真实变化阈值。段起点在 +1000ms，跟进截止于其后的 1200ms
        var k = 0
        fun blink() = screen(bx = 64, dots = setOf(if (k % 2 == 0) 2 else 3))
        now += 1000
        repeat(40) { // 4 秒，远超单段跟进硬上限
            feed(service, "admitFrame", blink(), now); now += 100; k++
        }
        // +1100…+2200ms 共 12 帧被跟进，最后一帧 k=12
        assertArrayEquals("硬上限内确实跟进过，停在截止帧", screen(bx = 64, dots = setOf(2)), lastFrame(service)!!.argb)

        repeat(10) {
            feed(service, "admitFrame", blink(), now); now += 100; k++
        }
        assertArrayEquals("超过硬上限后不再跟进（常驻动画不能让解码无休止）",
            screen(bx = 64, dots = setOf(2)), lastFrame(service)!!.argb)
        controller.destroy()
    }

    @Test
    fun `静止画面逐位相同的帧不改动重放帧`() {
        val (controller, service) = newService()
        var now = 10_000L
        feed(service, "admitFrame", screen(bx = 64), now)
        repeat(5) {
            now += 300
            feed(service, "admitFrame", screen(bx = 64), now)
            feed(service, "diffOnlyFrame", screen(bx = 64), now)
        }
        assertArrayEquals(screen(bx = 64), lastFrame(service)!!.argb)
        controller.destroy()
    }
}
