/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess.assist

import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executor

/**
 * 更新提醒（2026-12-27，首页"检查更新"按钮红点）：把"有新版本"从一次性弹窗变成
 * 跨启动可见的状态。两件事——
 *
 * 1. **已知新版**：最近一次检查（静默或手动）判出的新版记进本机 SharedPreferences
 *    （[PREFS_NAME]），下次启动红点即刻可见，不必等联网；装上新版后构建日期追上
 *    即自动作废（[knownNewer]，同日构建按"已最新"口径同样作废）。
 * 2. **静默检查节流**：冷启动的静默查询与手动点击共用一个节拍——距上次任一次
 *    检查满 [SILENT_INTERVAL_MS] 才放行静默查询，即至多每天一次；失败静默
 *    （不提示、不改已知状态）。
 *
 * 落盘纪律：一次检查结果只写一笔（单个 edit().apply()）；已知新版没变不重写；
 * 不检查就不写。联网查询与结果归类在 [AppUpdateChecker]，本类不触网。
 *
 * 【线程】查询交给 [executor]（生产为一次性后台线程）；状态读写加锁，回调固定
 * 回主线程。
 */
class UpdateReminder(
    private val prefs: SharedPreferences,
    private val buildDate: String,
    private val check: () -> UpdateResult,
    private val executor: Executor,
) {

    companion object {
        /** 独立 prefs 文件：更新状态既不是连线配置（assist_settings）也不是对局存档 */
        const val PREFS_NAME = "app_update"

        /** 两次检查（静默或手动）之后，静默查询的最短间隔：公开承诺"至多每天一次"的出处 */
        const val SILENT_INTERVAL_MS = 24L * 60 * 60 * 1000

        private const val KEY_TAG = "known_tag"
        private const val KEY_DATE = "known_date"
        private const val KEY_LAST_CHECK = "last_check_ms"
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    /** 当前应亮的已知新版；构建日期已追上的旧记录作废并清除（升级后红点自然消失） */
    fun knownNewer(): ReleaseInfo? = synchronized(this) { knownNewerLocked() }

    /**
     * 静默检查：节流放行才发起，返回是否发起。[onDone] 在主线程带回记完后的已知新版。
     * 放行条件三者居一：从未查过、距上次检查已满 [SILENT_INTERVAL_MS]、时钟回拨
     * （上次检查时间"在未来"，不回拨放行会被错误时钟长期封死）。
     */
    fun silentCheckIfDue(nowMs: Long, onDone: (ReleaseInfo?) -> Unit): Boolean {
        synchronized(this) {
            val last = prefs.getLong(KEY_LAST_CHECK, 0L)
            if (last > 0L && nowMs >= last && nowMs - last < SILENT_INTERVAL_MS) return false
        }
        runCheck { _, known -> onDone(known) }
        return true
    }

    /** 手动检查：不受节流约束。[onDone] 在主线程带回原始结果（上屏用）与当前已知新版 */
    fun manualCheck(onDone: (result: UpdateResult, known: ReleaseInfo?) -> Unit) {
        runCheck(onDone)
    }

    private fun runCheck(onDone: (result: UpdateResult, known: ReleaseInfo?) -> Unit) {
        executor.execute {
            // 结果先落盘再回主线程：页面中途关闭也不丢，下次启动红点照常反映
            val result = check()
            val known = record(result, System.currentTimeMillis())
            mainHandler.post { onDone(result, known) }
        }
    }

    /** 记录一次检查结果并落盘（单笔写）；返回记完后的已知新版 */
    fun record(result: UpdateResult, nowMs: Long): ReleaseInfo? = synchronized(this) {
        val known = readKnownLocked()
        val editor = prefs.edit()
        when (result) {
            is UpdateResult.Newer -> if (known != ReleaseInfo(result.tag, result.date)) {
                editor.putString(KEY_TAG, result.tag).putString(KEY_DATE, result.date)
            }
            UpdateResult.UpToDate -> if (known != null) editor.remove(KEY_TAG).remove(KEY_DATE)
            // 失败不改已知状态：断网不让已有红点消失，也不会凭空出现
            is UpdateResult.Failure -> Unit
        }
        editor.putLong(KEY_LAST_CHECK, nowMs).apply()
        knownNewerLocked()
    }

    private fun knownNewerLocked(): ReleaseInfo? {
        val known = readKnownLocked() ?: return null
        if (isNewer(known.date, buildDate)) return known
        prefs.edit().remove(KEY_TAG).remove(KEY_DATE).apply()
        return null
    }

    private fun readKnownLocked(): ReleaseInfo? {
        val tag = prefs.getString(KEY_TAG, null) ?: return null
        val date = prefs.getString(KEY_DATE, null) ?: return null
        return ReleaseInfo(tag, date)
    }
}
