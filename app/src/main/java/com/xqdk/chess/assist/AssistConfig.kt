/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess.assist

import android.content.Context
import com.xqdk.chess.assist.ui.OverlayScale
import com.xqdk.chess.assist.ui.OverlayTheme

/**
 * 连线功能的持久化配置（SharedPreferences）。
 */
class AssistConfig(context: Context) {
    private val sp = context.getSharedPreferences("assist_settings", Context.MODE_PRIVATE)

    /** 应用级 Context：读取屏幕宽度做显示档位智能默认，避免持有 Activity */
    private val appContext = context.applicationContext

    /**
     * 棋盘识别引擎："onnx"（角点检测+全盘分类，对未收录皮肤泛化好，默认）
     * 或 "yolo"（检测式，onnx 加载失败时自动回退的目标）。
     */
    var recognizerEngine: String
        get() = sp.getString(KEY_RECOGNIZER_ENGINE, "onnx") ?: "onnx"
        set(value) { sp.edit().putString(KEY_RECOGNIZER_ENGINE, value).apply() }

    /** 最近一次识别时的帧尺寸（悬浮窗遮挡判断用：把归一化棋盘框换算回像素） */
    var frameSize: Pair<Int, Int>
        get() {
            val w = sp.getInt(KEY_FRAME_W, 0)
            val h = sp.getInt(KEY_FRAME_H, 0)
            return w to h
        }
        set(value) {
            sp.edit().putInt(KEY_FRAME_W, value.first).putInt(KEY_FRAME_H, value.second).apply()
        }

    /** 稳定确认帧数（1..8） */
    var confirmCount: Int
        get() = sp.getInt(KEY_CONFIRM, 3).coerceIn(1, 8)
        set(value) { sp.edit().putInt(KEY_CONFIRM, value.coerceIn(1, 8)).apply() }

    /**
     * 悬浮窗上次位置（左上角，归一化 0..1 基准=内容区尺寸）。归一化值**允许为负
     * 或超 1**——贴边停靠钳制允许面板挂进状态栏/导航栏区域，因此"未保存过"的
     * 判定不能再用负值哨兵，改由 [hasOverlayPos] 布尔位承担。
     */
    var overlayPos: Pair<Float, Float>
        get() = sp.getFloat(KEY_OVERLAY_X, -1f) to sp.getFloat(KEY_OVERLAY_Y, -1f)
        set(value) {
            sp.edit().putFloat(KEY_OVERLAY_X, value.first).putFloat(KEY_OVERLAY_Y, value.second).apply()
        }

    /** 是否保存过悬浮窗位置（false = 从未拖动过，落位走默认底部中央） */
    var hasOverlayPos: Boolean
        get() = sp.getBoolean(KEY_OVERLAY_POS_SET, false)
        set(value) { sp.edit().putBoolean(KEY_OVERLAY_POS_SET, value).apply() }

    /**
     * 见招拆招教练窗上次位置（归一化 0..1，口径同 [overlayPos]，允许负/超 1——
     * 贴边钳制语义一致）。2026-11-30 新增；开关本身会话级不持久化（默认关），
     * 只有拖动位置跨会话保留（拖过一次的用户预期位置被记住）。
     */
    var coachPos: Pair<Float, Float>
        get() = sp.getFloat(KEY_COACH_X, -1f) to sp.getFloat(KEY_COACH_Y, -1f)
        set(value) {
            sp.edit().putFloat(KEY_COACH_X, value.first).putFloat(KEY_COACH_Y, value.second).apply()
        }

    /** 是否保存过教练窗位置（false = 从未拖动过，落位走主面板正下方） */
    var hasCoachPos: Boolean
        get() = sp.getBoolean(KEY_COACH_POS_SET, false)
        set(value) { sp.edit().putBoolean(KEY_COACH_POS_SET, value).apply() }

    /** 搜索深度（与对弈"固定深度"制式一致，默认 20） */
    var searchDepth: Int
        get() = sp.getInt(KEY_SEARCH_DEPTH, 20)
        set(value) { sp.edit().putInt(KEY_SEARCH_DEPTH, value.coerceIn(6, 40)).apply() }

    /** 引擎 Hash（MB，与搜索设置同口径；面板按钮循环 256→512→1024→2048） */
    var hashMb: Int
        get() = sp.getInt(KEY_HASH_MB, 256)
        set(value) { sp.edit().putInt(KEY_HASH_MB, value).apply() }

    /**
     * 引擎变招路数（MultiPV，1-3；悬浮窗左列"N变"按钮循环）。
     * 1 路 = 全部算力集中最佳着（最强）；2-3 路附带给备选候选。默认 1（2026-10-30
     * 用户拍板：算力全部给最佳着；要看备选再手动开 2-3 路，代价是同深度明显变慢）。
     */
    var multiPv: Int
        get() = sp.getInt(KEY_MULTI_PV, 1).coerceIn(1, 3)
        set(value) { sp.edit().putInt(KEY_MULTI_PV, value.coerceIn(1, 3)).apply() }

    /**
     * 思考制式（象棋鱼"按深度思考/按时间思考"的连线映射）："depth"（默认，建议更强）
     * 或 "time"（固定时长收束，节奏可预期，快棋友好）。
     */
    var searchMode: String
        get() = sp.getString(KEY_SEARCH_MODE, "depth") ?: "depth"
        set(value) { sp.edit().putString(KEY_SEARCH_MODE, value).apply() }

    /** 时间制搜索时长 ms（500-30000，默认 3000；仅 searchMode="time" 时生效） */
    var searchTimeMs: Int
        get() = sp.getInt(KEY_SEARCH_TIME_MS, 3000).coerceIn(500, 30000)
        set(value) { sp.edit().putInt(KEY_SEARCH_TIME_MS, value).apply() }

    /** 悬浮窗主题（OverlayTheme.key：深色玻璃/纯黑 OLED/浅色纸感，连线页切换） */
    var overlayTheme: String
        get() = sp.getString(KEY_OVERLAY_THEME, null) ?: OverlayTheme.DARK.key
        set(value) { sp.edit().putString(KEY_OVERLAY_THEME, value).apply() }

    /**
     * 悬浮窗显示大小档（#20 修正，2026-12-13）：standard / compact / mini。
     * 未手动设置过时按屏幕宽度智能默认——屏幕宽度 <400dp 的机型默认"紧凑"
     * （标准档 392dp 在这些机型上接近/超出屏宽，棋盘占满时横向无避让空间）。
     */
    var overlayScale: OverlayScale
        get() {
            val key = sp.getString(KEY_OVERLAY_SCALE, null)
            if (key != null) return OverlayScale.fromKey(key)
            val widthDp = appContext.resources.configuration.screenWidthDp
            return if (widthDp in 1..399) OverlayScale.COMPACT else OverlayScale.STANDARD
        }
        set(value) { sp.edit().putString(KEY_OVERLAY_SCALE, value.key).apply() }

    /**
     * 识别引擎分段计时开关（默认关）。开启后 ONNX 引擎每次识别多打一条 timing 日志
     * （角点/透视/分类各段耗时），供性能对比实验与排查识别耗时用；平时关闭零开销。
     * 不放主页 UI：这是诊断开关，实验机用 adb 改 shared_prefs 即可。
     */
    var benchProfiling: Boolean
        get() = sp.getBoolean(KEY_BENCH_PROFILING, false)
        set(value) { sp.edit().putBoolean(KEY_BENCH_PROFILING, value).apply() }

    /**
     * 空闲预计算（β，默认开）：对方思考期提前以同参搜索当前局面，结果进预判缓存；
     * 对方落子后若命中预判线，我方建议零等待直接显示且不再发引擎请求。连线页
     * 设置行热切换（ScreenAssistService.setPrecomputeEnabled）。
     */
    var precomputeEnabled: Boolean
        get() = sp.getBoolean(KEY_PRECOMPUTE_ENABLED, true)
        set(value) { sp.edit().putBoolean(KEY_PRECOMPUTE_ENABLED, value).apply() }

    /**
     * 学习模式执方（"red"/"black"，默认红）。落地页学习模式进页回放；执方芯片
     * 切换即开新局（LearnActivity 确认对话框后落盘）。
     */
    var learnSide: String
        get() = sp.getString(KEY_LEARN_SIDE, "red") ?: "red"
        set(value) { sp.edit().putString(KEY_LEARN_SIDE, value).apply() }

    /**
     * 学习模式对手强度档（"warm"/"sparring"/"full"，默认 full=实战全力）。
     * 档位命名与 Skill Level 值为产品自定教学语义（LearnActivity 查表）；
     * 强度芯片切换即开新局（确认对话框后落盘）。
     */
    var learnSkill: String
        get() = sp.getString(KEY_LEARN_SKILL, "full") ?: "full"
        set(value) { sp.edit().putString(KEY_LEARN_SKILL, value).apply() }

    companion object {
        private const val KEY_RECOGNIZER_ENGINE = "recognizer_engine"
        private const val KEY_FRAME_W = "frame_w"
        private const val KEY_FRAME_H = "frame_h"
        private const val KEY_CONFIRM = "confirm_count"
        private const val KEY_OVERLAY_X = "overlay_x"
        private const val KEY_OVERLAY_Y = "overlay_y"
        private const val KEY_OVERLAY_POS_SET = "overlay_pos_set"
        private const val KEY_COACH_X = "coach_x"
        private const val KEY_COACH_Y = "coach_y"
        private const val KEY_COACH_POS_SET = "coach_pos_set"
        private const val KEY_SEARCH_DEPTH = "search_depth"
        private const val KEY_HASH_MB = "hash_mb"
        private const val KEY_MULTI_PV = "multi_pv"
        private const val KEY_SEARCH_MODE = "search_mode"
        private const val KEY_SEARCH_TIME_MS = "search_time_ms"
        private const val KEY_OVERLAY_THEME = "overlay_theme"
        private const val KEY_OVERLAY_SCALE = "overlay_scale"
        private const val KEY_BENCH_PROFILING = "bench_profiling"
        private const val KEY_PRECOMPUTE_ENABLED = "precompute_enabled"
        private const val KEY_LEARN_SIDE = "learn_side"
        private const val KEY_LEARN_SKILL = "learn_skill"
    }
}
