/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess

import android.app.Dialog
import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.TextView
import com.xqdk.chess.assist.ReleaseInfo
import com.xqdk.chess.assist.UpdateReminder
import com.xqdk.chess.assist.UpdateResult
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowToast
import java.util.concurrent.Executor

/**
 * 首页"检查更新"红点（2026-12-27）：落地页冷启动的静默检查与手动点击两条路径
 * 如何驱动红点。联网查询一律经 LauncherActivity.reminderFactory 注入假实现——
 * 本类任何用例都不得触网。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LauncherUpdateBadgeTest {

    private val day = UpdateReminder.SILENT_INTERVAL_MS
    private val newer = UpdateResult.Newer("v9.0", "20991231")
    private val known = ReleaseInfo("v9.0", "20991231")

    private val prefs: SharedPreferences
        get() = RuntimeEnvironment.getApplication()
            .getSharedPreferences(UpdateReminder.PREFS_NAME, Context.MODE_PRIVATE)

    @Before
    fun clearPrefs() {
        prefs.edit().clear().commit()
    }

    @After
    fun restore() {
        // companion 状态跨用例、跨测试类存活：不还原会把假工厂串给别的落地页用例
        LauncherActivity.resetReminderFactoryForTest()
        prefs.edit().clear().commit()
    }

    /** 注入不触网的检查：固定结果 + 可控执行器；[onQuery] 每次查询计一次 */
    private fun inject(
        result: UpdateResult,
        executor: Executor = Executor { it.run() },
        onQuery: () -> Unit = {},
    ) {
        LauncherActivity.reminderFactory = { ctx ->
            UpdateReminder(
                ctx.getSharedPreferences(UpdateReminder.PREFS_NAME, Context.MODE_PRIVATE),
                BuildConfig.BUILD_DATE,
                check = { onQuery(); result },
                executor = executor,
            )
        }
    }

    /** 用公开接口种下"上次检查"的结果（[agoMs] 毫秒前），不碰内部键名 */
    private fun seed(result: UpdateResult, agoMs: Long) {
        reader().record(result, System.currentTimeMillis() - agoMs)
    }

    private fun reader() = UpdateReminder(
        prefs, BuildConfig.BUILD_DATE, check = { UpdateResult.Failure("不应被调用") },
        executor = Executor { it.run() },
    )

    private fun launch(saved: Bundle? = null): LauncherActivity {
        val controller = Robolectric.buildActivity(LauncherActivity::class.java)
        return (if (saved != null) controller.create(saved).start().resume() else controller.setup()).get()
    }

    private fun dot(a: LauncherActivity): View = a.findViewById(R.id.dot_update_available)

    private fun button(a: LauncherActivity): Button = a.findViewById(R.id.btn_check_update)

    /** 本用例里弹出的"发现新版本"窗（启动必弹的免责声明不算）：按标题文字认——
     *  appcompat 1.7 起 AlertDialog 直接继承 AppCompatDialog、不再继承 android.app.AlertDialog */
    private fun updateDialogs(): List<Dialog> =
        ShadowAlertDialog.getShownDialogs().filter { d ->
            d.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)?.text?.toString()
                ?.startsWith("发现新版本") == true
        }

    @Test
    fun `已知新版：红点可见，按钮朗读带"有新版本"`() {
        seed(newer, 0L)
        val a = launch()
        assertEquals(View.VISIBLE, dot(a).visibility)
        assertEquals("检查更新（有新版本）", button(a).contentDescription.toString())
    }

    @Test
    fun `无新版：红点隐藏，按钮朗读不带后缀`() {
        seed(UpdateResult.UpToDate, 0L)
        val a = launch()
        assertEquals(View.GONE, dot(a).visibility)
        assertNull(button(a).contentDescription)
    }

    @Test
    fun `到期自动静默检查：发现新版亮红点并落盘，不弹窗不出提示`() {
        var queries = 0
        inject(newer, onQuery = { queries++ })
        val a = launch() // 从未查过 → 到期
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, queries)
        assertEquals(View.VISIBLE, dot(a).visibility)
        assertEquals("已知新版落盘（下次启动免联网即亮）", known, reader().knownNewer())
        assertTrue("静默检查发现新版不弹窗", updateDialogs().isEmpty())
        assertNull("静默检查不出 Toast", ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun `不足间隔不发起静默检查`() {
        var queries = 0
        inject(newer, onQuery = { queries++ })
        seed(UpdateResult.UpToDate, 60_000L) // 一分钟前刚查过
        launch()
        assertEquals(0, queries)
    }

    @Test
    fun `配置重建不重复静默检查`() {
        var queries = 0
        inject(newer, onQuery = { queries++ })
        launch(saved = Bundle())
        assertEquals(0, queries)
    }

    @Test
    fun `静默检查失败：不亮红点、不弹提示，且计入节流`() {
        var queries = 0
        inject(UpdateResult.Failure("网络不可达"), onQuery = { queries++ })
        val a = launch()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(View.GONE, dot(a).visibility)
        assertNull("失败静默，不出 Toast", ShadowToast.getTextOfLatestToast())
        assertTrue(updateDialogs().isEmpty())
        // 网络不可达的用户每次冷启动都重试等于每次启动都联网：失败同样封住当天
        val again = launch()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, queries)
        assertEquals(View.GONE, dot(again).visibility)
    }

    @Test
    fun `静默检查查到已最新：旧红点熄灭`() {
        inject(UpdateResult.UpToDate)
        seed(newer, 2 * day)
        val a = launch()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(View.GONE, dot(a).visibility)
        assertNull(reader().knownNewer())
    }

    @Test
    fun `手动检查发现新版：弹窗、红点亮，下次启动仍可见`() {
        var queries = 0
        inject(newer, onQuery = { queries++ })
        seed(UpdateResult.UpToDate, 0L) // 静默路径不到期：红点只能来自手动点击
        val a = launch()
        assertEquals(View.GONE, dot(a).visibility)
        button(a).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("发现新版应弹窗", 1, updateDialogs().size)
        assertEquals(View.VISIBLE, dot(a).visibility)
        assertEquals("检查更新", button(a).text.toString())
        assertTrue("检查完按钮恢复可点", button(a).isEnabled)

        // 换成"已最新"的假检查再冷启动：静默路径刚查过不发，红点仍亮——来自落盘状态
        inject(UpdateResult.UpToDate, onQuery = { queries++ })
        val again = launch()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, queries)
        assertEquals(View.VISIBLE, dot(again).visibility)
    }

    @Test
    fun `手动检查已最新：红点熄灭并提示`() {
        inject(UpdateResult.UpToDate)
        seed(newer, 0L)
        val a = launch()
        assertEquals("启动先按落盘状态亮红点", View.VISIBLE, dot(a).visibility)
        button(a).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(View.GONE, dot(a).visibility)
        assertNull(button(a).contentDescription)
        assertEquals("已是最新版本（构建日期 ${BuildConfig.BUILD_DATE}）", ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun `手动检查失败：红点保持、提示原因`() {
        inject(UpdateResult.Failure("网络超时，可稍后重试"))
        seed(newer, 0L)
        val a = launch()
        button(a).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(View.VISIBLE, dot(a).visibility)
        assertEquals("网络超时，可稍后重试", ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun `查询未返回时页面已关闭：不弹窗不崩溃，结果仍落盘`() {
        var pending: Runnable? = null
        inject(newer, executor = Executor { pending = it })
        seed(UpdateResult.UpToDate, 0L)
        val a = launch()
        button(a).performClick()
        assertNotNull("查询任务应已提交（被扣住未执行）", pending)
        a.finish()
        pending!!.run()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("页面已关闭不得再弹窗", updateDialogs().isEmpty())
        assertEquals("结果照样落盘，下次启动红点可见", known, reader().knownNewer())
    }

    @Test
    fun `升级后旧记录作废：发布日不晚于构建日即不亮`() {
        inject(UpdateResult.UpToDate) // 未到期，不会被调用；到期也不触网
        seed(UpdateResult.Newer("v9.0", BuildConfig.BUILD_DATE), 0L)
        val a = launch()
        assertEquals(View.GONE, dot(a).visibility)
        assertNull("作废记录已清除", reader().knownNewer())
    }
}
