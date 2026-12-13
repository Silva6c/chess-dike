/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess.learn

import com.xqdk.chess.assist.AnalysisEngine
import com.xqdk.chess.assist.AnalysisLine
import com.xqdk.chess.assist.AnalysisResult
import com.xqdk.chess.gamelogic.Board
import com.xqdk.chess.gamelogic.Move
import com.xqdk.chess.gamelogic.Piece
import com.xqdk.chess.gamelogic.Position
import com.xqdk.chess.gamelogic.Rule
import com.xqdk.chess.learn.concept.ConceptDiff
import com.xqdk.chess.learn.concept.ConceptRules
import com.xqdk.chess.learn.concept.PhraseTemplates
import com.xqdk.chess.learn.concept.ThreatNarrative
import java.util.ArrayDeque

/**
 * 学习模式对局状态机（2026-11-09 用户拍板功能）。
 *
 * 教学流程：人类走子 → 评估搜索（P'=走后对方行棋方，一次搜索两用：分值判定 +
 * bestmove 即皮卡鱼应着）→ 优解（≥-0.3 兵）放行并立即回着；坏棋 → RED_WARNING
 * 红箭头警示（盘面保持我方着实落预览）→ CORRECTION：我方着**逻辑撤回**（棋子回
 * 起点实子、可正常互动），终点格以"幽灵棋子+灰虚线框"标记（纯视觉层，见
 * LearnBoardView），requestOneShotPv 三解绿箭头指导 + 负分，等待更正。
 * 更正=评估新着；重复被撤的同一着=执迷不悟→放行并复用缓存的红箭头应着。
 *
 * 【雷区】逻辑盘面（[board]）是唯一权威状态：被拒/被撤的着法**从不落盘**，
 * EVALUATING/RED_WARNING 期的"已落"只是 [previewMove] 视觉预览，CORRECTION 期的
 * "已撤"只是 [ghostMove] 视觉标记——view 层据此叠加渲染，点选互动恒映射到逻辑
 * 盘面，"走其他错误着法"的自由互动不受幽灵层影响。
 * 【雷区】引擎回调一律 FEN 守卫（悔棋/新局在搜中时结果过期即丢）；interrupted
 * 结果不得作为决策依据（重发同 FEN 请求）。
 */
class LearnGameController(
    private val engine: LearnEngine,
    private val scheduler: Scheduler,
    private val listener: Listener,
) : AnalysisEngine.Listener {

    /** 延迟调度抽象（生产=主线程 Handler，测试=同步直跑），隔离 Android 依赖 */
    fun interface Scheduler {
        fun postDelayed(r: Runnable, delayMs: Long)
    }

    /** 渲染事件：controller 任何状态变化后回调，activity 从快照拉取渲染（pull 模型） */
    interface Listener {
        fun onRender()
        fun onEngineReady()
        fun onEngineError(message: String)
    }

    enum class State { HUMAN_TURN, EVALUATING, RED_WARNING, CORRECTION, WAITING_REPLY, GAME_OVER }

    /** 三解指导项（中文着法 + 我方视角分文案/原始分值，CORRECTION 态渲染与
     *  放行判定基线共用——ourCp/ourMate 为该着评估的原始读数） */
    data class GreenSolution(
        val move: Move,
        val chsText: String,
        val scoreText: String,
        val ourCp: Int,
        val ourMate: Int?,
    )

    /** 三解承诺缓存（放行判定基线 + "当时更看好"文案素材共用）：keys=三解
     *  (from,to) 坐标键（MultiPV 排序，首位=最优）、bestCp/bestMate=最优着原始
     *  读数（纠正态放行判定基准）、bestChs=首选中文着法。Position 覆写 equals
     *  无 hashCode——键一律坐标对 */
    data class SolutionPromise(
        val keys: List<Pair<Pair<Int, Int>, Pair<Int, Int>>>,
        val bestCp: Int,
        val bestMate: Int?,
        val bestChs: String?,
    )

    companion object {
        /**
         * 优解判定的容忍损失（我方视角 cp，正数）：本手评估 ≥ 上一手评估 - 0.8 兵
         * 即放行。演进：①绝对阈值（≥-0.3）在执黑时系统性误判（评估打在对方行棋方
         * P' 上，强引擎执红先手分恒正）→ 改相对上一手评估的损失判定；②30→80——
         * 每手天然损失 = 行棋方易位 tempo（约 0.2~0.3 兵）+ 深度 12 评估噪声
         * （±0.2），30cp 底噪即触顶，"准确着子依然有指导"（用户二次报告）。
         * 80cp 只纠 0.8 兵以上的实质性错误。基线 = 上一手放行时的评估（≈当前局面
         * outlook，引擎回着搜索分数充当），首着无基线按 0 起算。
         * 【雷区】mate 哨兵（±10000）不参与损失算术——被防守后的真值与哨兵差
         * 9000+ 会把准确着子误判成巨亏，mate 场景走 handleEvalDone 的专属分支。
         * 2026-11-22 口径升级（用户拍板）：拦截与评语档位整体换**胜率损失**口径
         * （winRateOf，温度 350，皮卡鱼 z1/Chess.com 同源）——本常量语义保留为
         * "均势下的拦截线 + 档位定义锚点"（GOOD_WIN_DROP=其胜率换算，边界处同
         * 表达式恒等），非零基线由曲线自然缩放：同样丢 0.8 兵，均势是大错、
         * 败局里无感。原"基线 ≤−600cp 一刀切放行"（2026-11-21）删除——副作用=
         * 丢大子后整局静音（2026-11-22 用户报告"几乎不拦截、放纵玩家"）。
         */
        const val GOOD_LOSS_CP = 80
        /** mate 哨兵参与损失算术前的钳制值（防哨兵与真值差 9000+ 误判） */
        private const val MATE_CLAMP = 1500
        /** 红箭头警示期时长（用户流程"给与红色走法→然后撤回"的节拍） */
        const val RED_WARNING_MS = 1000L
        /** mate 分在 cp 语义下的哨兵值（阈值判定统一用） */
        private const val MATE_CP = 10000
        /** 变着链展示截断手数（E1：超过即 "…" 截断） */
        private const val PV_TEXT_MAX = 4

        /**
         * 评语档位上限（相对上一手评估的损失 cp，E3 三档 + 妙手档）：≤5 妙手（须
         * 本手新形成捉双/牵制）/ ≤15 好棋 / ≤45 稳健 / ≤80 略亏。每手天然损失底噪
         * ≈ tempo 0.2~0.3 兵 + 深度 12 噪声 ±0.2（见 GOOD_LOSS_CP 注释），阈值下限
         * 不碰底噪；80 = GOOD_LOSS_CP 纠正线。2026-11-19 用户拍板；妙手档 2026-11-20。
         * 2026-11-22 起档位判定吃胜率损失（TIER_DROP_* = 本组常量在基线 0 处的
         * 胜率换算，均势逐点等价；劣势局好防守相对代价小 → 自动升档，不惩罚防守）。
         */
        const val COMMENT_BRILLIANT_MAX = 5
        const val COMMENT_GOOD_MAX = 15
        const val COMMENT_STEADY_MAX = 45
        /**
         * 胜率换算温度（cp，2026-11-22 用户拍板）：拦截线与评语档位统一吃**胜率
         * 损失**（sigmoid 温度 350，皮卡鱼 z1 评语引擎同源，见专题-助教功能与教学
         * 范式对比.md §2.3）——同样的 cp 损失在不同局面下相对代价不同。曲线性质：
         * 均势下与 GOOD_LOSS_CP 线严格等价（斜率在 0 附近对称）；中度劣势收紧
         * （基线 −600 时约 ≥1.9 兵才纠）；濒死（基线胜率已 ≤ 线，约 ≤−9.8 兵）
         * 无下降空间 → 自动放行只陪伴（自然替代 2026-11-21 的 −600 一刀切，
         * 该豁免曾让丢大子后整局静音——2026-11-22 用户报告"几乎不拦截"）。
         * mate 分支不走曲线（哨兵不进差分，见 GOOD_LOSS_CP 雷区注释）。
         */
        private const val WIN_TEMP_CP = 350.0
        /** 拦截线胜率换算（=GOOD_LOSS_CP 在基线 0 处的胜率等价 ≈5.69%） */
        private val GOOD_WIN_DROP = 0.5 - winRateOf(-GOOD_LOSS_CP.toDouble())
        /** 评语档位胜率阈值（由 cp 档位常量在基线 0 处换算，边界处与判定同表达式恒等） */
        private val TIER_DROP_BRILLIANT = 0.5 - winRateOf(-COMMENT_BRILLIANT_MAX.toDouble())
        private val TIER_DROP_GOOD = 0.5 - winRateOf(-COMMENT_GOOD_MAX.toDouble())
        private val TIER_DROP_STEADY = 0.5 - winRateOf(-COMMENT_STEADY_MAX.toDouble())

        /** cp → [0,1] 我方胜率估计（sigmoid，温度见 WIN_TEMP_CP） */
        private fun winRateOf(cp: Double): Double = 1.0 / (1.0 + kotlin.math.exp(-cp / WIN_TEMP_CP))

        /**
         * 弃子评审"与引擎最优差"豁免线（cp，2026-11-23 用户拍板吸收皮卡鱼弃子评审
         * 链，见专题报告 §2.4）：战术弃子（弃子攻杀/弃子换先）经引擎复核认可即放行。
         * 皮卡鱼原版 nearBest=1.5% 胜率 ≈ 21cp @350 温度且 minDepth 14 离线深算；
         * 产品在线浅算（深度 12，噪声 ±0.2 兵）阈值放宽到 40cp（≈2.9% 胜率）覆盖
         * 浅算抖动。复核判定见 [trySacrificeReview]。
         */
        const val SACRIFICE_NEAR_BEST_CP = 40

        /** 概念事件色标（E4，仅事实级）：0=丢子（走势图红点）、1=被将军（琥珀点）、
         *  2=悬挂出现（我方落点子无根，青灰点，2026-11-23 悬挂族授权消费）、
         *  3=得子（本手吃对方子，绿点——与丢子红点对称） */
        const val EVENT_PIECE_LOST = 0
        const val EVENT_IN_CHECK = 1
        const val EVENT_HANGING = 2
        const val EVENT_GAIN = 3
    }

    /**
     * 评语档位（E3 三档 + 2026-11-20 增妙手档 + 2026-11-23 增弃子档）：渲染配色
     * BRILLIANT=xq_zhu（朱砂点睛）/ GOOD=xq_jade / STEADY=xq_muted /
     * SLIGHT_LOSS=xq_amber / SACRIFICE=xq_jade（弃子=引擎认可的战术送子，好棋系）
     */
    enum class CommentTier { BRILLIANT, GOOD, STEADY, SLIGHT_LOSS, SACRIFICE }

    /**
     * 结构化评语（2026-11-20 提示重设计）：徽章（tier+损失数字）+主句 heading+次句
     * detail 三层素材，教练卡分层展示——徽章常驻、文字按需（无内容不硬凑，治"裸词
     * 套话"）。heading/detail 均可为 null。
     */
    data class CoachComment(
        val tier: CommentTier,
        /** 本手相对上一手评估的损失（cp，非负；徽章数字 = 兵两位小数） */
        val lossCp: Int,
        /** 主句（一眼行）：战术成立/概念点缀/"皮卡鱼当时更看好 X"（仅略亏档纠正路径） */
        val heading: String?,
        /** 次句：第二素材 */
        val detail: String?,
    )

    // ==== 权威状态（activity 只读拉取）====
    var state: State = State.GAME_OVER
        private set
    var myRed: Boolean = true
        private set
    var board: Board = Board()
        private set

    /** 对手强度档（UCI Skill Level 值；null=实战全力）。仅影响皮卡鱼回着选择质量
     *  （2026-11-23 用户拍板"加难度，原创设计不抄皮卡鱼"——档位命名/交互在 activity），
     *  评估分值恒为真实分，拦截/评语口径零变化；随存档持久 */
    var opponentSkill: Int? = null
        private set

    // 互动态
    var selected: Position? = null
        private set
    var legalTargets: List<Position> = emptyList()
        private set

    // 叠加视觉态（逻辑盘面之外的渲染层）
    /** EVALUATING/RED_WARNING：我方着"已落"预览（棋子画在终点、起点留空） */
    var previewMove: Move? = null
        private set
    /** CORRECTION：被撤着法的幽灵标记（终点半透明子+虚线框，起点实子恢复） */
    var ghostMove: Move? = null
        private set
    /** 皮卡鱼应着/警示箭头（RED_WARNING 粗；CORRECTION 细——执迷后果预告） */
    var redArrow: Move? = null
        private set
    /** CORRECTION 三解绿箭头 */
    var greenSolutions: List<GreenSolution> = emptyList()
        private set
    /** CORRECTION：皮卡鱼变着链文案（"皮卡鱼接下来：炮二平五 → …"；null=无 PV 不显示）。
     *  数据源=被撤着评估搜索的 PV（引擎自己的思路，只翻译不发明） */
    var correctionPvText: String? = null
        private set
    /** CORRECTION：概念状态并列文案（"走后：马无根（正被对方瞄准） · 实测 -1.20"；
     *  null=无新增概念状态）。句式铁律=走后状态+实测分差并列，因果句式全禁（红队约束） */
    var correctionNotesText: String? = null
        private set
    /** CORRECTION：威胁句（"皮卡鱼接下来吃你的马"/"…将军"，评估线 PV 首手的吃子/
     *  将军事实语义；null=平淡着法不强调）。放行态**不**出威胁句——"平时零建议"
     *  铁律禁预告对手着法，纠正态本就亮红箭头全透明、预告合规 */
    var correctionThreat: String? = null
        private set
    /** HUMAN_TURN：刚放行着法的一次性结构化评语（徽章+主句+次句，见 [CoachComment]）；
     *  null=无可显示。每决策点只评一次——悔棋重走不重评（红队试探循环缓解）；
     *  不持久化（退出重进不复活） */
    var coachComment: CoachComment? = null
        private set
    /** 已评过的最深决策点深度（悔棋不回退，随存档持久——"每决策点只评一次"铁律） */
    private var maxDecisionSeen = 0

    // 分数/走势
    /** 最近一次放行着我方视角分（mate 用 ±MATE_CP 哨兵；null=尚无） */
    var lastEvalCp: Int? = null
        private set
    var lastEvalMate: Int? = null
        private set
    /** 走势点（我方视角 cp 原值，mate=±MATE_CP 哨兵；绘图端自行钳制） */
    val trend = mutableListOf<Int>()

    /** 走势概念事件（E4，与 trend 平行索引：下标→色标常量）。仅事实级事件
     *  （丢子/被将军）——状态级事件密度过高不上图（设计稿 §5 E4） */
    val conceptEvents = mutableListOf<Pair<Int, Int>>()

    /** 终局文案（GAME_OVER 时非空） */
    var resultText: String? = null
        private set

    /** 最近一步已落盘的着法（我方放行着或皮卡鱼回着；琥珀角标渲染用，悔棋后清） */
    var lastMove: Move? = null
        private set

    // 纠正周期内部态
    private var rejectedMove: Move? = null
    private var rejectedEvalCp: Int = 0
    private var rejectedMate: Int? = null
    private var punishingMove: Move? = null
    private var pendingEvalFen: String? = null
    private var pendingGuidanceFen: String? = null
    private var pendingReplyFen: String? = null
    /** 同一评估请求的失败重发计数（引擎无应着时防死循环） */
    private var evalRetries = 0
    /** 纠正态三解承诺缓存（2026-11-20"当时更看好"素材 + 2026-11-21 放行判定基线
     *  共用）：attemptMove 清 greenSolutions 后评语与放行判定仍需读取，故独立缓存。
     *  【清理点】acceptHumanMove（已消费）/坏棋分支（更正着仍坏=新纠正周期）/
     *  undo/startNewGame/restoreSave */
    private var correctionPromise: SolutionPromise? = null

    /** 弃子评审上下文（拦截候选触发复核时缓存评估产物；豁免/拒绝裁决共用）：
     *  boardAfter 不缓存——复核期间逻辑盘面未变，现算 applyMoveToScratch 即得 */
    private data class SacrificeContext(
        val mv: Move,
        /** 本手评估读数（我方视角 cp；mate 场景不进复核，恒为 cp 面） */
        val ourCp: Int,
        /** 评语基线（拦截判定所用基线，弃子档徽章数字 = baseline − ourCp） */
        val baseline: Int,
        /** 评估搜索的皮卡鱼应着（P′ 最优=弃子被吃后的惩罚着，拒绝时作红箭头） */
        val bestMoveUcci: String?,
        /** 评估线 PV（拒绝时作变着链/威胁句素材，与普通坏棋同源） */
        val pv: List<String>,
    )
    /** 弃子复核在途 FEN（普通态拦截候选+送子形态时发 MultiPV 复核；null=无在途复核） */
    private var pendingSacrificeFen: String? = null
    private var sacrificeContext: SacrificeContext? = null
    /** 复核失败重发计数（引擎无应着防死循环，与 evalRetries 同口径） */
    private var sacrificeRetries = 0

    /** 我方决策点 FEN 栈（悔棋用：每个 HUMAN_TURN 入栈，撤 2 层=回到上一决策点） */
    private val decisionPoints = ArrayDeque<String>()

    val canUndo: Boolean
        get() = (state == State.HUMAN_TURN && decisionPoints.size >= 2) || state == State.CORRECTION


    /** 逻辑盘面 → 90 子平铺数组（canonical piece[y*9+x]，LearnBoardView 渲染契约） */
    fun piecesArray(): IntArray = IntArray(90) { i -> board.getPieceByPosition(i % 9, i / 9) }

    val isBusy: Boolean
        get() = state == State.EVALUATING || state == State.RED_WARNING || state == State.WAITING_REPLY

    /** 当前分值文案（我方视角；RED_WARNING/CORRECTION 期显示被撤着的负分"纠正"分） */
    val scoreText: String?
        get() = when {
            state == State.RED_WARNING || state == State.CORRECTION ->
                formatScoreCp(rejectedEvalCp, rejectedMate)
            lastEvalCp != null -> formatScoreCp(lastEvalCp!!, lastEvalMate)
            else -> null
        }

    // ==== 生命周期 ====

    /** 对手强度档切换（activity 芯片入口；null=实战全力）：引擎侧两次搜索之间
     *  生效（skillLevel 记账口径）。不随 startNewGame 重置——档位是会话配置，
     *  恢复存档时由 restoreSave 按档重设 */
    fun setOpponentSkill(level: Int?) {
        opponentSkill = level
        engine.setSkillLevel(level)
        listener.onRender()
    }

    /** 开新局：重置全部状态（不重启引擎进程——position fen 全量，无残差）。
     *  我方执黑时红先 = 皮卡鱼先走：直接进 WAITING_REPLY 请求开局着法 */
    fun startNewGame(myRedSide: Boolean) {
        myRed = myRedSide
        board = Board() // 默认构造=标准开局，红先
        state = State.HUMAN_TURN
        selected = null
        legalTargets = emptyList()
        previewMove = null
        ghostMove = null
        redArrow = null
        greenSolutions = emptyList()
        lastEvalCp = null
        lastEvalMate = null
        lastMove = null
        trend.clear()
        conceptEvents.clear()
        resultText = null
        rejectedMove = null
        punishingMove = null
        correctionPvText = null
        correctionNotesText = null
        correctionThreat = null
        correctionPromise = null
        coachComment = null
        maxDecisionSeen = 0
        pendingEvalFen = null
        pendingGuidanceFen = null
        pendingReplyFen = null
        pendingSacrificeFen = null
        sacrificeContext = null
        evalRetries = 0
        sacrificeRetries = 0
        decisionPoints.clear()
        decisionPoints.addLast(board.toFENString())
        if (!myRedSide) {
            // 红先：皮卡鱼执红先行（首个决策点在回着落盘后由 applyEngineReply 入栈）
            pendingReplyFen = board.toFENString()
            state = State.WAITING_REPLY
            engine.request(pendingReplyFen!!)
        }
        listener.onRender()
    }

    // ==== 对局进度快照（退出持久化 / 重进恢复，2026-11-10 用户反馈"退出自动清理局面"）====

    /**
     * 对局进度快照（纯 JVM 数据；序列化落盘在 LearnActivity 侧）。
     * 只保**权威状态**：视觉叠加层（预览/幽灵/箭头）与在途引擎工作不保存——
     * 恢复一律落在干净的决策点上。
     */
    data class SavedGame(
        /** 权威盘面 FEN（含行棋方） */
        val fen: String,
        val myRed: Boolean,
        /** 我方决策点 FEN 栈（悔棋链；awaitingReply 时栈尾=走子前盘面） */
        val decisionPoints: List<String>,
        /** 走势点（我方视角 cp 原值，含 mate 哨兵 ±MATE_CP） */
        val trend: List<Int>,
        val lastEvalCp: Int?,
        val lastEvalMate: Int?,
        /** 最后落盘着的 UCCI（琥珀角标渲染用；null=尚无） */
        val lastMoveUcci: String?,
        /** true=我方着已落盘、正等皮卡鱼回着（恢复后须重发回着请求） */
        val awaitingReply: Boolean,
        /** 终局文案（GAME_OVER 恢复用；null=对局进行中） */
        val resultText: String?,
        /** 已评过的最深决策点深度（E3"每决策点只评一次"，跨重启持久） */
        val decisionSeenMax: Int = 0,
        /** 走势概念事件（E4，下标→色标；与 trend 平行索引） */
        val conceptEvents: List<Pair<Int, Int>> = emptyList(),
    )

    /**
     * 捕捉当前进度快照（LearnActivity.onPause 落盘，任意状态可捕捉）：
     * 静默态盘面在决策点；EVALUATING/RED_WARNING/CORRECTION 的在途着从未落盘
     * （恢复=回到走子前）；WAITING_REPLY 的我方着已落盘（awaitingReply 标记）；
     * GAME_OVER 保留终局文案。
     */
    fun captureSave() = SavedGame(
        fen = board.toFENString(),
        myRed = myRed,
        decisionPoints = decisionPoints.toList(),
        trend = trend.toList(),
        lastEvalCp = lastEvalCp,
        lastEvalMate = lastEvalMate,
        lastMoveUcci = lastMove?.getUCCIString(),
        awaitingReply = state == State.WAITING_REPLY,
        resultText = resultText.takeIf { state == State.GAME_OVER },
        decisionSeenMax = maxDecisionSeen,
        conceptEvents = conceptEvents.toList(),
    )

    /**
     * 从快照恢复（LearnActivity.onCreate，引擎实例已重新启动）。恢复语义：
     * GAME_OVER→原样呈现终局；awaitingReply→WAITING_REPLY 并**重发回着请求**
     * （新引擎实例无从继承旧请求）；其余→HUMAN_TURN（在途评估/纠正叠加层不恢复，
     * 着法本就未落盘）。盘面 FEN 非法时返回 false，调用方按无存档开新局。
     */
    fun restoreSave(s: SavedGame): Boolean {
        val restored = Board()
        if (!restored.restoreFromFEN(s.fen)) return false
        board = restored
        myRed = s.myRed
        // 悔棋栈逐条校验（存档损坏时丢弃坏点），空栈兜底当前盘面
        decisionPoints.clear()
        decisionPoints.addAll(s.decisionPoints.filter { Board().restoreFromFEN(it) })
        if (decisionPoints.isEmpty()) decisionPoints.addLast(s.fen)
        trend.clear()
        trend.addAll(s.trend)
        conceptEvents.clear()
        conceptEvents.addAll(s.conceptEvents)
        lastEvalCp = s.lastEvalCp
        lastEvalMate = s.lastEvalMate
        lastMove = s.lastMoveUcci?.let { moveFromUcci(it, s.fen) }
        resultText = s.resultText
        // 叠加层与在途态一律不恢复：恢复点=干净决策点
        selected = null
        legalTargets = emptyList()
        previewMove = null
        ghostMove = null
        redArrow = null
        greenSolutions = emptyList()
        rejectedMove = null
        punishingMove = null
        correctionPvText = null
        correctionNotesText = null
        correctionThreat = null
        correctionPromise = null
        coachComment = null
        maxDecisionSeen = s.decisionSeenMax
        pendingEvalFen = null
        pendingGuidanceFen = null
        pendingSacrificeFen = null
        sacrificeContext = null
        evalRetries = 0
        sacrificeRetries = 0
        state = when {
            s.resultText != null -> {
                pendingReplyFen = null
                State.GAME_OVER
            }
            s.awaitingReply -> {
                pendingReplyFen = board.toFENString()
                engine.request(pendingReplyFen!!)
                State.WAITING_REPLY
            }
            else -> {
                pendingReplyFen = null
                // HUMAN_TURN 恒有"栈尾=盘面"决策点（存档异常时补一条，悔棋链不悬空）
                if (decisionPoints.lastOrNull() != s.fen) decisionPoints.addLast(s.fen)
                State.HUMAN_TURN
            }
        }
        listener.onRender()
        return true
    }

    // ==== 点选互动（恒映射逻辑盘面）====

    fun onCellTap(x: Int, y: Int) {
        if (state != State.HUMAN_TURN && state != State.CORRECTION) return
        val pos = Position(x, y)
        // 已选中时点合法落点 → 尝试走子
        if (selected != null && pos in legalTargets) {
            attemptMove(selected!!, pos)
            return
        }
        val piece = board.getPieceByPosition(x, y)
        if (Piece.isValid(piece) && Piece.isRed(piece) == myRed) {
            selected = pos
            legalTargets = Rule.PossibleToPositions(piece, x, y, board)
        } else {
            selected = null
            legalTargets = emptyList()
        }
        listener.onRender()
    }

    /** 我方着法入口（起点已由选中态保证是我方子） */
    private fun attemptMove(from: Position, to: Position) {
        val mv = Move(from, to)
        if (!Rule.isValidMove(mv, board)) return

        // 执迷判定（仅 CORRECTION 态、与被撤的那一着 from/to 全等）→ 直接放行，
        // 复用纠正期的评估分与缓存的红箭头应着（用户拍板口径）
        val rejected = rejectedMove
        val isStubborn = state == State.CORRECTION && rejected != null &&
            rejected.fromPosition == from && rejected.toPosition == to
        if (isStubborn) {
            selected = null
            legalTargets = emptyList()
            acceptHumanMove(mv, rejectedEvalCp, rejectedMate,
                engineReplyUcci = punishingMove?.getUCCIString())
            return
        }

        selected = null
        legalTargets = emptyList()
        // 旧纠正周期的叠加层随新评估一并清除（幽灵/红箭头/三解属于被取代的那一轮；
        // rejectedMove 同步清空——若新着也是坏棋，handleEvalDone 会挂新一轮纠正）
        ghostMove = null
        redArrow = null
        greenSolutions = emptyList()
        rejectedMove = null
        punishingMove = null
        correctionPvText = null
        correctionNotesText = null
        correctionThreat = null
        coachComment = null
        // 评估搜索打在 P'（走后对方行棋方）上：一次搜索两用（分值 + bestmove 回着）。
        // 盘面不改——"已落"由 previewMove 视觉承担
        val fenAfter = applyMoveToScratch(board, mv).toFENString()
        previewMove = mv
        state = State.EVALUATING
        pendingEvalFen = fenAfter
        evalRetries = 0
        engine.request(fenAfter)
        listener.onRender()
    }

    // ==== 引擎回调（AnalysisEngine.Listener）====

    override fun onEngineReady() {
        // 引擎回调在引擎线程：统一投递主线程执行（controller 单线程模型，免去共享
        // 字段 @Volatile 标记；测试注入同步 scheduler 则同线程直跑）
        scheduler.postDelayed({ listener.onEngineReady() }, 0)
    }

    override fun onSearchUpdate(result: AnalysisResult) {
        // 决策只认 bestmove（onSearchDone）；渐进 info 行对教学流程无意义
    }

    override fun onEngineError(message: String) {
        scheduler.postDelayed({ listener.onEngineError(message) }, 0)
    }

    override fun onSearchDone(result: AnalysisResult) {
        scheduler.postDelayed({ dispatchSearchDone(result) }, 0)
    }

    private fun dispatchSearchDone(result: AnalysisResult) {
        when {
            result.fen == pendingEvalFen && state == State.EVALUATING -> handleEvalDone(result)
            result.fen == pendingSacrificeFen && state == State.EVALUATING -> handleSacrificeReview(result)
            result.fen == pendingGuidanceFen && state == State.CORRECTION -> handleGuidanceDone(result)
            result.fen == pendingReplyFen && state == State.WAITING_REPLY -> handleReplyDone(result)
        }
    }

    /** 评估搜索收束：一次搜索两用（分值判定 + bestmove 即回着） */
    private fun handleEvalDone(result: AnalysisResult) {
        // 【雷区】interrupted 结果不得作为决策依据（被打断的浅结果深度不足）：
        // 学习模式无闪电打断，interrupted 只可能来自引擎管线失败——重发同 FEN
        val line = result.bestLine
        val mv = previewMove
        if (mv == null) {
            // 防御（state 守卫下理论不可达）：复位避免卡死在 EVALUATING
            pendingEvalFen = null
            state = State.HUMAN_TURN
            listener.onRender()
            return
        }
        if (result.interrupted || line == null || result.bestMove == null) {
            if (++evalRetries > 2) {
                // 引擎持续无应着：退回走子前状态，不吞掉用户那步棋的互动
                pendingEvalFen = null
                previewMove = null
                state = State.HUMAN_TURN
                listener.onEngineError("引擎评估失败，请重试")
                listener.onRender()
                return
            }
            engine.request(result.fen)
            return
        }

        val (ourCp, ourMate) = ourScoreOf(line)
        // 拦截口径=**胜率损失**（2026-11-22 用户拍板，温度 350 与皮卡鱼 z1 同源，
        // 见 WIN_TEMP_CP 注释）：本手胜率较基线下降 > GOOD_WIN_DROP 即坏棋。
        // 评估基准：纠正态=三解承诺（绿箭头最优着读数，见 SolutionPromise——
        // 纠正周期前的旧基线 lastEvalCp 是"纠正前世界"，拿它量更正着不公平，
        // 会把引擎自己推荐的浅绿箭头也误纠，2026-11-21 用户报告）；普通态=
        // 上一手放行评估。mate 哨兵钳制不进差分（沿用 GOOD_LOSS_CP 雷区口径）——
        // mate 分支保持结构化，胜率算术只管 cp 面。
        val promise = correctionPromise
        val baseline = (promise?.bestCp ?: (lastEvalCp ?: 0)).coerceIn(-MATE_CLAMP, MATE_CLAMP)
        val baselineMate = promise?.bestMate ?: lastEvalMate
        val baselineWr = winRateOf(baseline.toDouble())
        val isGood = when {
            ourMate != null && ourMate > 0 -> true
            // 纠正态：更正着 ∈ 三解 → 放行（绿箭头=引擎认可的候选，纠正自己
            // 推荐的着法=自相矛盾；浅绿第三解与最优的分差可能超线，但分差已
            // 如实显示在绿字行——玩家知情选择，不再拦）
            promise != null && promise.keys.any {
                it.first == (mv.fromPosition.x to mv.fromPosition.y) &&
                    it.second == (mv.toPosition.x to mv.toPosition.y)
            } -> true
            // 基线已处被杀局 → 放行一切：死局里无"损失"可言，唯一防着也常让
            // cp/mate 读数抖动，纠正只会骚扰（2026-11-21 用户报告"快被将死时
            // 准确步子被纠正"；必须先于下方送杀判定）
            baselineMate != null && baselineMate < 0 -> true
            // 基线我方杀局：mate 闪烁守卫——本手搜索可能暂时丢杀，只要没把局面
            // 让穿（ourCp ≥ −0.8 兵）一律放行；让穿（弃杀）即纠
            baselineMate != null && baselineMate > 0 -> ourCp >= -GOOD_LOSS_CP
            else -> {
                // 胜率曲线统一裁决（含送杀，无需特判）：ourMate<0 → 我方胜率归零，
                // 下降量=基线胜率——局面还活着（基线胜率 > 线）送杀照纠，濒死放行
                val ourWr = if (ourMate != null) 0.0 else winRateOf(ourCp.toDouble())
                baselineWr - ourWr <= GOOD_WIN_DROP
            }
        }
        if (isGood) {
            // 结构化评语（2026-11-20 提示重设计）：四档徽章（妙手/好棋/稳健/略亏）+
            // 损失数字 + 主句/次句素材分层，徽章常驻、文字按需（治"裸词套话"）。
            // 铁律沿用：每决策点只评一次（悔棋重走不重评）；首着无基线与 mate 分支
            // 不评；放行态不出威胁句（不预告对手着法——威胁句仅纠正态）。
            val boardAfter = applyMoveToScratch(board, mv)
            val depth = decisionPoints.size + 1
            coachComment = null
            // 评语条件：普通态要求有旧基线（lastEvalCp）；纠正态有三解承诺即可评
            //（首手坏棋的更正走也有可比基准）。mate 双 null 守卫照旧（死局不评）
            if ((lastEvalCp != null || promise != null) && depth > maxDecisionSeen &&
                ourMate == null && baselineMate == null
            ) {
                val loss = baseline - ourCp
                // 档位=胜率损失（与拦截同曲线，TIER_DROP_* 为阈值；徽章数字仍按
                // 兵数显示）。劣势局的好防守相对代价小 → 自动升档（"好棋/稳健"
                // 而非"略亏"，不惩罚防守；均势下与裸 cp 档位逐点等价）
                val winDrop = baselineWr - winRateOf(ourCp.toDouble())
                // 妙手档：胜率损失 ≤ 妙手线 且本手新形成捉双/牵制（主动战术成立才配"妙手"）
                val tactics = ConceptDiff.establishedTactics(
                    board, boardAfter, mv.fromPosition, mv.toPosition, myRed,
                )
                val tier = when {
                    winDrop <= TIER_DROP_BRILLIANT && tactics.isNotEmpty() -> CommentTier.BRILLIANT
                    winDrop <= TIER_DROP_GOOD -> CommentTier.GOOD
                    winDrop <= TIER_DROP_STEADY -> CommentTier.STEADY
                    else -> CommentTier.SLIGHT_LOSS
                }
                var heading: String? = null
                var detail: String? = null
                when (tier) {
                    CommentTier.BRILLIANT -> {
                        heading = tactics.firstOrNull()?.text
                        detail = ConceptDiff.improvements(board, boardAfter, myRed)
                            .map { it.text }.firstOrNull { it != heading }
                    }
                    CommentTier.GOOD, CommentTier.STEADY -> {
                        val accents = ConceptDiff.improvements(board, boardAfter, myRed).map { it.text }
                        heading = accents.firstOrNull()
                        detail = accents.getOrNull(1)
                    }
                    CommentTier.SLIGHT_LOSS -> {
                        // "皮卡鱼当时更看好 X"（2026-11-20 用户拍板解锁，仅略亏档）：
                        // 数据源=三解承诺缓存首位（决策点 MultiPV 最优，中文现成）——
                        // 仅纠正更正路径有此数据（普通路径无决策点搜索，诚实降级为
                        // 概念点缀）。既成事实句式（着法已走完）非"你若 X"预测应对；
                        // 试探循环已被"每决策点只评一次"结构性化解。更正着=三解首选
                        // 时仍略亏（深度口径差）→ 不披露，防自相矛盾文案。
                        val promiseNow = correctionPromise
                        val preferredChs = promiseNow?.bestChs
                        val preferredKey = promiseNow?.keys?.firstOrNull()
                        val isPreferredMove = preferredKey != null &&
                            preferredKey.first == (mv.fromPosition.x to mv.fromPosition.y) &&
                            preferredKey.second == (mv.toPosition.x to mv.toPosition.y)
                        if (preferredChs != null && preferredKey != null && !isPreferredMove) {
                            heading = "皮卡鱼当时更看好 $preferredChs"
                            detail = ConceptDiff.diff(board, boardAfter, myRed)
                                .firstOrNull()?.text
                        } else {
                            val accents = ConceptDiff.diff(board, boardAfter, myRed).map { it.text }
                            heading = accents.firstOrNull()
                            // top-1 子排名句（2026-11-28 J-A1 降级路径授权）：对方
                            // 最佳应着（PV 首手）的直接对象=损失排序载体；无可判定
                            // 载体（平淡应着）回落概念点缀，不硬凑
                            detail = lossCarrierName(boardAfter, line.pv, myRed)
                                ?.let { PhraseTemplates.lossCarrier(it) }
                                ?: accents.getOrNull(1)
                        }
                    }
                    // SACRIFICE 不在此生成（弃子档由 grantSacrifice 专属产出——
                    // 弃子豁免走不到本评语段：豁免时 isGood=false 短路进复核路径）；
                    // 分支仅为 when 穷尽性保留，heading/detail 保持 null
                    CommentTier.SACRIFICE -> Unit
                }
                coachComment = CoachComment(tier, loss, heading, detail)
                maxDecisionSeen = depth
            }
            // 优解放行：bestmove 即皮卡鱼应着（同一搜索），不再发请求
            acceptHumanMove(mv, ourCp, ourMate, engineReplyUcci = result.bestMove)
        } else {
            // 拦截候选：先给战术弃子一次复核机会（2026-11-23 用户拍板吸收皮卡鱼
            // 弃子评审链，见 trySacrificeReview）——复核在途或豁免放行时不进纠正
            // 周期；未触发复核才走普通坏棋（本手"已落"预览在复核期间保持）
            val boardAfter = applyMoveToScratch(board, mv)
            if (!trySacrificeReview(mv, ourCp, ourMate, baseline, result.bestMove, line.pv, boardAfter)) {
                // 坏棋：进入纠正周期（更正着仍坏=新纠正周期，旧三解承诺随之失效）
                beginRejectionFlow(mv, ourCp, ourMate, result.bestMove, line.pv, boardAfter)
            }
        }
    }

    /** 完整坏棋流程：清旧三解承诺 + 纠正素材缓存 + RED_WARNING 转场（到点转
     *  CORRECTION 重发三解搜索）。弃子复核放弃降级与本手坏棋共用 */
    private fun beginRejectionFlow(
        mv: Move,
        ourCp: Int,
        ourMate: Int?,
        bestMoveUcci: String?,
        pv: List<String>,
        boardAfter: Board,
    ) {
        correctionPromise = null
        stageRejection(mv, ourCp, ourMate, bestMoveUcci, pv, boardAfter)
        state = State.RED_WARNING
        scheduler.postDelayed({
            // 守卫：等待期内新局会把状态切走，此时过期不转
            if (state == State.RED_WARNING) enterCorrection()
        }, RED_WARNING_MS)
        listener.onRender()
    }

    /**
     * 弃子评审链（2026-11-23 用户拍板，皮卡鱼复盘弃子链 St 表的在线浅算版——
     * 学其"多条件 AND 验证门槛"思想，见专题报告 §2.4）：战术弃子（弃子攻杀/
     * 弃子换先）被胜率曲线判为拦截候选时，若本手是**送子形态**（车/马/炮主体
     * 走到无根位，兵卒送吃不算），先问引擎一次——引擎认可（复核首选或与最优
     * 差 ≤ [SACRIFICE_NEAR_BEST_CP]）即豁免放行并给"弃子"徽章；不认可照常纠正。
     *
     * 【口径对齐】①ourMate>0（弃子成杀）已在 isGood 首分支放行，先于本函数；
     * ②ourMate<0（送杀）不豁免——"活局送杀仍纠"口径保留（送杀且三解也不认可
     * → 照纠）；③濒死/被杀基线放行分支也先于本函数；④mate 哨兵不进差分：
     * 触发条件保证 ourMate=null 且基线 mate=null（else 分支），复核结果一侧
     * mate 非 null 时只认 keys 命中不做 cp 差分。
     *
     * 【纠正态零新请求】correctionPromise 非 null 时（纠正更正路径），同参数
     * MultiPV 搜索的结果已在承诺缓存里（keys/最优读数）——差分判定直接复用，
     * 不重复发请求；浅绿三解 keys 命中已在 isGood 分支放行，此处只兜"三解外
     * 但分值接近最优"的送子着（2026-11-21"非三解坏着仍纠"拍板收窄适用：仅
     * 弃子形态且差 ≤ 线才豁免，非送子形态差再小也照纠）。
     *
     * @return true=复核已发（在途）或已豁免放行（handleEvalDone 不再进坏棋分支）
     */
    private fun trySacrificeReview(
        mv: Move,
        ourCp: Int,
        ourMate: Int?,
        baseline: Int,
        bestMoveUcci: String?,
        pv: List<String>,
        boardAfter: Board,
    ): Boolean {
        if (ourMate != null) return false // 送杀不豁免；成杀已在首分支放行
        // 送子形态：本手落点子（我方车/马/炮主体——皮卡鱼 y_ 车马炮同级口径，
        // 价值锚马值；兵卒送吃是正常战术不评审）走后无根（被敌伪攻击且无己方防守）
        val moved = boardAfter.getPieceByPosition(mv.toPosition.x, mv.toPosition.y)
        if (!Piece.isValid(moved) || Piece.isRed(moved) != myRed ||
            ConceptRules.pieceValue(moved) < ConceptRules.pieceValue(Piece.WMA)
        ) return false
        if (!isTargetHanging(boardAfter, mv.toPosition, myRed)) return false

        val ctx = SacrificeContext(mv, ourCp, baseline, bestMoveUcci, pv)
        val promise = correctionPromise
        if (promise != null) {
            // 纠正态：三解承诺即同参数复核结果（零新请求，见上【纠正态零新请求】）
            if (promise.bestMate == null && promise.bestCp - ourCp <= SACRIFICE_NEAR_BEST_CP) {
                grantSacrifice(ctx)
                return true
            }
            return false
        }
        // 普通态：发一次 MultiPV 复核（P=我方决策点盘面，与本手评估同深度）
        sacrificeContext = ctx
        pendingSacrificeFen = board.toFENString()
        sacrificeRetries = 0
        engine.requestOneShotPv(pendingSacrificeFen!!, 3)
        return true
    }

    /** 弃子复核收束（dispatchSearchDone EVALUATING 分支）：豁免或照常纠正 */
    private fun handleSacrificeReview(result: AnalysisResult) {
        val ctx = sacrificeContext
        if (result.interrupted) {
            if (++sacrificeRetries > 2) {
                // 引擎持续无应答：放弃复核照常纠（诚实降级，不吞掉用户的棋）——
                // 复核从未收束、无三解数据 → 走完整坏棋流程（转纠正后重发三解搜索）
                pendingSacrificeFen = null
                sacrificeContext = null
                val ctx0 = ctx!!
                beginRejectionFlow(ctx0.mv, ctx0.ourCp, null, ctx0.bestMoveUcci, ctx0.pv,
                    applyMoveToScratch(board, ctx0.mv))
            } else {
                engine.requestOneShotPv(result.fen, 3)
            }
            return
        }
        pendingSacrificeFen = null
        sacrificeContext = null
        if (ctx == null) return // 防御（state 守卫下理论不可达）
        // 解析复核三解（与纠正态三解同口径；结果同时充当拒绝路径的绿箭头）
        val solutions = parseSolutions(result)
        greenSolutions = solutions
        storePromise(solutions)
        val myKey = (ctx.mv.fromPosition.x to ctx.mv.fromPosition.y) to
            (ctx.mv.toPosition.x to ctx.mv.toPosition.y)
        val best = solutions.firstOrNull()
        val granted = solutions.any {
            (it.move.fromPosition.x to it.move.fromPosition.y) to
                (it.move.toPosition.x to it.move.toPosition.y) == myKey
        } || (best != null && best.ourMate == null && best.ourCp - ctx.ourCp <= SACRIFICE_NEAR_BEST_CP)
        if (granted) grantSacrifice(ctx) else rejectFromReview(ctx)
    }

    /** 弃子评审豁免：放行 + "弃子"徽章（heading=本手新成立战术，无则徽章独立成立） */
    private fun grantSacrifice(ctx: SacrificeContext) {
        val depth = decisionPoints.size + 1
        if (depth > maxDecisionSeen) {
            val boardAfter = applyMoveToScratch(board, ctx.mv)
            val tactics = ConceptDiff.establishedTactics(
                board, boardAfter, ctx.mv.fromPosition, ctx.mv.toPosition, myRed,
            )
            coachComment = CoachComment(
                CommentTier.SACRIFICE, (ctx.baseline - ctx.ourCp).coerceAtLeast(0),
                tactics.firstOrNull()?.text, null,
            )
            maxDecisionSeen = depth
        }
        // 豁免放行：复核搜索打在 P（我方行棋）上，bestMove 是我方最优着而非皮卡鱼
        // 应着——回着走 acceptHumanMove 的 null 兜底（WAITING_REPLY 正常搜 P′）
        acceptHumanMove(ctx.mv, ctx.ourCp, null, engineReplyUcci = null)
    }

    /** 弃子复核拒绝：照常纠正，但三解/承诺已由复核结果就位（不再重发搜索）——
     *  直接进 CORRECTION（红箭头+绿箭头同屏，跳过 RED_WARNING 转场） */
    private fun rejectFromReview(ctx: SacrificeContext) {
        val boardAfter = applyMoveToScratch(board, ctx.mv)
        stageRejection(ctx.mv, ctx.ourCp, null, ctx.bestMoveUcci, ctx.pv, boardAfter)
        previewMove = null
        ghostMove = rejectedMove
        state = State.CORRECTION
        pendingGuidanceFen = null
        listener.onRender()
    }

    /** 坏棋缓存与纠正卡素材（红箭头/变着链/威胁句/概念差量；state 转场在调用方） */
    private fun stageRejection(
        mv: Move,
        ourCp: Int,
        ourMate: Int?,
        bestMoveUcci: String?,
        pv: List<String>,
        boardAfter: Board,
    ) {
        rejectedMove = mv
        rejectedEvalCp = ourCp
        rejectedMate = ourMate
        punishingMove = bestMoveUcci?.let { moveFromUcci(it, boardAfter.toFENString()) }
        // E1 变着链：评估线 PV 的中文翻译（引擎自己的思路；解析失败/空链不显示）
        correctionPvText = translatePvChain(pv, boardAfter.toFENString())
        // 威胁句（2026-11-20）：PV 首手（引擎应着）的吃子/将军事实语义，纠正卡主句素材
        correctionThreat = threatPhrase(boardAfter, pv, myRed)
        // E2 概念差量：P（走前权威盘面）→ P′（走后对方行棋），新增概念状态即
        // "走后状态"素材；实测分差并列（句式铁律=状态+分差并列，只述不因果）
        val noteTexts = ConceptDiff.diff(board, boardAfter, myRed).map { it.text }
        correctionNotesText = if (noteTexts.isEmpty()) null
        else "走后：" + noteTexts.joinToString("；") +
            " · 实测 " + formatScoreCp(ourCp, ourMate)
        pendingEvalFen = null
        redArrow = punishingMove
    }

    /** RED_WARNING → CORRECTION：撤"已落"预览（M 从未落盘，清预览即回逻辑盘面），
     *  改挂幽灵标记并发起三解搜索 */
    private fun enterCorrection() {
        previewMove = null
        ghostMove = rejectedMove
        state = State.CORRECTION
        pendingGuidanceFen = board.toFENString()
        engine.requestOneShotPv(pendingGuidanceFen!!, 3)
        listener.onRender()
    }

    /** 三解搜索收束：绿箭头 + 分文案 */
    private fun handleGuidanceDone(result: AnalysisResult) {
        if (result.interrupted) {
            engine.requestOneShotPv(result.fen, 3)
            return
        }
        pendingGuidanceFen = null
        greenSolutions = parseSolutions(result)
        // 三解承诺缓存（放行判定基线 + "当时更看好"素材，见 SolutionPromise 注释）
        storePromise(greenSolutions)
        listener.onRender()
    }

    /** MultiPV 结果 → 三解列表（纠正态绿箭头与弃子复核共用同一解析口径） */
    private fun parseSolutions(result: AnalysisResult): List<GreenSolution> =
        result.lines.take(3).mapNotNull { line ->
            val ucci = line.pv.firstOrNull() ?: return@mapNotNull null
            val mv = moveFromUcci(ucci, result.fen) ?: return@mapNotNull null
            // 中文描述按逻辑盘面 P 生成（三解是 P 的候选）
            val chs = Move(mv.fromPosition, mv.toPosition, board).getChsString()
            val (cp, mate) = ourScoreOf(line)
            GreenSolution(mv, chs, formatScoreCp(cp, mate), cp, mate)
        }

    /** 三解承诺缓存建立（放行判定基线 + "当时更看好"素材，见 SolutionPromise 注释） */
    private fun storePromise(solutions: List<GreenSolution>) {
        solutions.firstOrNull()?.let { first ->
            correctionPromise = SolutionPromise(
                keys = solutions.map { s ->
                    (s.move.fromPosition.x to s.move.fromPosition.y) to
                        (s.move.toPosition.x to s.move.toPosition.y)
                },
                bestCp = first.ourCp,
                bestMate = first.ourMate,
                bestChs = first.chsText,
            )
        }
    }

    /** 执迷放行的兜底回着（缓存 R 缺失时正常搜 P'）；回着搜索的分数同时充当
     *  下一手判定的基线（执黑首着的基线即来自引擎开局搜索，见 handleEvalDone） */
    private fun handleReplyDone(result: AnalysisResult) {
        pendingReplyFen = null
        val ucci = result.bestMove
        if (result.interrupted || ucci == null) {
            engine.request(result.fen)
            return
        }
        // 基线回填：mate 必须与 cp 成对保留（不加走势点，走势仅随放行的我方着法
        // 推进）。【雷区】只写 cp 不写 mate 会重演哨兵毒化——回着线上 mate=±2 时
        // lastEvalCp=±10000，下一手判定被钳到 ±1500 基线：我方杀局基线下几乎
        // 任何普通棋都误判纠正（2026-11-10 折线/基线审计发现的真 bug）
        result.bestLine?.let {
            val (cp, mate) = ourScoreOf(it)
            lastEvalCp = cp
            lastEvalMate = mate
        }
        applyEngineReply(ucci)
    }

    // ==== 落盘与终局 ====

    /**
     * 放行我方着法：落盘 + 记走势 + 判对方是否已无着可走（将杀/困毙=我方直接胜，
     * 无需回着）；否则应用回着（同一评估搜索的 bestmove / 执迷缓存的 R）。
     * @param engineReplyUcci 回着 UCCI；null = 回着需另发搜索（执迷缓存缺失兜底）
     */
    private fun acceptHumanMove(mv: Move, ourCp: Int, ourMate: Int?, engineReplyUcci: String?) {
        val captured = board.getPieceByPosition(mv.toPosition.x, mv.toPosition.y)
        board = applyMoveToScratch(board, mv)
        lastEvalCp = ourCp
        lastEvalMate = ourMate
        trend.add(ourCp)
        // E4 事实级事件（我方着即成事实，挂本手走势点）：悬挂出现=落点子无根
        //（警示优先）；否则本手吃对方子=得子（与丢子红点对称）。对方回着的丢子/
        // 被将军事件同下标覆盖（更重事实优先），其余场景保留本手事件
        recordMyMoveEvents(mv, captured)
        lastMove = mv
        previewMove = null
        ghostMove = null
        redArrow = null
        greenSolutions = emptyList()
        rejectedMove = null
        punishingMove = null
        correctionPvText = null
        correctionNotesText = null
        correctionThreat = null
        // 评语已生成（三解首选素材已消费）——缓存窗口就此关闭
        correctionPromise = null

        // 我方一着将杀/困毙对方 → 直接终局（引擎无应着）
        if (!Rule.hasLegalMove(!myRed, board)) {
            endGame(iWon = true)
            return
        }

        if (engineReplyUcci != null) {
            applyEngineReply(engineReplyUcci)
        } else {
            // 执迷缓存缺失兜底：正常搜 P' 取回着
            val fenAfter = board.toFENString()
            pendingReplyFen = fenAfter
            state = State.WAITING_REPLY
            engine.request(fenAfter)
            listener.onRender()
        }
    }

    /** 应用皮卡鱼回着并切回我方回合（终局判定：我方无着可走=皮卡鱼胜） */
    private fun applyEngineReply(ucci: String) {
        // bestmove (none) = 行棋方无着可走（正常路径已被 hasLegalMove 预检拦截，
        // 此处为防御性兜底）：按困毙/将杀语义判我方胜
        if (ucci == "(none)") {
            endGame(iWon = true)
            return
        }
        val reply = moveFromUcci(ucci, board.toFENString()) ?: run {
            engineReplyRejected()
            return
        }
        val movedPiece = board.getPieceByPosition(reply.fromPosition)
        if (!Rule.isValidMove(reply, board) || !Piece.isValid(movedPiece) ||
            Piece.isRed(movedPiece) == myRed
        ) {
            engineReplyRejected()
            return
        }
        val ourValueBefore = myPieceValueSum(board)
        board = applyMoveToScratch(board, reply)
        lastMove = reply
        // E4 事实级概念事件：挂到刚记的走势点（trend 在 acceptHumanMove 已追加；
        // 恢复路径 awaitingReply 的补发回着同样落在末点，语义一致）
        recordConceptEvent(ourValueBefore)
        if (!Rule.hasLegalMove(myRed, board)) {
            endGame(iWon = false)
            return
        }
        state = State.HUMAN_TURN
        decisionPoints.addLast(board.toFENString())
        listener.onRender()
    }

    /** 引擎回着非法/不可解析（正常 bestmove 恒合法，属引擎异常）：如实上报，我方照常行棋 */
    private fun engineReplyRejected() {
        state = State.HUMAN_TURN
        decisionPoints.addLast(board.toFENString())
        listener.onEngineError("引擎回着异常，已跳过该手")
        listener.onRender()
    }    private fun endGame(iWon: Boolean) {
        pendingEvalFen = null
        pendingGuidanceFen = null
        pendingReplyFen = null
        selected = null
        legalTargets = emptyList()
        previewMove = null
        ghostMove = null
        redArrow = null
        greenSolutions = emptyList()
        // 困毙=未被将军但无着可走，同样判负（Rule.hasLegalMove 已含该语义）
        val loserRed = if (iWon) !myRed else myRed
        val inDanger = kingInDanger(loserRed)
        resultText = if (iWon) {
            if (inDanger) "我方获胜 · 将杀" else "我方获胜 · 对方困毙"
        } else {
            if (inDanger) "皮卡鱼获胜 · 我方被将杀" else "皮卡鱼获胜 · 我方困毙"
        }
        state = State.GAME_OVER
        listener.onRender()
    }

    /** 输掉一方的将帅是否正被攻击（区分将杀/困毙） */
    private fun kingInDanger(loserRed: Boolean): Boolean {
        val king = if (loserRed) Piece.WSHUAI else Piece.BJIANG
        val pos = Rule.findJiangShuaiPos(king, board) ?: return false
        return Rule.isJiangShuaiInDanger(king, pos, board)
    }

    // ==== E4 走势概念事件（仅事实级：丢子/被将军）====

    /**
     * 事实级概念事件检测（回着落盘后调用）：丢子=回着后我方教学价值和下降
     * （快照 pieceValue 口径，纯棋规事实）；被将军=回着后我方正被照将。
     * 同手双事实取丢子优先（更重）；同下标重挂以前写覆盖（回滚后同位重记）。
     */
    private fun recordConceptEvent(valueBefore: Int) {
        val index = trend.size - 1
        if (index < 0) return // 防御：事件只随放行的我方着推进（无走势点不挂）
        val kind = when {
            myPieceValueSum(board) < valueBefore -> EVENT_PIECE_LOST
            ConceptRules.inCheck(board, myRed) -> EVENT_IN_CHECK
            else -> return
        }
        conceptEvents.removeAll { it.first == index }
        conceptEvents.add(index to kind)
    }

    /** 我方子力教学价值和（快照 pieceValue 口径，E4 丢子判定用） */
    private fun myPieceValueSum(b: Board): Int {
        var n = 0
        for (y in 0..9) for (x in 0..8) {
            val p = b.getPieceByPosition(x, y)
            if (Piece.isValid(p) && Piece.isRed(p) == myRed) n += ConceptRules.pieceValue(p)
        }
        return n
    }

    /**
     * 我方着的事实级事件（2026-11-23 E4 扩容，挂刚记的走势点）：悬挂出现=落点
     * 子无根（快照 hangingSquares 单点口径，与弃子评审送子形态同款——悬挂族
     * PASS 的趋势标注承载）；否则本手吃对方子=得子。同手"我方事件+回着事件"
     * 冲突由覆盖语义裁决：[recordConceptEvent] 丢子/被将军（更重事实）覆盖，
     * 其余（平淡回着）保留我方事件。
     */
    private fun recordMyMoveEvents(mv: Move, capturedPiece: Int) {
        val index = trend.size - 1
        if (index < 0) return // 防御：事件只随放行的我方着推进
        val kind = when {
            isTargetHanging(board, mv.toPosition, myRed) -> EVENT_HANGING
            Piece.isValid(capturedPiece) && Piece.isRed(capturedPiece) != myRed -> EVENT_GAIN
            else -> return
        }
        conceptEvents.removeAll { it.first == index }
        conceptEvents.add(index to kind)
    }

    // ==== 悔棋 / 帮助方法 ====

    fun undo() {
        when (state) {
            State.CORRECTION -> {
                // 退出纠正：清幽灵/箭头，回到该决策点（盘面从未变，无需恢复）
                ghostMove = null
                redArrow = null
                greenSolutions = emptyList()
                rejectedMove = null
                punishingMove = null
                correctionPvText = null
                correctionNotesText = null
                correctionThreat = null
                correctionPromise = null
                pendingGuidanceFen = null
                selected = null
                legalTargets = emptyList()
                state = State.HUMAN_TURN
                listener.onRender()
            }
            State.HUMAN_TURN -> {
                // 撤 2 层（皮卡鱼回着 + 我方着）回到上一决策点。
                // 【近似】lastEvalCp 取回撤后的走势末点（上一手放行时的评估），而非
                // 该决策点当时的回着搜索基线——差一个回着效应（tempo 级 ≤0.3 兵），
                // 在 80cp 容差内可忽略；精确基线需为决策点栈并行存基线，不值当
                if (decisionPoints.size < 2) return
                decisionPoints.removeLast()
                board = Board().apply { restoreFromFEN(decisionPoints.last()) }
                trend.removeLastOrNull()
                // 概念事件与走势平行回滚（被撤下标的事件随之移除）
                conceptEvents.removeAll { it.first >= trend.size }
                lastEvalCp = trend.lastOrNull()
                lastEvalMate = null
                lastMove = null
                selected = null
                legalTargets = emptyList()
                // 被撤那手的评语随之失效（maxDecisionSeen 不回退——重走不重评）
                coachComment = null
                listener.onRender()
            }
            else -> Unit // 转场态（EVALUATING/RED_WARNING/WAITING_REPLY/GAME_OVER）不响应
        }
    }

    /** P 盘面套用着法返回新 Board（copy-on-write：原盘面不动，历史/引擎回看安全） */
    private fun applyMoveToScratch(src: Board, mv: Move): Board {
        val scratch = Board(src)
        val piece = scratch.getPieceByPosition(mv.fromPosition)
        scratch.setPieceByPosition(mv.fromPosition, Piece.EMPTY)
        scratch.setPieceByPosition(mv.toPosition, piece)
        scratch.bRedGo = !src.bRedGo
        return scratch
    }

    /** UCCI → Move（挂上 fen 对应盘面，供 getChsString 中文描述），非法返回 null */
    private fun moveFromUcci(ucci: String, fen: String): Move? {
        val scratch = Board().apply { restoreFromFEN(fen) }
        val mv = Move(Position(0, 0), Position(0, 0), scratch)
        if (!mv.fromUCCIString(ucci)) return null
        return mv
    }

    /**
     * 皮卡鱼变着链中文翻译（E1，只翻译不发明）：评估线 PV 逐手套到 P'（走后对方
     * 行棋）的演进盘面上生成中文着法序列，截断到 [PV_TEXT_MAX] 手。空链、FEN 非法
     * 或任一手解析失败 → null（不显示，绝不发明文案）。
     */
    private fun translatePvChain(pv: List<String>, fenAfter: String): String? {
        if (pv.isEmpty()) return null
        var b = Board().apply { if (!restoreFromFEN(fenAfter)) return null }
        val parts = mutableListOf<String>()
        for (ucci in pv.take(PV_TEXT_MAX)) {
            val parsed = moveFromUcci(ucci, b.toFENString()) ?: return null
            // 起点必须有子（解析只查坐标越界，防 PV 垃圾数据渲染成"未知动作"）
            if (!Piece.isValid(b.getPieceByPosition(parsed.fromPosition))) return null
            parts.add(Move(parsed.fromPosition, parsed.toPosition, b).getChsString())
            b = applyMoveToScratch(b, parsed)
        }
        if (parts.isEmpty()) return null
        val ellipsis = if (pv.size > PV_TEXT_MAX) " …" else ""
        return "皮卡鱼接下来：" + parts.joinToString(" → ") + ellipsis
    }

    /**
     * 威胁句翻译（2026-11-30 单源提取至 ThreatNarrative，见招拆招教练窗复用）：
     * 原实现整体迁移（M7/M8/J-Q7/炮形专名等授权分支注释随迁），subject 保持
     * 默认"皮卡鱼"——学习模式文案逐字不变，既有威胁句测试即重构保护。
     */
    private fun threatPhrase(boardAfter: Board, pv: List<String>, myRed: Boolean): String? =
        ThreatNarrative.threat(boardAfter, pv, myRed)

    /** 目标位是否无根（被敌伪攻击 ≥1 且无己方伪防守——快照 hangingSquares 的
     *  单点口径，攻击者与被攻击子异色=敌攻） */
    private fun isTargetHanging(b: Board, pos: Position, myRed: Boolean): Boolean {
        var attackedByEnemy = false
        var defendedByOwn = false
        for (y in 0..9) for (x in 0..8) {
            val p = b.getPieceByPosition(x, y)
            if (!Piece.isValid(p)) continue
            val red = Piece.isRed(p)
            for (t in ConceptRules.pseudoAttackSquares(b, x, y)) {
                if (t.x == pos.x && t.y == pos.y) {
                    if (red != myRed) attackedByEnemy = true else defendedByOwn = true
                }
            }
        }
        return attackedByEnemy && !defendedByOwn
    }

    /** top-1 损失载体（2026-11-28 J-A1 降级路径授权，零新请求）：对方最佳应着
     *  （PV 首手）吃掉或瞄准的我方子——授权语义="该着损失主要来自 X 子"是**排序
     *  语义**（top-1=最大单点载体，实际语义"该着后 X 子处境恶化最多"），无 N cp
     *  量级无百分比；平淡应着无可判定载体返回 null 不硬凑。适用域=损失 ≥30cp
     *  着法（研究侧量值化建议）——略亏档 45cp+ 天然满足 */
    private fun lossCarrierName(boardAfter: Board, pv: List<String>, myRed: Boolean): String? {
        val ucci = pv.firstOrNull() ?: return null
        val parsed = moveFromUcci(ucci, boardAfter.toFENString()) ?: return null
        // 吃子型载体：对方应着落点本有我方子
        val target = boardAfter.getPieceByPosition(parsed.toPosition)
        if (Piece.isValid(target) && Piece.isRed(target) == myRed) {
            return Piece.pieceNameMap[target]?.toString()
        }
        // 威胁型载体：落点子攻击的首个我方高价值子（≥马，isForkTarget 同值阈值）
        val aim = ConceptRules.attackTargets(
            boardAfter, parsed.toPosition.x, parsed.toPosition.y,
        ).firstOrNull { t ->
            val q = boardAfter.getPieceByPosition(t.x, t.y)
            Piece.isValid(q) && Piece.isRed(q) == myRed &&
                ConceptRules.pieceValue(q) >= ConceptRules.pieceValue(Piece.WMA)
        } ?: return null
        return Piece.pieceNameMap[boardAfter.getPieceByPosition(aim.x, aim.y)]?.toString()
    }

    /** 引擎行分数（红方视角）→ 我方视角：(cp 哨兵口径, 我方 mate 步数或 null)。
     *  mate>0=红将杀：我方红为胜、我方黑为败；cp 按 myRed 换算（黑方执方时取反） */
    private fun ourScoreOf(line: AnalysisLine): Pair<Int, Int?> {
        val m = line.mateIn
        if (m != null) {
            val ours = if (myRed) m else -m
            return (if (ours > 0) MATE_CP else -MATE_CP) to ours
        }
        val cp = if (myRed) line.redScoreCp else -line.redScoreCp
        return cp to null
    }

    /** 我方视角分文案（mate 用 M 格式，cp 用 ± 兵） */
    private fun formatScoreCp(cp: Int, mate: Int?): String {
        if (mate != null) return if (mate > 0) "M$mate" else "-M${-mate}"
        return if (cp >= 0) "+%.2f".format(cp / 100.0) else "%.2f".format(cp / 100.0)
    }
}
