/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess.guide

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * 新手引导的持久状态：全新安装 → 待自动演示；升级安装 / 判定出错 → 已看过；
 * 决定只落一笔；只有 markSeen 推进到已看过。新装判定本身（纯函数）与默认判定
 * 路径（读包管理器）各有用例。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GuidePrefsTest {

    private val base: SharedPreferences
        get() = RuntimeEnvironment.getApplication()
            .getSharedPreferences(GuidePrefs.PREFS_NAME, Context.MODE_PRIVATE)

    /** 计数的 prefs：数落了几笔 */
    private class CountingPrefs(private val delegate: SharedPreferences) : SharedPreferences by delegate {
        var edits = 0
        override fun edit(): SharedPreferences.Editor {
            edits++
            return delegate.edit()
        }
    }

    @Before
    fun clear() {
        base.edit().clear().commit()
    }

    @Test
    fun `全新安装：首读落待自动演示，只落一笔，之后零写入`() {
        val cp = CountingPrefs(base)
        val g = GuidePrefs(cp) { true }
        assertEquals(GuidePrefs.State.UNKNOWN, g.state)
        g.ensureDecided()
        assertEquals(GuidePrefs.State.AUTO_PENDING, g.state)
        assertTrue(g.shouldAutoStart())
        assertEquals(1, cp.edits)
        g.ensureDecided()
        g.shouldAutoStart()
        assertEquals("已有决定零写入", 1, cp.edits)
    }

    @Test
    fun `升级安装：首读直接落已看过，不自动演示`() {
        val cp = CountingPrefs(base)
        val g = GuidePrefs(cp) { false }
        g.ensureDecided()
        assertEquals(GuidePrefs.State.SEEN, g.state)
        assertFalse(g.shouldAutoStart())
        assertEquals(1, cp.edits)
    }

    @Test
    fun `新装判定出错按升级处理（宁可不再演示，也不反复打扰）`() {
        val g = GuidePrefs(base) { throw IllegalStateException("查询失败") }
        g.ensureDecided()
        assertEquals(GuidePrefs.State.SEEN, g.state)
        assertFalse(g.shouldAutoStart())
    }

    @Test
    fun `markSeen 是推进到已看过的唯一入口：之前状态保持待演示`() {
        val g = GuidePrefs(base) { true }
        g.ensureDecided()
        assertEquals(GuidePrefs.State.AUTO_PENDING, g.state)
        // 中途离开（进程没了状态还在）：新实例读到的仍是待演示
        assertEquals(GuidePrefs.State.AUTO_PENDING, GuidePrefs(base) { false }.state)
        g.markSeen()
        assertEquals(GuidePrefs.State.SEEN, g.state)
        assertFalse(g.shouldAutoStart())
    }

    @Test
    fun `已看过再 markSeen 零写入`() {
        val cp = CountingPrefs(base)
        val g = GuidePrefs(cp) { true }
        g.ensureDecided()
        g.markSeen()
        val after = cp.edits
        g.markSeen()
        assertEquals(after, cp.edits)
    }

    @Test
    fun `未知数值按已看过处理`() {
        base.edit().putInt("state", 99).commit()
        val g = GuidePrefs(base) { true }
        assertEquals(GuidePrefs.State.SEEN, g.state)
        assertFalse(g.shouldAutoStart())
    }

    @Test
    fun `新装判定：全新安装两时间同刻或相近，升级安装与回拨的负差值都算升级`() {
        val t = T0
        assertTrue("全新安装：两时间同刻", GuidePrefs.isFreshInstall(t, t))
        assertTrue("相差 59 秒仍在窗口内", GuidePrefs.isFreshInstall(t, t + 59_000))
        assertFalse("刚好到窗口边界算升级", GuidePrefs.isFreshInstall(t, t + 60_000))
        assertFalse("升级安装：首次安装后隔了三天才更新", GuidePrefs.isFreshInstall(t, t + 3 * 86_400_000L))
        assertFalse("时钟回拨成负差值同样算升级", GuidePrefs.isFreshInstall(t + 86_400_000L, t))
    }

    // ==================== 默认判定路径（不注入定值，GuideHost 真的读包管理器）====================

    @After
    fun resetHost() = GuideTestSupport.resetAll()

    /** 落决定后文件里的状态 */
    private val decided: GuidePrefs.State
        get() = GuidePrefs.State.of(base.getInt("state", 0))

    /** 把包管理器里本应用的安装/更新时间改成给定值（前提断言：读回来确实变了） */
    private fun installTimes(firstInstallTime: Long, lastUpdateTime: Long) {
        val ctx = RuntimeEnvironment.getApplication()
        shadowOf(ctx.packageManager).installPackage(
            PackageInfo().apply {
                packageName = ctx.packageName
                this.firstInstallTime = firstInstallTime
                this.lastUpdateTime = lastUpdateTime
            },
        )
        assertEquals(
            "包管理器里的更新时间已就位（用例前提）",
            lastUpdateTime,
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).lastUpdateTime,
        )
    }

    @Test
    fun `默认判定：包管理器里两时间同刻（全新安装）→ 待自动演示`() {
        installTimes(firstInstallTime = T0, lastUpdateTime = T0)
        GuideHost.decideAutoStart(RuntimeEnvironment.getApplication())
        assertEquals(GuidePrefs.State.AUTO_PENDING, decided)
    }

    @Test
    fun `默认判定：首次安装后隔三天才更新（升级安装）→ 已看过`() {
        installTimes(firstInstallTime = T0, lastUpdateTime = T0 + 3 * 86_400_000L)
        GuideHost.decideAutoStart(RuntimeEnvironment.getApplication())
        assertEquals(GuidePrefs.State.SEEN, decided)
    }

    @Test
    fun `默认判定：读不到安装信息（查询抛错）→ 按升级处理`() {
        val ctx = RuntimeEnvironment.getApplication()
        shadowOf(ctx.packageManager).removePackage(ctx.packageName)
        GuideHost.decideAutoStart(ctx)
        assertEquals(GuidePrefs.State.SEEN, decided)
    }

    private companion object {
        /** 任意固定的安装时刻（毫秒），只用相对差值 */
        const val T0 = 1_765_000_000_000L
    }
}
