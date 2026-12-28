package com.xqdk.chess.assist

import android.os.Looper
import com.xqdk.chess.assist.ui.OverlayAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.android.controller.ServiceController

/**
 * 特征测试（#7 拆分前锁定现状）：悬浮窗面板动作——档位循环、变招、三连击、思考制式。
 *
 * 断言对象是 ScreenAssistService 当前的实现行为（文案、取模方式、配置写回），
 * 拆分后这些行为不得变化。私有成员的访问全部收拢在本类顶部的辅助函数里，
 * 拆分落地时只需整体替换这些辅助函数。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OverlayActionCycleLevelTest {

    private class Svc(val controller: ServiceController<ScreenAssistService>, val service: ScreenAssistService)

    /**
     * 创建服务并等待 onCreate 起的 ONNX 后台加载线程收尾。
     * JVM 下 onnxruntime 无 native 库 → 加载失败，线程会迟到的 setStatus("ONNX 引擎加载失败…")；
     * 不等它写完，后续档位文案断言会被它偶发覆盖。此处等到"回退 YOLO 且回退文案已写出"
     * 或"加载成功（onnxEngine 非空）"后再放主线程队列。
     */
    private fun newService(): Svc {
        val controller = Robolectric.buildService(ScreenAssistService::class.java).create()
        val s = Svc(controller, controller.get())
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            val fallbackDone =
                s.service.getRecognizerEngine() != ScreenAssistService.ENGINE_ONNX &&
                    s.service.getStatusText().startsWith("ONNX 引擎加载失败")
            val loaded = s.service.analysisState.onnxEngine != null
            if (fallbackDone || loaded) break
            Thread.sleep(20)
        }
        shadowOf(Looper.getMainLooper()).idle()
        return s
    }

    private fun action(service: ScreenAssistService, action: OverlayAction) {
        ScreenAssistService::class.java
            .getDeclaredMethod("onOverlayAction", OverlayAction::class.java)
            .apply { isAccessible = true }
            .invoke(service, action)
    }

    /**
     * 服务持有的配置对象（`private val config by lazy` 编译为 "config$delegate" 字段 +
     * 私有 getter getConfig()，没有名为 config 的字段，所以反射 getConfig()）。
     */
    private fun config(s: Svc): AssistConfig {
        val getter = ScreenAssistService::class.java.getDeclaredMethod("getConfig")
        getter.isAccessible = true
        return getter.invoke(s.service) as AssistConfig
    }

    private fun status(s: Svc): String = s.service.getStatusText()

    /** 让主线程队列跑完再销毁 */
    private fun settle(s: Svc) {
        shadowOf(Looper.getMainLooper()).idle()
        s.controller.destroy()
    }

    private fun strengthLevels(s: Svc): List<Pair<String, Int>> =
        s.service.analysisState.strengthLevels

    private fun timeLevels(s: Svc): List<Pair<String, Int>> =
        s.service.analysisState.timeLevels

    private fun hashLevels(s: Svc): List<Int> =
        s.service.analysisState.hashLevels

    @Test
    fun `强度档位循环并写回配置`() {
        val s = newService()
        val levels = strengthLevels(s)
        val i0 = s.service.analysisState.strengthIndex
        assertTrue("档位表不应为空", levels.isNotEmpty())

        action(s.service, OverlayAction.CYCLE_STRENGTH)
        val i1 = (i0 + 1) % levels.size
        assertEquals(i1, s.service.analysisState.strengthIndex)
        assertEquals(levels[i1].second, config(s).searchDepth)
        assertEquals("引擎强度：${levels[i1].first}", status(s))

        // 再转 size-1 次回到原档，配置深度同步回到原档深度
        repeat(levels.size - 1) { action(s.service, OverlayAction.CYCLE_STRENGTH) }
        assertEquals(i0, s.service.analysisState.strengthIndex)
        assertEquals(levels[i0].second, config(s).searchDepth)
        settle(s)
    }

    @Test
    fun `时间档位循环并写回配置`() {
        val s = newService()
        val levels = timeLevels(s)
        val i0 = s.service.analysisState.timeIndex
        assertTrue("时间档位表不应为空", levels.isNotEmpty())

        action(s.service, OverlayAction.CYCLE_TIME)
        val i1 = (i0 + 1) % levels.size
        assertEquals(i1, s.service.analysisState.timeIndex)
        assertEquals(levels[i1].second, config(s).searchTimeMs)
        assertTrue("思考时长：", status(s).startsWith("思考时长："))

        // 再转 size-1 次回到原档，配置时长同步回到原档
        repeat(levels.size - 1) { action(s.service, OverlayAction.CYCLE_TIME) }
        assertEquals(i0, s.service.analysisState.timeIndex)
        assertEquals(levels[i0].second, config(s).searchTimeMs)
        settle(s)
    }

    @Test
    fun `Hash 档位循环并写回配置`() {
        val s = newService()
        val levels = hashLevels(s)
        val i0 = s.service.analysisState.hashIndex
        assertTrue("Hash 档位表不应为空", levels.isNotEmpty())

        action(s.service, OverlayAction.CYCLE_HASH)
        val i1 = (i0 + 1) % levels.size
        assertEquals(i1, s.service.analysisState.hashIndex)
        assertEquals(levels[i1], config(s).hashMb)
        assertTrue("引擎 Hash：", status(s).startsWith("引擎 Hash："))

        // 再转 size-1 次回到原档，配置 Hash 同步回到原档
        repeat(levels.size - 1) { action(s.service, OverlayAction.CYCLE_HASH) }
        assertEquals(i0, s.service.analysisState.hashIndex)
        assertEquals(levels[i0], config(s).hashMb)
        settle(s)
    }

    @Test
    fun `变招路数 1→2→3→1 循环`() {
        val s = newService()
        val mp0 = s.service.analysisState.multiPv
        assertEquals(config(s).multiPv, mp0)

        // 源码规则：multiPv = multiPv % 3 + 1（1→2→3→1）
        for (k in 1..3) {
            action(s.service, OverlayAction.CYCLE_MULTIPV)
            val expect = (mp0 + k - 1) % 3 + 1
            val cur = s.service.analysisState.multiPv
            assertEquals(expect, cur)
            assertEquals("config.multiPv 应与字段同步", cur, config(s).multiPv)
        }
        // 三次调用即走完一轮回到初值
        assertEquals(mp0, s.service.analysisState.multiPv)
        assertEquals(mp0, config(s).multiPv)

        // 第四次进入下一轮的第一个值
        action(s.service, OverlayAction.CYCLE_MULTIPV)
        val next = mp0 % 3 + 1
        assertEquals(next, s.service.analysisState.multiPv)
        assertEquals(next, config(s).multiPv)
        settle(s)
    }

    @Test
    fun `无分析时变招安全`() {
        val s = newService()

        // 无开局库候选且无分析结果：cycleCandidate 的 n=0，不改 selectedCandidate
        action(s.service, OverlayAction.CYCLE_CANDIDATE)
        assertEquals(0, s.service.analysisState.selectedCandidate)
        settle(s)
    }

    @Test
    fun `三连击无候选时安全`() {
        val s = newService()

        // currentFen 为空（未确认棋盘）→ onTripleTap 早退，不抛异常、不改进度状态
        action(s.service, OverlayAction.TRIPLE_ANALYSIS)
        assertEquals(0, s.service.analysisState.selectedCandidate)
        settle(s)
    }

    @Test
    fun `切换思考制式`() {
        val s = newService()

        s.service.setSearchMode(true)
        assertTrue(s.service.analysisState.searchModeIsTime)
        assertEquals("time", config(s).searchMode)

        s.service.setSearchMode(false)
        assertFalse(s.service.analysisState.searchModeIsTime)
        assertEquals("depth", config(s).searchMode)
        settle(s)
    }
}
