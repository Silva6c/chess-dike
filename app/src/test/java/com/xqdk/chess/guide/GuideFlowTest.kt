/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess.guide

import android.content.Context
import android.view.View
import android.widget.TextView
import com.xqdk.chess.LauncherActivity
import com.xqdk.chess.R
import com.xqdk.chess.assist.ui.AssistActivity
import com.xqdk.chess.learn.LearnActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * 新手引导的跨页全流程（真实三个 Activity，生命周期由用例驱动）：新装首启同意免责
 * 后才演示 → 点真卡片进学习页 → 返回落地页续接 → 进连线页（已授权的权限步自动
 * 越过）→ 悬浮窗预览可交互 → 返回落地页收尾 → 完成落盘 → 再次冷启动不再出现。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w393dp-h826dp-440dpi")
class GuideFlowTest {

    private val granted = GuideSignals(overlayGranted = true, notificationGranted = true)
    private var launcherC: ActivityController<LauncherActivity>? = null
    private var learnC: ActivityController<LearnActivity>? = null
    private var assistC: ActivityController<AssistActivity>? = null

    @Before
    fun setUp() {
        GuideTestSupport.prefs.edit().clear().commit()
        GuideTestSupport.injectNoNetworkUpdateCheck()
        GuideTestSupport.resetAll()
    }

    @After
    fun tearDown() {
        assistC?.close()
        learnC?.close()
        launcherC?.close()
        GuideTestSupport.resetAll()
        GuideTestSupport.prefs.edit().clear().commit()
        RuntimeEnvironment.getApplication()
            .getSharedPreferences("assist_settings", Context.MODE_PRIVATE)
            .edit().remove("search_mode").commit()
    }

    private val state: GuidePrefs.State
        get() = GuidePrefs(GuideTestSupport.prefs) { true }.state

    private fun coldLaunch(): LauncherActivity {
        val c = Robolectric.buildActivity(LauncherActivity::class.java)
        launcherC = c
        // visible()：让窗口真正走一次布局（蒙层挂载后靠布局回调重测）
        val a = c.create().start().resume().visible().get()
        GuideTestSupport.settle()
        return a
    }

    private fun overlay(): GuideOverlayView? = GuideHost.overlayForTest()

    private fun nextActivity() = shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity

    private fun press(ov: GuideOverlayView, label: String? = null) {
        if (label != null) assertEquals(label, ov.primaryLabelForTest())
        ov.primaryButtonForTest().performClick()
        GuideTestSupport.settle()
    }

    @Test
    fun `新装首启全流程：同意免责后演示 → 学习页 → 返回 → 连线页预览 → 收尾 → 完成 → 不再自动出现`() {
        GuideTestSupport.injectGuide(freshInstall = true, signals = granted)
        val launcher = coldLaunch()
        assertFalse("未同意免责前不演示", GuideHost.isActive())
        assertEquals("冷启动已落决定：待自动演示", GuidePrefs.State.AUTO_PENDING, state)
        assertNull(overlay())

        GuideTestSupport.agreeDisclaimer()
        GuideTestSupport.settle()
        val ov = overlay() ?: error("同意免责后应开始演示")
        assertSame(launcher, ov.activity)
        assertEquals("学习模式", ov.titleForTest())

        // 点真卡片进学习页：引导跟到学习页的第 2 步
        launcher.findViewById<View>(R.id.card_learn).performClick()
        assertEquals(LearnActivity::class.java.name, nextActivity().component!!.className)
        launcherC!!.pause()
        learnC = Robolectric.buildActivity(LearnActivity::class.java).setup()
        GuideTestSupport.settle()
        val learn = learnC!!.get()
        val lov = overlay() ?: error("学习页未承接引导")
        assertSame(learn, lov.activity)
        assertEquals("棋盘", lov.titleForTest())
        assertEquals("2 / 13", lov.progressForTest())

        // 教练卡步：刚进页教练卡是隐藏的 → 不挖洞，说明卡居中
        press(lov)
        assertEquals("教练卡", lov.titleForTest())
        assertTrue("教练卡不可见时不挖洞", lov.holesForTest().isEmpty())
        assertTrue(lov.isCardShownForTest())

        // 对局控制步：走势卡 + 按钮行两个洞，都落在视口内
        press(lov)
        assertEquals("走势与对局控制", lov.titleForTest())
        assertEquals(2, lov.holesForTest().size)
        assertTrue(lov.holesForTest().all { it.top >= 0 && it.bottom <= lov.height })

        // 系统返回：学习页卸蒙层，落地页续接到"连线模式"而不是从头重放
        learnC!!.pause()
        GuideTestSupport.settle()
        assertNull("离开页面即卸蒙层", overlay())
        launcherC!!.resume()
        GuideTestSupport.settle()
        val ov2 = overlay() ?: error("回到落地页应续接")
        assertSame(launcher, ov2.activity)
        assertEquals("连线模式", ov2.titleForTest())
        assertEquals("5 / 13", ov2.progressForTest())

        // 进连线页：两个权限步已授权 → 自动越过，直达第③步
        press(ov2, "进入连线模式")
        assertEquals(AssistActivity::class.java.name, nextActivity().component!!.className)
        launcherC!!.pause()
        assistC = Robolectric.buildActivity(AssistActivity::class.java).setup()
        GuideTestSupport.settle()
        val assist = assistC!!.get()
        val aov = overlay() ?: error("连线页未承接引导")
        assertSame(assist, aov.activity)
        assertEquals("③ 开始屏幕识别", aov.titleForTest())
        assertEquals("8 / 13", aov.progressForTest())
        assertEquals(2, aov.holesForTest().size)

        // 悬浮窗预览：舞台出现，说明卡落在舞台下方，预览面板按钮可以真点
        press(aov, "看看悬浮窗")
        assertEquals("悬浮窗面板", aov.titleForTest())
        val preview = aov.previewForTest() ?: error("预览舞台未出现")
        assertTrue("预览步不在页面上挖洞", aov.holesForTest().isEmpty())
        val stage = aov.previewFrameForTest() ?: error("舞台未布局")
        assertTrue("说明卡在舞台下方", aov.cardFrameForTest().top >= stage.bottom)
        val panel = preview.panelForTest()
        val candidate = panel.findViewById<TextView>(R.id.overlay_candidate)
        val before = candidate.text.toString()
        panel.findViewById<View>(R.id.overlay_btn_change).performClick()
        assertNotEquals("点「变招」候选随之切换", before, candidate.text.toString())
        assertFalse("见招拆招窗默认收起", preview.isCoachShownForTest())
        panel.findViewById<View>(R.id.overlay_btn_coach).performClick()
        GuideTestSupport.settle()
        assertTrue("点「见招拆招」教练窗出现", preview.isCoachShownForTest())
        assertTrue(
            "教练窗落在主面板下方，不叠在面板上",
            preview.coachTopForTest() >= preview.panelBottomForTest(),
        )
        assertTrue(
            "舞台长高后说明卡仍让开舞台",
            aov.cardFrameForTest().top >= aov.previewFrameForTest()!!.bottom,
        )
        val multipv = panel.findViewById<TextView>(R.id.overlay_btn_multipv)
        assertEquals("1变", multipv.text.toString())
        multipv.performClick()
        assertEquals("2变", multipv.text.toString())

        // 迷你棋盘 → 左列 → 右列，每步目标环套住对应的预览部位
        press(aov)
        assertEquals("迷你棋盘", aov.titleForTest())
        assertEquals(
            GuideGeometry.hole(aov.rectInOverlayForTest(panel.findViewById(R.id.overlay_chess))!!, 11, aov.width, aov.height),
            aov.stageRingForTest(),
        )
        press(aov)
        assertEquals("左侧按钮", aov.titleForTest())
        press(aov)
        press(aov, "返回分流页")
        assertEquals("右侧按钮", aov.titleForTest())
        assertTrue("返回分流页 = 结束连线页", assist.isFinishing)
        assertEquals("引导下标已越过连线页全部步", 12, aov.engineIndexForTest())

        // 回到落地页收尾：完成 → 记为看过 → 卸蒙层
        assistC!!.pause()
        launcherC!!.resume()
        GuideTestSupport.settle()
        val ov3 = overlay() ?: error("回到落地页应收尾")
        assertEquals("演示完毕", ov3.titleForTest())
        assertEquals("13 / 13", ov3.progressForTest())
        assertFalse(ov3.isSkipShownForTest())
        assertTrue(ov3.isTourLinkShownForTest())
        assertEquals("演示完才记看过", GuidePrefs.State.AUTO_PENDING, state)
        press(ov3, "完成")
        assertNull(overlay())
        assertFalse(GuideHost.isActive())
        assertEquals(GuidePrefs.State.SEEN, state)

        // 再次冷启动：同意免责后不再出现
        launcherC!!.close()
        launcherC = null
        coldLaunch()
        GuideTestSupport.agreeDisclaimer()
        GuideTestSupport.settle()
        assertNull("已看过：不再自动演示", overlay())
        assertEquals(GuidePrefs.State.SEEN, state)
    }

    @Test
    fun `老用户升级：同意免责后不演示，引导状态直接落已看过`() {
        GuideTestSupport.injectGuide(freshInstall = false, signals = granted)
        coldLaunch()
        assertEquals("升级安装首读即落已看过", GuidePrefs.State.SEEN, state)
        GuideTestSupport.agreeDisclaimer()
        GuideTestSupport.settle()
        assertNull(overlay())
        assertFalse(GuideHost.isActive())
    }

    @Test
    fun `权限步：未授权时停在①，授权完成（页面信号变化）自动越过②续接到③`() {
        var signals = GuideSignals(overlayGranted = false, notificationGranted = false)
        GuideTestSupport.injectGuide({ true }, { signals })
        assistC = Robolectric.buildActivity(AssistActivity::class.java).setup()
        GuideTestSupport.settle()
        val assist = assistC!!.get()
        GuideHost.decideAutoStart(assist)
        GuideHost.startGuide(assist)
        GuideTestSupport.settle()
        val ov = overlay() ?: error("连线页未承接引导")
        // 引导起点在落地页：连线页接入时前跳到本页第一个适用的步
        assertEquals("① 悬浮窗权限", ov.titleForTest())
        assertTrue(ov.isFingerShownForTest())

        signals = GuideSignals(overlayGranted = true, notificationGranted = false)
        GuideHost.pageChanged()
        GuideTestSupport.settle()
        assertEquals("② 通知权限", ov.titleForTest())

        signals = granted
        GuideHost.pageChanged()
        GuideTestSupport.settle()
        assertEquals("③ 开始屏幕识别", ov.titleForTest())
        assertEquals("没点完成就不算看过", GuidePrefs.State.AUTO_PENDING, state)
    }

    @Test
    fun `从连线页中途返回：落地页接到收尾步而不是重放前半段`() {
        GuideTestSupport.injectGuide(freshInstall = true, signals = granted)
        assistC = Robolectric.buildActivity(AssistActivity::class.java).setup()
        GuideTestSupport.settle()
        val assist = assistC!!.get()
        GuideHost.startGuide(assist)
        GuideTestSupport.settle()
        val ov = overlay() ?: error("连线页未承接引导")
        assertEquals("③ 开始屏幕识别", ov.titleForTest())
        press(ov) // 悬浮窗面板
        press(ov) // 迷你棋盘
        assertEquals("迷你棋盘", ov.titleForTest())

        // 返回键：连线页卸蒙层，落地页续接到收尾步
        assistC!!.pause()
        GuideTestSupport.settle()
        assertNull(overlay())
        val launcher = coldLaunch()
        val ov2 = overlay() ?: error("回到落地页应收尾")
        assertSame(launcher, ov2.activity)
        assertEquals("演示完毕", ov2.titleForTest())
    }
}
