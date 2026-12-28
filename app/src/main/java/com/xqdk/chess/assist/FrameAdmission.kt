/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess.assist

/**
 * 帧准入纯逻辑：帧差签名漂移与慢路径非真实变化帧的放行决策。
 *
 * 线程归属：纯逻辑、无共享状态，仅 worker 线程调用。
 *
 * 出处：自 ScreenAssistService.kt 文件尾原样迁出。
 */

/**
 * 当前帧签名相对基线的变化占比（纯函数，便于单测）。基线缺失或采样区尺寸变化
 * （转屏/定位到棋盘后改裁剪区）视为全新画面（返回 1）。
 */
internal fun signatureDrift(cur: IntArray, base: IntArray?): Float {
    val b = base ?: return 1f
    if (b.size != cur.size) return 1f
    var diff = 0
    for (i in cur.indices) if (cur[i] != b[i]) diff++
    return diff.toFloat() / cur.size.coerceAtLeast(1)
}

/** 慢路径下一帧（非真实画面变化）的放行去向 */
internal enum class FrameAdmission { REPLAY, PROBE, DROP }

/**
 * 慢路径非真实变化帧的放行决策（纯逻辑，便于单测）。补帧额度有余额时按"同画面
 * 补帧"放行（[FrameAdmission.REPLAY]）；额度耗尽后，有零星漂移的帧（相对基线、
 * 且相对上次探过的画面都有低于阈值的差异：小棋子无动画落子、时钟数字）最多再放行
 * [probeMax] 次探针推理（[FrameAdmission.PROBE]），之后一律 [FrameAdmission.DROP]
 * 直到下一次真实画面变化（届时由调用方 [reset]）。探针计数而非低频心跳：常驻
 * 闪烁源（光标/加载圈）最多触发这么几次就停，静止的无棋盘画面保持静默。
 * 探针在**真正推理之后**才计数（[onProbeConsumed]）：放行只是把帧送去识别入口，
 * 随后可能被节拍闸口/停稳等待拦下（未推理）——放行即计数的话，退避期里每个慢路径
 * 帧都会白扣一次。所以探针只在节拍器就绪（[probeReady]）时放行；被闸口拦下的
 * 极少数情况不计。同一时刻最多一个帧任务在途（pendingFrame 互斥），不会重复放行。
 */
internal class SlowPathAdmission(private val probeMax: Int = SUB_THRESHOLD_PROBE_MAX) {
    private var probesUsed = 0

    /** 真实画面变化到达：探针计数复位 */
    fun reset() {
        probesUsed = 0
    }

    fun decide(drifted: Boolean, replayAvailable: Boolean, probeReady: Boolean = true): FrameAdmission = when {
        replayAvailable -> FrameAdmission.REPLAY
        drifted && probesUsed < probeMax && probeReady -> FrameAdmission.PROBE
        else -> FrameAdmission.DROP
    }

    /** 一次探针真正执行了推理 */
    fun onProbeConsumed() {
        probesUsed++
    }

    companion object {
        /** 慢路径补帧额度耗尽后，相对基线有零星漂移（低于阈值的累计变化：小棋子落子/
         *  时钟数字/图标）的帧最多再放行几次推理——每次真实画面变化后重新计数，常驻
         *  闪烁源（光标/加载圈）最多触发这么多次就停，静止画面仍保持静默 */
        const val SUB_THRESHOLD_PROBE_MAX = 2
    }
}
