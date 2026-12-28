/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess.guide

import android.content.Context
import android.view.View
import android.widget.TextView
import com.xqdk.chess.R
import com.xqdk.chess.assist.ui.AssistActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * 悬浮窗「按钮说明」：只列预览面板上实际存在的按钮（深度/时间芯片按制式二选一）、
 * 点行切换高亮、预览按钮有真实反馈、「知道了」收起不记看过、页脚反向引流。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w393dp-h826dp-440dpi")
class GuideTourTest {

    /** 目标环外扩 4dp（440dpi 下 11px） */
    private val pad = 11

    /** 次级按钮最小高度 44dp（440dpi 下 121px） */
    private val minTouch = 121
    private var assistC: ActivityController<AssistActivity>? = null
    private var launcherC: ActivityController<com.xqdk.chess.LauncherActivity>? = null

    @Before
    fun setUp() {
        GuideTestSupport.prefs.edit().clear().commit()
        GuideTestSupport.injectNoNetworkUpdateCheck()
        GuideTestSupport.resetAll()
        GuideTestSupport.injectGuide(freshInstall = true, signals = GuideSignals(true, true))
    }

    @After
    fun tearDown() {
        assistC?.close()
        launcherC?.close()
        GuideTestSupport.resetAll()
        GuideTestSupport.prefs.edit().clear().commit()
        RuntimeEnvironment.getApplication()
            .getSharedPreferences("assist_settings", Context.MODE_PRIVATE)
            .edit().remove("search_mode").commit()
    }

    private fun openAssist(): AssistActivity {
        val c = Robolectric.buildActivity(AssistActivity::class.java).setup()
        assistC = c
        GuideTestSupport.settle()
        return c.get()
    }

    private fun startTour(activity: AssistActivity): GuideOverlayView {
        GuideHost.startTour(activity)
        GuideTestSupport.settle()
        return GuideHost.overlayForTest() ?: error("按钮说明未挂载")
    }

    private fun expectedRing(ov: GuideOverlayView, v: View) =
        GuideGeometry.hole(ov.rectInOverlayForTest(v)!!, pad, ov.width, ov.height)

    @Test
    fun `深度制：13 行、首行高亮迷你棋盘、点行切换高亮、预览按钮有真实反馈`() {
        val assist = openAssist()
        val ov = startTour(assist)
        assertTrue(ov.isTourCardShownForTest())
        assertFalse(ov.isCardShownForTest())
        assertEquals(13, ov.tourRowCountForTest())
        assertEquals(0, ov.activeTourRowForTest())
        assertEquals(
            listOf("迷你棋盘", "变招", "N变", "悔棋", "手动", "见招拆招", "深度 / 时间",
                "哈希", "引擎", "更新", "停止", "关闭", "闪电"),
            ov.tourRowNamesForTest(),
        )
        val panel = ov.previewForTest()!!.panelForTest()
        assertEquals(expectedRing(ov, panel.findViewById(R.id.overlay_chess)), ov.stageRingForTest())
        assertTrue("列表卡落在预览舞台下方", ov.tourCardFrameForTest()!!.top >= ov.previewFrameForTest()!!.bottom)
        assertTrue(ov.isGuideLinkShownForTest())
        // 页脚入口是描边按钮而非裸高亮文字（2026-12-27 用户走查拍板）：
        // 描边选择器不是 TextButton 的涟漪底；点击区不矮于 44dp
        val toGuide = ov.tourGuideButtonForTest()!!
        assertEquals("跟着做一遍新手引导", toGuide.text.toString())
        assertTrue(toGuide.background is android.graphics.drawable.StateListDrawable)
        assertTrue(toGuide.minHeight >= minTouch)

        ov.tourRowAtForTest(6)!!.performClick()
        GuideTestSupport.settle()
        assertEquals(6, ov.activeTourRowForTest())
        assertEquals(expectedRing(ov, panel.findViewById(R.id.overlay_btn_strength)), ov.stageRingForTest())

        // 列表卡盖着页面，但预览面板是舞台里的真视图：按钮点得动
        val hash = panel.findViewById<TextView>(R.id.overlay_btn_hash)
        assertEquals("256", hash.text.toString().substringAfter(' '))
        hash.performClick()
        assertEquals("512", hash.text.toString().substringAfter(' '))
    }

    @Test
    fun `时间制：深度芯片隐藏，深度时间行落到时间芯片`() {
        RuntimeEnvironment.getApplication()
            .getSharedPreferences("assist_settings", Context.MODE_PRIVATE)
            .edit().putString("search_mode", "time").commit()
        val assist = openAssist()
        val ov = startTour(assist)
        val panel = ov.previewForTest()!!.panelForTest()
        val strength = panel.findViewById<View>(R.id.overlay_btn_strength)
        val time = panel.findViewById<View>(R.id.overlay_btn_time)
        assertFalse(strength.isShown)
        assertTrue(time.isShown)
        ov.tourRowAtForTest(6)!!.performClick()
        GuideTestSupport.settle()
        assertEquals("仍是 13 行（同一行二选一落位）", 13, ov.tourRowCountForTest())
        assertEquals(expectedRing(ov, time), ov.stageRingForTest())
    }

    @Test
    fun `知道了：收起且不记看过`() {
        GuidePrefs(GuideTestSupport.prefs) { true }.ensureDecided()
        val ov = startTour(openAssist())
        ov.tourDoneButtonForTest()!!.performClick()
        GuideTestSupport.settle()
        assertNull(GuideHost.overlayForTest())
        assertFalse(GuideHost.isActive())
        assertEquals("按钮说明结束不推进引导状态", GuidePrefs.State.AUTO_PENDING, GuidePrefs(GuideTestSupport.prefs) { true }.state)
    }

    @Test
    fun `页脚链接：从连线页回到落地页并从第 1 步开始`() {
        val assist = openAssist()
        val ov = startTour(assist)
        ov.tourGuideButtonForTest()!!.performClick()
        assertTrue("连线页让位回落地页", assist.isFinishing)
        assertEquals(GuideEngine.Mode.GUIDE, ov.modeForTest())
        assistC!!.pause()
        GuideTestSupport.settle()
        val c = Robolectric.buildActivity(com.xqdk.chess.LauncherActivity::class.java)
        launcherC = c
        c.create().start().resume().visible()
        GuideTestSupport.settle()
        val lov = GuideHost.overlayForTest() ?: error("落地页未承接引导")
        assertEquals("学习模式", lov.titleForTest())
        assertEquals("1 / 13", lov.progressForTest())
    }
}
