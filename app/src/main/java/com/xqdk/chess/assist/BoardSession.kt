/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess.assist

import com.xqdk.chess.gamelogic.Piece

/** 已确认局面历史的一条：确认时的局面、轮次与 FEN（供悔棋回退；见 [BoardSessionState.history]） */
internal class HistoryEntry(val result: RecognitionResult, val redGo: Boolean, val fen: String)

/**
 * 当前对局会话的状态（只放字段，无方法、无行为）。
 *
 * 线程归属：会话字段以 worker 线程（帧循环、确认链、面板动作队列）写入为主，主线程在会话开局/收场路径上也直写 paused、manualMode 与会话计数（startCapture / stopGuidance）；currentFen/currentPieces/currentOrientation、tracker、manualMode/paused/manualSelected/recMissStreak 被主线程渲染读取，currentCanonical 只在 worker 线程读写；跨线程字段保持原 @Volatile；history 为 worker 独占的 ArrayDeque（主线程只经 workerHandler 队列清空）。
 *
 * 出处：自 ScreenAssistService 原样迁出（声明、初值与注释逐字不变，仅 private → internal）。
 */
internal class BoardSessionState {
    @Volatile internal var paused = false

    /**
     * 紧急手动模式：识别连续失效/产出幽灵局面时，暂停帧识别，由用户在小棋盘上
     * 点选"起点→终点"录入实战着法（自动翻转走子方）、再点一次已选中子将其删除。
     */
    @Volatile internal var manualMode = false

    /** 手动模式下小棋盘当前选中的格（canonical x,y） */
    @Volatile internal var manualSelected: Pair<Int, Int>? = null

    internal var tracker = BoardTracker(3)

    @Volatile internal var recMissStreak = 0

    /** 裁剪推理下连续不稳定的帧数（棋盘挪动后残框自锁时回退全屏重定位） */
    @Volatile internal var cropUnstableStreak = 0

    /** 本次会话检出的棋盘网格（用于悬浮窗遮挡判断与裁剪推理），识别失败时清空自愈 */
    @Volatile internal var sessionGrid: BoardGrid? = null

    /** 连续产出结构非法局面的帧数（走子动画过渡帧常客）：连续 3 帧强制角点重定位。
     *  跨线程（startCapture 主线程重置 vs worker 帧循环读写）故 @Volatile（体检 P2） */
    @Volatile internal var invalidStreak = 0

    @Volatile internal var currentFen = ""

    /** canonical 布局 90 子（红恒在 y=9；迷你棋盘视图按 flipped 自行做屏幕朝向映射） */
    @Volatile internal var currentPieces: IntArray? = null

    /** 当前确认局面的 canonical 棋盘（开局库查询用） */
    @Volatile internal var currentCanonical: Array<IntArray>? = null

    // @Volatile：worker 写、主线程渲染读（陈旧朝向仅瞬时自愈，加栅栏一劳永逸）
    @Volatile internal var currentOrientation = Orientation.STANDARD

    /** 已确认局面历史（悔棋用）：每次确认入栈，回退时弹出当前、显示上一条 */
    internal val history = ArrayDeque<HistoryEntry>()
}

/**
 * 对局会话控制器：确认局面的展示态维护、悔棋回退、紧急手动模式的开关与手工走子/删子、
 * 手动局面历史入栈与编辑生效。
 *
 * 线程归属：全部方法仅在 worker 线程调用（帧回调/确认链与面板动作队列；除 CLOSE 外的
 * 面板动作与 onManualCellTap 均由悬浮窗控制器投递到 worker）。主线程不直接调用本类，
 * 只读 [state] 的字段渲染。
 *
 * 依赖：自己的状态对象 [state]（BoardSessionState）；分析状态对象 [analysisState] 由壳在
 * 构造时传入（只写诊断日志）；悬浮窗控制器 [overlay]（只调 setStatus / postRender）；
 * 仍在壳里的成员（建议状态重置、补帧预算重置、分析调度、教练回调）经 [host]。
 */
internal class BoardSession(
    private val host: AssistHost,
    private val overlay: OverlayWindowController,
    val state: BoardSessionState,
    private val analysisState: AnalysisState,
) {
    /**
     * 清"当前盘面"展示态与识别锚点（仅 worker 线程调用：tracker 的写侧都在 worker，
     * 主线程侧经 workerHandler.post 投递）。history 不在这里清，由调用方一并 clear()。
     */
    internal fun clearBoardDisplayState() {
        state.tracker.reset(state.tracker.redGo) // 保留执子方，避免重确认瞬间翻边
        state.sessionGrid = null
        state.currentFen = ""
        state.currentPieces = null
        state.currentCanonical = null
        state.currentOrientation = Orientation.STANDARD
        state.manualSelected = null
        host.resetSuggestionState()
        host.coachReset() // 教练基准随盘面作废（防跨会话/跨局面张冠李戴）
    }

    internal fun onBoardConfirmed() {
        val confirmed = state.tracker.confirmed ?: return
        // 克隆快照：与 tracker 确认基线/history 锚点解耦——手动模式原地改子
        // （onManualCellTap）不得同步改写 tracker 的确认基线与悔棋锚点
        state.currentCanonical = AssistBoard.clone(confirmed.canonical)
        state.currentPieces = flatten(confirmed.canonical)
        state.currentOrientation = confirmed.orientation
        state.currentFen = AssistBoard.toFen(confirmed.canonical, state.tracker.redGo)
        host.resetSuggestionState()
        state.history.addLast(HistoryEntry(confirmed, state.tracker.redGo, state.currentFen))
        if (state.history.size > 60) state.history.removeFirst()
        // 对局局面不进 logcat（旁路泄露面；诊断日志开启时已有同等信息落盘）
        analysisState.diagLog?.appendEvent("棋盘确认", state.currentFen)
        overlay.postRender()
        host.scheduleAnalysis()
        host.coachOnConfirm()
    }

    private fun flatten(p: Array<IntArray>): IntArray {
        val out = IntArray(90)
        for (y in 0 until 10) for (x in 0 until 9) out[y * 9 + x] = p[y][x]
        return out
    }

    /**
     * 悔棋：回退到上一个已确认局面并重新分析（上一手之前的建议）。
     * 纯本地状态回退，不操作游戏 App；回退后暂停实时同步，点『继续』恢复。
     */
    internal fun undoOneStep() {
        if (state.history.size <= 1) {
            overlay.setStatus("没有可悔的局面（会随对弈自动积累）")
            return
        }
        state.history.removeLast()
        val prev = state.history.last()
        state.tracker.restore(prev.result, prev.redGo)
        // 克隆：prev.result.canonical 是历史条目持有的数组，直接引用会在手动模式
        // 原地改子时污染悔棋锚点（连续悔棋拿到被改写的同一局面）
        state.currentCanonical = AssistBoard.clone(prev.result.canonical)
        state.currentPieces = flatten(prev.result.canonical)
        state.currentOrientation = prev.result.orientation
        state.currentFen = prev.fen
        host.resetSuggestionState()
        // 暂停实时同步：否则屏幕上的当前局面会在下一帧覆盖悔棋结果
        // （手动模式下帧识别本就被 manualMode 拦截，退出后无需再点"继续"）
        if (!state.manualMode) state.paused = true
        host.coachReset() // 悔棋回退历史局面：教练基准与内容随动作作废（防张冠李戴）
        overlay.postRender()
        host.scheduleAnalysis()
        overlay.setStatus("已悔棋一步\n点『继续』恢复")
    }

    /**
     * 紧急手动模式开关：识别彻底失效（如某些残局界面）或产出幽灵局面时，
     * 暂停帧识别，由用户在小棋盘上手工维护局面让引擎继续指导。
     * 种子局面取最近一次确认局面；识别从未成功时从起始局面开始录入。
     */
    internal fun toggleManualMode() {
        state.manualMode = !state.manualMode
        state.manualSelected = null
        if (state.manualMode) {
            host.coachReset() // 手动编辑局面：教练基准与内容随识别让位而作废
            if (state.currentCanonical == null) {
                val start = AssistBoard.canonicalStart()
                state.currentCanonical = start
                state.currentPieces = flatten(start)
                state.currentOrientation = Orientation.STANDARD
                state.currentFen = AssistBoard.toFen(start, state.tracker.redGo)
            }
            // 快照种子局面（悔棋的锚点；与已确认局面相同则不重复入栈）
            val canonical = state.currentCanonical
            if (canonical != null && state.history.lastOrNull()?.fen != state.currentFen) {
                pushManualHistory(canonical, state.tracker.redGo)
            }
            // 进入即调度一次分析：识别从未成功时以种子局面进手动模式，不调度则
            // 悬浮窗停在"轮到我方走"无建议，直到用户首次手工操作
            host.scheduleAnalysis()
            overlay.setStatus("手动模式（再点手动退出）\n点子选中→点目标格=走子\n再点选中子=删除\n『更新棋局』纠正轮次")
        } else {
            // 退出即恢复自动识别：先"停止"（paused）再进手动编辑的用户，不复位则
            // 帧识别仍被 paused 门闩拦住，下面的承诺落空（悬浮窗永远停在旧局面）
            state.paused = false
            host.resetReplayBudget() // 恢复自动识别：静止画面重新获得补帧额度
            overlay.setStatus("已退出手动模式\n恢复自动识别")
        }
        overlay.postRender()
    }

    /** 手动模式：小棋盘点格（canonical x,y）——选子 / 走子 / 删子 */
    internal fun onManualCellTap(x: Int, y: Int) {
        if (!state.manualMode) return
        val board = state.currentCanonical ?: return
        val sel = state.manualSelected
        if (sel == null) {
            // 未选中：点有子的格则选中，空格无操作
            if (board[y][x] != Piece.EMPTY) {
                state.manualSelected = x to y
                overlay.postRender()
            }
            return
        }
        if (sel == x to y) {
            // 再点一次已选中的子：删除（帅/将必须保留，否则局面非法、引擎无法分析）
            val p = board[y][x]
            state.manualSelected = null
            if (p == Piece.WSHUAI || p == Piece.BJIANG) {
                overlay.setStatus("手动模式\n帅/将不可删除")
                overlay.postRender()
                return
            }
            board[y][x] = Piece.EMPTY
            applyManualBoard(board, flipTurn = false)
            return
        }
        // 走子：起点必须有子；目标格可为空格或对方子（吃子），按实战着法录入并翻转走子方
        val moving = board[sel.second][sel.first]
        state.manualSelected = null
        if (moving == Piece.EMPTY) {
            overlay.postRender()
            return
        }
        // 目标格为己方子：实战着法不存在——静默录入会产出"吃掉己子"的少子无规则局面
        // 直接喂引擎（validate 只查数量上限与照面，拦不住）
        if (board[y][x] != Piece.EMPTY && Piece.isRed(board[y][x]) == Piece.isRed(moving)) {
            overlay.setStatus("手动模式\n目标格是己方子，不能走")
            overlay.postRender()
            return
        }
        board[sel.second][sel.first] = Piece.EMPTY
        board[y][x] = moving
        applyManualBoard(board, flipTurn = true)
    }

    /** 手动局面快照入历史栈（复用悔棋：可逐步撤销手工编辑） */
    private fun pushManualHistory(board: Array<IntArray>, redGo: Boolean) {
        val result = RecognitionResult(
            AssistBoard.clone(board), AssistBoard.clone(board), state.currentOrientation,
            emptyList(), 0, countPieces(board), 1.0)
        state.history.addLast(HistoryEntry(result, redGo, AssistBoard.toFen(board, redGo)))
        if (state.history.size > 60) state.history.removeFirst()
    }

    private fun countPieces(board: Array<IntArray>): Int =
        board.sumOf { row -> row.count { it != Piece.EMPTY } }

    /** 手动编辑生效：入栈新局面（history.last 恒等于当前显示局面，悔棋可逐步回退），重建缓存并重新查库/分析 */
    private fun applyManualBoard(board: Array<IntArray>, flipTurn: Boolean) {
        if (flipTurn) state.tracker.redGo = !state.tracker.redGo
        state.currentCanonical = board
        state.currentPieces = flatten(board)
        state.currentFen = AssistBoard.toFen(board, state.tracker.redGo)
        pushManualHistory(board, state.tracker.redGo)
        host.resetSuggestionState()
        overlay.postRender()
        host.scheduleAnalysis()
    }
}
