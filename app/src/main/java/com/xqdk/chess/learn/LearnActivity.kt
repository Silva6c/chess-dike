/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess.learn

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.xqdk.chess.R
import com.xqdk.chess.assist.AssistConfig
import com.xqdk.chess.assist.ScreenAssistService
import com.xqdk.chess.guide.GuideHost

/**
 * 学习模式页（2026-11-09 用户拍板）：应用内棋盘 · 皮卡鱼人机对弈 + 走子纠正教学。
 * 只提供：悔棋 / 新局 / 走势曲线 / 执红黑；唯一"建议"是走坏棋后的自动纠正
 * （幽灵棋子 + 三绿箭头），不提供其他任何功能。
 *
 * 线程模型：controller 的引擎回调统一投递主线程（LearnGameController.Scheduler），
 * 本页所有渲染与按钮均在主线程；引擎实例在本页 onDestroy 时 shutdown（互斥纪律）。
 * 对局进度持久化：onPause 快照落盘（learn_game prefs）、onCreate 有档即恢复——
 * 退出重进不清局面（2026-11-10 用户反馈修复）。
 *
 * 双引擎互斥（用户拍板）：进本页即绑定连线服务，onServiceConnected 时若识别仍在
 * 录屏会话中则 stopGuidance()——省一份 256MB Hash + NNUE 的双进程并发。
 */
class LearnActivity : AppCompatActivity() {

    private lateinit var controller: LearnGameController
    private lateinit var engine: PikafishLearnEngine

    private lateinit var boardView: LearnBoardView
    private lateinit var tvState: TextView
    private lateinit var tvScore: TextView
    private lateinit var coachCard: android.view.View
    private lateinit var tvCoachBadge: TextView
    private lateinit var tvCoachMain: TextView
    private lateinit var tvSolutions: TextView
    private lateinit var tvPv: TextView
    private lateinit var tvGuide: TextView
    private lateinit var tvResult: TextView
    private lateinit var trendView: TrendChartView
    private lateinit var btnNewGame: Button
    private lateinit var btnUndo: Button
    private lateinit var btnSide: Button
    private lateinit var btnStrength: Button

    /** 对手强度三档（2026-11-23 用户拍板"加难度，原创设计不抄皮卡鱼"——档位命名
     *  与 Skill Level 值为产品自定教学语义，仅模仿"教练按学生水平下"思想；实战=
     *  引擎默认全力，热身/对练走 UCI Skill Level 降档，评估分值不受影响。
     *  同日真机反馈"皮卡鱼仍然很强"二次调低：皮卡鱼 NNUE 底子远强于传统引擎，
     *  skill 2/8 对业余仍过强 → 热身降到最低档 0（高频送子）、对练降到 4） */
    private val skillLevels = listOf(
        Triple("热身", 0, "warm"),
        Triple("对练", 4, "sparring"),
        Triple("实战", null, "full"),
    )

    private val mainHandler = Handler(Looper.getMainLooper())

    /** 对局进度存档（独立 prefs 文件：会话数据，不混入 AssistConfig 配置面） */
    private val learnPrefs by lazy {
        getSharedPreferences("learn_game", Context.MODE_PRIVATE)
    }

    // ==== 双引擎互斥：绑定连线服务并停止识别 ====
    private var assistBound = false
    private val assistConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = binder as? ScreenAssistService.CastBinder
            assistBound = true
            // 仅录屏会话中才需要停（bind-only 空转时服务无会话，stopGuidance 虽幂等
            // 但会 stopSelf 空耗一次服务生命周期）
            if (svc?.service()?.isCapturing() == true) svc.service().stopGuidance()
        }

        override fun onServiceDisconnected(name: ComponentName?) = Unit
    }

    /** controller 渲染事件 → 拉取快照整页刷新 */
    private val renderer = object : LearnGameController.Listener {
        override fun onRender() {
            // controller 已保证全部回调在主线程（Scheduler 投递），此处直渲染
            render()
        }

        override fun onEngineReady() {
            render()
        }

        override fun onEngineError(message: String) {
            Toast.makeText(this@LearnActivity, message, Toast.LENGTH_SHORT).show()
            render()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_learn)

        boardView = findViewById(R.id.learn_board)
        tvState = findViewById(R.id.tv_learn_state)
        tvScore = findViewById(R.id.tv_learn_score)
        coachCard = findViewById(R.id.coach_card)
        tvCoachBadge = findViewById(R.id.tv_coach_badge)
        tvCoachMain = findViewById(R.id.tv_coach_main)
        tvSolutions = findViewById(R.id.tv_solutions)
        tvPv = findViewById(R.id.tv_pv)
        tvGuide = findViewById(R.id.tv_guide)
        tvResult = findViewById(R.id.tv_result)
        trendView = findViewById(R.id.trend_chart)
        btnNewGame = findViewById(R.id.btn_new_game)
        btnUndo = findViewById(R.id.btn_undo)
        btnSide = findViewById(R.id.btn_side)
        btnStrength = findViewById(R.id.btn_strength)

        val config = AssistConfig(this)
        engine = PikafishLearnEngine(applicationContext)
        controller = LearnGameController(
            engine = engine,
            scheduler = { r, delayMs -> mainHandler.postDelayed(r, delayMs) },
            listener = renderer,
        )
        engine.setListener(controller)
        engine.start()
        // 有进度存档则恢复（退出重进不清局面）；无存档/存档损坏→按执方开新局。
        // 对手强度档统一按 config 回放（档位=会话配置非对局属性，切档必开新局）
        val saved = loadSavedGame()
        if (saved == null || !controller.restoreSave(saved)) {
            controller.startNewGame(config.learnSide != "black")
        }
        controller.setOpponentSkill(skillFor(config.learnSkill))

        boardView.onCellTap = { x, y -> controller.onCellTap(x, y) }

        btnNewGame.setOnClickListener {
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("开新局")
                .setMessage("当前对局将丢弃并重新开始，确定？")
                .setPositiveButton("开新局") { _, _ -> controller.startNewGame(controller.myRed) }
                .setNegativeButton("取消", null)
                .show()
        }
        btnUndo.setOnClickListener { controller.undo() }
        btnSide.setOnClickListener {
            val nextRed = !controller.myRed
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("切换执方")
                .setMessage("切换为执${if (nextRed) "红" else "黑"}方将开新局，确定？")
                .setPositiveButton("切换并开新局") { _, _ ->
                    config.learnSide = if (nextRed) "red" else "black"
                    controller.startNewGame(nextRed)
                }
                .setNegativeButton("取消", null)
                .show()
        }
        btnStrength.setOnClickListener {
            val nextIdx = (skillLevelIndex(config.learnSkill) + 1) % skillLevels.size
            val (name, skill, key) = skillLevels[nextIdx]
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("切换对手强度")
                .setMessage("切换为${name}档（皮卡鱼按该强度回着）将开新局，确定？")
                .setPositiveButton("切换并开新局") { _, _ ->
                    config.learnSkill = key
                    controller.setOpponentSkill(skill)
                    controller.startNewGame(controller.myRed)
                }
                .setNegativeButton("取消", null)
                .show()
        }

        // 双引擎互斥：进学习模式自动停识别（用户拍板）
        val intent = Intent(this, ScreenAssistService::class.java)
        assistBound = bindService(intent, assistConnection, Context.BIND_AUTO_CREATE)
    }

    override fun onResume() {
        super.onResume()
        // 新手引导进行中才挂蒙层，否则零开销（见 GuideHost）
        GuideHost.attach(this)
    }

    override fun onPause() {
        // 蒙层只跟当前页：离开即卸，回到任一页面时续接
        GuideHost.detach(this)
        super.onPause()
        // 退出即存档（返回/切后台/页面被杀都安全）：captureSave 任意状态可捕捉，
        // 开新局后存的是新局快照，无需显式清理旧档
        saveGameSnapshot(controller.captureSave())
    }

    override fun onDestroy() {
        if (assistBound) unbindService(assistConnection)
        engine.shutdown()
        super.onDestroy()
    }

    // ==== 对局进度持久化（独立 prefs：对局是会话数据，不混入 AssistConfig 配置面）====

    private fun saveGameSnapshot(s: LearnGameController.SavedGame) {
        learnPrefs.edit()
            .putString(KEY_SAVE_FEN, s.fen)
            .putBoolean(KEY_SAVE_MY_RED, s.myRed)
            .putString(KEY_SAVE_DECISIONS, s.decisionPoints.joinToString("\n"))
            .putString(KEY_SAVE_TREND, s.trend.joinToString(","))
            .putInt(KEY_SAVE_LAST_CP, s.lastEvalCp ?: Int.MIN_VALUE)
            .putInt(KEY_SAVE_LAST_MATE, s.lastEvalMate ?: 0)
            .putString(KEY_SAVE_LAST_MOVE, s.lastMoveUcci ?: "")
            .putBoolean(KEY_SAVE_AWAITING, s.awaitingReply)
            .putString(KEY_SAVE_RESULT, s.resultText ?: "")
            .putInt(KEY_SAVE_SEEN, s.decisionSeenMax)
            .putString(KEY_SAVE_EVENTS, s.conceptEvents.joinToString(",") { "${it.first}:${it.second}" })
            .apply()
    }

    /** 读存档；无档或字段损坏（如走势串混入非数字）返回 null 按无存档开新局 */
    private fun loadSavedGame(): LearnGameController.SavedGame? {
        val fen = learnPrefs.getString(KEY_SAVE_FEN, null) ?: return null
        return try {
            LearnGameController.SavedGame(
                fen = fen,
                myRed = learnPrefs.getBoolean(KEY_SAVE_MY_RED, true),
                decisionPoints = (learnPrefs.getString(KEY_SAVE_DECISIONS, "") ?: "")
                    .split('\n').filter { it.isNotBlank() },
                trend = (learnPrefs.getString(KEY_SAVE_TREND, "") ?: "")
                    .split(',').filter { it.isNotBlank() }.map { it.toInt() },
                lastEvalCp = learnPrefs.getInt(KEY_SAVE_LAST_CP, Int.MIN_VALUE)
                    .takeIf { it != Int.MIN_VALUE },
                lastEvalMate = learnPrefs.getInt(KEY_SAVE_LAST_MATE, 0).takeIf { it != 0 },
                lastMoveUcci = learnPrefs.getString(KEY_SAVE_LAST_MOVE, "")
                    ?.takeIf { it.isNotBlank() },
                awaitingReply = learnPrefs.getBoolean(KEY_SAVE_AWAITING, false),
                resultText = learnPrefs.getString(KEY_SAVE_RESULT, "")
                    ?.takeIf { it.isNotBlank() },
                decisionSeenMax = learnPrefs.getInt(KEY_SAVE_SEEN, 0),
                conceptEvents = (learnPrefs.getString(KEY_SAVE_EVENTS, "") ?: "")
                    .split(',').filter { it.contains(':') }.mapNotNull { pair ->
                        val p = pair.split(':')
                        p[0].toIntOrNull()?.let { i -> p[1].toIntOrNull()?.let { k -> i to k } }
                    },
            )
        } catch (_: Exception) {
            null
        }
    }

    /** 档 key → Skill Level 值（未知 key 兜底实战全力） */
    private fun skillFor(key: String): Int? =
        skillLevels.firstOrNull { it.third == key }?.second

    /** 当前档下标（芯片循环切换用） */
    private fun skillLevelIndex(key: String): Int =
        skillLevels.indexOfFirst { it.third == key }.takeIf { it >= 0 } ?: (skillLevels.size - 1)

    companion object {
        // 对局进度存档键（learn_game prefs）：lastEvalCp 哨兵 MIN_VALUE=null；
        // mateIn 恒 |m|≥1，0 即 null；UCCI/终局文案空串即 null
        private const val KEY_SAVE_FEN = "save_fen"
        private const val KEY_SAVE_MY_RED = "save_my_red"
        private const val KEY_SAVE_DECISIONS = "save_decisions"
        private const val KEY_SAVE_TREND = "save_trend"
        private const val KEY_SAVE_LAST_CP = "save_last_cp"
        private const val KEY_SAVE_LAST_MATE = "save_last_mate"
        private const val KEY_SAVE_LAST_MOVE = "save_last_move"
        private const val KEY_SAVE_AWAITING = "save_awaiting"
        private const val KEY_SAVE_RESULT = "save_result"
        private const val KEY_SAVE_SEEN = "save_seen_max"
        private const val KEY_SAVE_EVENTS = "save_events"
    }

    /** 拉取 controller 快照整页刷新（controller 已保证主线程调用） */
    private fun render() {
        boardView.pieces = controller.piecesArray()
        boardView.flipped = !controller.myRed
        boardView.previewMove = controller.previewMove
        boardView.ghostMove = controller.ghostMove
        boardView.redArrow = controller.redArrow
        boardView.redArrowDim = controller.state == LearnGameController.State.CORRECTION
        boardView.greenArrows = controller.greenSolutions.map { it.move }
        boardView.lastMove = controller.lastMove
        boardView.selected = controller.selected
        boardView.legalTargets = controller.legalTargets

        tvState.text = when (controller.state) {
            LearnGameController.State.HUMAN_TURN -> "轮到你走"
            LearnGameController.State.EVALUATING -> "评估中…"
            LearnGameController.State.RED_WARNING -> "这步欠佳 · 红箭头是皮卡鱼的应着"
            LearnGameController.State.CORRECTION ->
                if (controller.greenSolutions.isEmpty()) "纠正中… 参考绿色箭头更正"
                else "参考绿色箭头更正（灰框为被撤的那步）"
            LearnGameController.State.WAITING_REPLY -> "皮卡鱼思考中…"
            LearnGameController.State.GAME_OVER -> controller.resultText ?: "对局结束"
        }
        tvScore.text = controller.scoreText?.let { "我方 $it" } ?: ""
        tvScore.setTextColor(
            ContextCompat.getColor(
                this,
                when {
                    controller.scoreText?.startsWith("-") == true -> R.color.xq_warn
                    controller.scoreText != null -> R.color.xq_jade
                    else -> R.color.xq_muted
                },
            )
        )
        if (controller.state == LearnGameController.State.CORRECTION && controller.greenSolutions.isNotEmpty()) {
            tvSolutions.text = controller.greenSolutions
                .mapIndexed { i, s -> "${i + 1}. ${s.chsText} ${s.scoreText}" }
                .joinToString("    ")
            tvSolutions.visibility = android.view.View.VISIBLE
        } else {
            tvSolutions.visibility = android.view.View.GONE
        }
        // 变着链行（E1）：仅 CORRECTION 态且有翻译结果时显示
        if (controller.state == LearnGameController.State.CORRECTION && controller.correctionPvText != null) {
            tvPv.text = controller.correctionPvText
            tvPv.visibility = android.view.View.VISIBLE
        } else {
            tvPv.visibility = android.view.View.GONE
        }
        // ==== 教练卡（2026-11-20 提示重设计"便当盒"容器）：徽章常驻、文字按需 ====
        // 徽章行永远承载档位词+实测分差数字（好棋 0.08 / 欠佳 −1.20）——无文字素材
        // 时只显徽章（治"裸词套话"）；主句/细节行只在有具体内容时出现。
        var showCard = false
        var tone = CoachCardStyle.Tone.STEADY
        var badgeText = ""
        var mainText: String? = null
        if (controller.state == LearnGameController.State.RED_WARNING ||
            controller.state == LearnGameController.State.CORRECTION
        ) {
            // 纠正态：欠佳徽章（被撤着实测分）+威胁句主句+三解/变着链/走后提示
            // 渐进填充（评估完成即有变着链与走后提示，三解晚到自然补齐）
            showCard = true
            tone = CoachCardStyle.Tone.BAD
            badgeText = "欠佳 ${controller.scoreText ?: ""}".trim()
            mainText = controller.correctionThreat
        } else if (
            controller.state == LearnGameController.State.HUMAN_TURN &&
            controller.coachComment != null
        ) {
            val c = controller.coachComment!!
            val word = when (c.tier) {
                LearnGameController.CommentTier.BRILLIANT -> "妙手"
                LearnGameController.CommentTier.GOOD -> "好棋"
                LearnGameController.CommentTier.STEADY -> "稳健"
                LearnGameController.CommentTier.SACRIFICE -> "弃子"
                else -> "略亏"
            }
            showCard = true
            tone = when (c.tier) {
                LearnGameController.CommentTier.BRILLIANT -> CoachCardStyle.Tone.BRILLIANT
                LearnGameController.CommentTier.GOOD -> CoachCardStyle.Tone.GOOD
                LearnGameController.CommentTier.STEADY -> CoachCardStyle.Tone.STEADY
                LearnGameController.CommentTier.SACRIFICE -> CoachCardStyle.Tone.SACRIFICE
                else -> CoachCardStyle.Tone.SLIGHT_LOSS
            }
            badgeText = "$word ${"%.2f".format(c.lossCp / 100.0)}"
            mainText = c.heading
        }
        if (showCard) {
            // 入场动画只在 GONE→VISIBLE 触发一次（render 高频调用防重复播）
            if (coachCard.visibility != android.view.View.VISIBLE) {
                coachCard.alpha = 0f
                coachCard.translationY = 12f * resources.displayMetrics.density
                coachCard.animate().alpha(1f).translationY(0f).setDuration(250L).start()
            }
            coachCard.visibility = android.view.View.VISIBLE
            // 每次渲染取新 Drawable 实例（状态描边切换，禁共享——CoachCardStyle 注释）
            coachCard.background = CoachCardStyle.background(this, tone)
            tvCoachBadge.text = badgeText
            tvCoachBadge.setTextColor(ContextCompat.getColor(this, CoachCardStyle.badgeColorOf(tone)))
        } else {
            coachCard.visibility = android.view.View.GONE
        }
        // 主句：威胁句/当时更看好/概念点缀（null 不显示，徽章独立成立）
        if (showCard && mainText != null) {
            tvCoachMain.text = mainText
            tvCoachMain.visibility = android.view.View.VISIBLE
        } else {
            tvCoachMain.visibility = android.view.View.GONE
        }
        // 三解行（纠正态绿箭头配套，jade 色呼应箭头光效）
        if (controller.state == LearnGameController.State.CORRECTION && controller.greenSolutions.isNotEmpty()) {
            tvSolutions.text = controller.greenSolutions
                .mapIndexed { i, s -> "${i + 1}. ${s.chsText} ${s.scoreText}" }
                .joinToString("    ")
            tvSolutions.setTextColor(ContextCompat.getColor(this, R.color.xq_jade))
            tvSolutions.visibility = android.view.View.VISIBLE
        } else {
            tvSolutions.visibility = android.view.View.GONE
        }
        // 变着链行（纠正态：引擎应着的中文着法序列）
        if (controller.state == LearnGameController.State.CORRECTION && controller.correctionPvText != null) {
            tvPv.text = controller.correctionPvText
            tvPv.visibility = android.view.View.VISIBLE
        } else {
            tvPv.visibility = android.view.View.GONE
        }
        // 细节行：纠正态="走后状态 · 实测分差"并列（句式铁律）；放行态=评语次句
        val guideText = if (controller.state == LearnGameController.State.CORRECTION) {
            controller.correctionNotesText
        } else {
            controller.coachComment?.detail
        }
        if (guideText != null) {
            tvGuide.text = guideText
            tvGuide.visibility = android.view.View.VISIBLE
        } else {
            tvGuide.visibility = android.view.View.GONE
        }
        trendView.points = controller.trend
        trendView.eventMarks = controller.conceptEvents
        tvResult.visibility =
            if (controller.state == LearnGameController.State.GAME_OVER) android.view.View.VISIBLE
            else android.view.View.GONE
        if (controller.state == LearnGameController.State.GAME_OVER) tvResult.text = controller.resultText

        btnUndo.isEnabled = controller.canUndo
        btnSide.text = if (controller.myRed) "执红" else "执黑"
        // 强度芯片文本=当前档名（opponentSkill 反查表；未知值兜底实战）
        btnStrength.text = skillLevels.firstOrNull { it.second == controller.opponentSkill }?.first ?: "实战"
        // 教练卡显隐会改变引导挖洞目标的位置：通知蒙层重测（未在引导中则零开销）
        GuideHost.pageChanged()
    }
}
