/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess.guide

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 新手引导 / 按钮说明状态机（纯 JVM）：推进、越过不适用步、页面接入规则、
 * 跳过与完成的"看过"口径、按钮说明的选中与反向引流；末尾对真实步骤表做
 * 结构断言并全链路走一遍。
 */
class GuideEngineTest {

    private class Recorder : GuideEngine.Listener {
        val events = mutableListOf<String>()
        var finishedSeen: Boolean? = null

        override fun onStepChanged() {
            events += "step"
        }

        override fun onFinished(seen: Boolean) {
            finishedSeen = seen
        }

        override fun onNavigate(action: GuideAction) {
            events += "nav:$action"
        }
    }

    private val a = GuideStep("a", GuidePage.LAUNCHER, "A", "a")
    private val b = GuideStep("b", GuidePage.LAUNCHER, "B", "b", applies = { !it.overlayGranted })
    private val c = GuideStep(
        "c", GuidePage.LEARN, "C", "c", button = "返回分流页", action = GuideAction.BACK_TO_LAUNCHER,
    )
    private val d = GuideStep("d", GuidePage.ASSIST, "D", "d")
    private val e = GuideStep("e", GuidePage.LAUNCHER, "E", "e", button = "完成", action = GuideAction.FINISH)
    private val script = listOf(a, b, c, d, e)
    private val rec = Recorder()

    private fun engine() = GuideEngine(script, emptyList(), rec)

    @Test
    fun `启动落在第一步；逐步推进；末步完成即结束并记为看过`() {
        val g = engine()
        assertEquals(GuideEngine.Mode.IDLE, g.mode)
        g.startGuide()
        assertEquals(GuideEngine.Mode.GUIDE, g.mode)
        assertEquals("a", g.step?.key)
        g.pressPrimary()
        assertEquals("b", g.step?.key)
        g.pressPrimary()
        assertEquals("c", g.step?.key)
        g.pressPrimary()
        assertEquals("d", g.step?.key)
        g.pressPrimary()
        assertEquals("e", g.step?.key)
        g.pressPrimary()
        assertEquals(GuideEngine.Mode.IDLE, g.mode)
        assertNull(g.step)
        assertEquals(true, rec.finishedSeen)
        assertEquals(5, rec.events.count { it == "step" })
    }

    @Test
    fun `跨页按钮：先通知宿主导航，再进下一步`() {
        val g = engine()
        g.startGuide()
        g.pressPrimary()
        g.pressPrimary()
        assertEquals("c", g.step?.key)
        g.pressPrimary()
        assertEquals(listOf("nav:BACK_TO_LAUNCHER"), rec.events.filter { it.startsWith("nav") })
        assertEquals("d", g.step?.key)
    }

    @Test
    fun `不适用的步自动越过（可连续多步）`() {
        val g = engine()
        g.signals = GuideSignals(overlayGranted = true)
        g.startGuide()
        assertEquals("a", g.step?.key)
        g.pressPrimary()
        assertEquals("c", g.step?.key)
    }

    @Test
    fun `当前步中途变为不适用即前进（去系统设置授权回来自动续接）`() {
        val g = engine()
        g.startGuide()
        g.pressPrimary()
        assertEquals("b", g.step?.key)
        g.tick(GuideSignals(overlayGranted = false))
        assertEquals("仍适用不动", "b", g.step?.key)
        g.tick(GuideSignals(overlayGranted = true))
        assertEquals("c", g.step?.key)
    }

    @Test
    fun `页面接入：当前步在别的页，前跳到本页第一个步`() {
        val g = engine()
        g.startGuide()
        assertTrue(g.onPageAttached(GuidePage.LEARN, GuideSignals()))
        assertEquals("c", g.step?.key)
        // 返回落地页：从当前下标向后找，不回头重放已经走过的步
        assertTrue(g.onPageAttached(GuidePage.LAUNCHER, GuideSignals()))
        assertEquals("e", g.step?.key)
    }

    @Test
    fun `页面接入：本页是当前页则原地承接；越过后落点步不适用再越过`() {
        val g = engine()
        g.startGuide()
        assertTrue(g.onPageAttached(GuidePage.LAUNCHER, GuideSignals()))
        assertEquals("a", g.step?.key)
        g.pressPrimary()
        assertEquals("b", g.step?.key)
        val granted = GuideSignals(overlayGranted = true)
        assertTrue(g.onPageAttached(GuidePage.ASSIST, granted))
        assertEquals("d", g.step?.key)
    }

    @Test
    fun `页面接入：本页没有后续步则结束并记为看过；未激活时接入无事发生`() {
        val g = engine()
        assertFalse(g.onPageAttached(GuidePage.LAUNCHER, GuideSignals()))
        assertNull(rec.finishedSeen)
        g.startGuide()
        g.pressPrimary()
        g.pressPrimary()
        g.pressPrimary()
        assertEquals("d", g.step?.key)
        assertFalse(g.onPageAttached(GuidePage.LEARN, GuideSignals()))
        assertEquals(GuideEngine.Mode.IDLE, g.mode)
        assertEquals(true, rec.finishedSeen)
    }

    @Test
    fun `跳过：任意步结束并记为看过；未激活时跳过无效果`() {
        val g = engine()
        g.skip()
        assertNull(rec.finishedSeen)
        g.startGuide()
        g.pressPrimary()
        g.skip()
        assertEquals(GuideEngine.Mode.IDLE, g.mode)
        assertEquals(true, rec.finishedSeen)
    }

    @Test
    fun `按钮说明：选中项可切换，知道了结束且不记看过，可切回引导`() {
        val items = listOf(
            TourItem("x", "X", "名X", "dX", listOf(1)),
            TourItem("y", "Y", "名Y", "dY", listOf(2)),
        )
        val g = GuideEngine(script, items, rec)
        g.startTour()
        assertEquals(GuideEngine.Mode.TOUR, g.mode)
        assertEquals("x", g.tourItem?.key)
        g.selectTour(1)
        assertEquals("y", g.tourItem?.key)
        g.selectTour(5)
        assertEquals("越界忽略", "y", g.tourItem?.key)
        g.pressPrimary()
        assertEquals(GuideEngine.Mode.IDLE, g.mode)
        assertEquals("按钮说明结束不记看过", false, rec.finishedSeen)
        g.startGuide()
        assertEquals("a", g.step?.key)
    }

    @Test
    fun `真实步骤表：13 步、页序、键唯一、首末步与权限步形态`() {
        val s = GuideScript.steps
        assertEquals(13, s.size)
        assertEquals("键唯一", s.size, s.map { it.key }.toSet().size)
        assertEquals(
            listOf(
                GuidePage.LAUNCHER,
                GuidePage.LEARN, GuidePage.LEARN, GuidePage.LEARN,
                GuidePage.LAUNCHER,
                GuidePage.ASSIST, GuidePage.ASSIST, GuidePage.ASSIST,
                GuidePage.ASSIST, GuidePage.ASSIST, GuidePage.ASSIST, GuidePage.ASSIST,
                GuidePage.LAUNCHER,
            ),
            s.map { it.page },
        )
        assertEquals(GuideAction.FINISH, s.last().action)
        assertTrue("末步不挖洞", s.last().targets.isEmpty())
        assertEquals(GuideScript.STEP_WITH_TOUR_LINK, s.last().key)
        assertEquals(GuideAction.ENTER_LEARN, s.first().action)

        val overlay = s.first { it.key == "perm_overlay" }
        assertTrue(overlay.applies(GuideSignals()))
        assertFalse(overlay.applies(GuideSignals(overlayGranted = true)))
        val notify = s.first { it.key == "perm_notify" }
        assertTrue(notify.applies(GuideSignals()))
        assertFalse(notify.applies(GuideSignals(notificationGranted = true)))

        // 洞内可点的只有两张入口卡与两个权限行；手指只画在这些步上
        assertEquals(listOf("learn_card", "assist_card", "perm_overlay", "perm_notify"), s.filter { it.interactive }.map { it.key })
        assertEquals(s.filter { it.interactive }, s.filter { it.finger })

        assertEquals(13, GuideScript.tourItems.size)
        assertEquals("条目键唯一", 13, GuideScript.tourItems.map { it.key }.toSet().size)
    }

    @Test
    fun `真实步骤表：权限未授权时全链路走一遍恰好 13 次主按钮`() {
        val g = GuideEngine(GuideScript.steps, GuideScript.tourItems, rec)
        g.startGuide()
        var presses = 0
        while (g.mode == GuideEngine.Mode.GUIDE && presses < 50) {
            g.pressPrimary()
            presses++
        }
        assertEquals(13, presses)
        assertEquals(GuideEngine.Mode.IDLE, g.mode)
        assertEquals(true, rec.finishedSeen)
        // 四次跨页：进学习页、返回分流页、进连线页、返回分流页
        assertEquals(
            listOf("ENTER_LEARN", "BACK_TO_LAUNCHER", "ENTER_ASSIST", "BACK_TO_LAUNCHER"),
            rec.events.filter { it.startsWith("nav:") }.map { it.removePrefix("nav:") },
        )
    }
}
