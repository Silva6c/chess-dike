/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess.assist

import com.xqdk.chess.assist.ui.OverlayModel
import com.xqdk.chess.assist.ui.OverlayStateKind
import com.xqdk.chess.assist.ui.QiTone
import com.xqdk.chess.gamelogic.Piece
import com.xqdk.chess.openbook.BookData

/**
 * 悬浮窗内容模型构建（纯函数，便于单测）：由一次渲染读到的只读快照算出 [OverlayModel]。
 *
 * 线程归属：仅主线程调用——`renderOverlay` 经 `postRender` 投递到主线程；
 * 本文件不读写任何共享状态。
 *
 * 出处：纯计算段自 `ScreenAssistService.renderOverlay` 原样迁出。
 */

/** 建议成熟阈值：最佳着法连续未变化的时长，超过即视为"定着"（绿箭头） */
private const val SUGGEST_STABLE_MS = 1200L

/** 一次渲染读到的全部输入（只读快照，主线程在 renderOverlay 入口一次性取值） */
internal class OverlaySnapshot(
    val currentFen: String,
    val currentPieces: IntArray?,
    val currentOrientation: Orientation,
    val mySideIsRed: Boolean,
    val tracker: BoardTracker,
    val lastAnalysis: AnalysisResult?,
    val manualMode: Boolean,
    val paused: Boolean,
    val engineErrorText: String?,
    val engineReady: Boolean,
    val selectedCandidate: Int,
    val replayStalled: Boolean,
    val recMissStreak: Int,
    val bookMoves: List<BookData>?,
    val precomputeHit: Boolean,
    val searchSettled: Boolean,
    val stableSince: Long,
    val panelOccluded: Boolean,
    val coachOccluded: Boolean,
    val statusOverrideText: String?,
    val manualSelected: Pair<Int, Int>?,
    val searchModeIsTime: Boolean,
    val strengthLevels: List<Pair<String, Int>>,
    val strengthIndex: Int,
    val timeLevels: List<Pair<String, Int>>,
    val timeIndex: Int,
    val hashLevels: List<Int>,
    val hashIndex: Int,
    val engineName: String,
    val multiPv: Int,
    val coachVisible: Boolean,
)

/**
 * 由快照算出悬浮窗显示模型（纯函数）：[statusOverride] 为本次渲染的显式覆盖文案，
 * [nowMs] 为本次渲染的时刻（建议成熟度判定的时钟）。
 */
internal fun buildOverlayModel(snap: OverlaySnapshot, statusOverride: String?, nowMs: Long): OverlayModel {
        val fen = snap.currentFen
        val myRed = snap.mySideIsRed
        val a = snap.lastAnalysis
        val turnRed = snap.tracker.redGo
        val myTurn = if (fen.isEmpty()) false else (turnRed == myRed)

        // ---- 顶部状态行（语义点 + 次级小字，颜色由主题调色板解析）----
        val (stateText, stateKind) = when {
            snap.manualMode -> "手动模式" to OverlayStateKind.MANUAL
            snap.paused -> "已停止" to OverlayStateKind.IDLE
            snap.engineErrorText != null -> "引擎异常" to OverlayStateKind.ERROR
            snap.engineReady -> "识别中" to OverlayStateKind.RUNNING
            else -> "引擎预热中" to OverlayStateKind.WAITING
        }

        // ---- 主状态大字（一眼原则；setStatus 覆盖文案优先，随后一次渲染后失效）----
        val override = statusOverride ?: snap.statusOverrideText
        val headline = when {
            override != null -> override
            fen.isEmpty() -> "识别中"
            snap.paused -> "已停止指导"
            myTurn -> "轮到我方走"
            else -> "轮到对方走"
        }

        // 选择当前展示的候选
        val lines = a?.lines ?: emptyList()
        val line = if (lines.isNotEmpty()) lines[snap.selectedCandidate.coerceIn(0, lines.size - 1)] else null

        // 识别中断/持续不稳定时，旧建议所依据的局面可能已失效——不再展示，避免误导
        // （手动模式局面由用户维护，不受识别健康度影响）。replayStalled：同一帧补帧
        // 达上限仍未消解（非法帧路径 unstableStreak 可能停在 <5，旧判据会漏判）
        val recHealthy = snap.manualMode ||
            (!snap.replayStalled && snap.recMissStreak == 0 && snap.tracker.unstableStreak < 5)
        val book = if (myTurn) snap.bookMoves else null

        // 送子防线：着法起点必须是我方棋子——轮次错乱/幽灵 FEN 时宁可不显示
        fun fromIsOurs(ucci: String): Boolean {
            val arr = snap.currentPieces ?: return false
            if (ucci.length < 4) return false
            val fx = ucci[0] - 'a'
            val fy = 9 - (ucci[1] - '0')
            if (fx !in 0..8 || fy !in 0..9) return false
            val p = arr[fy * 9 + fx]
            return p in 1..14 && Piece.isRed(p) == myRed
        }

        // ---- 优势行 / 候选预案行 / 箭头（结构化槽位，"一眼原则"）----
        var advantageText: String? = null
        var advantageTone = QiTone.NONE
        var candidateText: String? = null
        var candidateTone = QiTone.NONE
        var candidateIndex = 0
        var candidateCount = 0
        var arrowFrom: Pair<Int, Int>? = null
        var arrowTo: Pair<Int, Int>? = null
        var suggestMature = false

        when {
            myTurn && recHealthy && book != null && book.isNotEmpty() -> {
                // 开局库命中：直接展示库内着法（定着绿✓，零等待）
                val idx = snap.selectedCandidate.coerceIn(0, book.size - 1)
                val bd = book[idx]
                val ucci = bd.move
                if (fromIsOurs(ucci)) {
                    suggestMature = true
                    val arrow = ucciToCells(ucci)
                    arrowFrom = arrow.first
                    arrowTo = arrow.second
                    val chs = describeSafe(fen, ucci)
                    candidateText = if (idx > 0) "开局库备选${idx + 1} $chs ✓" else "开局库 $chs ✓"
                    candidateTone = QiTone.GOOD
                    // 库内 vwin/vdraw/vlost 为胜/和/负场数，据此算胜率
                    val total = bd.winRate + bd.drawNum + bd.loseNum
                    if (total > 0) {
                        advantageText = "胜率约 ${(bd.winRate * 100 / total).toInt()}%"
                        advantageTone = QiTone.GOOD
                    }
                    candidateIndex = idx + 1
                    candidateCount = book.size
                } else {
                    candidateText = "轮次可能识别有误\n走一步后自动纠正"
                    candidateTone = QiTone.WARN
                }
            }
            myTurn && recHealthy && line != null -> {
                // 我方回合：建议（分析中会随 info 行实时更新）
                val ucci = line.pv.firstOrNull() ?: a?.bestUcci
                if (ucci != null && fromIsOurs(ucci)) {
                    suggestMature = snap.searchSettled ||
                        nowMs - snap.stableSince >= SUGGEST_STABLE_MS
                    val chs = describeSafe(fen, ucci)
                    val arrow = ucciToCells(ucci)
                    arrowFrom = arrow.first
                    arrowTo = arrow.second
                    candidateText = (if (snap.selectedCandidate > 0) "备选${snap.selectedCandidate + 1} $chs" else "建议 $chs") +
                        (if (suggestMature) " ✓" else "（暂定）") +
                        // 空闲预计算（β）命中标记：本建议来自对方思考期的提前深算
                        (if (snap.precomputeHit) "（预判β）" else "")
                    advantageText = "${lineScoreText(line)} 深${line.depth}"
                    // 色调按我方视角（红方视角与我方阵营同向为 GOOD）；isRedFavored 对杀棋行
                    // 走 mateIn 符号（redScoreCp 恒 0 不可用），执黑被杀时不再亮"好"色
                    advantageTone = if (line.isRedFavored == snap.mySideIsRed) QiTone.GOOD else QiTone.BAD
                    candidateIndex = snap.selectedCandidate + 1
                    candidateCount = lines.size
                } else if (ucci == "(none)") {
                    // 困毙/无着可走：引擎合法返回 (none)，不是识别错误
                    candidateText = "无可用着法\n（困毙或已无着可走）"
                    candidateTone = QiTone.WARN
                } else if (ucci != null) {
                    candidateText = "轮次可能识别有误\n走一步后自动纠正"
                    candidateTone = QiTone.WARN
                }
            }
            !myTurn && line != null && line.pv.size >= 2 -> {
                // 对方回合：算力产出我方应对，但只给文字预案——对方还没走，把"我方应手"
                // 画在当前盘面上会指向我方棋子，看起来像"我方打我方"
                val oppU = line.pv[0]
                val myU = line.pv[1]
                if (fromIsOurs(myU)) {
                    val oppDesc = describeSafe(fen, oppU)
                    val myDesc = describeSafe(AssistBoard.applyUcci(fen, oppU), myU)
                    candidateText = "若对方走$oppDesc\n我方应$myDesc"
                    advantageText = "${lineScoreText(line)} 深${line.depth}"
                    // 色调按我方视角（红方视角与我方阵营同向为 GOOD）；isRedFavored 对杀棋行
                    // 走 mateIn 符号（redScoreCp 恒 0 不可用），执黑被杀时不再亮"好"色
                    advantageTone = if (line.isRedFavored == snap.mySideIsRed) QiTone.GOOD else QiTone.BAD
                }
            }
            myTurn && snap.engineReady && fen.isNotEmpty() -> {
                candidateText = "引擎思考中…"
                candidateTone = QiTone.WARN
            }
        }

    return OverlayModel(
            stateText = stateText,
            stateKind = stateKind,
            // 遮挡黄字按责任窗细分（panel/coach 独立判定，聚合判据在 recomputeOcclusion）
            occludedText = when {
                snap.panelOccluded -> "挡住棋盘，建议移开"
                snap.coachOccluded -> "拆招窗挡住棋盘，建议移开"
                else -> null
            },
            headlineText = headline,
            advantageText = advantageText,
            advantageTone = advantageTone,
            candidateText = candidateText,
            candidateTone = candidateTone,
            candidateIndex = candidateIndex,
            candidateCount = candidateCount,
            pieces = snap.currentPieces,
            arrowFrom = arrowFrom,
            arrowTo = arrowTo,
            flipped = snap.currentOrientation == Orientation.FLIPPED,
            mySideIsRed = myRed,
            mature = suggestMature,
            paused = snap.paused,
            manualMode = snap.manualMode,
            selectedCell = snap.manualSelected,
            // 思考制式决定深度/时间芯片二选一（互斥：非当前制式的档值为 null → 芯片隐藏）
            depthText = if (!snap.searchModeIsTime) snap.strengthLevels[snap.strengthIndex].second.toString() else null,
            timeText = if (snap.searchModeIsTime) snap.timeLevels[snap.timeIndex].second.let { "${it / 1000}s" } else null,
            hashText = snap.hashLevels[snap.hashIndex].toString(),
            engineText = if (snap.engineName == ScreenAssistService.ENGINE_ONNX) "ONNX" else "YOLO",
            multiPv = snap.multiPv,
            coachActive = snap.coachVisible,
    )
}

private fun lineScoreText(line: AnalysisLine): String {
    // 方向由标签承担、数值恒正（scoreText 返回幅度）：杀棋行 redScoreCp 恒 0，
    // 标签必须用 isRedFavored（mateIn 符号）判——旧版用 redScoreCp>=0 时
    // "红方被杀"也标成"红方优势"并拼出"-M3"（2026-11-03 用户报告）
    return if (line.isRedFavored) "红方优势 ${line.scoreText()}" else "红方劣势 ${line.scoreText()}"
}

/** ucci(4字符) -> 内部 (x,y) 起止 */
private fun ucciToCells(ucci: String): Pair<Pair<Int, Int>, Pair<Int, Int>> {
    if (ucci.length < 4) return Pair(0 to 0, 0 to 0)
    val fx = ucci[0] - 'a'
    val fy = 9 - (ucci[1] - '0')
    val tx = ucci[2] - 'a'
    val ty = 9 - (ucci[3] - '0')
    return Pair(fx to fy, tx to ty)
}

/** MoveChinese.describe 容错版：解析失败时原样返回 UCCI */
internal fun describeSafe(fen: String, ucci: String): String =
    try { MoveChinese.describe(fen, ucci) } catch (e: Exception) { ucci }
