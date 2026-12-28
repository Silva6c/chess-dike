/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess.assist

/**
 * 单帧兜底重放预算（纯 JVM，便于单测）。
 *
 * 语义：同一帧（画面未变）的补帧重放按"上一次补帧的去向"分两路计账——
 * - [Kind.MISS]：推理了但没拿到合法棋盘（定位失败/局面非法）。同一帧的重放结果
 *   确定性相同，只有"连续 3 次失败 → 清角点缓存回全屏"这一次自愈可能翻盘，之后
 *   都是白烧，上限小（确认帧数 + 余量）。
 * - [Kind.TRACKED]：合法局面进了跟踪器。已确认局面过时（换局/局面跳转）时，新局面
 *   会被子数跳变门限连续拒收，要靠跟踪器"连续 N 帧未确认即丢弃旧确认"的自愈、
 *   再连续 confirmCount 帧一致才能重新锚定——上限必须容得下这条链
 *   （自愈门限 + 确认帧数 + 余量），否则静止画面上会卡死在补帧额度耗尽。
 *   （2026-12-20 红队验收发现：原单上限"确认帧数+3"恒小于自愈门限 12，等于把
 *   自愈路径堵死，比修复前的无限重放更糟。）
 * 任何"真实新帧"到达时调用 [reset] 清零。与 [RecognizePacer] 正交——节拍器管
 * "多久允许识别一次"，预算管"同一帧最多补几次"。
 *
 * 只对"真正执行了推理"的重放计账（[record]）：模型加载中、停稳等待、节拍闸口
 * 拦下的放行不记账——否则加载期/过渡期就把同一帧的额度白烧光，静止画面反而
 * 永远确认不了。
 *
 * 【线程】只允许在 assist-worker 线程使用（与 lastFrame/frameTick 同一线程）；
 * 主线程的复位须经 workerHandler.post 投递，不得跨线程直接调。
 */
class ReplayBudget(private val missMax: Int, private val trackMax: Int) {

    /** 一次补帧推理的去向（[record] 的入参） */
    enum class Kind { MISS, TRACKED }

    companion object {
        /** 两路上的公共余量：覆盖首帧之外的瞬时失败/重试 */
        const val MARGIN = 3

        /**
         * 识别失败自愈门限：连续这么多次失败后，服务端清角点缓存回全屏重定位
         * （ScreenAssistService 的 recMissStreak / invalidStreak 判据用同一常量），
         * 之后的第一次补帧才可能翻盘。识别失败上限必须 ≥ 本值 + 1——否则自愈后的
         * 那一次补帧会被自己那一路的额度拦下。
         */
        const val MISS_SELF_HEAL_STREAK = 3

        /**
         * 按确认帧数接线：识别失败上限 = 确认帧数 + 余量；跟踪上限 = 跟踪器自愈
         * 门限 + 确认帧数 + 余量（自愈丢弃旧确认后还要重新连续确认）。
         */
        fun forConfirmCount(confirmCount: Int) = ReplayBudget(
            missMax = confirmCount + MARGIN,
            trackMax = BoardTracker.SELF_HEAL_UNSTABLE_FRAMES + confirmCount + MARGIN)
    }

    init {
        require(missMax >= MISS_SELF_HEAL_STREAK + 1) {
            "识别失败补帧上限必须 ≥${MISS_SELF_HEAL_STREAK + 1}（自愈门限 + 自愈后的一次补帧），实际 $missMax"
        }
        require(trackMax >= missMax) {
            "跟踪补帧上限（$trackMax）不得小于识别失败上限（$missMax）"
        }
    }

    private var missUsed = 0
    private var trackUsed = 0
    /** 本帧上一次补帧的去向；null = 本帧还没补过 */
    private var lastKind: Kind? = null
    private var exhaustedNotified = false

    /** 代际：每次 [reset] 自增。放行（[canReplay]）与记账（[record]）之间若换了帧，记账作废 */
    var generation = 0
        private set

    /** 新帧到达/会话复位：清零两路额度与"已告警"标记 */
    fun reset() {
        missUsed = 0
        trackUsed = 0
        lastKind = null
        exhaustedNotified = false
        generation++
    }

    /**
     * 现在是否允许再补一帧（只判定不记账，记账见 [record]；同一帧同时最多一个
     * 补帧在途，判定与记账都在 worker 线程串行）。按本帧上一次补帧的去向查对应
     * 那一路的余额——同一帧的重放结果确定性相同，上一次失败则这一次必然还是失败。
     */
    fun canReplay(): Boolean = when (lastKind) {
        null -> missUsed < missMax && trackUsed < trackMax
        Kind.MISS -> missUsed < missMax
        Kind.TRACKED -> trackUsed < trackMax
    }

    /** 本帧额度是否已用尽（= 不允许再补帧） */
    fun isExhausted(): Boolean = !canReplay()

    /**
     * 一次补帧推理完成后记账。[generation] 为放行时读到的代际：期间若已换了帧
     * （新帧到达/几何变化/新会话），这次补帧属于旧帧，不计入新帧额度。
     */
    fun record(kind: Kind, generation: Int = this.generation) {
        if (generation != this.generation) return
        lastKind = kind
        if (kind == Kind.MISS) missUsed++ else trackUsed++
    }

    /** 额度刚耗尽时返回 true 一次（诊断日志去重，避免每 tick 刷行） */
    fun consumeExhaustedNotice(): Boolean {
        if (exhaustedNotified || !isExhausted()) return false
        exhaustedNotified = true
        return true
    }
}
