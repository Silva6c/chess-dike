/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess.assist

import android.content.Context
import android.content.SharedPreferences
import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.Executor

/**
 * 更新提醒状态机（首页"检查更新"红点，2026-12-27）：静默检查节流（至多每天一次、
 * 时钟回拨放行）、已知新版的落盘/清除/升级作废、失败不改状态、落盘纪律（一次
 * 检查只写一笔）。联网查询注入假实现，不触网。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpdateReminderTest {

    private val day = UpdateReminder.SILENT_INTERVAL_MS
    private val buildDate = "20261201"
    private val newer = UpdateResult.Newer("v9.0", "20261220")
    private val known = ReleaseInfo("v9.0", "20261220")

    private val prefs: SharedPreferences
        get() = RuntimeEnvironment.getApplication()
            .getSharedPreferences(UpdateReminder.PREFS_NAME, Context.MODE_PRIVATE)

    @Before
    fun clearPrefs() {
        prefs.edit().clear().commit()
    }

    /** 计数的 prefs：数一次检查落了几笔 */
    private class CountingPrefs(private val base: SharedPreferences) : SharedPreferences by base {
        var edits = 0
        override fun edit(): SharedPreferences.Editor {
            edits++
            return base.edit()
        }
    }

    private fun reminder(
        check: () -> UpdateResult = { newer },
        executor: Executor = Executor { it.run() },
        p: SharedPreferences = prefs,
    ) = UpdateReminder(p, buildDate, check, executor)

    @Test
    fun `静默检查节流：从未查过放行，间隔未满不放行，满一天再次放行`() {
        val r = reminder()
        assertTrue("从未查过应放行", r.silentCheckIfDue(1_000L) { })
        val t0 = 1_000_000L
        r.record(UpdateResult.UpToDate, t0)
        assertFalse("差 1ms 不放行", r.silentCheckIfDue(t0 + day - 1) { })
        assertTrue("正好满一天放行", r.silentCheckIfDue(t0 + day) { })
    }

    @Test
    fun `时钟回拨（上次检查时间在未来）照常放行`() {
        val r = reminder()
        r.record(UpdateResult.UpToDate, 5_000_000L)
        // 设备时钟被拨回一天：不回拨放行的话，要等真实时间追上这个"未来"才再查
        assertTrue(r.silentCheckIfDue(5_000_000L - day) { })
    }

    @Test
    fun `静默检查未到期不发起查询`() {
        var calls = 0
        val r = reminder(check = { calls++; newer })
        r.record(UpdateResult.UpToDate, 1_000_000L)
        r.silentCheckIfDue(1_000_000L + 1000L) { }
        assertEquals(0, calls)
    }

    @Test
    fun `查询失败也计入节流：网络不可达时至多每天尝试一次`() {
        val r = reminder(check = { UpdateResult.Failure("网络不可达") })
        r.record(UpdateResult.Failure("x"), 1_000_000L)
        assertFalse(r.silentCheckIfDue(1_000_000L + 1000L) { })
        assertTrue(r.silentCheckIfDue(1_000_000L + day) { })
    }

    @Test
    fun `发现新版即落盘：新实例读得到（红点跨启动保留）`() {
        reminder().record(newer, 1_000_000L)
        assertEquals(known, reminder().knownNewer())
    }

    @Test
    fun `查到已最新清除已知新版`() {
        val r = reminder()
        r.record(newer, 1_000_000L)
        assertNull(r.record(UpdateResult.UpToDate, 1_000_001L))
        assertNull(reminder().knownNewer())
    }

    @Test
    fun `查询失败不改已知状态：已有红点不因断网消失，无红点不因失败出现`() {
        val r = reminder(check = { UpdateResult.Failure("网络不可达") })
        assertNull("从未有新版，失败不凭空出现", r.record(UpdateResult.Failure("x"), 1L))
        r.record(newer, 2L)
        assertEquals(known, r.record(UpdateResult.Failure("x"), 3L))
        assertEquals(known, reminder().knownNewer())
    }

    @Test
    fun `升级后旧记录作废：构建日期追上即清除（同日构建按已最新口径同样作废）`() {
        for (bd in listOf("20261220", "20261221")) {
            reminder().record(newer, 1L)
            assertEquals("前置：旧构建上记录有效", known, reminder().knownNewer())
            assertNull("构建 $bd 不应再亮红点",
                UpdateReminder(prefs, bd, { newer }, Executor { it.run() }).knownNewer())
            assertNull("作废记录已清除", prefs.getString("known_tag", null))
        }
    }

    @Test
    fun `落盘纪律：一次检查只写一笔，读取不写`() {
        val counting = CountingPrefs(prefs)
        val r = reminder(p = counting)
        r.record(newer, 1L)
        assertEquals(1, counting.edits)
        r.record(newer, 2L) // 同一新版再查到：只更新检查时刻，仍是单笔
        assertEquals(2, counting.edits)
        assertEquals(known, r.knownNewer())
        assertEquals("读取不落盘", 2, counting.edits)
    }

    @Test
    fun `静默检查在后台执行，结果回主线程`() {
        // 工作线程在启动前登记到表里（线程里登记的话主线程 join 时表可能还是空的）
        val workers = ArrayList<Thread>()
        val r = reminder(executor = Executor { task ->
            Thread { task.run() }.also { workers.add(it); it.start() }
        })
        var got: ReleaseInfo? = null
        var onMain = false
        assertTrue(r.silentCheckIfDue(System.currentTimeMillis()) { knownAt ->
            got = knownAt
            onMain = Looper.myLooper() == Looper.getMainLooper()
        })
        workers.forEach { it.join(5_000) }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("查询确实在独立线程执行", 1, workers.size)
        assertTrue("查询确实不在主线程", workers.single() !== Thread.currentThread())
        assertEquals(known, got)
        assertTrue("回调回主线程", onMain)
    }

    @Test
    fun `手动检查不受节流约束`() {
        var calls = 0
        val r = reminder(check = { calls++; newer })
        val now = System.currentTimeMillis()
        r.record(UpdateResult.UpToDate, now) // 刚查过：静默路径已被封住
        assertFalse(r.silentCheckIfDue(now) { })
        var result: UpdateResult? = null
        r.manualCheck { res, knownAt -> result = res; assertEquals(known, knownAt) }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(newer, result)
        assertEquals(1, calls)
    }
}
