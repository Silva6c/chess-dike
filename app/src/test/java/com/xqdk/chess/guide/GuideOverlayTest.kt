/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess.guide

import android.view.View
import com.xqdk.chess.LauncherActivity
import com.xqdk.chess.R
import com.xqdk.chess.learn.LearnActivity
import com.xqdk.chess.ui.LauncherDecorLayout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * 引导蒙层在落地页上的行为：挂载/内容/挖洞位置/手指朝向、洞内触摸穿透与洞外
 * 消费、末步形态、跳过落盘、点阵暂停、收尾步进入按钮说明。权限出口注入定值，
 * 更新检查注入不触网的假实现。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w393dp-h826dp-440dpi")
class GuideOverlayTest {

    private val granted = GuideSignals(overlayGranted = true, notificationGranted = true)
    private val controllers = mutableListOf<ActivityController<out android.app.Activity>>()
    private lateinit var launcher: LauncherActivity

    @Before
    fun setUp() {
        GuideTestSupport.prefs.edit().clear().commit()
        GuideTestSupport.injectNoNetworkUpdateCheck()
        GuideTestSupport.resetAll()
        GuideTestSupport.injectGuide(freshInstall = true, signals = granted)
    }

    @After
    fun tearDown() {
        controllers.reversed().forEach { it.close() }
        GuideTestSupport.resetAll()
        GuideTestSupport.prefs.edit().clear().commit()
    }

    private fun <T : android.app.Activity> keep(c: ActivityController<T>): ActivityController<T> {
        controllers.add(c)
        return c
    }

    private fun launch(): LauncherActivity {
        val c = keep(Robolectric.buildActivity(LauncherActivity::class.java).setup())
        launcher = c.get()
        GuideTestSupport.settle()
        return launcher
    }

    private fun start(): GuideOverlayView {
        // 走生产的冷启动决定，再启动（等价于"同意免责 → autoStart"，不依赖弹窗时序）
        GuideHost.decideAutoStart(launcher)
        GuideHost.autoStart(launcher)
        GuideTestSupport.settle()
        return GuideHost.overlayForTest() ?: error("蒙层未挂载")
    }

    /** 主按钮连按 [n] 次（跨页导航在 JVM 里只落到影子 Intent） */
    private fun advance(ov: GuideOverlayView, n: Int) {
        repeat(n) {
            ov.primaryButtonForTest().performClick()
            GuideTestSupport.settle()
        }
    }

    /** 一路按到收尾步（已授权的权限步会被自动越过，所以按下标判断而不数次数） */
    private fun advanceToLast(ov: GuideOverlayView) {
        var guard = 0
        while (ov.engineIndexForTest() < 12 && guard++ < 20) {
            ov.primaryButtonForTest().performClick()
            GuideTestSupport.settle()
        }
        assertEquals(12, ov.engineIndexForTest())
    }

    @Test
    fun `未启动引导：不挂蒙层，点阵不受影响`() {
        launch()
        assertNull(GuideHost.overlayForTest())
        assertFalse(launcher.findViewById<LauncherDecorLayout>(R.id.launcher_decor).isDecorPausedForTest())
    }

    @Test
    fun `启动：蒙层与说明卡可见、进度与标题正确、洞在学习模式卡上、手指在卡片下方`() {
        launch()
        val ov = start()
        assertTrue(ov.isMaskShownForTest())
        assertTrue(ov.isCardShownForTest())
        assertEquals("1 / 13", ov.progressForTest())
        assertEquals("学习模式", ov.titleForTest())
        assertEquals("进入学习模式", ov.primaryLabelForTest())
        assertTrue(ov.isSkipShownForTest())

        val holes = ov.holesForTest()
        assertEquals(1, holes.size)
        val cardRect = ov.rectInOverlayForTest(launcher.findViewById<View>(R.id.card_learn))!!
        assertTrue("洞应包住整张卡", holes[0].left <= cardRect.left && holes[0].top <= cardRect.top)
        assertTrue(holes[0].right >= cardRect.right && holes[0].bottom >= cardRect.bottom)
        assertTrue("外扩不超过 pad", holes[0].left >= cardRect.left - 12 && holes[0].top >= cardRect.top - 12)

        assertTrue(ov.isFingerShownForTest())
        assertEquals("目标下方放得下：手指在下方朝上指", false, ov.isFingerAboveTargetForTest())
        // 说明卡落在手指下方，不压目标
        val frame = ov.cardFrameForTest()
        assertTrue(frame.top >= holes[0].bottom)
        assertEquals("卡宽 = min(360dp, 屏宽 − 24dp)", (360 * 2.75f).toInt(), ov.cardWidthForTest())
    }

    @Test
    fun `下一步：主按钮打开学习页且引导前移；落地页蒙层随即收起`() {
        launch()
        val ov = start()
        ov.primaryButtonForTest().performClick()
        GuideTestSupport.settle()
        val next = org.robolectric.Shadows.shadowOf(
            org.robolectric.RuntimeEnvironment.getApplication()).nextStartedActivity
        assertEquals(LearnActivity::class.java.name, next.component!!.className)
        assertEquals(1, ov.engineIndexForTest())
        assertFalse("当前步在别的页：落地页不显示说明卡", ov.isCardShownForTest())
    }

    @Test
    fun `洞内触摸穿透到真卡片；洞外被蒙层消费并让说明卡抖动`() {
        launch()
        val ov = start()
        var clicks = 0
        launcher.findViewById<View>(R.id.card_learn).setOnClickListener { clicks++ }

        val hole = ov.holesForTest()[0]
        val origin = IntArray(2).also { ov.getLocationInWindow(it) }
        GuideTestSupport.tap(launcher, (origin[0] + hole.centerX).toFloat(), (origin[1] + (hole.top + hole.bottom) / 2).toFloat())
        GuideTestSupport.settle() // 真控件的点击是 post 到下一条消息执行的
        assertEquals("洞内点击落到真卡片", 1, clicks)
        assertEquals("洞内点击不算点蒙层", 0, ov.nudgeCountForTest())

        // 洞外：右上角边距处（既不在洞里，也不在说明卡上）
        GuideTestSupport.tap(launcher, (origin[0] + ov.width - 4).toFloat(), (origin[1] + 4).toFloat())
        GuideTestSupport.settle()
        assertEquals("洞外点击到不了真卡片", 1, clicks)
        assertEquals("洞外点一下说明卡抖一下", 1, ov.nudgeCountForTest())
    }

    @Test
    fun `不可点的步：洞内触摸同样被蒙层消费（不触发下层棋盘）`() {
        launch()
        val ov = start()
        ov.primaryButtonForTest().performClick() // 引导前移到学习页第 2 步
        controllers.first().pause() // 落地页让位
        val lc = keep(Robolectric.buildActivity(LearnActivity::class.java).setup())
        GuideTestSupport.settle()
        val learn = lc.get()
        val lov = GuideHost.overlayForTest() ?: error("学习页未承接引导")
        assertEquals("棋盘", lov.titleForTest())
        assertEquals(1, lov.holesForTest().size)

        var boardTaps = 0
        learn.findViewById<com.xqdk.chess.learn.LearnBoardView>(R.id.learn_board).onCellTap = { _, _ -> boardTaps++ }
        val hole = lov.holesForTest()[0]
        val origin = IntArray(2).also { lov.getLocationInWindow(it) }
        GuideTestSupport.tap(learn, (origin[0] + hole.centerX).toFloat(), (origin[1] + (hole.top + hole.bottom) / 2).toFloat())
        GuideTestSupport.settle()
        assertEquals("蒙层吃掉了洞内触摸", 0, boardTaps)
        assertEquals(1, lov.nudgeCountForTest())
    }

    @Test
    fun `末步：不显示跳过、无洞无手指、显示按钮说明链接；完成后记为看过并卸蒙层`() {
        launch()
        val ov = start()
        advanceToLast(ov)
        assertEquals("演示完毕", ov.titleForTest())
        assertEquals("13 / 13", ov.progressForTest())
        assertEquals("完成", ov.primaryLabelForTest())
        assertFalse(ov.isSkipShownForTest())
        assertTrue(ov.holesForTest().isEmpty())
        assertFalse(ov.isFingerShownForTest())
        assertTrue(ov.isTourLinkShownForTest())
        // 入口是描边按钮而非裸高亮文字（2026-12-27 用户走查拍板）：描边选择器不是 TextButton 的涟漪底
        assertTrue(ov.tourLinkForTest().background is android.graphics.drawable.StateListDrawable)
        assertEquals(GuidePrefs.State.AUTO_PENDING, GuideTestSupport.prefs.let { GuidePrefs(it) { true }.state })

        ov.primaryButtonForTest().performClick()
        GuideTestSupport.settle()
        assertNull(GuideHost.overlayForTest())
        assertFalse(GuideHost.isActive())
        assertEquals(GuidePrefs.State.SEEN, GuidePrefs(GuideTestSupport.prefs) { true }.state)
    }

    @Test
    fun `跳过：立即卸蒙层并记为看过`() {
        launch()
        val ov = start()
        ov.skipButtonForTest().performClick()
        GuideTestSupport.settle()
        assertNull(GuideHost.overlayForTest())
        assertFalse(GuideHost.isActive())
        assertEquals(GuidePrefs.State.SEEN, GuidePrefs(GuideTestSupport.prefs) { true }.state)
        // 再 attach 不会复活
        controllers.first().pause()
        controllers.first().resume()
        GuideTestSupport.settle()
        assertNull(GuideHost.overlayForTest())
    }

    @Test
    fun `引导期间落地页点阵暂停，结束后恢复`() {
        launch()
        val decor = launcher.findViewById<LauncherDecorLayout>(R.id.launcher_decor)
        val ov = start()
        assertTrue("蒙层下暂停点阵律动", decor.isDecorPausedForTest())
        ov.skipButtonForTest().performClick()
        GuideTestSupport.settle()
        assertFalse("引导结束恢复律动", decor.isDecorPausedForTest())
    }

    @Test
    fun `收尾步打开按钮说明：列表卡出现、页脚不再放引导链接、知道了收起`() {
        launch()
        val ov = start()
        advanceToLast(ov)
        ov.tourLinkForTest().performClick()
        GuideTestSupport.settle()
        assertEquals(GuideEngine.Mode.TOUR, ov.modeForTest())
        assertTrue(ov.isTourCardShownForTest())
        assertFalse(ov.isCardShownForTest())
        assertNotNull(ov.previewForTest())
        assertEquals(13, ov.tourRowCountForTest())
        assertFalse("从引导进入：页脚不放引导链接", ov.isGuideLinkShownForTest())

        ov.tourDoneButtonForTest()!!.performClick()
        GuideTestSupport.settle()
        assertNull(GuideHost.overlayForTest())
    }
}
