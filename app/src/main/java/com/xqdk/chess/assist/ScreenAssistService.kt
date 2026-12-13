/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess.assist

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.DisplayMetrics
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.xqdk.chess.R
import com.xqdk.chess.assist.ui.CoachModel
import com.xqdk.chess.assist.ui.OverlayAction
import com.xqdk.chess.assist.ui.OverlayCoachView
import com.xqdk.chess.assist.ui.OverlayModel
import com.xqdk.chess.assist.ui.OverlayPanelView
import com.xqdk.chess.assist.ui.OverlayScale
import com.xqdk.chess.assist.ui.OverlayStateKind
import com.xqdk.chess.assist.ui.OverlayTheme
import com.xqdk.chess.assist.ui.QiTone
import com.xqdk.chess.gamelogic.Board
import com.xqdk.chess.gamelogic.Move
import com.xqdk.chess.gamelogic.Piece
import com.xqdk.chess.gamelogic.Position
import com.xqdk.chess.gamelogic.Rule
import com.xqdk.chess.gamelogic.Zobrist
import com.xqdk.chess.learn.concept.ConceptRules
import com.xqdk.chess.learn.concept.ThreatNarrative
import com.xqdk.chess.openbook.BHOpenBook
import com.xqdk.chess.openbook.BookData
import com.xqdk.chess.openbook.OpenBook
import kotlin.math.max
import kotlin.math.min

/**
 * 连线服务：录制屏幕（MediaProjection）→ YOLO 识别棋盘 → 悬浮窗提示（仅提示，无任何自动点击）。
 *
 * 合规说明：
 * - 仅使用 MediaProjection（录屏级授权，用户主动确认）与悬浮窗权限；
 * - 不注册无障碍服务、不注入触摸、不读写其他应用数据；
 * - 识别为只读，走子由玩家手动完成。
 *
 * 【雷区】线程模型（全文件最高不变量，动线程前必读）：
 * - **worker 线程（HandlerThread）**：帧回调、识别（YOLO/ONNX 全链）、桔库查库、
 *   确认链（BoardTracker）全部串行在这一个线程——识别器缓冲复用、帧差双缓冲、
 *   会话网格都以"单线程串行"为前提，新逻辑必须 post 到 workerHandler，
 *   禁止另起线程并发读会话状态；
 * - **主线程**：只做悬浮窗 add/removeView 与渲染（postRender 统一 post；
 *   renderOverlay 的 overlayClosed 守卫是 onDestroy 幽灵窗口防线，勿删）；
 * - **引擎线程（AnalysisEngine 单线程 executor）**：UCI 写入只发生在该线程
 *   （stop 自查机制，见 AnalysisEngine.stopRequested 注释），外部一律只置标志；
 * - 跨线程字段全部 @Volatile（onnxEngine/currentOrientation/manualMode 等），
 *   写侧持锁的（onnxEngine/onnxEngineLock）读侧不得绕锁做复合操作。
 */
class ScreenAssistService : Service() {

    companion object {
        private const val TAG = "AssistService"
        const val ACTION_START = "com.xqdk.chess.assist.START"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        private const val CHANNEL_ID = "assist_foreground"
        private const val NOTIF_ID = 1001
        private const val MIN_FRAME_INTERVAL_MS = 220L
        /** 慢路径采样间隔（棋盘未定位/识别不稳定时全图定位推理重，低频采样）。
         *  ⚠历史语义已废勿据恢复："面板遮挡才放慢、抓帧前隐藏面板"是 FLAG_SECURE
         *  之前的隐身闪烁机制遗迹——FLAG_SECURE 后面板已从录屏合成剔除，遮挡与
         *  识别无关（间隔条件里的遮挡判断已删，见 onImageAvailable slowPath） */
        private const val OVERLAY_FRAME_INTERVAL_MS = 1400L
        /** 建议成熟阈值：最佳着法连续未变化的时长，超过即视为"定着"（绿箭头） */
        private const val SUGGEST_STABLE_MS = 1200L
        /** 建议渲染节流：info 流（depth/bestmove 变化即推）高频到达时合并悬浮窗重绘——
         *  每条全量重绘会刷爆主线程（Cabinet 同款 120ms 节流 + 补绘排队），节流窗口内只安排一次补绘 */
        private const val SUGGEST_RENDER_THROTTLE_MS = 120L
        /** 帧差检测采样步长（像素，Cabinet 同款）：棋子/走子痕迹远大于步长，移动必被检出 */
        private const val FRAME_DIFF_STEP = 16
        /** 帧差"有变化"的占比阈值（变化采样点比例，与历史 1/500 行为一致） */
        private const val CHANGE_RATIO_MIN = 0.002f
        /** 切页级大变化阈值：超过即视为用户主动切 App/进对局页，清除识别退避
         *  （Cabinet 同款——残留退避会把开局首次定位拖慢数秒） */
        private const val CHANGE_RATIO_PAGE = 0.25f
        /** 帧循环兜底 tick 周期（Cabinet 同款）：画面静止后合成器不再产帧、回调停摆，
         *  确认链（多帧一致）靠它重放 lastFrame 推进，否则走子后永远"正在识别棋盘…" */
        private const val FRAME_TICK_MS = 700L
        /** 停稳门槛：画面刚运动过（走子动画/切页过渡）时等该时长静默再识别——
         *  过渡帧推理出来的是错误局面，白烧一轮还污染确认链（Cabinet 同款） */
        private const val MOTION_SETTLE_MS = 200L
        /** 停稳等待硬上限：常驻闪烁源导致等不到停稳时按此兜底放行，防永久卡死 */
        private const val MOTION_SETTLE_MAX_MS = 800L
        /** 诊断识别行的零段耗时（YOLO 引擎无五段计时，写入时五段列全 0） */
        private val SEG_NS_ZERO = longArrayOf(0L, 0L, 0L, 0L, 0L)
        /**
         * 单帧最少棋子数：低于该值视为"未见棋盘"（回全屏重定位）。
         * 残局可低至 3 子（帅仕 vs 将），不能沿用固定 10 子门槛——那会把合法残局
         * 永远拒之门外，反而让幻觉出 ≥10 检测的坏帧乘虚而入；合法性由 validate() 把关。
         */
        const val MIN_RECOGNIZED_PIECES = 3
        /** 识别引擎标识：ONNX 两步式（主力，默认）/ YOLO 检测式（回退），主页单选热切换 */
        const val ENGINE_ONNX = "onnx"
        const val ENGINE_YOLO = "yolo"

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
        private const val COACH_MATE_CLAMP = 1500
        /** 批评深度闸门容差：P2 完整搜索深度允许比基准浅 2 层（深度制波动容差） */
        private const val COACH_DEPTH_TOLERANCE = 2
        /** 平淡句分数门槛：对方着后我方分较基准劣化 ≥0.3 兵 → 平淡静默
         *  （"平淡"≠无害——主面板优势行已暴跌时说平淡句互相打脸，改沉默） */
        private const val COACH_PLAIN_SCORE_DROP_CP = 30

        /** 批评线胜率换算（=COACH_GOOD_LOSS_CP 在基线 0 处的胜率等价 ≈5.69%） */
        private val COACH_GOOD_WIN_DROP = 0.5 - coachWinRateOf(-COACH_GOOD_LOSS_CP.toDouble())

        /** cp → [0,1] 我方胜率估计（sigmoid，温度见 COACH_WIN_TEMP_CP） */
        private fun coachWinRateOf(cp: Double): Double =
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
    }

    /** 供 Activity 绑定调用的接口 */
    inner class CastBinder : Binder() {
        fun service(): ScreenAssistService = this@ScreenAssistService
    }

    fun isCapturing(): Boolean = mediaProjection != null && virtualDisplay != null

    /** 最近一次状态文本（供连线页显示） */
    fun getStatusText(): String = lastStatusText

    /** 当前识别引擎标识（连线页 onResume 回填 RadioGroup 用：悬浮窗热切换后页面
     *  与服务无推送通道，不回填则单选显示与实际引擎相反，点选反而触发真切换） */
    fun getRecognizerEngine(): String = engineName

    /**
     * 停止指导（美学终稿原则#1"一个动作"：连线页主按钮运行态"停止指导"与悬浮窗
     * "关闭"共用此路径）：停止录屏、移除面板、停止指导，之后可在连线页重新授权启动
     * （startCapture 会复位会话态，重启即恢复）。主线程调用（原 CLOSE 按钮路径）。
     */
    fun stopGuidance() {
        overlayClosed = true
        overlayPanel?.let { p -> runCatching { windowManager?.removeView(p) } }
        overlayPanel = null
        // 教练窗随会话收尾（见招拆招开关复位：重开会话默认关，与面板同生命周期）
        coachVisible = false
        mainHandler.post { removeCoachWindow() }
        paused = true
        // 预判缓存随会话作废（β 保守口径：重连后同一局面重新计算，避免跨会话陈旧命中）
        ponderCache.clear()
        lastPreFen = null
        releaseCapture()
        setStatus("已关闭（识别与录屏均已停止，可在连线页重新启动）")
        stopSelf()
    }

    /**
     * 延迟初始化：服务构造时 Context 尚未 attach（mBase==null），
     * 立即访问 getSharedPreferences 会崩溃；首次访问发生在 onCreate 及之后，安全。
     */
    private val config by lazy { AssistConfig(this) }

    // 跨线程三字段 @Volatile 补标（体检 P2）：写侧跨主线程（startCapture/stopGuidance/
    // onDestroy）与 worker 线程（projectionCallback.onStop），读侧两侧都有——文件头
    // 线程模型不变量"跨线程字段全部 @Volatile"的对齐；引用读写原子 + releaseCapture
    // 幂等，双路径并发释放最坏多做一次空安全释放
    @Volatile private var mediaProjection: MediaProjection? = null
    @Volatile private var virtualDisplay: VirtualDisplay? = null
    @Volatile private var imageReader: ImageReader? = null
    private val projectionManager by lazy {
        getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
    }

    private val workerThread = HandlerThread("assist-worker").apply { start() }
    private val workerHandler = Handler(workerThread.looper)
    private val mainHandler = Handler(android.os.Looper.getMainLooper())

    private var lastFrameTs = 0L
    private var pendingFrame = false

    /**
     * 最近一帧的引用（像素数组来自下方双缓冲池）：画面静止后合成器不再产帧
     * （acquireLatestImage 为 null），frameTick 兜底重放它推进多帧确认——已确认
     * 稳态下棋盘未动，其内容即当前屏幕。
     * 不保存 lastFrame 会出现走子后永远"正在识别棋盘…"（Cabinet kept 机制教训）。
     */
    @Volatile private var lastFrame: Frame? = null

    /**
     * 帧像素双缓冲池（识别热路径最大单点分配的治理）：
     * 1080×2280 一帧 ≈ 9.8MB，原先每帧 imageToFrame 新建数组，识别活跃期
     * （帧差活跃 + 未确认期）~10MB/帧喂 GC，中端机可感知卡顿。两块轮换。
     *
     * 安全性（全依赖 worker 线程串行，onImageAvailable/handleFrame/frameTick 都在
     * workerHandler 上执行）：覆盖只可能发生在 handleFrame 尚未开始或已经结束后
     * ——不存在边识别边写的撕裂。极端时序下（识别慢于帧率）在队列中的 handleFrame
     * 所引用的块可能被 takeFrameForDiff 重写为更新的画面，识别帧因此比触发帧"新"
     * ——识别目标本就是当前屏幕，方向正确，多帧确认链不受影响。
     * 【雷区】若未来把帧处理移出 worker 线程或允许多帧并发识别，本池必须同步加锁。
     */
    private val frameBufs = arrayOfNulls<IntArray>(2)
    private var frameBufFlip = 0

    /** 从双缓冲池取一块像素缓冲（尺寸变化如转屏时惰性重建） */
    private fun obtainFrameBuf(size: Int): IntArray {
        frameBufFlip = 1 - frameBufFlip
        var buf = frameBufs[frameBufFlip]
        if (buf == null || buf.size != size) {
            buf = IntArray(size)
            frameBufs[frameBufFlip] = buf
        }
        return buf
    }
    /**
     * 自上次识别消费以来画面是否出现过变化（累积标志，非瞬时值）：
     * 帧差判真变化置位；识别成功消费（tracker 有结论）后清位。
     * frameTick 只在"有未消费变化"或"确认链未完成"时重放，稳态零冗余推理。
     */
    @Volatile private var screenChangedSinceRec = true
    /** 帧差签名槽（上帧采样点像素值）：与上帧逐点比较即更新，零分配复用 */
    private var frameSig: IntArray? = null

    @Volatile private var paused = false
    /**
     * 紧急手动模式：识别连续失效/产出幽灵局面时，暂停帧识别，由用户在小棋盘上
     * 点选"起点→终点"录入实战着法（自动翻转走子方）、再点一次已选中子将其删除。
     */
    @Volatile private var manualMode = false
    /** 手动模式下小棋盘当前选中的格（canonical x,y） */
    @Volatile private var manualSelected: Pair<Int, Int>? = null
    /** 用户已点击“关闭”：不再重建悬浮窗，直到重新启动服务 */
    @Volatile private var overlayClosed = false
    /** 用户正在拖动面板（拖动期间取帧不隐藏面板） */
    @Volatile private var userDragging = false

    private var tracker = BoardTracker(3)
    private var yoloDetector: YoloBoardDetector? = null
    @Volatile private var recMissStreak = 0
    /** 裁剪推理下连续不稳定的帧数（棋盘挪动后残框自锁时回退全屏重定位） */
    @Volatile private var cropUnstableStreak = 0
    /** 本次会话检出的棋盘网格（用于悬浮窗遮挡判断与裁剪推理），识别失败时清空自愈 */
    @Volatile private var sessionGrid: BoardGrid? = null

    // ==================== 识别引擎状态机（ONNX 主力 + YOLO 回退，对齐 Cabinet）====================
    /** 当前生效引擎；worker 帧循环读写、主页经 pendingEngine 请求切换 */
    @Volatile private var engineName = ENGINE_YOLO
    /** ONNX 加载代际计数（initEngine 递增；loader 完成时比对，过期者自行释放） */
    @Volatile private var engineGen = 0
    /** 主页请求切换的目标引擎：worker 帧循环里应用（不在 UI 线程做重活） */
    @Volatile private var pendingEngine: String? = null
    /** ONNX 两步式识别器（模型 ~21.5MB 加载重，后台线程初始化，期间帧走跳过逻辑） */
    // @Volatile：写侧持 onnxEngineLock，读侧（handleFrameOnnx 跳帧判断）无锁
    @Volatile private var onnxEngine: OnnxBoardRecognizer? = null
    /** onnxEngine 的赋值/释放锁：后台加载线程与 switchEngine 并发，无锁会泄漏 native 会话 */
    private val onnxEngineLock = Any()
    /**
     * 性能诊断落盘文件（性能诊断开关开启时非空）：setBenchProfiling 主线程创建/
     * 封口，loader 线程注入识别器，识别线程写行——DiagLogWriter 内部 synchronized。
     */
    @Volatile private var diagLog: DiagLogWriter? = null
    /** 连续产出结构非法局面的帧数（走子动画过渡帧常客）：连续 3 帧强制角点重定位。
     *  跨线程（startCapture 主线程重置 vs worker 帧循环读写）故 @Volatile（体检 P2） */
    @Volatile private var invalidStreak = 0

    // ==================== 识别节拍器（Cabinet RecognizePacer 同款，见类 KDoc）====================
    // 两次识别最短间隔 = max(下限, 上次实际成本×2) × 失败退避(≤8s)，burst 期收紧 cost×1.1。
    // ONNX 下限 1000 / YOLO 下限 500：全图定位帧真机 ~1s，固定小间隔等于背靠背满载。
    private val onnxPacer = RecognizePacer(minFloorMs = 1000L)
    private val yoloPacer = RecognizePacer(minFloorMs = 500L)
    /** 按当前引擎取节拍器（帧回调/兜底 tick/识别闸口共用；仅 worker 线程访问） */
    private fun recognizePacer(): RecognizePacer =
        if (engineName == ENGINE_ONNX) onnxPacer else yoloPacer

    /**
     * 最近一次画面运动（帧差判真变化）时刻：停稳门槛依据（见 MOTION_SETTLE_MS）。
     * 仅 worker 线程读写（帧回调/识别/兜底 tick 全串行）。
     */
    private var lastMotionTs = 0L
    /** 停稳等待开始时刻（常驻闪烁源导致等不到停稳时，按 MOTION_SETTLE_MAX_MS 兜底放行） */
    private var motionWaitStart = 0L

    private var analysisEngine: AnalysisEngine? = null
    @Volatile private var engineReady = false
    /** 最近一次引擎错误（显示于状态栏，onEngineReady 时清除） */
    @Volatile private var engineErrorText: String? = null

    /** 建议成熟度跟踪：最佳着法连续 SUGGEST_STABLE_MS 未变（或本次搜索已结束）=> 定着（绿箭头） */
    @Volatile private var stableUcci: String? = null
    @Volatile private var stableSince = 0L
    @Volatile private var searchSettled = false
    /** 上次触发渲染的 info 行特征（深度/最佳着）：不变则不渲染（根因 4） */
    @Volatile private var lastRenderedDepth = -1
    @Volatile private var lastRenderedBest: String? = null

    @Volatile private var currentFen = ""
    /** canonical 布局 90 子（红恒在 y=9；迷你棋盘视图按 flipped 自行做屏幕朝向映射） */
    @Volatile private var currentPieces: IntArray? = null
    /** 当前确认局面的 canonical 棋盘（开局库查询用） */
    @Volatile private var currentCanonical: Array<IntArray>? = null
    // @Volatile：worker 写、主线程渲染读（陈旧朝向仅瞬时自愈，加栅栏一劳永逸）
    @Volatile private var currentOrientation = Orientation.STANDARD
    @Volatile private var lastAnalysis: AnalysisResult? = null
    @Volatile private var selectedCandidate = 0

    /** 开局库候选（我方回合命中时非空；随 selectedCandidate 循环展示） */
    @Volatile private var bookMoves: List<BookData>? = null
    /** 开局库（与对弈同款）；仅 worker 线程访问，首次查询时惰性初始化 */
    private var openBook: BHOpenBook? = null
    private var openBookFailed = false

    /** 已确认局面历史（悔棋用）：每次确认入栈，回退时弹出当前、显示上一条 */
    private class HistoryEntry(val result: RecognitionResult, val redGo: Boolean, val fen: String)
    private val history = ArrayDeque<HistoryEntry>()

    // ==================== 见招拆招教练窗（2026-11-30） ====================
    // 触发点都在 worker/引擎回调线程，窗口操作经 mainHandler.post 收敛到主线程；
    // coachVisible/coachDragging/coachOccluded 跨线程读 → @Volatile。

    /** 教练窗开关（悬浮窗"见招拆招"按钮 toggle；会话级不持久化，默认关=零开销） */
    @Volatile private var coachVisible = false
    /** 首次棋盘确认后置位：无棋盘时点开按钮不建窗（对齐 Cabinet 详情窗门槛） */
    @Volatile private var coachAutoShown = false
    private var coachView: OverlayCoachView? = null
    private var coachParams: WindowManager.LayoutParams? = null
    @Volatile private var coachDragging = false
    @Volatile private var coachOccluded = false

    /** 批评基准（我方视角，仅显式记录：我方回合搜索收敛 / 预判β命中）。
     *  【雷区】开局库命中回合**清空不读残留**——库路径不发引擎搜索，残留的是
     *  对方回合预案线（不同局面），拿它当基线会把对方那步的账算到我头上 */
    private var coachBaselineCp: Int? = null
    private var coachBaselineMate: Int? = null
    private var coachBaselineDepth: Int = 0
    /** 平淡句限频：连续平淡只说一次（真事件=威胁句/批评出现后重置） */
    private var coachLastPlain = false
    /** 指导平淡待裁决：对方着法几何平淡 → 等 P2 搜索收敛按分数门槛决定是否出平淡句 */
    @Volatile private var coachPendingPlain = false

    // ---- 2026-12-01 v2 三合一拆解状态 ----
    /**
     * 指导态量化基准：对方走子确认点记录"走前我方视角分数"（上一条搜索线的收敛
     * 值），对方回合引擎收敛后按同源 sigmoid 换算胜率变化——"对方这步赚了/亏了
     * 多少"的引擎实测口径（批评线同源温度 350，零新增引擎请求）。开局库命中回合
     * 清基准同款雷区：无 cp 基准时量化行不出（宁缺毋滥）。
     */
    private var coachEffectBaselineCp: Int? = null

    /** 引擎强度档位（固定深度，与深度制搜索一致） */
    private val strengthLevels = listOf("快速·深度12" to 12, "标准·深度20" to 20, "强劲·深度24" to 24)
    @Volatile private var strengthIndex = 0
    /** 引擎 Hash 档位（与搜索设置同口径）：从 256 起步循环 */
    private val hashLevels = listOf(256, 512, 1024, 2048)
    @Volatile private var hashIndex = 0
    /** 引擎变招路数（MultiPV 1-3，悬浮窗左列"变招档"按钮循环；默认 1 路算力最全） */
    @Volatile private var multiPv: Int = 1
    /** 时间制时长档位（时间制"时间"芯片循环；与 AnalysisEngine 的 500-30000ms 界一致） */
    private val timeLevels = listOf("1秒" to 1000, "2秒" to 2000, "3秒" to 3000, "5秒" to 5000, "10秒" to 10000, "30秒" to 30000)
    @Volatile private var timeIndex = 2
    /**
     * 当前思考制式（true=时间制）：悬浮窗深度/时间芯片二选一显示的依据。
     * 只在 onCreate / createEngine / 连线页 setSearchMode 三处写，其余只读。
     */
    @Volatile private var searchModeIsTime = false

    /** 悬浮窗显示大小档（#20，2026-12-13）：主面板/教练窗同步；建窗前从配置读取 */
    private var overlayScale: OverlayScale = OverlayScale.STANDARD
    private var windowManager: WindowManager? = null
    private var overlayPanel: OverlayPanelView? = null
    private var overlayParams: WindowManager.LayoutParams? = null

    private val binder = CastBinder()

    override fun onCreate() {
        super.onCreate()
        tracker = BoardTracker(config.confirmCount)
        // 强度档位与持久化设置对齐（设置值不在档位表内时用"标准"）；
        // 脏值（旧版本遗留/adb 手改）写回默认档——不写回则芯片显示档位与引擎
        // 实际搜索参数脱钩（显示"深度 20"实际按遗留值跑）
        val idx = strengthLevels.indexOfFirst { it.second == config.searchDepth }
        strengthIndex = if (idx >= 0) idx else 1
        if (idx < 0) config.searchDepth = strengthLevels[1].second
        // Hash 档位与持久化设置对齐（从 256 起步循环）
        val hidx = hashLevels.indexOfFirst { it == config.hashMb }
        hashIndex = if (hidx >= 0) hidx else 0
        if (hidx < 0) config.hashMb = hashLevels[0]
        // 变招路数与持久化设置对齐（1-3；1 路算力最全，默认 3 保留候选展示）
        multiPv = config.multiPv
        // 显示大小档（#20）：窄屏机型首次默认紧凑，由 AssistConfig 智能决策
        overlayScale = config.overlayScale
        // 空闲预计算（β）开关对齐持久化配置（默认开；连线页设置行热切换）
        precomputeEnabled = config.precomputeEnabled
        // 思考制式与时间档位对齐持久化配置（不在表内取默认 3 秒档并写回）
        searchModeIsTime = config.searchMode == "time"
        val tidx = timeLevels.indexOfFirst { it.second == config.searchTimeMs }
        timeIndex = if (tidx >= 0) tidx else 2
        if (tidx < 0) config.searchTimeMs = timeLevels[2].second
        // YOLO 棋子检测：直接检测 14 类棋子 + 棋盘框，免校准、跨 App 泛化。
        // 初始化失败（含 JVM 测试环境无 TFLite 原生库的 UnsatisfiedLinkError）只提示，不阻塞服务
        yoloDetector = try {
            YoloBoardDetector(this)
        } catch (t: Throwable) {
            Log.w(TAG, "yolo detector init failed", t)
            null
        }
        Log.i(TAG, "yolo detector: ${if (yoloDetector != null) "ready" else "unavailable"}")
        // 识别引擎按持久化配置初始化（默认 ONNX 主力；加载失败自动回退 YOLO）
        initEngine(config.recognizerEngine)
    }

    override fun onBind(intent: Intent?): IBinder = binder

    /**
     * 任务被划掉 = 用户明确要彻底退出：随任务收场（收面板 + 停录屏 + stopSelf），
     * 不留孤儿前台服务与悬浮窗——否则用户"划掉即退出"的心智落空，下次打开 App
     * 悬浮窗还在屏上（用户实测 bug 的另一入口）。主线程回调，满足 stopGuidance
     * 的线程要求；bind-only（从未开始识别）时同样安全：面板/录屏皆 null，
     * releaseCapture 与 stopSelf 幂等。
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        stopGuidance()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_START) {
            val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
            @Suppress("DEPRECATION")
            val data = if (Build.VERSION.SDK_INT >= 33)
                intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
            else intent.getParcelableExtra(EXTRA_RESULT_DATA)
            startForegroundInternal()
            startCapture(resultCode, data)
        }
        // START_NOT_STICKY：录屏授权不可跨进程死亡恢复（MediaProjection resultCode 一次性），
        // sticky 重启传 null intent 时不会调 startForeground，Android 12+ 会抛
        // ForegroundServiceDidNotStartInTimeException 直接崩溃
        return START_NOT_STICKY
    }

    private fun startForegroundInternal() {
        createChannel()
        val notification = buildNotification()
        val type = if (Build.VERSION.SDK_INT >= 29)
            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0
        ServiceCompat.startForeground(this, NOTIF_ID, notification, type)
        // 前台门闩置位：此后 notifyStatusChanged 才允许 notify（见字段注释）
        foregroundActive = true
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(CHANNEL_ID, "连线·屏幕识别", NotificationManager.IMPORTANCE_LOW)
        ch.description = "屏幕识别与悬浮窗指导运行中"
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(contentText: String? = null): Notification {
        val pi = PendingIntent.getActivity(
            this, 0,
            Intent(this, com.xqdk.chess.assist.ui.AssistActivity::class.java),
            // UPDATE_CURRENT：通知随状态文本重复构建，intent 不可变但描述需可覆盖；
            // 配合 launcher 页 singleTask，点通知回到既有实例而非叠加双实例
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("象棋迪克·连线识别运行中")
            .setContentText(contentText ?: "仅识别局面并给出走法建议，不会自动走子")
            .setSmallIcon(R.drawable.ic_launcher)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    // ==================== 截屏 ====================

    private fun startCapture(resultCode: Int, data: Intent?) {
        if (mediaProjection != null || data == null) return
        // 重新启动时允许再次显示悬浮窗
        overlayClosed = false
        paused = false
        // 会话态复位：CLOSE 后重新授权是新会话——旧会话的手动模式（拦截识别，不复位则
        // 重启后识别永不工作）、旧裁剪网格与计数（首帧自愈噪声）不能带入
        manualMode = false
        sessionGrid = null
        invalidStreak = 0
        recMissStreak = 0
        cropUnstableStreak = 0
        // 预判缓存/预计算局面随会话作废（与 stopGuidance 同口径，扫描 P2-2）：
        // 录屏被系统侧停止再重连这条重启路径原实现会漏，旧局面的预判线不带入新会话
        ponderCache.clear()
        lastPreFen = null
        // 新会话识别立即放行：清退避/burst/成本历史（旧会话的失败退避不带入）
        onnxPacer.reset()
        yoloPacer.reset()
        // 通知去重状态重置：旧会话最后通知文本残留会吞掉新会话的首条状态通知
        //（通知栏停在上一会话文案，体检 P2）
        lastNotifiedText = null
        val metrics = screenMetrics()
        val w = metrics.widthPixels
        val h = metrics.heightPixels
        val dpi = metrics.densityDpi

        // 授权结果被系统判失效（部分 ROM 对授权一次性/时效的私有限制、授权到取用
        // 之间被回收）会抛 SecurityException/IllegalStateException——此时前台通知已
        // 挂出，不接住即进程崩溃（体检 P1）：降级为状态提示 + 停服，用户重新授权即可
        val mp = try {
            projectionManager.getMediaProjection(resultCode, data)
        } catch (t: Throwable) {
            Log.w(TAG, "getMediaProjection failed", t)
            setStatus("录屏授权已失效\n请回连线页重新点击开始")
            stopSelf()
            return
        }
        mediaProjection = mp.also {
            // 录屏被系统侧停止（投屏开关/授权对话框"停止"）时服务无从知晓，识别永不自愈
            // 也无释放——注册回调，onStop 后释放采集并提示（回调任务在 worker 队列串行）
            it.registerCallback(projectionCallback, workerHandler)
        }
        diagLog?.appendEvent("录屏启动", "${w}×$h @${dpi}dpi")
        // 记录帧尺寸：悬浮窗遮挡判断把归一化棋盘框换算回像素时需要
        config.frameSize = w to h
        val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        reader.setOnImageAvailableListener(::onImageAvailable, workerHandler)
        imageReader = reader
        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "assist-capture", w, h, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface, null, workerHandler
        )
        Log.i(TAG, "capture started: ${w}x$h")

        // 帧循环兜底 tick：画面静止回调停摆时推进多帧确认（见 frameTick 注释）
        workerHandler.removeCallbacks(frameTick)
        workerHandler.postDelayed(frameTick, FRAME_TICK_MS)

        // 提前启动分析引擎（后台准备，不阻塞识别）。
        // 重建前先关停旧引擎：CLOSE 后服务仍被连线页绑定存活，重新授权走这里时
        // 直接覆盖引用会泄漏旧 pikafish 进程与 analysis-engine 线程（wait 循环永不退出）
        analysisEngine?.shutdown()
        analysisEngine = AnalysisEngine(
            this, analysisListener, config.searchDepth, config.multiPv,
            searchMode = if (config.searchMode == "time") AnalysisEngine.SearchMode.TIME
            else AnalysisEngine.SearchMode.DEPTH,
            searchTimeMs = config.searchTimeMs)
            .also {
                searchModeIsTime = config.searchMode == "time"
                it.setHash(config.hashMb); it.start()
            }
        postRender()
    }

    @Suppress("DEPRECATION")
    private fun screenMetrics(): DisplayMetrics {
        val dm = DisplayMetrics()
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        return dm
    }

    private fun onImageAvailable(reader: ImageReader) {
        val now = System.currentTimeMillis()
        // 遮挡黄字重算（每真实帧，沿变化才重绘）：FLAG_SECURE 后遮挡不影响识别，
        // 黄字纯属引导用户把面板移开棋盘
        recomputeOcclusion()
        // FLAG_SECURE（任务书根因 3 根治）：悬浮窗已从录屏合成中整体剔除——画面里
        // 永远没有自家面板，抓帧全程无需"隐藏-恢复"动作，原 alpha=0 → sleep(60) →
        // 抓帧 → alpha=1 机制整体删除（那是悬浮窗每 1.4s 消失重现闪烁的本体，
        // 也曾阻塞 assist-worker 线程并存在隐藏/抓帧无栅栏的识别污染）。
        // 慢路径保留降频语义（遮挡条件删除——FLAG_SECURE 后遮挡与识别无关）：
        // 棋盘未定位/识别不稳定时全图定位推理很重，低频采样
        val trackingUnstable = tracker.unstableStreak > 0
        val slowPath = sessionGrid == null || trackingUnstable
        val interval = if (slowPath) OVERLAY_FRAME_INTERVAL_MS else MIN_FRAME_INTERVAL_MS
        if (now - lastFrameTs < interval) {
            // 必须取走帧，否则 ImageReader 缓冲池占满后不再派发回调；
            // 取走后做轻量帧差（稀疏采样毫秒级）：真变化才标记（screenChangedSinceRec）
            takeFrameForDiff(reader, now)
            return
        }
        lastFrameTs = now
        try {
            // 上一帧还在识别队列时本帧注定被覆盖：转帧差采样（真变化不丢标志）
            if (pendingFrame) {
                takeFrameForDiff(reader, now)
                return
            }
            val image = reader.acquireLatestImage() ?: return
            try {
                // 快速路径第一道帧差：全帧稀疏采样，窗口外背景静止即整帧丢弃
                // （省下整屏解码与 YOLO 推理）。慢路径（未定位/确认期）不短路——
                // 定位与多帧确认每帧都要推理
                val ratio = frameChangeRatio(image)
                if (ratio >= CHANGE_RATIO_MIN) {
                    lastMotionTs = now
                    screenChangedSinceRec = true
                    recognizePacer().requestBurst()
                    // 切页级大变化（用户主动切 App/弹窗）：清退避，新页面立即全速定位
                    if (ratio >= CHANGE_RATIO_PAGE) {
                        recognizePacer().clearBackoff()
                        diagLog?.appendEvent("切页", "清退避（画面变化 ${(ratio * 100).toInt()}%）")
                    }
                }
                if (ratio < CHANGE_RATIO_MIN && !slowPath) return
                val frame = imageToFrame(image)
                lastFrame = frame
                pendingFrame = true
                workerHandler.post { pendingFrame = false; handleFrame(frame) }
            } finally {
                image.close()
            }
        } catch (e: Exception) {
            Log.w(TAG, "onImageAvailable failed", e)
        }
    }

    /** 节流/丢弃路径的帧处理：取走并关闭帧，做稀疏采样帧差；真变化才置位标志并保存像素 */
    private fun takeFrameForDiff(reader: ImageReader, now: Long) {
        try {
            reader.acquireLatestImage()?.use { img ->
                val ratio = frameChangeRatio(img)
                if (ratio >= CHANGE_RATIO_MIN) {
                    lastMotionTs = now
                    screenChangedSinceRec = true
                    recognizePacer().requestBurst()
                    if (ratio >= CHANGE_RATIO_PAGE) {
                        recognizePacer().clearBackoff()
                        diagLog?.appendEvent("切页", "清退避（画面变化 ${(ratio * 100).toInt()}%）")
                    }
                    // 变化帧像素即刻保存（Cabinet kept 机制）：录屏帧"取走即焚"，
                    // 不保存则兜底重放拿到的永远是更旧的画面（走子后冻结的根源）
                    lastFrame = imageToFrame(img)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "frame diff failed", e)
        }
    }

    /**
     * 帧循环兜底 tick（Cabinet FRAME_TICK_MS 同款）：画面静止后合成器不再产帧、
     * ImageReader 回调停摆，多帧确认链会饿死（走子后永远"正在识别棋盘…"）。
     * 仅在"有未消费的画面变化"或"确认链未完成"时重放 lastFrame 推进；
     * 稳态（已确认且无变化）零冗余推理。
     */
    private val frameTick = object : Runnable {
        override fun run() {
            // 录屏已释放：不再续期（releaseCapture 的 removeCallbacks 与在途 tick 并发时会重新入队空转）
            if (mediaProjection == null) return
            // 遮挡黄字重算放守卫外（Cabinet 同款口径）：paused/manualMode/灭屏下也持续
            // 重算——识别停摆时网格可能刚被更新/清空，黄字若冻结在旧值会"提示行照显示"
            recomputeOcclusion()
            if (!paused && !manualMode) {
                val unstable = tracker.unstableStreak > 0
                // 重放也过识别节拍器：退避期重放是白做一轮完整处理（闸口反正拦下）
                if ((screenChangedSinceRec || unstable) && !pendingFrame &&
                    recognizePacer().canRecognizeNow()) {
                    val f = lastFrame
                    if (f != null) {
                        pendingFrame = true
                        workerHandler.post { pendingFrame = false; handleFrame(f) }
                    }
                }
            }
            // burst 快速确认期用 150ms 细粒度：间隔下限 300ms 时 tick 相位损失减半，
            // 走子→确认链每一环都省一截；稳态仍 700ms（闸口反正会拦，粒度只影响响应延迟）
            workerHandler.postDelayed(this, if (recognizePacer().isBursting()) 150L else FRAME_TICK_MS)
        }
    }

    private var frameRowBytes: ByteArray? = null

    private fun imageToFrame(image: Image): Frame {
        val plane = image.planes[0]
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val buffer = plane.buffer
        val w = image.width
        val h = image.height
        // 双缓冲池取用（原先此处每帧 IntArray(w*h) ≈ 10MB，是识别管线最大分配点）
        val px = obtainFrameBuf(w * h)
        if (pixelStride == 4) {
            // 快路径：整行一次批量 JNI 读，再在 JVM 内解 RGBA（避免每像素 4 次单字节 JNI 调用）
            var row = frameRowBytes
            if (row == null || row.size < w * 4) row = ByteArray(w * 4)
            frameRowBytes = row
            var p = 0
            for (y in 0 until h) {
                buffer.position(y * rowStride)
                buffer.get(row, 0, w * 4)
                var i = 0
                while (i < w * 4) {
                    px[p++] = (0xFF shl 24) or
                        ((row[i].toInt() and 0xFF) shl 16) or
                        ((row[i + 1].toInt() and 0xFF) shl 8) or
                        (row[i + 2].toInt() and 0xFF)
                    i += 4
                }
            }
        } else {
            for (y in 0 until h) {
                val rowStart = y * rowStride
                for (x in 0 until w) {
                    val off = rowStart + x * pixelStride
                    val r = buffer.get(off).toInt() and 0xFF
                    val g = buffer.get(off + 1).toInt() and 0xFF
                    val b = buffer.get(off + 2).toInt() and 0xFF
                    px[y * w + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
        }
        return Frame(w, h, px)
    }

    /**
     * 帧差变化占比（变化采样点 / 参与比较的采样点，0~1，Cabinet 同款）：
     * 对（棋盘外扩区或全屏）区域做步长 16px 的稀疏采样，与上帧逐点比较。
     * 录屏为合成器直出，静止画面逐位一致，差异占比 > 0.2% 才算"有变化"（只滤零星闪烁）。
     * 采样区与推理 cropHint 同区（已定位棋盘时只采棋盘外扩 ~1.2 格区域）。
     * 比较即更新签名槽（frameSig），零分配复用。
     */
    private fun frameChangeRatio(image: Image): Float {
        val plane = image.planes[0]
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val buffer = plane.buffer
        val w = image.width
        val h = image.height
        val crop = cropHint(w, h)
        val x0 = if (crop != null) max(0, crop[0].toInt()) else 0
        val y0 = if (crop != null) max(0, crop[1].toInt()) else 0
        val x1 = if (crop != null) min(w, crop[2].toInt()) else w
        val y1 = if (crop != null) min(h, crop[3].toInt()) else h
        val cols = ((x1 - x0) / FRAME_DIFF_STEP).coerceAtLeast(1)
        val rows = ((y1 - y0) / FRAME_DIFF_STEP).coerceAtLeast(1)
        val cur = frameSig?.takeIf { it.size == cols * rows }
            ?: IntArray(cols * rows).also { frameSig = it }
        var diff = 0
        var idx = 0
        if (pixelStride == 4) {
            // 快路径：逐行批量 JNI 读（复用 frameRowBytes），行内稀疏采样
            var row = frameRowBytes
            if (row == null || row.size < w * 4) row = ByteArray(w * 4)
            frameRowBytes = row
            for (ry in 0 until rows) {
                val y = min(h - 1, y0 + ry * FRAME_DIFF_STEP)
                buffer.position(y * rowStride)
                buffer.get(row, 0, w * 4)
                for (cx in 0 until cols) {
                    val x = min(w - 1, x0 + cx * FRAME_DIFF_STEP)
                    val off = x * 4
                    val v = (0xFF shl 24) or
                        ((row[off].toInt() and 0xFF) shl 16) or
                        ((row[off + 1].toInt() and 0xFF) shl 8) or
                        (row[off + 2].toInt() and 0xFF)
                    if (v != cur[idx]) diff++
                    cur[idx] = v
                    idx++
                }
            }
        } else {
            // 兜底：非 4 字节步长的逐点读（采样点稀疏，开销可接受）
            for (ry in 0 until rows) {
                val y = min(h - 1, y0 + ry * FRAME_DIFF_STEP)
                for (cx in 0 until cols) {
                    val x = min(w - 1, x0 + cx * FRAME_DIFF_STEP)
                    val off = y * rowStride + x * pixelStride
                    val v = (0xFF shl 24) or
                        ((buffer.get(off).toInt() and 0xFF) shl 16) or
                        ((buffer.get(off + 1).toInt() and 0xFF) shl 8) or
                        (buffer.get(off + 2).toInt() and 0xFF)
                    if (v != cur[idx]) diff++
                    cur[idx] = v
                    idx++
                }
            }
        }
        // 新建签名的全 0 初值与实际像素比对必然超限，首帧/采样区尺寸变化自动判"有变化"
        return diff.toFloat() / (cols * rows).coerceAtLeast(1)
    }

    // ==================== 识别与分析 ====================

    /**
     * 裁剪推理提示（像素尺寸版本，帧差采样区共用）：已知棋盘位置时只取棋盘外扩约
     * 1.2 格的区域；尺寸向下取 16 的倍数。返回 null 表示整帧。
     */
    private fun cropHint(frameW: Int, frameH: Int): DoubleArray? {
        val g = sessionGrid ?: return null
        val x0 = g.nx0 * frameW
        val y0 = g.ny0 * frameH
        val x1 = g.nx1 * frameW
        val y1 = g.ny1 * frameH
        val mx = (x1 - x0) / 8.0 * 1.2
        val my = (y1 - y0) / 9.0 * 1.2
        val cx0 = max(0.0, x0 - mx)
        val cy0 = max(0.0, y0 - my)
        val cx1 = min(frameW.toDouble(), x1 + mx)
        val cy1 = min(frameH.toDouble(), y1 + my)
        val w = ((cx1 - cx0).toInt() / 16) * 16
        val h = ((cy1 - cy0).toInt() / 16) * 16
        if (w < 64 || h < 64) return null
        return doubleArrayOf(cx0, cy0, cx0 + w, cy0 + h)
    }

    private fun cropHint(frame: Frame): DoubleArray? = cropHint(frame.width, frame.height)

    private fun handleFrame(frame: Frame) {
        // 引擎切换请求在 worker 帧循环里应用（不在 UI 线程释放/加载会话）；
        // 置于 paused/manual 早退之前——暂停/手动期间的切换请求不被无限推迟
        // （状态栏已提示"切换成功"而实际未生效）
        pendingEngine?.let { want ->
            pendingEngine = null
            if (want != engineName) switchEngine(want)
        }
        if (paused || manualMode) return
        // 停稳门槛：画面刚运动过（走子动画/切页过渡）时先等 MOTION_SETTLE_MS 静默
        // 再识别——过渡帧推理出来的是错误局面，白烧一轮还污染确认；常驻闪烁源
        // 导致永远等不到停稳时按 MOTION_SETTLE_MAX_MS 兜底放行（Cabinet 同款）
        val nowTs = System.currentTimeMillis()
        if (nowTs - lastMotionTs < MOTION_SETTLE_MS) {
            if (motionWaitStart == 0L) motionWaitStart = nowTs
            if (nowTs - motionWaitStart < MOTION_SETTLE_MAX_MS) return
        } else {
            motionWaitStart = 0L
        }
        // 保存最近一帧引用（Frame 像素独立分配，保存引用安全）：
        // 画面静止回调停摆时由 frameTick 重放它推进多帧确认
        lastFrame = frame
        if (engineName == ENGINE_ONNX) {
            handleFrameOnnx(frame)
            return
        }
        val yolo = yoloDetector ?: run {
            recMissStreak++
            if (recMissStreak == 1 || recMissStreak % 20 == 0) {
                setStatus("识别引擎初始化失败：请尝试重启应用（重装可修复）")
            }
            return
        }
        val now = System.currentTimeMillis()
        // 节拍器闸口：成本自适应间隔 + 失败退避（此前固定 250ms 在画面持续变化时
        // 背靠背整屏推理，真机热节流拖垮全系统——Cabinet 同款教训）
        if (!yoloPacer.canRecognizeNow(now)) return
        val pace = yoloPacer.describe()
        val crop = cropHint(frame)
        val t0 = System.currentTimeMillis()
        val mapped = try {
            yolo.detect(frame, crop)
        } catch (e: Exception) {
            Log.w(TAG, "yolo detect failed", e)
            null
        }
        val cost = System.currentTimeMillis() - t0
        if (mapped == null || mapped.pieceCount < MIN_RECOGNIZED_PIECES) {
            // 诊断识别行（YOLO 无五段计时，段耗时全 0；定位列标 yolo）
            diagLog?.appendRecognize(now, "yolo", SEG_NS_ZERO, cost, pace, ok = false,
                failReason = if (mapped == null) "检出失败" else "棋子过少(${mapped.pieceCount})")
            // 对局中已定位棋盘的首次失败多为走子动画过渡帧：不退避不烧 burst（Cabinet
            // 同款语义）；连续 3 次失败才判定棋盘真挪走/被遮挡——清会话网格回全屏重定位
            // （自愈。原实现失败即清网格：动画期每帧回全屏，反复全屏重定位白烧 CPU）
            val transient = sessionGrid != null && recMissStreak == 0
            yoloPacer.markEnd(now = System.currentTimeMillis(), costMs = cost,
                ok = false, transient = transient)
            recMissStreak++
            if (recMissStreak >= 3) sessionGrid = null
            if (!transient && (recMissStreak == 1 || recMissStreak % 10 == 0)) {
                setStatus("正在识别棋盘…\n请让棋盘完整无遮挡")
            }
            return
        }
        yoloPacer.markEnd(now = System.currentTimeMillis(), costMs = cost,
            ok = mapped.grid != null, transient = mapped.grid != null || sessionGrid != null)
        recMissStreak = 0
        // 悬浮窗遮挡判断沿用网格语义：用 YOLO 棋盘框更新会话网格（同时作为裁剪推理提示）
        sessionGrid = mapped.grid
        val result = RecognitionResult(
            mapped.canonical, mapped.screenRaw, mapped.orientation,
            AssistBoard.validate(mapped.canonical), 0, mapped.pieceCount, mapped.avgScore)
        // 诊断识别行（YOLO 成功路径；结果合法性沿用 issues 语义）
        diagLog?.appendRecognize(now, "yolo", SEG_NS_ZERO, cost, pace,
            ok = result.issues.isEmpty(),
            failReason = if (result.issues.isEmpty()) null else "非法×${result.issues.size}")
        Log.d(TAG, "rec(yolo): pieces=${mapped.pieceCount} orient=${mapped.orientation} " +
            "issue=${result.issues.size} dropped=${mapped.dropped}")
        when (tracker.onFrame(result)) {
            BoardTracker.Event.NEW_BOARD, BoardTracker.Event.NEW_GAME -> {
                cropUnstableStreak = 0
                // 画面变化已被识别成功消费：兜底 tick 不再重放（等下一次真实变化）
                screenChangedSinceRec = false
                onBoardConfirmed()
            }
            BoardTracker.Event.UNSTABLE -> {
                // 裁剪框内长时间不稳定（棋盘挪动后残框自锁）：回退全屏重新定位
                if (crop != null) {
                    cropUnstableStreak++
                    if (cropUnstableStreak >= 10) {
                        cropUnstableStreak = 0
                        sessionGrid = null
                    }
                } else {
                    cropUnstableStreak = 0
                }
                if (tracker.unstableStreak >= 15) {
                    setStatus("识别不稳定\n请让棋盘完整无遮挡\n画面稳定后自动恢复")
                }
            }
            BoardTracker.Event.SAME_BOARD -> {
                // 已确认局面与屏幕一致：本帧画面已消费，兜底 tick 可停重放
                screenChangedSinceRec = false
            }
        }
        // 同 ONNX：成功但仍未确认时续 burst，保持 300ms 级确认节奏（见 handleFrameOnnx）
        if (mapped.grid != null && tracker.confirmed == null) yoloPacer.requestBurst(4)
    }

    /**
     * ONNX 引擎识别一帧（主力引擎）：RTMPose 角点定位 + 全盘分类，产出后走与
     * YOLO 相同的确认链（tracker.onFrame）。帧管线（帧差/lastFrame/frameTick）不动，
     * 引擎替换只发生在本函数的"识别调用"层。
     */
    private fun handleFrameOnnx(frame: Frame) {
        val eng = onnxEngine
        if (eng == null || !eng.loaded) return // 模型加载中/已回退：跳帧
        val now = System.currentTimeMillis()
        // 节拍器闸口：间隔 = max(1s, 上次成本×2) × 失败退避。真机全图定位帧 ~1s 时
        // 自动拉长到 2~4s，杜绝背靠背推理；burst 期收紧为 cost×1.1 保持确认节奏
        if (!onnxPacer.canRecognizeNow(now)) return
        // 放行节拍快照：此刻的 pacer 状态即本帧被放行依据（识别行"节拍"列）
        val pace = onnxPacer.describe()
        val t0 = System.currentTimeMillis()
        val r = try {
            eng.recognize(frame)
        } catch (t: Throwable) {
            Log.w(TAG, "onnx recognize error", t)
            null
        }
        val cost = System.currentTimeMillis() - t0
        if (r == null) {
            // 诊断识别行（失败帧同样写，带定位标签/五段耗时/失败原因）
            diagLog?.appendRecognize(now, eng.lastPoseTag, eng.lastSegmentsNs(), cost,
                pace, ok = false, failReason = eng.lastFailReason ?: "未知")
            Log.d(TAG, "onnx recognize -> null (cost=$cost)")
            // 已定位棋盘下的失败多为走子动画过渡帧（悬空子/计数抖动）：按瞬时失败
            // 记账（不退避不烧 burst）、保留会话网格（棋盘没动，角点缓存与遮挡判断
            // 继续有效）；连续 3 次失败才判定棋盘真挪走/切了 App，强制角点重定位 +
            // 回全屏（自愈，Cabinet 同款语义）
            val transient = sessionGrid != null && recMissStreak == 0
            onnxPacer.markEnd(now = System.currentTimeMillis(), costMs = cost,
                ok = false, transient = transient)
            recMissStreak++
            if (recMissStreak >= 3) {
                if (recMissStreak == 3) diagLog?.appendEvent("自愈", "连续 3 帧识别失败→清角点缓存回全屏")
                eng.invalidateCorners()
                sessionGrid = null
            }
            if (!transient && (recMissStreak == 1 || recMissStreak % 10 == 0)) {
                setStatus("正在识别棋盘…\n请让棋盘完整无遮挡")
            }
            return
        }
        recMissStreak = 0
        // 角点包围盒换算会话网格（悬浮窗遮挡判断与 YOLO 裁剪提示同语义复用）。
        // 非法结果不可信——尤其不能用它更新遮挡网格：曾因切换 App 后旧网格残留，
        // 遮挡判断失准，识别吃到悬浮窗入镜的残缺画面形成死循环（Cabinet 教训）
        val grid = try {
            BoardGrid.fromPxCorners(
                r.boxPx[0].coerceIn(0.0, frame.width.toDouble()),
                r.boxPx[1].coerceIn(0.0, frame.height.toDouble()),
                r.boxPx[2].coerceIn(0.0, frame.width.toDouble()),
                r.boxPx[3].coerceIn(0.0, frame.height.toDouble()),
                frame.width, frame.height)
        } catch (e: Exception) { null }
        val result = RecognitionResult(
            r.canonical, r.screenRaw, r.orientation,
            AssistBoard.validate(r.canonical), 0, r.pieceCount, r.avgLogit)
        // 过渡帧也可能产出结构非法局面（悬空子被错读）：非法帧不清 sessionGrid
        // （棋盘没动，旧网格仍是当前最佳估计），连续非法由 invalidStreak 熔断强制
        // 角点重定位；棋盘真挪走由 r==null 路径自愈
        val issuesEmpty = result.issues.isEmpty()
        // 诊断识别行（非法帧按失败写，带原因——定位成功但棋子误读与定位失败是
        // 两类完全不同的故障，旧版一律"失败"读不出语义）
        diagLog?.appendRecognize(now, eng.lastPoseTag, eng.lastSegmentsNs(), cost, pace,
            ok = issuesEmpty, failReason = if (issuesEmpty) null else "非法×${result.issues.size}")
        // 记账：合法帧成功；非法帧在已定位棋盘下按过渡帧记账（不退避不烧 burst，
        // Cabinet 同款——悬空子被错读的过渡帧是确认路上的必要重试而非画面异常）
        onnxPacer.markEnd(now = System.currentTimeMillis(), costMs = cost,
            ok = issuesEmpty, transient = issuesEmpty || sessionGrid != null)
        if (issuesEmpty) {
            invalidStreak = 0
            sessionGrid = grid
            // 合法帧即视为画面已消费（frameTick 是否继续重放由 unstableStreak 决定）
            screenChangedSinceRec = false
        } else {
            invalidStreak++
            if (invalidStreak >= 3) {
                if (invalidStreak == 3) diagLog?.appendEvent("自愈", "连续 3 帧局面非法→强制全图重定位")
                // 幂等操作：连续非法期间每帧强制一次全图重定位（Cabinet 同款不清零）
                eng.invalidateCorners()
            }
        }
        Log.d(TAG, "rec(onnx): pieces=${r.pieceCount} orient=${r.orientation} " +
            "issue=${result.issues.size} ${r.elapsedMs}ms")
        when (tracker.onFrame(result)) {
            BoardTracker.Event.NEW_BOARD, BoardTracker.Event.NEW_GAME -> {
                cropUnstableStreak = 0
                onBoardConfirmed()
            }
            BoardTracker.Event.UNSTABLE -> {
                if (tracker.unstableStreak >= 15) {
                    setStatus("识别不稳定\n请让棋盘完整无遮挡\n画面稳定后自动恢复")
                }
            }
            BoardTracker.Event.SAME_BOARD -> {
                screenChangedSinceRec = false
            }
        }
        // 成功但仍未确认（候选累积中）：续 burst 保持 300ms 级确认节奏——角点缓存
        // 复用帧很便宜（实测 ~180ms），常规下限 1s 会把开局首次确认拖到 2s+；
        // 确认完成后不再续，burst 逐帧耗尽自然回归稳态（无空转风险）
        if (issuesEmpty && tracker.confirmed == null) onnxPacer.requestBurst(4)
    }

    /** 主页切换识别引擎（worker 帧循环里应用；切换后局面重新确认） */
    fun setRecognizerEngine(name: String) { pendingEngine = name }

    /**
     * 性能诊断开关（连线页"性能诊断"按钮，原仅 adb 改 shared_prefs 可达——真机
     * release 包没有 root 改不了）：开启后 ONNX 识别器每次识别输出分段计时
     * （logcat 过滤 AssistService）并落盘到 Download 目录的 md 文件（DiagLogWriter，
     * 用户从文件管理器直接取，无需 adb）。返回值 = 诊断文件路径（开启时为新建
     * 文件位置、关闭时为已封口文件位置；创建失败或关闭成功但拿不到路径时为 null），
     * 供应用内 Toast 标明位置。
     * 分段计时是识别器构造参数，切换须整体重建会话：先释放旧实例（native 会话
     * 泄漏防线，switchEngine 同款锁内释放），再走 initEngine 后台重载（engineGen
     * 代际守卫防旧 loader 覆盖），重载期间识别走跳帧逻辑。
     * 主线程调用（按钮点击路径）；release/initEngine 自身的线程纪律见其注释。
     */
    fun setBenchProfiling(on: Boolean): String? {
        config.benchProfiling = on
        Log.i(TAG, "bench profiling -> $on")
        // 诊断文件随开关新建/封口（连续切换时先封口旧文件防句柄泄漏）
        diagLog?.close()
        val newLog = if (on) DiagLogWriter(this) else null
        diagLog = newLog
        // 会话参数快照 + 开关事件：诊断回来先看这两行，参数对不对/何时开关一目了然
        newLog?.appendConfig(
            recognizer = engineName.uppercase(),
            searchDesc = if (searchModeIsTime) "时间制 ${config.searchTimeMs}ms" else "深度制 ${config.searchDepth} 层",
            multiPv = config.multiPv,
            hashMb = config.hashMb,
            confirmCount = config.confirmCount)
        newLog?.appendEvent("诊断开关", if (on) "开启" else "关闭")
        if (engineName != ENGINE_ONNX) return newLog?.displayPath
        synchronized(onnxEngineLock) {
            onnxEngine?.release()
            onnxEngine = null
        }
        initEngine(ENGINE_ONNX)
        return newLog?.displayPath
    }

    /**
     * 空闲预计算（β）开关（连线页设置行，热生效）：开启后对方回合预案搜索的结果
     * 进预判缓存，我方回合命中预判线零等待出着；关闭立即清缓存并回落常规行为
     * （不记预计算局面、不喂缓存）。主线程调用（按钮点击路径）。
     */
    fun setPrecomputeEnabled(on: Boolean) {
        config.precomputeEnabled = on
        precomputeEnabled = on
        Log.i(TAG, "precompute -> $on")
        if (!on) {
            ponderCache.clear()
            lastPreFen = null
        }
    }

    /** 按配置初始化识别引擎；onnx 模型加载重（~21.5MB），放后台线程，期间帧走跳过逻辑 */
    private fun initEngine(name: String) {
        engineName = name
        if (name != ENGINE_ONNX) return
        // 加载代际：ONNX→YOLO→ONNX 快速切换时两个 loader 都可能通过 engineName 校验，
        // 旧 loader 会覆盖新 loader 的会话（旧者永不 release 泄漏 native 内存）；
        // 以代际标识让过期 loader 自行释放。自增持锁：与 onDestroy 的代际失效
        // （engineGen++，体检 P0）并发时不丢增——丢增会让两个 loader 同代际、
        // 旧者覆盖新者且永不 release
        val gen = synchronized(onnxEngineLock) { ++engineGen }
        Thread {
            // profiling 由 AssistConfig.benchProfiling 控制（诊断开关，连线页"性能
            // 诊断"按钮切换，切换经 setBenchProfiling 重建引擎后生效）；诊断识别行
            // 的写行收口在服务层（handleFrameOnnx），识别器只暴露分段耗时快照
            val eng = OnnxBoardRecognizer(assets, profiling = config.benchProfiling)
            val loadStart = System.currentTimeMillis()
            val ok = try { eng.load() } catch (t: Throwable) {
                Log.w(TAG, "onnx load threw", t); false
            }
            synchronized(onnxEngineLock) {
                // 期间已被切换走或已有更新的加载批次：释放会话（二次校验与赋值同锁）
                if (engineName != ENGINE_ONNX || gen != engineGen) {
                    eng.release()
                    return@Thread
                }
                onnxEngine = if (ok) eng else null
            }
            if (!ok) {
                engineName = ENGINE_YOLO
                setStatus("ONNX 引擎加载失败\n已回退 YOLO 识别")
            }
            diagLog?.appendEvent("ONNX加载",
                if (ok) "成功，${System.currentTimeMillis() - loadStart}ms"
                else "失败（${System.currentTimeMillis() - loadStart}ms）→ 回退 YOLO")
            Log.i(TAG, "onnx engine: ${if (ok) "ready" else "load failed, fallback to yolo"}")
        }.start()
    }

    /** 切换引擎：释放旧 ONNX 会话、重置跟踪状态（两引擎输出细节有差异，重新确认更稳） */
    private fun switchEngine(want: String) {
        Log.i(TAG, "switch engine: $engineName -> $want")
        diagLog?.appendEvent("识别引擎切换", "$engineName → $want")
        tracker.reset()
        resetSuggestionState()
        // 节拍器归零：新引擎首识别立即放行，旧引擎的成本历史/退避不带入
        onnxPacer.reset()
        yoloPacer.reset()
        synchronized(onnxEngineLock) {
            onnxEngine?.release()
            onnxEngine = null
        }
        sessionGrid = null
        recMissStreak = 0
        cropUnstableStreak = 0
        invalidStreak = 0
        screenChangedSinceRec = true
        engineName = want
        if (want == ENGINE_ONNX) initEngine(want)
    }

    private fun onBoardConfirmed() {
        val confirmed = tracker.confirmed ?: return
        // 克隆快照：与 tracker 确认基线/history 锚点解耦——手动模式原地改子
        // （onManualCellTap）不得同步改写 tracker 的确认基线与悔棋锚点
        currentCanonical = AssistBoard.clone(confirmed.canonical)
        currentPieces = flatten(confirmed.canonical)
        currentOrientation = confirmed.orientation
        currentFen = AssistBoard.toFen(confirmed.canonical, tracker.redGo)
        resetSuggestionState()
        history.addLast(HistoryEntry(confirmed, tracker.redGo, currentFen))
        if (history.size > 60) history.removeFirst()
        // 对局局面不进 logcat（旁路泄露面；诊断日志开启时已有同等信息落盘）
        diagLog?.appendEvent("棋盘确认", currentFen)
        postRender()
        scheduleAnalysis()
        coachOnConfirm()
    }

    private fun flatten(p: Array<IntArray>): IntArray {
        val out = IntArray(90)
        for (y in 0 until 10) for (x in 0 until 9) out[y * 9 + x] = p[y][x]
        return out
    }

    /** 重置建议状态：局面/轮次变化后，旧的分析结果与成熟度跟踪全部作废 */
    private fun resetSuggestionState() {
        lastAnalysis = null
        selectedCandidate = 0
        bookMoves = null
        stableUcci = null
        stableSince = 0L
        searchSettled = false
        precomputeHit = false
        // 渲染特征值一并作废：新局面的第一条 info 行必须触发渲染
        lastRenderedDepth = -1
        lastRenderedBest = null
    }

    /** MoveChinese.describe 容错版：解析失败时原样返回 UCCI */
    private fun describeSafe(fen: String, ucci: String): String =
        try { MoveChinese.describe(fen, ucci) } catch (e: Exception) { ucci }

    /**
     * 分析调度（worker 线程）：我方回合先查开局库（与对弈同款，命中即秒出且不占用
     * 引擎），未命中先查预判缓存（空闲预计算 β），再走引擎深度搜索；对方回合引擎
     * 预案（预计算开 = 搜索结果进预判缓存，供对方落子命中时零等待出着）。
     */
    private fun scheduleAnalysis() {
        workerHandler.post {
            val canonical = currentCanonical ?: return@post
            val fen = currentFen
            if (fen.isEmpty()) return@post
            val redGo = tracker.redGo
            val myTurn = redGo == mySideIsRed()
            if (myTurn) {
                val moves = queryBook(canonical, redGo)
                if (!moves.isNullOrEmpty()) {
                    bookMoves = moves
                    // 开局库命中回合无 cp 基准（库路径不发引擎搜索）——显式清空，
                    // 防批评读到上一回合残留基准把账算错（2026-11-30 红队/完备性审查）
                    coachBaselineCp = null
                    coachBaselineMate = null
                    coachBaselineDepth = 0
                    mainHandler.post { postRender() }
                    return@post
                }
                // 空闲预计算（β）：桔库未命中后查预判缓存——对方思考期同参搜索过的
                // 预判线，若其首着 applyUcci 后与识别确认 FEN 全串相等，说明对方走了
                // 预判着：我方建议零等待直接显示且**不再发引擎请求**（缓存即同参完整
                // 搜索结果，等价于"这次搜索已提前完成"，省一次搜索即省发热）。分数/
                // 深度沿用预判线（预判着法就是该线假设的对方应着，评估对我方局面直接
                // 有效）；识别误读的局面自然套不中 → miss 走常规搜索，无误报空间
                if (precomputeEnabled) {
                    val hit = ponderCache.pick(fen)
                    if (hit != null && hit.pv.size >= 2) {
                        val ourPv = hit.pv.drop(1)
                        val best = ourPv.first()
                    lastAnalysis = AnalysisResult(fen, redGo, best,
                        listOf(AnalysisLine(1, hit.depth, hit.redScoreCp, hit.mateIn, ourPv)))
                    // 深算结果直接成熟定着（✓），无需走 SUGGEST_STABLE_MS 等待
                    searchSettled = true
                    stableUcci = best
                    stableSince = System.currentTimeMillis()
                    precomputeHit = true
                    // 教练批评基准同点记录：预判线分数="对方走预判着后"的评估，换算
                    // 我方视角即我方回合合法基线（β命中回合批评可用）
                    coachBaselineCp = (if (mySideIsRed()) hit.redScoreCp else -hit.redScoreCp)
                        .coerceIn(-COACH_MATE_CLAMP, COACH_MATE_CLAMP)
                    coachBaselineMate = hit.mateIn?.let { if (mySideIsRed()) it else -it }
                    coachBaselineDepth = hit.depth
                    diagLog?.appendEvent("预判命中", fen)
                        mainHandler.post { postRender() }
                        return@post
                    }
                }
            }
            bookMoves = null
            if (!engineReady) {
                mainHandler.post { setStatus(engineErrorText ?: "引擎预热中…") }
                return@post
            }
            // 对方回合预案搜索（同参）：记住局面 FEN，onSearchDone 据此把最终结果
            // 喂进预判缓存（预计算关闭时不记，缓存也不消费）
            if (!myTurn && precomputeEnabled) lastPreFen = fen
            analysisEngine?.request(fen)
            if (myTurn) mainHandler.post { setStatus("引擎思考中…") }
        }
    }

    /** 查询开局库（惰性初始化；仅 worker 线程调用）。异常时降级为 null（走引擎）。 */
    private fun queryBook(canonical: Array<IntArray>, redGo: Boolean): List<BookData>? {
        if (openBookFailed) return null
        val book = openBook ?: try {
            BHOpenBook(this).also { openBook = it }
        } catch (t: Throwable) {
            Log.w(TAG, "openbook init failed", t)
            openBookFailed = true
            return null
        }
        return try {
            book.query(Zobrist.getZobristFromBoard(canonical, redGo), redGo, OpenBook.SortRule.BEST_SCORE)
        } catch (t: Throwable) {
            Log.w(TAG, "book query failed", t)
            null
        }
    }

    // ==================== 空闲预计算（β，v3.3） ====================

    /**
     * 开关（连线页设置行热切换；onCreate 自 config 对齐初值，默认开）。关闭 =
     * 不记预计算局面、不喂缓存、命中查询跳过——行为与 v3.2 完全一致。
     */
    @Volatile private var precomputeEnabled = true

    /**
     * 最近一次对方回合（预计算）请求的 FEN：onSearchDone 据此把该次搜索的最终
     * 结果喂进预判缓存。@Volatile 跨线程（worker 写 / 引擎线程读，与 currentFen
     * 同款约定）。
     */
    @Volatile private var lastPreFen: String? = null

    /** 预判命中标记：命中路径给候选文案加"（预判β）"后缀；resetSuggestionState 清零 */
    @Volatile private var precomputeHit = false

    private val ponderCache = PonderCache()

    // 诊断引擎行的局面级计时（诊断开关关闭时仅空转赋值，开销可忽略）
    @Volatile private var engineRowFen: String? = null
    @Volatile private var engineRowStartTs = 0L
    @Volatile private var engineRowDepth = -1

    private val analysisListener = object : AnalysisEngine.Listener {
        override fun onEngineReady() {
            engineReady = true
            engineErrorText = null
            setStatus("识别中")
            scheduleAnalysis()
        }

        override fun onSearchUpdate(result: AnalysisResult) {
            if (result.fen != currentFen) return
            lastAnalysis = result
            // 成熟度跟踪：最佳着法连续未变化超过阈值 => 定着（绿箭头）
            val best = result.lines.firstOrNull()?.pv?.firstOrNull() ?: result.bestUcci
            val prevSettled = searchSettled
            if (best != stableUcci) {
                stableUcci = best
                stableSince = System.currentTimeMillis()
                searchSettled = false
            }
            // 引擎 info 行节流（根因 4）：每条含分数的 info 行不再无条件全量渲染，
            // 只在深度变化 / 最佳着变化 / 成熟度翻转时渲染，另配 120ms 节流兜底。
            // 深度取第一线（与渲染展示的 line.depth 语义一致，多线深度同步爬升）
            val depth = result.lines.firstOrNull()?.depth ?: 0
            if (depth != lastRenderedDepth || best != lastRenderedBest || prevSettled != searchSettled) {
                lastRenderedDepth = depth
                lastRenderedBest = best
                throttledPostRender()
            }
            // 诊断引擎行：同局面深度每推进一档写一行（与渲染节流同口径，不会刷屏）
            if (result.fen != engineRowFen) {
                engineRowFen = result.fen
                engineRowStartTs = System.currentTimeMillis()
                engineRowDepth = -1
            }
            if (depth != engineRowDepth) {
                engineRowDepth = depth
                diagLog?.appendEngine(result.fen, depth,
                    System.currentTimeMillis() - engineRowStartTs, result.bestUcci, done = false)
            }
        }

        override fun onSearchDone(result: AnalysisResult) {
            // 空闲预计算（β）：对方回合预计算搜索的最终结果进预判缓存。必须在下方
            // currentFen 同局面守卫**之前**——bestmove 返回时局面多半已推进（对方落子
            // 已被确认），守卫会把预计算结果当过期挡掉。只喂**完整跑完**的搜索：
            // interrupted=对方秒落子/闪电出着打断了它，行数浅不值得缓存（扫描 P2-1，
            // 此门槛同时覆盖深度制与时间制）
            if (precomputeEnabled && result.fen == lastPreFen && !result.interrupted) {
                ponderCache.feed(result.fen, result)
            }
            if (result.fen != currentFen) return
            lastAnalysis = result
            // 常规搜索结果落定即覆盖命中种子（扫描 P3-2）：此后展示的是真实搜索，
            // "（预判β）"标记不得残留张冠李戴
            precomputeHit = false
            searchSettled = true
            diagLog?.appendEngine(result.fen, result.bestLine?.depth ?: 0,
                System.currentTimeMillis() - engineRowStartTs, result.bestUcci, done = true)
            // 状态文案回"识别中"并渲染（成熟度翻转暂定→定着由渲染体现）；
            // setStatus 内部统一走 postRender 管线，重复 postRender 已合并，无双渲染
            setStatus("识别中")
            coachOnSearchDone(result)
        }

        override fun onEngineError(message: String) {
            Log.w(TAG, "engine error: $message")
            diagLog?.appendEvent("引擎异常", if (message.length > 40) message.take(40) + "…" else message)
            if (overlayClosed) return
            // 引擎已不可用：错误显示到状态栏与通知栏，不再静默（超长信息截断，避免占满左列）
            engineReady = false
            val short = if (message.length > 40) message.take(40) + "…" else message
            engineErrorText = short
            setStatus("引擎异常：$short")
        }
    }

    // ==================== 悬浮窗 ====================

    private fun ensureOverlay(): OverlayPanelView? {
        if (overlayPanel != null) return overlayPanel
        // ⚠⚠ 雷区（用户实测两轮的顽固 bug 根因，勿删此守卫）：面板只允许在录屏会话
        // 内"新建"。本服务是 bind-only 也会被创建（连线页 bindService，未授权录屏），
        // 此时 overlayClosed=false（字段初值）、悬浮窗权限已授予（首次使用后），任何
        // postRender——onServiceConnected 的 setSearchMode、引擎加载失败的 setStatus——
        // 都会走到这里把悬浮窗建出来：用户重开 App，悬浮窗"自动跳出"，而非点击
        // "开始屏幕识别"后出现。不变量：面板生命周期 ⊆ 录屏会话生命周期
        // （startCapture 拿到 mediaProjection 后第一帧建窗；stopGuidance/releaseCapture
        // 收会话）。已存在面板的"更新"不受此守卫影响（录屏被系统停止后面板仍显示
        // 收场提示，点关闭或退出才移除）。
        if (mediaProjection == null) return null
        if (!android.provider.Settings.canDrawOverlays(this)) return null
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val panel = OverlayPanelView(this)
        // 显示大小档（#20）：子根整体等比缩放，窗口仍 WRAP_CONTENT 自适应
        panel.contentScale = overlayScale.factor
        val dm = screenMetrics()
        // ⚠ 坐标系：TYPE_APPLICATION_OVERLAY 的 x/y 原点在"内容区"顶部（不含状态栏），
        // 而 screenMetrics() 返回物理整屏（realMetrics）——用物理高度落位会把面板底部
        // 裁出屏（模拟器实测底部差 66px）。落位/钳制/位置归一化统一用内容区尺寸；
        // dm（物理尺寸）仅用于 config.frameSize 的识别坐标系语义（勿混用）
        val availW = resources.displayMetrics.widthPixels
        val availH = resources.displayMetrics.heightPixels
        // 面板标准档尺寸（对齐 Cabinet 392dp 三列契约）：总宽 392dp
        // （6+114+4+171+2+90+6），高约 222dp（2026-11-30 由 197→222dp：左列新增
        // "见招拆招"行；与 overlay_panel.xml 头注释、OverlayPanelViewRenderTest
        // 高度断言三处同步不得漂移）。显示大小档在此乘系数，仅用于建窗默认落位/
        // 钳制——窗口本体 WRAP_CONTENT，真实 frame 由视图测量（含 contentScale）决定。
        // ⚠ 注释算式加和是 393，以代码值 dp(392) 为准
        val panelW = (panel.dp(392) * overlayScale.factor).toInt()
        val panelH = (panel.dp(222) * overlayScale.factor).toInt()
        // 位置恢复：hasOverlayPos=false（从未拖动过）走默认底部中央；true 时按归一化
        // 值恢复（允许负/超 1——贴边停靠会挂进状态栏/导航栏区域，恢复后由钳制归位）
        val savedPos = if (config.hasOverlayPos) config.overlayPos else null
        // 默认位置：屏幕底部中央的空白区（多数象棋 App 棋盘下方有空余区域，
        // 不遮挡棋盘）；持久化位置按旧面板尺寸归一化，面板尺寸变化后可能整体出屏
        // => 钳回（拖动/落位共用 OverlayPanelView.clampX/Y 同一口径：四向均允许
        // 贴边停靠，保留 PARK_KEEP_DP 可抓取）
        val keepPx = panel.dp(OverlayPanelView.PARK_KEEP_DP)
        val x = (if (savedPos == null) (availW - panelW) / 2 else (savedPos.first * availW).toInt())
            .let { OverlayPanelView.clampX(it, panelW, availW, keepPx) }
        val y = (if (savedPos == null) availH - panelH else (savedPos.second * availH).toInt())
            .let { OverlayPanelView.clampY(it, panelH, availH, keepPx) }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            // FLAG_SECURE（防闪烁根治，任务书任务三 1）：secure 层从录屏/截屏/MediaProjection
            // 虚拟屏的合成中整体剔除——悬浮窗照常显示给用户眼睛，但永不入镜，抓帧零闪烁、
            // 识别看到完整棋盘。预期副作用：用户手动截屏截不到悬浮窗；模拟器 adb screencap
            // 整体失败（RC=1 零字节）属 secure 语义，不是 bug
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_SECURE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            this.x = x
            this.y = y
        }
        panel.onAction = { action ->
            // 线程收敛（识别管线互不干扰）：除 CLOSE 外全部动作 post 到 worker 执行。
            // UNDO/FLIP_TURN/MANUAL 会写 tracker/currentFen/history 等识别状态，这些
            // 状态的生产者（handleFrame → tracker.onFrame）都在 worker 线程——UI 线程
            // 直接写与帧循环存在数据竞争；post 后与识别任务同队列串行化。
            // CLOSE 需 removeView（必须 UI 线程），保持主线程执行
            if (action == OverlayAction.CLOSE) onOverlayAction(action)
            else workerHandler.post { onOverlayAction(action) }
        }
        // 手动点格 post 到 worker（与 onAction 同策略）：onManualCellTap 写
        // currentCanonical/history/tracker，与帧循环并发会撕裂 ArrayDeque（原实现
        // 在 UI 线程原地改，与 post 到 worker 的 UNDO/FLIP 双线程并发写）
        panel.onCellTap = { x, y -> workerHandler.post { onManualCellTap(x, y) } }
        panel.onDragStateChange = { dragging ->
            userDragging = dragging
            // 拖动结束即时重算遮挡（黄字沿变化显隐），不等 ≤700ms 的下一帧/tick
            if (!dragging) workerHandler.post { recomputeOcclusion() }
        }
        // attach 前预应用主题（背景/文字色部分路径在 attach 前设置不生效——
        // Cabinet 踩坑教训 ②，addView 后还需 panel.post 二次应用）
        panel.applyTheme(OverlayTheme.fromKey(config.overlayTheme))
        panel.setDragHandle(params, wm) {
            // hasOverlayPos 哨兵位：归一化值允许为负（贴边上探挂进状态栏区域），
            // "保存过没有"不能再靠负值判断（2026-11-02 扫描 P1-1）
            config.hasOverlayPos = true
            config.overlayPos = params.x.toFloat() / availW to params.y.toFloat() / availH
        }
        wm.addView(panel, params)
        // 入场动效：淡入 + 1.02→1 缩放（150ms；只做出现提示，禁持续动画/循环光效）
        panel.alpha = 0f
        panel.scaleX = 1.02f
        panel.scaleY = 1.02f
        panel.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(150).start()
        // attach 后再应用一次主题（同 Cabinet：attach 前设置在悬浮窗上部分不生效）
        panel.post { panel.applyTheme(OverlayTheme.fromKey(config.overlayTheme)) }
        overlayPanel = panel
        overlayParams = params
        windowManager = wm
        return panel
    }

    /** 面板是否压住已定位棋盘（FLAG_SECURE 后不影响识别，黄字纯属引导用户移开） */
    @Volatile private var panelOccluded = false

    /**
     * 遮挡几何重算（worker 线程）：沿变化才 postRender（渲染事件驱动，无 TTL 无计时器）。
     * 调用点：onImageAvailable 入口（每真实帧）、frameTick（每 700ms 兜底——合成器
     * 停帧后 ImageReader 不再回调，网格由 tick 重放路径更新时本函数是唯一刷新通道，
     * 缺它则黄字冻结在旧值；2026-11-20 误报轮补齐）、拖动结束（松手即刷新）。
     */
    private fun recomputeOcclusion() {
        val occ = !userDragging && overlayIntersectsBoard()
        val cocc = !coachDragging && coachIntersectsBoard()
        if (occ != panelOccluded || cocc != coachOccluded) {
            panelOccluded = occ
            coachOccluded = cocc
            Log.i(TAG, "board occlusion: panel=$occ coach=$cocc")
            postRender()
        }
    }

    /** 切换悬浮窗主题（连线页"悬浮窗主题"按钮循环调用）：持久化 + 已建面板/教练窗即时换肤 */
    fun applyOverlayTheme(theme: OverlayTheme) {
        config.overlayTheme = theme.key
        overlayPanel?.applyTheme(theme)
        coachView?.applyTheme(theme)
    }

    /**
     * 切换悬浮窗显示大小档（连线页"悬浮窗大小"按钮循环调用）：持久化 + 已建
     * 主面板/教练窗即时等比缩放。#20 修正：窗口仍 WRAP_CONTENT，两窗测量上报
     * 缩放后尺寸、frame 自动收缩；这里按新档位的估算尺寸重钳位置，遮挡判定由
     * 后续帧/tick 按实测宽高自愈。
     */
    fun applyOverlayScale(scale: OverlayScale) {
        config.overlayScale = scale
        overlayScale = scale
        val wm = windowManager ?: return
        val availW = resources.displayMetrics.widthPixels
        val availH = resources.displayMetrics.heightPixels
        overlayPanel?.let { panel ->
            panel.contentScale = scale.factor
            val p = overlayParams ?: return@let
            val keepPx = panel.dp(OverlayPanelView.PARK_KEEP_DP)
            val w = (panel.dp(392) * scale.factor).toInt()
            val h = (panel.dp(222) * scale.factor).toInt()
            p.x = OverlayPanelView.clampX(p.x, w, availW, keepPx)
            p.y = OverlayPanelView.clampY(p.y, h, availH, keepPx)
            wm.updateViewLayout(panel, p)
        }
        coachView?.let { view ->
            view.contentScale = scale.factor
            val p = coachParams ?: return@let
            val keepPx = view.dp(OverlayPanelView.PARK_KEEP_DP)
            val w = (view.dp(360) * scale.factor).toInt()
            val h = (view.dp(150) * scale.factor).toInt()
            p.x = OverlayPanelView.clampX(p.x, w, availW, keepPx)
            p.y = OverlayPanelView.clampY(p.y, h, availH, keepPx)
            wm.updateViewLayout(view, p)
        }
        workerHandler.post { recomputeOcclusion() }
    }

    /** 悬浮窗面板是否"明显压在棋盘上"（相交面积/面板面积 ≥1/4 才算挡，见
     *  BoardGrid.panelOccludesBoard 口径注释——任意相交旧判据的擦边误报已根治） */
    private fun overlayIntersectsBoard(): Boolean {
        val panel = overlayPanel ?: return false
        val params = overlayParams ?: return false
        val (fw, fh) = config.frameSize
        return BoardGrid.panelOccludesBoard(
            params.x, params.y, panel.width, panel.height, sessionGrid, fw, fh,
        )
    }

    /** 切换候选着法（变招按钮/点迷你棋盘/库命中态三连击的共用入口） */
    private fun cycleCandidate() {
        val n = maxOf(bookMoves?.size ?: 0, lastAnalysis?.lines?.size ?: 0)
        if (n > 0) {
            selectedCandidate = (selectedCandidate + 1) % n
            postRender()
        }
    }

    /**
     * 三连击小棋盘（0.7s 内连点三下；2026-11-16 改三连击与"三变"语义一致，
     * 2026-11-20 再收紧 1s→0.7s 防裹进慢速切候选节奏）= 单次三变解析：临时
     * MultiPV=3 重搜当前局面，常规变招档不变，下一局面自动回落（引擎侧单次
     * 多路槽按 FEN 配对消费一次）。开局库命中时渲染优先展示
     * 库内候选、引擎三变不可见——落回候选切换，保持每次点击都有响应。
     */
    private fun onTripleTap() {
        if (paused || manualMode) return
        val fen = currentFen
        if (fen.isEmpty() || !engineReady) return
        if (tracker.redGo == mySideIsRed() && !bookMoves.isNullOrEmpty()) {
            cycleCandidate()
            return
        }
        selectedCandidate = 0
        analysisEngine?.requestOneShotPv(fen, 3)
        diagLog?.appendEvent("档位", "三连击三变：临时 MultiPV=3 重搜当前局面")
        setStatus("临时三变解析…")
    }

    private fun onOverlayAction(action: OverlayAction) {
        when (action) {
            OverlayAction.PAUSE -> {
                paused = !paused
                if (paused) coachReset() // 停止指导=教练窗同步静默（三态协议：paused→清空）
                setStatus(if (paused) "已停止指导\n点『继续』恢复" else "继续指导")
            }
            OverlayAction.CLOSE -> {
                // 关闭悬浮窗：停止录屏、移除面板、停止指导（与录制耦合，之后可在连线页重新授权启动）
                stopGuidance()
            }
            OverlayAction.CYCLE_CANDIDATE -> cycleCandidate()
            OverlayAction.TRIPLE_ANALYSIS -> onTripleTap()
            OverlayAction.UNDO -> undoOneStep()
            OverlayAction.MANUAL -> toggleManualMode()
            OverlayAction.FLIP_TURN -> {
                // 更新棋局（原"轮次"）：识别差分偶发失败会让 redGo 卡在旧值（显示"轮到对方走"
                // 而实际轮到我方），一键翻转并按新轮次重建 FEN、重新查库/启动引擎
                tracker.redGo = !tracker.redGo
                resetSuggestionState()
                coachReset() // 轮次翻转：旧基准与解读按错误归属作废
                val canonical = currentCanonical
                if (canonical != null) {
                    currentFen = AssistBoard.toFen(canonical, tracker.redGo)
                }
                postRender()
                scheduleAnalysis()
                setStatus("棋局已更新\n现${if (tracker.redGo == mySideIsRed()) "轮到我方走" else "轮到对方走"}")
            }
            OverlayAction.CYCLE_STRENGTH -> cycleStrength()
            OverlayAction.CYCLE_TIME -> cycleTime()
            OverlayAction.CYCLE_HASH -> cycleHash()
            OverlayAction.CYCLE_ENGINE -> {
                // 识别引擎热切换：经 pendingEngine 在 worker 帧循环应用（不在 UI 线程
                // 释放/加载会话），切换后 tracker 重置、局面重新确认。
                // 同步落盘：悬浮窗热切换不写回配置的话，重开连线页（AssistActivity
                // onServiceConnected 按配置下发）会把热切换静默回滚
                val want = if (engineName == ENGINE_ONNX) ENGINE_YOLO else ENGINE_ONNX
                AssistConfig(this).recognizerEngine = want
                setRecognizerEngine(want)
                setStatus("切换识别引擎：${if (want == ENGINE_ONNX) "ONNX 角点式" else "YOLO 检测式"}\n切换后重新确认棋盘")
            }
            OverlayAction.CYCLE_MULTIPV -> cycleMultiPv()
            OverlayAction.FLASH_STOP -> {
                // 闪电出着：打断当前搜索立即采纳最优；空闲/新局面排队中为 no-op，
                // 按实际结果提示（无脑提示"已出着"会误导用户等待一个不会来的 bestmove）
                val flashed = analysisEngine?.flashStop() == true
                setStatus(if (flashed) "闪电出着：已打断搜索，采纳当前最优"
                else "闪电出着：当前没有思考中的搜索")
            }
            OverlayAction.TOGGLE_COACH -> {
                // 见招拆招开关：会话级不持久化（重开会话默认关）；关闭态零开销
                //（两处触发点 early-return，主面板行为零变化）。无棋盘时开窗被
                // coachAutoShown 门槛挡住（窗口 hidden 直到首次棋盘确认）
                coachVisible = !coachVisible
                diagLog?.appendEvent("教练窗", if (coachVisible) "开启" else "关闭")
                if (coachVisible) {
                    coachAutoShown = true
                    mainHandler.post { ensureCoachWindow() }
                } else {
                    mainHandler.post { removeCoachWindow() }
                }
                postRender()
            }
        }
    }

    // ==================== 见招拆招教练窗（窗口与触发，2026-11-30） ====================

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
    private fun coachOnConfirm() {
        if (!coachVisible || overlayClosed || paused || manualMode) return
        val myRed = mySideIsRed()
        // ② 识别健康闸门（与 renderOverlay 建议行 recHealthy 同口径）
        if (recMissStreak != 0 || tracker.unstableStreak >= 5) return
        // ③ 走子方判定：history 已含本条确认，上一条=倒数第二
        val prev = if (history.size >= 2) history[history.size - 2] else run {
            coachReset(); return
        }
        val confirmed = tracker.confirmed ?: run { coachReset(); return }
        val mySideInt = if (myRed) 1 else 0
        when (AssistBoard.movedSide(prev.result.canonical, confirmed.canonical)) {
            mySideInt -> { coachPendingPlain = false; return } // 我方走：保留指导内容，批评由 P2 收敛点接手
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
            Log.w(TAG, "coach move validation error", t); false
        }
        if (!legal) { coachReset(); return }
        val ucci = "${'a' + from.first}${9 - from.second}${'a' + to.first}${9 - to.second}"
        val afterBoard = Board().apply { restoreFromFEN(currentFen) }
        // 量化基准在 P1 我方回合收敛点预存（coachEffectBaselineCp，见
        // coachOnSearchDone 我方分支）；开局库命中回合被显式清空=无基准，
        // P2 收敛点量化行自动退化为纯应着行（宁缺毋滥，防拿错局面算账）
        val note = ThreatNarrative.interpretOpponentMove(beforeBoard, afterBoard, ucci, myRed)
        coachLastPlain = false
        coachPendingPlain = false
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
        coachPendingPlain = true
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
    private fun coachOnSearchDone(result: AnalysisResult) {
        if (!coachVisible || overlayClosed || paused || manualMode) return
        // 困毙/无着可走（引擎合法返回 (none)）：对局已尽，教练清窗静默
        if (result.bestUcci == "(none)") { coachReset(); return }
        val myRed = mySideIsRed()
        val myTurn = tracker.redGo == myRed
        val line = result.bestLine ?: return
        val myCp = if (myRed) line.redScoreCp else -line.redScoreCp
        val myMate = line.mateIn?.let { if (myRed) it else -it }
        if (myTurn) {
            // 基准记录（仅完整收敛的常规搜索；开局库回合不走此处→批评跳过）。
            // v2：同一读数兼作指导态量化基准（对方着后胜率变化的"走前"锚点）
            coachBaselineCp = myCp.coerceIn(-COACH_MATE_CLAMP, COACH_MATE_CLAMP)
            coachBaselineMate = myMate
            coachBaselineDepth = line.depth
            coachEffectBaselineCp = coachBaselineCp
            return
        }
        // ---- 对方回合收敛（P2=我方刚走完；对方着法已在确认点解读）----
        // v2 三合一之二/之三：效果量化行（胜率 X%→Y%）+ 应着行（建议 {top-1}）
        // ——与主面板绿箭头同源同值（同一 lastAnalysis.bestLine），非新增预告。
        // 应着名=bestLine PV 首手（与主面板建议行同源口径；bestUcci 恒非 null）：
        // describeSafe 容错解析失败原样返回
        val suggestName = describeSafe(currentFen, line.pv.firstOrNull() ?: result.bestUcci ?: "")
        val myWr = coachWinRateOf(myCp.toDouble())
        val effectBase = coachEffectBaselineCp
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
        if (coachPendingPlain) {
            coachPendingPlain = false
            // 平淡三联门槛（v2 重排）：确认点已判"无概念句+无悬挂"，此处只查
            // 分数门槛（劣化 ≥0.3 兵→主面板优势已暴跌，平淡句防打脸静默）+限频。
            // 门槛通过 → 平淡句出窗（量化行带应着，信息量不再为零）
            if (!coachLastPlain && Companion.coachPlainAllowed(
                    effectBase ?: myCp, myCp,
                )
            ) {
                coachLastPlain = true
                updateCoachWindow(CoachModel("对方这步没有直接威胁", QiTone.NONE, effectText))
                return
            }
            // 门槛不过：静默保留指导内容（不覆盖）
            return
        }
        // ---- 批评线（口径不动：80cp 曲线+质量闸门+mate 四分支）----
        val baselineCp = coachBaselineCp ?: return // 无基准（开局库命中回合）：跳过批评
        if (!Companion.coachQualityGate(result.interrupted, line.depth, coachBaselineDepth)) return
        val bad = coachIsBadMove(baselineCp, coachBaselineMate, myCp, myMate)
        if (bad) {
            // 批评（2026-11-30 拍板）：徽章式损失（学习模式纠正态"欠佳"同词）+
            // 量化行（v2：胜率变化，"为什么"的引擎实测口径）+威胁预告行。
            val lossCp = (baselineCp - myCp).coerceAtLeast(0)
            val afterBoard = Board().apply { restoreFromFEN(currentFen) }
            val threat = ThreatNarrative.threat(
                afterBoard, line.pv, myRed, subject = ThreatNarrative.SUBJECT_OPPONENT,
            )
            val wrBase = coachWinRateOf(baselineCp.toDouble())
            coachLastPlain = false
            coachPendingPlain = false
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

    /**
     * 批评判定：委托伴生对象纯函数 [Companion.coachIsBadMove]（口径与四分支
     * 说明见彼处；单测直测纯函数）。
     */
    private fun coachIsBadMove(
        baselineCp: Int, baselineMate: Int?, ourCp: Int, ourMate: Int?,
    ): Boolean = Companion.coachIsBadMove(baselineCp, baselineMate, ourCp, ourMate)

    /** 见招拆招状态清理（undo/手动/更新轮次/换局/困毙/终止）：基准作废+窗内容清占位 */
    private fun coachReset() {
        coachBaselineCp = null
        coachBaselineMate = null
        coachBaselineDepth = 0
        coachEffectBaselineCp = null
        coachLastPlain = false
        coachPendingPlain = false
        if (coachVisible) updateCoachWindow(null)
    }

    /** 创建教练窗（主线程，对齐 Cabinet ensureDetailWindow 机制）；已存在则直接复用 */
    private fun ensureCoachWindow(): OverlayCoachView? {
        if (overlayClosed) return null
        if (!android.provider.Settings.canDrawOverlays(this)) return null
        coachView?.let { return it }
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val view = OverlayCoachView(this)
        // 显示大小档（#20）：与主面板同步等比缩放
        view.contentScale = overlayScale.factor
        val availW = resources.displayMetrics.widthPixels
        val availH = resources.displayMetrics.heightPixels
        // 窗口估算值（仅默认落位/钳制用，窗口本体 WRAP_CONTENT）：宽 = 锚定行
        // 332dp + 根 padding 28dp；高 = 三行结构堆叠（行1≤2 行 14sp + 行2/行3 各
        // ≤2 行 12sp + padding，三行全出自然高度约 150dp——2026-12-01 v2 两行→
        // 三行）。⚠ 与 overlay_coach.xml 尺寸契约注释同步，两处不得漂移
        val w = (view.dp(360) * overlayScale.factor).toInt()
        val h = (view.dp(150) * overlayScale.factor).toInt()
        val (nx, ny) = config.coachPos
        // 是否保存过位置：坐标允许为负（左侧贴边停靠），不能再用 nx<0 哨兵判断
        // （2026-12-13 与主面板 hasOverlayPos 同口径修复）
        val hasCoachPos = config.hasCoachPos
        // 默认落位（用户从未拖过）：主面板正下方 8dp，放不下回退主面板正上方，
        // 都不行退回屏中 3/5（坐标系口径同 ensureOverlay：x/y 原点=内容区顶部）
        var defX = (availW - w) / 2
        var defY = (availH * 3) / 5
        val panelP = overlayParams
        if (!hasCoachPos && panelP != null) {
            val panelH = overlayPanel?.height ?: 0
            defX = panelP.x + ((overlayPanel?.width ?: w) - w) / 2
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
            val d = resources.displayMetrics
            config.hasCoachPos = true
            config.coachPos = p.x.toFloat() / d.widthPixels to p.y.toFloat() / d.heightPixels
        }
        // 拖动教练窗期间同样抑制识别管线取帧（窗口在移动，帧内位置不稳定）
        view.onDragStateChange = { dragging ->
            coachDragging = dragging
            if (!dragging) workerHandler.post { recomputeOcclusion() }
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
        coachParams = p
        coachView = view
        // 教练窗入屏可能新增遮挡：即时重算，不等下一 tick
        workerHandler.post { recomputeOcclusion() }
        return view
    }

    /** 隐藏教练窗（保留实例引用置空以便再次显示时重建，同主面板收尾口径） */
    private fun removeCoachWindow() {
        coachView?.let { v -> runCatching { windowManager?.removeView(v) } }
        coachView = null
        coachParams = null
        // 教练窗出屏可能解除遮挡：即时重算，不等下一 tick
        workerHandler.post { recomputeOcclusion() }
    }

    /** 教练窗内容更新（worker/引擎回调线程调用，窗口操作收敛主线程）；
     *  model=null = 清为占位（三态协议的"空"态） */
    private fun updateCoachWindow(model: CoachModel?) {
        if (!coachVisible || overlayClosed || !coachAutoShown) return
        mainHandler.post {
            val v = ensureCoachWindow() ?: return@post
            v.render(model ?: CoachModel("—"))
        }
    }

    /** 教练窗是否压住已定位棋盘（BoardGrid.panelOccludesBoard 同口径 ≥1/4 面积） */
    private fun coachIntersectsBoard(): Boolean {
        val v = coachView ?: return false
        val p = coachParams ?: return false
        val (fw, fh) = config.frameSize
        return BoardGrid.panelOccludesBoard(
            p.x, p.y, v.width, v.height, sessionGrid, fw, fh,
        )
    }

    private fun OverlayCoachView.dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    /**
     * 悔棋：回退到上一个已确认局面并重新分析（上一手之前的建议）。
     * 纯本地状态回退，不操作游戏 App；回退后暂停实时同步，点『继续』恢复。
     */
    private fun undoOneStep() {
        if (history.size <= 1) {
            setStatus("没有可悔的局面（会随对弈自动积累）")
            return
        }
        history.removeLast()
        val prev = history.last()
        tracker.restore(prev.result, prev.redGo)
        // 克隆：prev.result.canonical 是历史条目持有的数组，直接引用会在手动模式
        // 原地改子时污染悔棋锚点（连续悔棋拿到被改写的同一局面）
        currentCanonical = AssistBoard.clone(prev.result.canonical)
        currentPieces = flatten(prev.result.canonical)
        currentOrientation = prev.result.orientation
        currentFen = prev.fen
        resetSuggestionState()
        // 暂停实时同步：否则屏幕上的当前局面会在下一帧覆盖悔棋结果
        // （手动模式下帧识别本就被 manualMode 拦截，退出后无需再点"继续"）
        if (!manualMode) paused = true
        coachReset() // 悔棋回退历史局面：教练基准与内容随动作作废（防张冠李戴）
        postRender()
        scheduleAnalysis()
        setStatus("已悔棋一步\n点『继续』恢复")
    }

    /**
     * 紧急手动模式开关：识别彻底失效（如某些残局界面）或产出幽灵局面时，
     * 暂停帧识别，由用户在小棋盘上手工维护局面让引擎继续指导。
     * 种子局面取最近一次确认局面；识别从未成功时从起始局面开始录入。
     */
    private fun toggleManualMode() {
        manualMode = !manualMode
        manualSelected = null
        if (manualMode) {
            coachReset() // 手动编辑局面：教练基准与内容随识别让位而作废
            if (currentCanonical == null) {
                val start = AssistBoard.canonicalStart()
                currentCanonical = start
                currentPieces = flatten(start)
                currentOrientation = Orientation.STANDARD
                currentFen = AssistBoard.toFen(start, tracker.redGo)
            }
            // 快照种子局面（悔棋的锚点；与已确认局面相同则不重复入栈）
            val canonical = currentCanonical
            if (canonical != null && history.lastOrNull()?.fen != currentFen) {
                pushManualHistory(canonical, tracker.redGo)
            }
            // 进入即调度一次分析：识别从未成功时以种子局面进手动模式，不调度则
            // 悬浮窗停在"轮到我方走"无建议，直到用户首次手工操作
            scheduleAnalysis()
            setStatus("手动模式（再点手动退出）\n点子选中→点目标格=走子\n再点选中子=删除\n『更新棋局』纠正轮次")
        } else {
            // 退出即恢复自动识别：先"停止"（paused）再进手动编辑的用户，不复位则
            // 帧识别仍被 paused 门闩拦住，下面的承诺落空（悬浮窗永远停在旧局面）
            paused = false
            setStatus("已退出手动模式\n恢复自动识别")
        }
        postRender()
    }

    /** 手动模式：小棋盘点格（canonical x,y）——选子 / 走子 / 删子 */
    private fun onManualCellTap(x: Int, y: Int) {
        if (!manualMode) return
        val board = currentCanonical ?: return
        val sel = manualSelected
        if (sel == null) {
            // 未选中：点有子的格则选中，空格无操作
            if (board[y][x] != Piece.EMPTY) {
                manualSelected = x to y
                postRender()
            }
            return
        }
        if (sel == x to y) {
            // 再点一次已选中的子：删除（帅/将必须保留，否则局面非法、引擎无法分析）
            val p = board[y][x]
            manualSelected = null
            if (p == Piece.WSHUAI || p == Piece.BJIANG) {
                setStatus("手动模式\n帅/将不可删除")
                postRender()
                return
            }
            board[y][x] = Piece.EMPTY
            applyManualBoard(board, flipTurn = false)
            return
        }
        // 走子：起点必须有子；目标格可为空格或对方子（吃子），按实战着法录入并翻转走子方
        val moving = board[sel.second][sel.first]
        manualSelected = null
        if (moving == Piece.EMPTY) {
            postRender()
            return
        }
        // 目标格为己方子：实战着法不存在——静默录入会产出"吃掉己子"的少子无规则局面
        // 直接喂引擎（validate 只查数量上限与照面，拦不住）
        if (board[y][x] != Piece.EMPTY && Piece.isRed(board[y][x]) == Piece.isRed(moving)) {
            setStatus("手动模式\n目标格是己方子，不能走")
            postRender()
            return
        }
        board[sel.second][sel.first] = Piece.EMPTY
        board[y][x] = moving
        applyManualBoard(board, flipTurn = true)
    }

    /** 手动局面快照入历史栈（复用悔棋：可逐步撤销手工编辑） */
    private fun pushManualHistory(board: Array<IntArray>, redGo: Boolean) {
        val result = RecognitionResult(
            AssistBoard.clone(board), AssistBoard.clone(board), currentOrientation,
            emptyList(), 0, countPieces(board), 1.0)
        history.addLast(HistoryEntry(result, redGo, AssistBoard.toFen(board, redGo)))
        if (history.size > 60) history.removeFirst()
    }

    private fun countPieces(board: Array<IntArray>): Int =
        board.sumOf { row -> row.count { it != Piece.EMPTY } }

    /** 手动编辑生效：入栈新局面（history.last 恒等于当前显示局面，悔棋可逐步回退），重建缓存并重新查库/分析 */
    private fun applyManualBoard(board: Array<IntArray>, flipTurn: Boolean) {
        if (flipTurn) tracker.redGo = !tracker.redGo
        currentCanonical = board
        currentPieces = flatten(board)
        currentFen = AssistBoard.toFen(board, tracker.redGo)
        pushManualHistory(board, tracker.redGo)
        resetSuggestionState()
        postRender()
        scheduleAnalysis()
    }

    /** 引擎强度：固定深度三档循环（同款制式），持久化并对下一次搜索生效 */
    private fun cycleStrength() {
        strengthIndex = (strengthIndex + 1) % strengthLevels.size
        val (name, depth) = strengthLevels[strengthIndex]
        config.searchDepth = depth
        analysisEngine?.setSearchDepth(depth)
        diagLog?.appendEvent("档位", "引擎强度→$name（深度 $depth）")
        postRender()
        setStatus("引擎强度：$name")
    }

    /** Hash 档位循环（256→512→1024→2048），持久化并对下一次搜索生效 */
    private fun cycleHash() {
        hashIndex = (hashIndex + 1) % hashLevels.size
        val mb = hashLevels[hashIndex]
        config.hashMb = mb
        analysisEngine?.setHash(mb)
        diagLog?.appendEvent("档位", "Hash→${mb}MB")
        postRender()
        setStatus("引擎 Hash：${mb}MB")
    }

    /** 时间制时长档位循环（1→2→3→5→10→30 秒），持久化并对下一次搜索生效 */
    private fun cycleTime() {
        timeIndex = (timeIndex + 1) % timeLevels.size
        val (name, ms) = timeLevels[timeIndex]
        config.searchTimeMs = ms
        analysisEngine?.setSearchMode(AnalysisEngine.SearchMode.TIME, ms)
        diagLog?.appendEvent("档位", "思考时长→$name")
        postRender()
        // 提示机制性代价：时间制每步固定烧满设定时长（与深度制"简单局面秒收"体感
        // 差异大，曾有用户误判为"推理变慢"故障）
        setStatus("思考时长：$name（时间制每步固定烧满该时长，深度制可秒收）")
    }

    /**
     * 连线页切换思考制式（深度制/时间制）：热更新引擎 + 刷新悬浮窗芯片——
     * 悬浮窗深度/时间芯片按本标记二选一显示（OverlayModel 的 depthText/timeText 互斥）。
     * 调用线程主线程（AssistActivity 监听），volatile 写 + postRender 均线程安全。
     */
    fun setSearchMode(isTime: Boolean) {
        searchModeIsTime = isTime
        config.searchMode = if (isTime) "time" else "depth"
        analysisEngine?.setSearchMode(
            if (isTime) AnalysisEngine.SearchMode.TIME else AnalysisEngine.SearchMode.DEPTH,
            config.searchTimeMs)
        diagLog?.appendEvent("档位", "搜索制式→${if (isTime) "时间制" else "深度制"}")
        // ⚠ 本函数是连线页 onServiceConnected 的无条件回调（冷启动必经），这里的
        // postRender 曾是"重开 App 悬浮窗自动跳出"的直接触发链——现由 ensureOverlay
        // 的录屏会话守卫拦截（无会话时 renderOverlay 为 no-op），勿回退该守卫
        postRender()
    }

    /**
     * 变招路数循环（1→2→3→1），持久化并对下一次搜索生效。
     * 1 路（无变招）算力全部集中于最佳着——最强；2-3 路附带备选候选但摊薄算力。
     * 路数=1 时旧候选消失、"变招"按钮自然无备选可切（符合预期）。
     */
    private fun cycleMultiPv() {
        multiPv = multiPv % 3 + 1
        config.multiPv = multiPv
        analysisEngine?.setMultiPv(multiPv)
        diagLog?.appendEvent("档位", "变招→${multiPv} 路")
        postRender()
        setStatus(
            if (multiPv == 1) "变招：1 路（算力最全）"
            // 量化代价：MultiPV>1 根节点多路并行展开，同深度搜索明显变慢（引擎机制，
            // Cabinet 引擎层注释同口径），供用户在"候选展示"与"出招速度"间权衡
            else "变招：$multiPv 路（附${multiPv - 1}个备选，同深度搜索约慢一半）"
        )
    }

    /** 我方颜色（随动自动判定：屏幕下方阵营=我方，红在下=我方执红） */
    private fun mySideIsRed(): Boolean = currentOrientation == Orientation.STANDARD

    @Volatile private var lastStatusText = "未启动"
    /** setStatus 的瞬时提示文案：只在随后一次渲染中生效（此后回到常规状态文案），由主线程消费后清空 */
    @Volatile private var statusOverrideText: String? = null
    /** 最近一次已推送到通知栏的状态文本（通知去重：内容不变不 notify，根因 10） */
    @Volatile private var lastNotifiedText: String? = null

    /** 服务是否处于前台（startForegroundInternal 置位 / releaseCapture 复位）：
     *  notifyStatusChanged 的门闩——非前台一律不 notify。stopForeground 不会取消
     *  非前台服务自行 notify 的同 ID ongoing 通知，无门闩则 bind-only 服务的
     *  setStatus（如引擎加载失败）会挂出滑不掉的"运行中"僵尸通知（体检 P1） */
    @Volatile private var foregroundActive = false

    /**
     * 状态更新（统一渲染入口，根因 4）：只更新文本 + 走 postRender 管线，不再自己
     * 直接 renderOverlay——与 onSearchDone 等处的 postRender 合并，消灭双渲染。
     */
    private fun setStatus(text: String) {
        lastStatusText = text
        statusOverrideText = text
        notifyStatusChanged(text)
        postRender()
        // 渲染消费后失效：下一次 postRender（引擎 info/棋盘确认等）回到常规状态文案。
        // post 到主线程队尾，保证在本次渲染之后执行（FIFO）
        mainHandler.post { statusOverrideText = null }
    }

    /** 通知栏只在新状态文本变化时 notify（根因 10：原来每次 setStatus 都刷通知栏） */
    private fun notifyStatusChanged(text: String) {
        // 僵尸通知守卫：onDestroy 先 stopForeground 移除通知再 quitSafely（不等待队列
        // 清空），worker 在途回调仍可能 setStatus 重新 notify——挂出服务已死却不可
        // 滑动清除的 ongoing 通知。与 renderOverlay/onEngineError 的守卫同口径。
        if (overlayClosed) return
        // 非前台门闩（体检 P1）：bind-only 服务从未 startForeground，其 setStatus
        //（引擎加载失败等）不得挂通知；stopForeground 不会取消非前台服务的自行
        // notify，漏出即滑不掉的僵尸 ongoing 通知
        if (!foregroundActive) return
        if (text == lastNotifiedText) return
        lastNotifiedText = text
        runCatching {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(NOTIF_ID, buildNotification(text))
        }
    }

    /** 渲染合并去重（根因 4）：主线程消息队列里已有待执行渲染时不再排队 */
    @Volatile private var renderPending = false

    private fun postRender() {
        if (renderPending) return
        renderPending = true
        mainHandler.post {
            renderPending = false
            renderOverlay(statusOverride = statusOverrideText)
        }
    }

    /** 建议渲染节流窗口：info 流高频到达时窗口内只渲染一次，其余安排一次补绘（Cabinet 同款） */
    @Volatile private var lastRenderAt = 0L
    @Volatile private var renderThrottlePending = false

    /** 120ms 渲染节流（引擎 info 行专用）：窗口内只渲染一次 + 补绘排队，防搜索高峰期刷爆主线程 */
    private fun throttledPostRender() {
        val now = System.currentTimeMillis()
        if (now - lastRenderAt >= SUGGEST_RENDER_THROTTLE_MS) {
            lastRenderAt = now
            postRender()
        } else if (!renderThrottlePending) {
            renderThrottlePending = true
            val delay = SUGGEST_RENDER_THROTTLE_MS - (now - lastRenderAt)
            mainHandler.postDelayed({
                renderThrottlePending = false
                lastRenderAt = System.currentTimeMillis()
                postRender()
            }, delay)
        }
    }

    private fun renderOverlay(statusOverride: String? = null) {
        // 用户点“关闭”后不重建（直到重新启动服务）
        if (overlayClosed) return
        // 无录屏会话时 ensureOverlay 拒绝"新建"（雷区注释见其函数头）：bind-only
        // 服务的全部 postRender 在此安全变 no-op，悬浮窗只在点击"开始屏幕识别"
        // （ACTION_START 拿到录屏授权）之后出现
        val panel = ensureOverlay() ?: return
        val fen = currentFen
        val myRed = mySideIsRed()
        val a = lastAnalysis
        val turnRed = tracker.redGo
        val myTurn = if (fen.isEmpty()) false else (turnRed == myRed)

        // ---- 顶部状态行（语义点 + 次级小字，颜色由主题调色板解析）----
        val (stateText, stateKind) = when {
            manualMode -> "手动模式" to OverlayStateKind.MANUAL
            paused -> "已停止" to OverlayStateKind.IDLE
            engineErrorText != null -> "引擎异常" to OverlayStateKind.ERROR
            engineReady -> "识别中" to OverlayStateKind.RUNNING
            else -> "引擎预热中" to OverlayStateKind.WAITING
        }

        // ---- 主状态大字（一眼原则；setStatus 覆盖文案优先，随后一次渲染后失效）----
        val override = statusOverride ?: statusOverrideText
        val headline = when {
            override != null -> override
            fen.isEmpty() -> "识别中"
            paused -> "已停止指导"
            myTurn -> "轮到我方走"
            else -> "轮到对方走"
        }

        // 选择当前展示的候选
        val lines = a?.lines ?: emptyList()
        val line = if (lines.isNotEmpty()) lines[selectedCandidate.coerceIn(0, lines.size - 1)] else null

        // 识别中断/持续不稳定时，旧建议所依据的局面可能已失效——不再展示，避免误导
        // （手动模式局面由用户维护，不受识别健康度影响）
        val recHealthy = manualMode || (recMissStreak == 0 && tracker.unstableStreak < 5)
        val book = if (myTurn) bookMoves else null

        // 送子防线：着法起点必须是我方棋子——轮次错乱/幽灵 FEN 时宁可不显示
        fun fromIsOurs(ucci: String): Boolean {
            val arr = currentPieces ?: return false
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
                val idx = selectedCandidate.coerceIn(0, book.size - 1)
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
                    suggestMature = searchSettled ||
                        System.currentTimeMillis() - stableSince >= SUGGEST_STABLE_MS
                    val chs = describeSafe(fen, ucci)
                    val arrow = ucciToCells(ucci)
                    arrowFrom = arrow.first
                    arrowTo = arrow.second
                    candidateText = (if (selectedCandidate > 0) "备选${selectedCandidate + 1} $chs" else "建议 $chs") +
                        (if (suggestMature) " ✓" else "（暂定）") +
                        // 空闲预计算（β）命中标记：本建议来自对方思考期的提前深算
                        (if (precomputeHit) "（预判β）" else "")
                    advantageText = "${lineScoreText(line)} 深${line.depth}"
                    // 色调按我方视角（红方视角与我方阵营同向为 GOOD）；isRedFavored 对杀棋行
                    // 走 mateIn 符号（redScoreCp 恒 0 不可用），执黑被杀时不再亮"好"色
                    advantageTone = if (line.isRedFavored == mySideIsRed()) QiTone.GOOD else QiTone.BAD
                    candidateIndex = selectedCandidate + 1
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
                    advantageTone = if (line.isRedFavored == mySideIsRed()) QiTone.GOOD else QiTone.BAD
                }
            }
            myTurn && engineReady && fen.isNotEmpty() -> {
                candidateText = "引擎思考中…"
                candidateTone = QiTone.WARN
            }
        }

        panel.render(OverlayModel(
            stateText = stateText,
            stateKind = stateKind,
            // 遮挡黄字按责任窗细分（panel/coach 独立判定，聚合判据在 recomputeOcclusion）
            occludedText = when {
                panelOccluded -> "挡住棋盘，建议移开"
                coachOccluded -> "拆招窗挡住棋盘，建议移开"
                else -> null
            },
            headlineText = headline,
            advantageText = advantageText,
            advantageTone = advantageTone,
            candidateText = candidateText,
            candidateTone = candidateTone,
            candidateIndex = candidateIndex,
            candidateCount = candidateCount,
            pieces = currentPieces,
            arrowFrom = arrowFrom,
            arrowTo = arrowTo,
            flipped = currentOrientation == Orientation.FLIPPED,
            mySideIsRed = myRed,
            mature = suggestMature,
            paused = paused,
            manualMode = manualMode,
            selectedCell = manualSelected,
            // 思考制式决定深度/时间芯片二选一（互斥：非当前制式的档值为 null → 芯片隐藏）
            depthText = if (!searchModeIsTime) strengthLevels[strengthIndex].second.toString() else null,
            timeText = if (searchModeIsTime) timeLevels[timeIndex].second.let { "${it / 1000}s" } else null,
            hashText = hashLevels[hashIndex].toString(),
            engineText = if (engineName == ENGINE_ONNX) "ONNX" else "YOLO",
            multiPv = multiPv,
            coachActive = coachVisible,
        ))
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

    override fun onDestroy() {
        Log.i(TAG, "service destroyed")
        // 幽灵窗口守卫：销毁后 cleanup 与在途回调（引擎 onSearchDone/worker setStatus →
        // postRender）存在竞态，renderOverlay 见 overlayClosed=false 会重新 addView+重发
        // 通知——服务已死窗口却挂在屏上。置位后 renderOverlay 直接放弃渲染。
        overlayClosed = true
        // 教练窗随服务销毁移除（主线程收尾在 removeCallbacks 之前完成——窗口操作
        // 必须 UI 线程，与主面板"幽灵窗口守卫"同款时序）
        coachVisible = false
        coachView?.let { v -> runCatching { windowManager?.removeView(v) } }
        coachView = null
        coachParams = null
        releaseCapture()
        // 先清主线程在途回调（渲染/节流补绘）：否则残留的 renderOverlay 可能重新 addView
        mainHandler.removeCallbacksAndMessages(null)
        // 先停 worker 再释放识别器：worker 可能仍在 detect/recognize 中途，
        // close 与 run 并发会让识别静默停摆至销毁
        workerThread.quitSafely()
        // 诊断文件封口（worker 已停，不会再有写行并发；开着开关被系统杀服务时
        // 文件仍以"结束行"收尾，用户取到的数据完整）
        diagLog?.appendEvent("服务停止", "onDestroy")
        diagLog?.close()
        diagLog = null
        yoloDetector?.close()
        yoloDetector = null
        // 与 loader 线程同锁：loader 在 synchronized(onnxEngineLock) 内赋值 onnxEngine，
        // 裸读裸释放会漏掉"release 之后 loader 才完成赋值"的时序 → 21.5MB native 会话泄漏。
        // ⚠ engineGen++（代际失效）是体检 P0 配套：本块只处理"已赋值"的会话；在途
        // loader 随后到达赋值点时 gen != engineGen 必然成立 → 自行 release。缺此行时
        // "onCreate 起加载、加载窗口内销毁服务"（点开 App 立即退出，高频操作）的窗口里
        // OrtSession 照常赋值，泄漏至进程死且 bind-only 场景下反复开关逐次累计
        synchronized(onnxEngineLock) {
            engineGen++
            onnxEngine?.release()
            onnxEngine = null
        }
        analysisEngine?.shutdown()
        analysisEngine = null
        // 桔库 SQLite 句柄关闭（worker 已 quitSafely，在途查库完成后执行）：
        // 服务反复启停每次泄漏一个 SQLiteDatabase，累计触发系统 SQLite 缓存上限
        openBook?.close()
        openBook = null
        overlayPanel?.let { p ->
            // 窗口可能已被系统先行移除：runCatching（与 CLOSE 路径同款）
            runCatching { windowManager?.removeView(p) }
        }
        overlayPanel = null
        // 通知兜底撤除（幂等）：前台路径 stopForeground 已撤；其余一切路径（含
        // 门闩生效前的历史遗漏）在此封死（体检 P1）
        runCatching { getSystemService(NotificationManager::class.java).cancel(NOTIF_ID) }
        super.onDestroy()
    }

    private fun releaseCapture() {
        workerHandler.removeCallbacks(frameTick)
        try { virtualDisplay?.release() } catch (e: Exception) { }
        virtualDisplay = null
        try { imageReader?.close() } catch (e: Exception) { }
        imageReader = null
        runCatching { mediaProjection?.unregisterCallback(projectionCallback) }
        try { mediaProjection?.stop() } catch (e: Exception) { }
        mediaProjection = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        // 前台门闩复位：此后 setStatus 不再 notify（非前台 notify 是僵尸通知来源）
        foregroundActive = false
    }

    /** 录屏系统侧停止回调（startCapture 注册、releaseCapture 注销）：
     *  录屏被系统停止时释放采集并提示（此前服务不知道录屏已死，永远"运行中"） */
    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            workerHandler.post {
                if (mediaProjection != null) {
                    releaseCapture()
                    paused = true
                    setStatus("录屏已被系统停止\n可在连线页重新授权启动")
                }
            }
        }
    }

    private fun OverlayPanelView.dp(v: Int): Int =
        (v * resources.displayMetrics.density).toInt()
}
