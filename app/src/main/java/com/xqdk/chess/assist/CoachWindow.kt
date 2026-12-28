/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess.assist

import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import com.xqdk.chess.assist.ui.CoachModel
import com.xqdk.chess.assist.ui.OverlayCoachView
import com.xqdk.chess.assist.ui.OverlayPanelView
import com.xqdk.chess.assist.ui.OverlayTheme
import com.xqdk.chess.assist.ui.QiTone
import com.xqdk.chess.gamelogic.Board
import com.xqdk.chess.gamelogic.Move
import com.xqdk.chess.gamelogic.Piece
import com.xqdk.chess.gamelogic.Position
import com.xqdk.chess.gamelogic.Rule
import com.xqdk.chess.learn.concept.ConceptRules
import com.xqdk.chess.learn.concept.ThreatNarrative
import kotlin.math.max

internal fun OverlayCoachView.dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

/**
 * 见招拆招教练窗的状态（只放字段，无方法、无行为）。
 *
 * 线程归属：窗口句柄与布局参数由主线程写入，worker 的遮挡重算（recomputeOcclusion）只读它们——跨线程读写均标 @Volatile；coachDragging 主线程写、worker 遮挡重算读；coachVisible/coachAutoShown/coachDragging/coachPendingPlain 是跨线程字段，保持原 @Volatile；批评基准、量化基准与平淡标志由 worker 线程的确认链与引擎线程的搜索回调读写，均标 @Volatile。
 *
 * 出处：自 ScreenAssistService 迁出（声明、初值与注释随迁；2026-12-27 补齐窗口字段/教练基准的 @Volatile）。
 */
internal class CoachState {
    // ==================== 见招拆招教练窗（2026-11-30） ====================
    // 触发点都在 worker/引擎回调线程，窗口操作经 mainHandler.post 收敛到主线程；
    // coachVisible/coachDragging/coachOccluded 跨线程读 → @Volatile。

    /** 教练窗开关（悬浮窗"见招拆招"按钮 toggle；会话级不持久化，默认关=零开销） */
    @Volatile internal var coachVisible = false

    /** 首次棋盘确认后置位：无棋盘时点开按钮不建窗（对齐 Cabinet 详情窗门槛） */
    @Volatile internal var coachAutoShown = false

    // 窗口句柄与布局参数：主线程建窗/移除/拖动写，worker 遮挡重算读（跨线程，@Volatile）
    @Volatile internal var coachView: OverlayCoachView? = null

    @Volatile internal var coachParams: WindowManager.LayoutParams? = null

    @Volatile internal var coachDragging = false

    /** 批评基准（我方视角，仅显式记录：我方回合搜索收敛 / 预判β命中）。
     *  【雷区】开局库命中回合**清空不读残留**——库路径不发引擎搜索，残留的是
     *  对方回合预案线（不同局面），拿它当基线会把对方那步的账算到我头上 */
    @Volatile internal var coachBaselineCp: Int? = null

    @Volatile internal var coachBaselineMate: Int? = null

    @Volatile internal var coachBaselineDepth: Int = 0

    /** 平淡句限频：连续平淡只说一次（真事件=威胁句/批评出现后重置） */
    @Volatile internal var coachLastPlain = false

    /** 指导平淡待裁决：对方着法几何平淡 → 等 P2 搜索收敛按分数门槛决定是否出平淡句 */
    @Volatile internal var coachPendingPlain = false

    // ---- 2026-12-01 v2 三合一拆解状态 ----
    /**
     * 指导态量化基准：对方走子确认点记录"走前我方视角分数"（上一条搜索线的收敛
     * 值），对方回合引擎收敛后按同源 sigmoid 换算胜率变化——"对方这步赚了/亏了
     * 多少"的引擎实测口径（批评线同源温度 350，零新增引擎请求）。开局库命中回合
     * 清基准同款雷区：无 cp 基准时量化行不出（宁缺毋滥）。
     */
    @Volatile internal var coachEffectBaselineCp: Int? = null
}

/**
 * 见招拆招教练窗控制器：确认点解读（威胁叙事、悬挂因果行、平淡待裁决）、引擎收敛后的批评与
 * 量化行裁决、窗内容占位与重建、建窗/删窗与拖动落位、基准清理。
 *
 * 线程归属：coachOnConfirm 在 worker 线程；coachOnSearchDone 在引擎回调线程；updateCoachWindow 由
 * worker 与引擎回调线程调用（窗口操作经 mainHandler 收敛主线程）；ensureCoachWindow/removeCoachWindow
 * 由主线程或 mainHandler 队列调用；recomputeOcclusion 经 workerHandler 投递到 worker（只读窗口句柄）。
 *
 * 依赖：自己的状态对象 [state]（CoachState）；其他模块的状态对象由壳在构造时传入（只读写字段）；
 * 悬浮窗控制器 [overlay]（只调 recomputeOcclusion）；仍在壳里的成员经 [host]；两个 Handler 由壳传入。
 */
internal class CoachWindowController(
    private val context: Context,
    private val host: AssistHost,
    private val overlay: OverlayWindowController,
    private val mainHandler: Handler,
    private val workerHandler: Handler,
    val state: CoachState,
    private val overlayState: OverlayState,
    private val sessionState: BoardSessionState,
    private val pipelineState: FramePipelineState,
    private val captureState: CaptureState,
) {
    private val config: AssistConfig get() = host.config

    /**
     * 指导触发（worker 线程，onBoardConfirmed 尾部）：对方每次走后解读。
     * 闸门链（任一不过按需清窗，防幻影/新局陈旧叙事）：
     * ①开关+会话健康 → ②识别健康（recMissStreak/unstableStreak 与主面板建议行
     * 同款——不健康期不出声，防对幻影着法输出指导）→ ③movedSide==对方 →
     * ④canonical diff 恰 2 格（一起点清空+一落点对方子；不满足=换局/摆子/误读，
     * 清窗）→ ⑤Rule.isValidMove 合法性（幽灵局面的两格变色不叙述）。
     *
     * 通过 → 2026-12-01 v2 三合一拆解确认点组装：
     * - 主句：ThreatNarrative.interpretOpponentMove（v2 扩源：威胁六分支 ∪ 十形
     *   差量 ∪ 肋车）句首拼对方着法中文名；**主句为 null 不再直接静默**——继续
     *   悬挂因果/平淡裁决（放宽白名单拍板：有实质内容就说）；
     * - 悬挂因果行（受控因果唯一豁免，J-X2 唯一 PASS 归因句）：主句为 null 且
     *   走后我方存在被瞄准且无根的子 → "这步盯上了你的{子}（无根）"，量化行
     *   同步胜率口径兜底；
     * - 量化基准：记录走前我方视角分数（lastAnalysis 的我方回合收敛线）供
     *   P2 收敛点算胜率变化——开局库命中回合无基准则量化行不出。
     */
    internal fun coachOnConfirm() {
        if (!state.coachVisible || overlayState.overlayClosed || sessionState.paused || sessionState.manualMode) return
        val myRed = host.mySideIsRed()
        // ② 识别健康闸门（与 renderOverlay 建议行 recHealthy 同口径）
        if (pipelineState.replayStalled || sessionState.recMissStreak != 0 || sessionState.tracker.unstableStreak >= 5) return
        // ③ 走子方判定：history 已含本条确认，上一条=倒数第二
        val prev = if (sessionState.history.size >= 2) sessionState.history[sessionState.history.size - 2] else run {
            coachReset(); return
        }
        val confirmed = sessionState.tracker.confirmed ?: run { coachReset(); return }
        val mySideInt = if (myRed) 1 else 0
        when (AssistBoard.movedSide(prev.result.canonical, confirmed.canonical)) {
            mySideInt -> { state.coachPendingPlain = false; return } // 我方走：保留指导内容，批评由 P2 收敛点接手
            null -> { coachReset(); return } // 走子方歧义（摆子/双色变化）：保守清窗
        }
        // ④ 恰 2 格 diff 还原对方着法（吃子情形：起点清空+落点变成对方子，同 2 格）
        var fromPair: Pair<Int, Int>? = null
        var toPair: Pair<Int, Int>? = null
        var twoSquare = true
        run outer@{
            for (y in 0..9) for (x in 0..8) {
                val o = prev.result.canonical[y][x]
                val n = confirmed.canonical[y][x]
                if (o == n) continue
                if (o != Piece.EMPTY && n == Piece.EMPTY && fromPair == null) { fromPair = x to y; continue }
                if (n != Piece.EMPTY && toPair == null) { toPair = x to y; continue }
                twoSquare = false
                return@outer
            }
        }
        if (!twoSquare) { coachReset(); return }
        // 局部提取破除闭包捕获（Kotlin 对捕获变量不做 smart cast）
        val from = fromPair ?: run { coachReset(); return }
        val to = toPair ?: run { coachReset(); return }
        // ⑤ 合法性校验（gamelogic Rule）：幽灵局面的两格变色不叙述
        val beforeBoard = Board().apply { restoreFromFEN(prev.fen) }
        val legal = try {
            val mv = Move(Position(from.first, from.second), Position(to.first, to.second), beforeBoard)
            Rule.isValidMove(mv, beforeBoard)
        } catch (t: Throwable) {
            Log.w(ScreenAssistService.TAG, "coach move validation error", t); false
        }
        if (!legal) { coachReset(); return }
        val ucci = "${'a' + from.first}${9 - from.second}${'a' + to.first}${9 - to.second}"
        val afterBoard = Board().apply { restoreFromFEN(sessionState.currentFen) }
        // 量化基准在 P1 我方回合收敛点预存（coachEffectBaselineCp，见
        // coachOnSearchDone 我方分支）；开局库命中回合被显式清空=无基准，
        // P2 收敛点量化行自动退化为纯应着行（宁缺毋滥，防拿错局面算账）
        val note = ThreatNarrative.interpretOpponentMove(beforeBoard, afterBoard, ucci, myRed)
        state.coachLastPlain = false
        state.coachPendingPlain = false
        val moveName = describeSafe(prev.fen, ucci)
        if (note != null) {
            // 句式（2026-11-30 拍板）：句首着法名前缀，解读去主语防重复——
            // "对方：炮8平5，摆出空头炮" / "对方：车8平5，吃掉了你的车"
            updateCoachWindow(CoachModel("对方：$moveName，${note.removePrefix("对方")}", coachGuidanceTone(note)))
            return
        }
        // 主句 null（平淡着法）→ 悬挂因果行裁决（受控因果唯一豁免：走后我方存在
        // 无根子=J-X2 悬挂判据兜底的因果句"这步盯上了你的X（无根）"——判据兜底
        // 才用因果，否则退平淡三联门槛）
        val hangName = findMyHangingPieceName(afterBoard, myRed)
        if (hangName != null) {
            updateCoachWindow(CoachModel(
                "对方：$moveName，这步盯上了你的$hangName（无根）", QiTone.WARN,
            ))
            return
        }
        // 悬挂也没有 → 平淡待裁决（确认点不出声，等 P2 收敛按分数门槛+限频）
        state.coachPendingPlain = true
    }

    /**
     * 走后我方无根子检索（悬挂因果行的判据兜底，J-X2 口径快照单点版）：返回
     * 第一颗"被对方伪攻击且无己方伪防守"的我方子名称（车/炮/马高价值优先）；
     * 将/士/象/兵不在悬挂叙事内（M8 口径+防噪声——小子被瞄准属常态不占主句）。
     * 无命中返回 null。与 ThreatNarrative.isTargetHanging 同源几何（复制同款
     * 遍历，概念层私有函数不外泄）。
     */
    private fun findMyHangingPieceName(after: Board, myRed: Boolean): String? {
        val notable = setOf(
            if (myRed) Piece.WJU else Piece.BJU,
            if (myRed) Piece.WPAO else Piece.BPAO,
            if (myRed) Piece.WMA else Piece.BMA,
        )
        for (y in 0..9) for (x in 0..8) {
            val p = after.getPieceByPosition(x, y)
            if (!Piece.isValid(p) || Piece.isRed(p) != myRed || p !in notable) continue
            var attackedByEnemy = false
            var defendedByOwn = false
            for (yy in 0..9) for (xx in 0..8) {
                val q = after.getPieceByPosition(xx, yy)
                if (!Piece.isValid(q)) continue
                val red = Piece.isRed(q)
                for (t in ConceptRules.pseudoAttackSquares(after, xx, yy)) {
                    if (t.x == x && t.y == y) {
                        if (red != myRed) attackedByEnemy = true else defendedByOwn = true
                    }
                }
            }
            if (attackedByEnemy && !defendedByOwn) {
                return Piece.pieceNameMap[p]?.toString() ?: ""
            }
        }
        return null
    }

    /** 指导句档位：真威胁红 / 炮瞄宽慰琥珀（词汇=威胁句白名单，语义分档仅配色） */
    private fun coachGuidanceTone(note: String): QiTone =
        if (note.contains("只是瞄准")) QiTone.WARN else QiTone.BAD

    /**
     * 批评/平淡裁决（引擎回调线程，onSearchDone 尾部，fen==currentFen 守卫已过）：
     * - 我方回合收敛 = 批评基准记录（常规搜索点；预判β命中点另记）；
     * - 对方回合收敛（P2=我方刚走完）= 四重闸门后批评，或平淡句分数裁决。
     */
    internal fun coachOnSearchDone(result: AnalysisResult) {
        if (!state.coachVisible || overlayState.overlayClosed || sessionState.paused || sessionState.manualMode) return
        // 困毙/无着可走（引擎合法返回 (none)）：对局已尽，教练清窗静默
        if (result.bestUcci == "(none)") { coachReset(); return }
        val myRed = host.mySideIsRed()
        val myTurn = sessionState.tracker.redGo == myRed
        val line = result.bestLine ?: return
        val myCp = if (myRed) line.redScoreCp else -line.redScoreCp
        val myMate = line.mateIn?.let { if (myRed) it else -it }
        if (myTurn) {
            // 基准记录（仅完整收敛的常规搜索；开局库回合不走此处→批评跳过）。
            // v2：同一读数兼作指导态量化基准（对方着后胜率变化的"走前"锚点）
            state.coachBaselineCp = myCp.coerceIn(-COACH_MATE_CLAMP, COACH_MATE_CLAMP)
            state.coachBaselineMate = myMate
            state.coachBaselineDepth = line.depth
            state.coachEffectBaselineCp = state.coachBaselineCp
            return
        }
        // ---- 对方回合收敛（P2=我方刚走完；对方着法已在确认点解读）----
        // v2 三合一之二/之三：效果量化行（胜率 X%→Y%）+ 应着行（建议 {top-1}）
        // ——与主面板绿箭头同源同值（同一 lastAnalysis.bestLine），非新增预告。
        // 应着名=bestLine PV 首手（与主面板建议行同源口径；bestUcci 恒非 null）：
        // describeSafe 容错解析失败原样返回
        val suggestName = describeSafe(sessionState.currentFen, line.pv.firstOrNull() ?: result.bestUcci ?: "")
        val myWr = coachWinRateOf(myCp.toDouble())
        val effectBase = state.coachEffectBaselineCp
        val effectText: String?
        if (effectBase == null) {
            // 无走前基准（引擎冷启动/开局库命中回合）：量化行退化为纯应着行
            effectText = "建议 $suggestName"
        } else {
            val wrBefore = coachWinRateOf(effectBase.toDouble())
            val d = ((myWr - wrBefore) * 100).toInt() // 百分点差（正=我方赚）
            effectText = when {
                d >= 2 -> "对方这步有失，胜率 ${fmtWr(wrBefore)}%→${fmtWr(myWr)}%；建议 $suggestName"
                d <= -2 -> "对方这步见效，胜率 ${fmtWr(wrBefore)}%→${fmtWr(myWr)}%；建议 $suggestName"
                else -> "局面持平，胜率 ${fmtWr(myWr)}%；建议 $suggestName"
            }
        }
        if (state.coachPendingPlain) {
            state.coachPendingPlain = false
            // 平淡三联门槛（v2 重排）：确认点已判"无概念句+无悬挂"，此处只查
            // 分数门槛（劣化 ≥0.3 兵→主面板优势已暴跌，平淡句防打脸静默）+限频。
            // 门槛通过 → 平淡句出窗（量化行带应着，信息量不再为零）
            if (!state.coachLastPlain && coachPlainAllowed(
                    effectBase ?: myCp, myCp,
                )
            ) {
                state.coachLastPlain = true
                updateCoachWindow(CoachModel("对方这步没有直接威胁", QiTone.NONE, effectText))
                return
            }
            // 门槛不过：静默保留指导内容（不覆盖）
            return
        }
        // ---- 批评线（口径不动：80cp 曲线+质量闸门+mate 四分支）----
        val baselineCp = state.coachBaselineCp ?: return // 无基准（开局库命中回合）：跳过批评
        if (!coachQualityGate(result.interrupted, line.depth, state.coachBaselineDepth)) return
        val bad = coachIsBadMove(baselineCp, state.coachBaselineMate, myCp, myMate)
        if (bad) {
            // 批评（2026-11-30 拍板）：徽章式损失（学习模式纠正态"欠佳"同词）+
            // 量化行（v2：胜率变化，"为什么"的引擎实测口径）+威胁预告行。
            val lossCp = (baselineCp - myCp).coerceAtLeast(0)
            val afterBoard = Board().apply { restoreFromFEN(sessionState.currentFen) }
            val threat = ThreatNarrative.threat(
                afterBoard, line.pv, myRed, subject = ThreatNarrative.SUBJECT_OPPONENT,
            )
            val wrBase = coachWinRateOf(baselineCp.toDouble())
            state.coachLastPlain = false
            state.coachPendingPlain = false
            updateCoachWindow(
                CoachModel(
                    "欠佳 ${"%.2f".format(lossCp / 100.0)}", QiTone.WARN,
                    "胜率 ${fmtWr(wrBase)}%→${fmtWr(myWr)}%",
                    threat,
                )
            )
        }
    }

    /** 胜率显示格式（v2 量化行）：[0,1]→整数百分数四舍五入 */
    private fun fmtWr(wr: Double): Int = (wr * 100).let { Math.round(it).toInt() }.coerceIn(0, 100)

    /** 见招拆招状态清理（undo/手动/更新轮次/换局/困毙/终止）：基准作废+窗内容清占位 */
    internal fun coachReset() {
        state.coachBaselineCp = null
        state.coachBaselineMate = null
        state.coachBaselineDepth = 0
        state.coachEffectBaselineCp = null
        state.coachLastPlain = false
        state.coachPendingPlain = false
        if (state.coachVisible) updateCoachWindow(null)
    }

    /** 创建教练窗（主线程，对齐 Cabinet ensureDetailWindow 机制）；已存在则直接复用 */
    internal fun ensureCoachWindow(): OverlayCoachView? {
        if (overlayState.overlayClosed) return null
        if (!android.provider.Settings.canDrawOverlays(context)) return null
        state.coachView?.let { return it }
        // ⚠ 雷区（与主面板 ensureOverlay 同款不变量）：教练窗同属录屏会话生命周期，
        // bind-only 服务（连线页 bindService，未授权录屏）不得新建——无录屏会话时
        // 返回 null（面板已由主面板守卫挡住，这里补齐教练窗的同类防线）
        if (captureState.mediaProjection == null) return null
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val view = OverlayCoachView(context)
        // 显示大小档（#20）：与主面板同步等比缩放
        view.contentScale = overlayState.overlayScale.factor
        val availW = context.resources.displayMetrics.widthPixels
        val availH = context.resources.displayMetrics.heightPixels
        // 窗口估算值（仅默认落位/钳制用，窗口本体 WRAP_CONTENT）：宽 = 锚定行
        // 332dp + 根 padding 28dp；高 = 三行结构堆叠（行1≤2 行 14sp + 行2/行3 各
        // ≤2 行 12sp + padding，三行全出自然高度约 150dp——2026-12-01 v2 两行→
        // 三行）。⚠ 与 overlay_coach.xml 尺寸契约注释同步，两处不得漂移
        val w = (view.dp(360) * overlayState.overlayScale.factor).toInt()
        val h = (view.dp(150) * overlayState.overlayScale.factor).toInt()
        val (nx, ny) = config.coachPos
        // 是否保存过位置：坐标允许为负（左侧贴边停靠），不能再用 nx<0 哨兵判断
        // （2026-12-13 与主面板 hasOverlayPos 同口径修复）
        val hasCoachPos = config.hasCoachPos
        // 默认落位（用户从未拖过）：主面板正下方 8dp，放不下回退主面板正上方，
        // 都不行退回屏中 3/5（坐标系口径同 ensureOverlay：x/y 原点=内容区顶部）
        var defX = (availW - w) / 2
        var defY = (availH * 3) / 5
        val panelP = overlayState.overlayParams
        if (!hasCoachPos && panelP != null) {
            val panelH = overlayState.overlayPanel?.height ?: 0
            defX = panelP.x + ((overlayState.overlayPanel?.width ?: w) - w) / 2
            val belowY = panelP.y + panelH + 8
            defY = if (belowY + h <= availH) belowY else max(0, panelP.y - h - 8)
        }
        val keepPx = view.dp(OverlayPanelView.PARK_KEEP_DP)
        val x = (if (hasCoachPos) (nx * availW).toInt() else defX)
            .let { OverlayPanelView.clampX(it, w, availW, keepPx) }
        val y = (if (hasCoachPos) (ny * availH).toInt() else defY)
            .let { OverlayPanelView.clampY(it, h, availH, keepPx) }
        val p = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            // flags 逐字同主面板：FLAG_SECURE 漏带=教练窗入镜被识别管线当棋子，
            // 复发"识别吃到悬浮窗残缺画面"的死循环（主面板历史雷区，勿省）
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_SECURE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            this.x = x
            this.y = y
        }
        view.applyTheme(OverlayTheme.fromKey(config.overlayTheme))
        view.setDragHandle(p, wm) {
            val d = context.resources.displayMetrics
            config.hasCoachPos = true
            config.coachPos = p.x.toFloat() / d.widthPixels to p.y.toFloat() / d.heightPixels
        }
        // 拖动教练窗期间同样抑制识别管线取帧（窗口在移动，帧内位置不稳定）
        view.onDragStateChange = { dragging ->
            state.coachDragging = dragging
            if (!dragging) workerHandler.post { overlay.recomputeOcclusion() }
        }
        wm.addView(view, p)
        // 与主面板同款入场动效（150ms 淡入 + 微缩放）
        view.alpha = 0f
        view.scaleX = 1.02f
        view.scaleY = 1.02f
        view.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(150).start()
        // attach 后再应用一次主题：attach 前设置的背景/文字色在部分悬浮窗路径上
        // 不生效（主面板同款踩坑），attach 后设置才可靠
        view.post { view.applyTheme(OverlayTheme.fromKey(config.overlayTheme)) }
        state.coachParams = p
        state.coachView = view
        overlayState.windowManager = wm
        // 教练窗入屏可能新增遮挡：即时重算，不等下一 tick
        workerHandler.post { overlay.recomputeOcclusion() }
        return view
    }

    /** 隐藏教练窗（保留实例引用置空以便再次显示时重建，同主面板收尾口径） */
    internal fun removeCoachWindow() {
        state.coachView?.let { v -> runCatching { overlayState.windowManager?.removeView(v) } }
        state.coachView = null
        state.coachParams = null
        // 教练窗出屏可能解除遮挡：即时重算，不等下一 tick
        workerHandler.post { overlay.recomputeOcclusion() }
    }

    /** 教练窗内容更新（worker/引擎回调线程调用，窗口操作收敛主线程）；
     *  model=null = 清为占位（三态协议的"空"态） */
    private fun updateCoachWindow(model: CoachModel?) {
        if (!state.coachVisible || overlayState.overlayClosed || !state.coachAutoShown) return
        mainHandler.post {
            val v = ensureCoachWindow() ?: return@post
            v.render(model ?: CoachModel("—"))
        }
    }
}
