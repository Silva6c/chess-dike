/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess.assist

/**
 * 见招拆招教练窗批评口径（纯函数）：批评裁决、质量闸门与平淡句分数门槛。
 *
 * 线程归属：纯函数、无状态，任意线程可调；现有调用方是 worker 线程的教练确认链
 * 与引擎线程的搜索回调。
 *
 * 出处：自 ScreenAssistService.kt 伴生对象原样迁出。
 */

// ==================== 见招拆招教练窗（2026-11-30） ====================

/**
 * 批评线锚点 cp（学习模式 GOOD_LOSS_CP 同值）：语义=均势下拦截线 + 档位
 * 定义锚点，实际裁决吃**胜率损失曲线**（COACH_WIN_TEMP_CP sigmoid 温度
 * 350，与学习模式 2026-11-22 口径同源）——同样丢兵在败局里相对代价小，
 * 曲线自然缩放，濒死局自动放行不骚扰。
 */
private const val COACH_GOOD_LOSS_CP = 80
/** 胜率换算温度（cp，学习模式 WIN_TEMP_CP 同值同源） */
private const val COACH_WIN_TEMP_CP = 350.0
/** mate 哨兵参与算术前的钳制值（防哨兵与真值差 9000+ 误判，学习模式同源） */
internal const val COACH_MATE_CLAMP = 1500
/** 批评深度闸门容差：P2 完整搜索深度允许比基准浅 2 层（深度制波动容差） */
private const val COACH_DEPTH_TOLERANCE = 2
/** 平淡句分数门槛：对方着后我方分较基准劣化 ≥0.3 兵 → 平淡静默
 *  （"平淡"≠无害——主面板优势行已暴跌时说平淡句互相打脸，改沉默） */
private const val COACH_PLAIN_SCORE_DROP_CP = 30

/** 批评线胜率换算（=COACH_GOOD_LOSS_CP 在基线 0 处的胜率等价 ≈5.69%） */
private val COACH_GOOD_WIN_DROP = 0.5 - coachWinRateOf(-COACH_GOOD_LOSS_CP.toDouble())

/** cp → [0,1] 我方胜率估计（sigmoid，温度见 COACH_WIN_TEMP_CP） */
internal fun coachWinRateOf(cp: Double): Double =
    1.0 / (1.0 + kotlin.math.exp(-cp / COACH_WIN_TEMP_CP))

/**
 * 批评判定（纯函数，无状态依赖——单测直测 mate 四分支与胜率曲线；
 * 口径=学习模式拦截同源，2026-11-22 胜率损失曲线）：mate 四分支结构化
 * （哨兵不进差分）——ourMate>0 我方杀局不批 / baselineMate<0 被杀局不批
 * （死局无损失可言）/ baselineMate>0 丢杀看是否让穿 −0.8 兵 / 否则胜率
 * 损失 > 拦截线（濒死局基线胜率已低于线 → 无下降空间自动放行，不骚扰）。
 */
internal fun coachIsBadMove(
    baselineCp: Int, baselineMate: Int?, ourCp: Int, ourMate: Int?,
): Boolean = when {
    ourMate != null && ourMate > 0 -> false
    baselineMate != null && baselineMate < 0 -> false
    baselineMate != null && baselineMate > 0 -> ourCp < -COACH_GOOD_LOSS_CP
    else -> {
        val ourWr = if (ourMate != null) 0.0 else coachWinRateOf(ourCp.toDouble())
        coachWinRateOf(baselineCp.toDouble()) - ourWr > COACH_GOOD_WIN_DROP
    }
}

/**
 * 批评质量闸门（纯函数，单测直测）：被打断的浅结果（闪电/三连击打断预案
 * 搜索）不得裁决——interrupted 直接拒；完整结果深度允许比基准浅
 * [COACH_DEPTH_TOLERANCE] 层（深度制逐层收敛的正常波动）。
 */
internal fun coachQualityGate(interrupted: Boolean, lineDepth: Int, baselineDepth: Int): Boolean =
    !interrupted && lineDepth >= baselineDepth - COACH_DEPTH_TOLERANCE

/** 平淡句分数门槛（纯函数）：劣化 <0.3 兵才允许说平淡（主面板优势暴跌时静默防打脸） */
internal fun coachPlainAllowed(baselineCp: Int, myCp: Int): Boolean =
    baselineCp - myCp < COACH_PLAIN_SCORE_DROP_CP
