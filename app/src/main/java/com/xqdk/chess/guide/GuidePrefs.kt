/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess.guide

import android.content.SharedPreferences
import kotlin.math.abs

/**
 * 新手引导的持久状态。独立 prefs 文件 [PREFS_NAME]（引导进度既不是更新状态
 * app_update 也不是连线配置 assist_settings），单键三态：
 *
 * - [State.UNKNOWN]：尚未决定。装上含引导的版本后的首次冷启动落一次决定——
 *   全新安装（首次安装时间与最近更新时间几乎相同）→ [State.AUTO_PENDING]；
 *   升级安装、或判定出错 → [State.SEEN]。落定后不再改判。
 * - [State.AUTO_PENDING]：待自动演示。演示「完成」或「跳过」之前，每次冷启动
 *   都从头上演。
 * - [State.SEEN]：已看过。不再自动演示，只能从帮助页入口重温。
 *
 * 2026-12-27 用户拍板：老用户升级后不自动弹——升级用户在落决定时直接写 SEEN；
 * 全新安装用户只有 [markSeen] 一个入口推进到 SEEN。
 */
class GuidePrefs(
    private val prefs: SharedPreferences,
    /** 是否全新安装（生产读 PackageInfo 的安装/更新时间；单测注入定值） */
    private val freshInstall: () -> Boolean,
) {

    enum class State(val value: Int) {
        UNKNOWN(0), AUTO_PENDING(1), SEEN(2);

        companion object {
            /** 未知数值按已看过处理（宁可不再演示，也不反复打扰） */
            fun of(value: Int): State = entries.firstOrNull { it.value == value } ?: SEEN
        }
    }

    val state: State
        get() = State.of(prefs.getInt(KEY_STATE, 0))

    /** 首次读取落一次决定；已有决定则零写入 */
    fun ensureDecided() {
        if (state != State.UNKNOWN) return
        val fresh = runCatching { freshInstall() }.getOrDefault(false)
        write(if (fresh) State.AUTO_PENDING else State.SEEN)
    }

    fun shouldAutoStart(): Boolean = state == State.AUTO_PENDING

    /** 演示「完成」或「跳过」：推进到 SEEN 的唯一写入口 */
    fun markSeen() {
        if (state != State.SEEN) write(State.SEEN)
    }

    private fun write(state: State) {
        prefs.edit().putInt(KEY_STATE, state.value).apply()
    }

    companion object {
        const val PREFS_NAME = "app_guide"
        private const val KEY_STATE = "state"

        /** 新装判定窗口（毫秒）：首次安装与最近更新相差不到它即视为全新安装 */
        const val FRESH_INSTALL_WINDOW_MS = 60_000L

        /**
         * 新装判定（纯函数）：全新安装时首次安装时间与最近更新时间是同一刻；升级
         * 安装只刷新最近更新时间，差值就是两次安装的间隔。取绝对值：时钟回拨造成
         * 的负差值同样按升级处理。
         */
        fun isFreshInstall(
            firstInstallTime: Long,
            lastUpdateTime: Long,
            windowMs: Long = FRESH_INSTALL_WINDOW_MS,
        ): Boolean = abs(lastUpdateTime - firstInstallTime) < windowMs
    }
}
