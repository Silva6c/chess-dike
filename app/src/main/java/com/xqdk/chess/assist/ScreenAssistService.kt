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
import android.hardware.display.DisplayManager
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.DisplayMetrics
import android.util.Log
import android.view.Gravity
import android.view.View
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
 *   写侧持锁的（onnxEngine/onnxEngineLock）读侧不得绕锁做复合操作；
 * - **采集资源例外**（会话代际、MediaProjection、VirtualDisplay、ImageReader、采集
 *   尺寸）：建屏在主线程、几何重建在 worker、释放两侧都有，统一由 captureLock 互斥
 *   （见字段注释）；worker 之外的线程不得绕过该锁直接读写这几个字段。
 */
class ScreenAssistService : Service() {

    companion object {
        internal const val TAG = "AssistService"
        const val ACTION_START = "com.xqdk.chess.assist.START"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        internal const val CHANNEL_ID = "assist_foreground"
        internal const val NOTIF_ID = 1001
        internal const val MIN_FRAME_INTERVAL_MS = 220L
        /** 慢路径采样间隔（棋盘未定位/识别不稳定时全图定位推理重，低频采样）。
         *  ⚠历史语义已废勿据恢复："面板遮挡才放慢、抓帧前隐藏面板"是 FLAG_SECURE
         *  之前的隐身闪烁机制遗迹——FLAG_SECURE 后面板已从录屏合成剔除，遮挡与
         *  识别无关（间隔条件里的遮挡判断已删，见 onImageAvailable slowPath） */
        internal const val OVERLAY_FRAME_INTERVAL_MS = 1400L
        /** 帧差检测采样步长（像素，Cabinet 同款）：棋子/走子痕迹远大于步长，移动必被检出 */
        internal const val FRAME_DIFF_STEP = 16
        /** 帧差"有变化"的占比阈值（变化采样点比例，与历史 1/500 行为一致） */
        internal const val CHANGE_RATIO_MIN = 0.002f
        /** 切页级大变化阈值：超过即视为用户主动切 App/进对局页，清除识别退避
         *  （Cabinet 同款——残留退避会把开局首次定位拖慢数秒） */
        internal const val CHANGE_RATIO_PAGE = 0.25f
        /** 帧循环兜底 tick 周期（Cabinet 同款）：画面静止后合成器不再产帧、回调停摆，
         *  确认链（多帧一致）靠它重放 lastFrame 推进，否则走子后永远"正在识别棋盘…" */
        internal const val FRAME_TICK_MS = 700L
        /** 几何变化防抖窗口：旋转/折叠过渡期显示器回调与内容尺寸回调可能连发多次，
         *  合并成延迟后的一次重建（见 scheduleGeometryRebuild） */
        internal const val GEOMETRY_SETTLE_MS = 250L
        /** 停稳门槛：画面刚运动过（走子动画/切页过渡）时等该时长静默再识别——
         *  过渡帧推理出来的是错误局面，白烧一轮还污染确认链（Cabinet 同款） */
        internal const val MOTION_SETTLE_MS = 200L
        /** 停稳等待硬上限：常驻闪烁源导致等不到停稳时按此兜底放行，防永久卡死 */
        internal const val MOTION_SETTLE_MAX_MS = 800L
        /** 运动尾窗时长：画面有变化（帧差占比 > 0，不必达阈值）后这么久内再变视为同一段
         *  运动（见 [trackMotionTail]）；一段运动静止超过本时长即结束 */
        internal const val MOTION_TAIL_MS = 3 * MIN_FRAME_INTERVAL_MS
        /** 单段运动跟进硬上限：走子动画/切页过渡都在 1s 内；持续更久的是常驻动画
         *  （加载圈/走时），不再逐帧解码跟进 */
        internal const val MOTION_RUN_MAX_MS = 1200L
        /** 诊断识别行的零段耗时（YOLO 引擎无五段计时，写入时五段列全 0） */
        internal val SEG_NS_ZERO = longArrayOf(0L, 0L, 0L, 0L, 0L)
        /**
         * 单帧最少棋子数：低于该值视为"未见棋盘"（回全屏重定位）。
         * 残局可低至 3 子（帅仕 vs 将），不能沿用固定 10 子门槛——那会把合法残局
         * 永远拒之门外，反而让幻觉出 ≥10 检测的坏帧乘虚而入；合法性由 validate() 把关。
         */
        const val MIN_RECOGNIZED_PIECES = 3
        /** 识别引擎标识：ONNX 两步式（主力，默认）/ YOLO 检测式（回退），主页单选热切换 */
        const val ENGINE_ONNX = "onnx"
        const val ENGINE_YOLO = "yolo"
    }

    // ==================== 各模块的状态对象 ====================
    // 六个状态对象只放字段（自本类原样迁出，注释与 @Volatile 随字段走），初始化时机与原来的
    // 字段初始化器相同：服务构造期，早于 onCreate。它们彼此零依赖；写权限不收紧——需要读写的
    // 代码经 xxxState.x 访问，语义与原来的裸字段完全相同（跨线程字段仍靠 @Volatile）。

    /** 悬浮窗主面板：窗口句柄、布局参数、缩放档、遮挡标志、状态文案三件套、前台门闩、渲染节流 */
    internal val overlayState = OverlayState()
    /** 见招拆招教练窗：窗口句柄、拖动、批评基准与平淡标志 */
    internal val coachState = CoachState()
    /** 当前对局会话：确认链、当前局面、识别健康度、历史、手动模式 */
    internal val sessionState = BoardSessionState()
    /** 识别与分析：引擎句柄、开局库、建议状态、档位、引擎行统计 */
    internal val analysisState = AnalysisState()
    /** 帧管线：帧缓冲、帧差签名、运动尾窗、补帧额度、节拍器 */
    internal val pipelineState = FramePipelineState()
    /** 采集：会话代际、投影/虚拟屏/读取器、尺寸、系统停止标志、防抖登记 */
    internal val captureState = CaptureState()

    /** 悬浮窗主面板控制器（onCreate 里 super.onCreate() 之后第一条语句构造；此后主线程与 worker 都经它 setStatus / postRender） */
    internal lateinit var overlay: OverlayWindowController

    /** 见招拆招教练窗控制器（onCreate 里 super.onCreate() 之后、overlay 控制器之后构造；coachOnConfirm 在 worker 调用） */
    internal lateinit var coach: CoachWindowController

    /** 对局会话控制器（onCreate 里 super.onCreate() 之后、coach 控制器之后构造；全部方法在 worker 调用） */
    internal lateinit var boardSession: BoardSession

    /** 分析协调控制器（onCreate 里 super.onCreate() 之后、boardSession 控制器之后构造；公开开关在主线程，调度在 worker，监听器在引擎回调线程） */
    internal lateinit var analysis: AnalysisCoordinator

    /** 帧管线控制器（onCreate 里 super.onCreate() 之后、analysis 控制器之后构造；全部方法仅在 worker 线程调用） */
    internal lateinit var pipeline: FramePipeline

    /** 采集控制器（onCreate 里 super.onCreate() 之后、pipeline 控制器之后构造；建屏在主线程，几何重建与系统停止在 worker，释放两侧都调） */
    internal lateinit var capture: CaptureController

    /** 供 Activity 绑定调用的接口 */
    inner class CastBinder : Binder() {
        fun service(): ScreenAssistService = this@ScreenAssistService
    }

    fun isCapturing(): Boolean = captureState.mediaProjection != null && captureState.virtualDisplay != null

    /** 上一次录屏会话是否被系统侧收回（连线页"录屏已停止，请重新开始"提示的依据） */
    fun isProjectionStoppedBySystem(): Boolean = captureState.projectionStoppedBySystem

    /** 最近一次状态文本（供连线页显示） */
    fun getStatusText(): String = overlayState.lastStatusText

    /** 当前识别引擎标识（连线页 onResume 回填 RadioGroup 用：悬浮窗热切换后页面
     *  与服务无推送通道，不回填则单选显示与实际引擎相反，点选反而触发真切换） */
    fun getRecognizerEngine(): String = analysisState.engineName

    /**
     * 停止指导（美学终稿原则#1"一个动作"：连线页主按钮运行态"停止指导"与悬浮窗
     * "关闭"共用此路径）：停止录屏、移除面板、停止指导，之后可在连线页重新授权启动
     * （startCapture 会复位会话态，重启即恢复）。主线程调用（原 CLOSE 按钮路径）。
     */
    fun stopGuidance() {
        overlayState.overlayClosed = true
        overlayState.overlayPanel?.let { p -> runCatching { overlayState.windowManager?.removeView(p) } }
        overlayState.overlayPanel = null
        overlayState.overlayParams = null
        // 教练窗随会话收尾（见招拆招开关复位：重开会话默认关，与面板同生命周期）
        coachState.coachVisible = false
        mainHandler.post { removeCoachWindow() }
        sessionState.paused = true
        // 预判缓存随会话作废（β 保守口径：重连后同一局面重新计算，避免跨会话陈旧命中）
        analysisState.ponderCache.clear()
        analysisState.lastPreFen = null
        // ---- 会话收场（2026-12-20 引擎/开局库释放修复）：此前引擎与开局库只在
        // onDestroy 释放，而关窗后服务仍被连线页绑定（按 Home 去下棋不销毁本页，
        // onDestroy 不执行），pikafish 进程与 SQLite 句柄一直空转到页面销毁；此态下
        // isCapturing()=false，学习模式的双引擎互斥守卫也拦不住它 ----
        // 旧盘面/建议/悔棋历史作废 + 关开局库：tracker/history/openBook 的生产者都在
        // worker（帧循环），经队列串行收，避免与在途帧任务并发写
        workerHandler.post {
            clearBoardDisplayState()
            sessionState.history.clear()
            closeOpenBookOnWorker()
        }
        // 引擎在主线程只"摘引用"，真正的停机丢给 worker：ExternalEngine.shutDown 最坏
        // 要轮询等进程退出（~250ms），放主线程可感知卡顿。摘下的是哪个实例就停哪个，
        // 与用户随后重新授权建起的新引擎互不相干（2026-12-20 红队验收意见）
        takeAnalysisEngine()?.let { eng -> workerHandler.post { shutdownEngine(eng) } }
        releaseCapture()
        // 用户主动关闭：连线页回到常规"就绪"口径。与释放同一把锁、放在释放之后：
        // 系统停止的收场（worker，同锁内置 true）若与用户关闭并发，谁后执行谁生效，
        // 不会出现"已置 true 的停止原因被锁外的 false 抹掉"的交错
        synchronized(captureState.captureLock) { captureState.projectionStoppedBySystem = false }
        setStatus("已关闭（识别与录屏均已停止，可在连线页重新启动）")
        stopSelf()
    }

    // ==================== 会话收场公共出口（关窗 / 系统停止录屏 / 帧几何变化共用） ====================

    private fun shutdownAnalysisEngine() = analysis.shutdownAnalysisEngine()

    private fun takeAnalysisEngine(): AnalysisEngine? = analysis.takeAnalysisEngine()

    private fun shutdownEngine(eng: AnalysisEngine?) = analysis.shutdownEngine(eng)

    private fun closeOpenBookOnWorker() = analysis.closeOpenBookOnWorker()

    private fun clearBoardDisplayState() = boardSession.clearBoardDisplayState()

    /**
     * 延迟初始化：服务构造时 Context 尚未 attach（mBase==null），
     * 立即访问 getSharedPreferences 会崩溃；首次访问发生在 onCreate 及之后，安全。
     */
    private val config by lazy { AssistConfig(this) }

    private val displayManager by lazy {
        getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    }

    /**
     * 控制器回调入口：按 [AssistHost] 接口把仍留在壳里的成员委托给控制器——
     * 壳内方法保持 private，控制器只看到本对象的接口方法。
     */
    private val host: AssistHost = object : AssistHost {
        override val config: AssistConfig get() = this@ScreenAssistService.config
        override val displayManager: DisplayManager get() = this@ScreenAssistService.displayManager
        override fun screenMetrics(): DisplayMetrics = this@ScreenAssistService.screenMetrics()
        override fun onOverlayAction(action: OverlayAction) = this@ScreenAssistService.onOverlayAction(action)
        override fun onManualCellTap(x: Int, y: Int) = this@ScreenAssistService.onManualCellTap(x, y)
        override fun renderOverlay(statusOverride: String?) = this@ScreenAssistService.renderOverlay(statusOverride)
        override fun mySideIsRed(): Boolean = this@ScreenAssistService.mySideIsRed()
        override fun resetSuggestionState() = this@ScreenAssistService.resetSuggestionState()
        override fun resetReplayBudget() = this@ScreenAssistService.resetReplayBudget()
        override fun scheduleAnalysis() = this@ScreenAssistService.scheduleAnalysis()
        override fun coachReset() = this@ScreenAssistService.coachReset()
        override fun coachOnConfirm() = this@ScreenAssistService.coachOnConfirm()
        override fun coachOnSearchDone(result: AnalysisResult) = this@ScreenAssistService.coachOnSearchDone(result)
        override fun switchEngine(want: String) = this@ScreenAssistService.switchEngine(want)
        override fun onBoardConfirmed() = this@ScreenAssistService.onBoardConfirmed()
        override val frameTick: Runnable get() = this@ScreenAssistService.frameTick
        override fun onImageAvailable(reader: ImageReader) = this@ScreenAssistService.onImageAvailable(reader)
        override fun createProjectionCallback(session: Int): MediaProjection.Callback =
            this@ScreenAssistService.SessionProjectionCallback(session)
        override fun resetRecognitionForGeometryChange() = this@ScreenAssistService.resetRecognitionForGeometryChange()
        override fun stopSelf() = this@ScreenAssistService.stopSelf()
        override fun stopForeground(flags: Int) = this@ScreenAssistService.stopForeground(flags)
    }

    private fun scheduleGeometryRebuild(authoritative: Boolean, w: Int, h: Int, session: Int = captureState.captureSession) =
        capture.scheduleGeometryRebuild(authoritative, w, h, session)

    private val workerThread = HandlerThread("assist-worker").apply { start() }
    private val workerHandler = Handler(workerThread.looper)
    private val mainHandler = Handler(android.os.Looper.getMainLooper())

    private val binder = CastBinder()

    override fun onCreate() {
        super.onCreate()
        overlay = OverlayWindowController(
            this, host, mainHandler, workerHandler,
            overlayState, captureState, sessionState, coachState, analysisState,
        )
        coach = CoachWindowController(
            this, host, overlay, mainHandler, workerHandler,
            coachState, overlayState, sessionState, pipelineState, captureState,
        )
        boardSession = BoardSession(
            host, overlay, sessionState, analysisState,
        )
        analysis = AnalysisCoordinator(
            this, host, overlay, mainHandler, workerHandler,
            analysisState, sessionState, coachState, pipelineState, overlayState, captureState,
        )
        pipeline = FramePipeline(
            host, overlay, workerHandler,
            pipelineState, sessionState, analysisState, captureState,
        )
        capture = CaptureController(
            this, host, overlay, workerHandler,
            captureState, overlayState, analysisState,
        )
        sessionState.tracker = BoardTracker(config.confirmCount)
        // 重放预算上限随确认帧数：写死的话把确认帧数调高的用户在静止画面上会
        // 永远确认不了（补帧额度不够凑满一次确认）
        pipelineState.replayBudget = ReplayBudget.forConfirmCount(config.confirmCount)
        // 强度档位与持久化设置对齐（设置值不在档位表内时用"标准"）；
        // 脏值（旧版本遗留/adb 手改）写回默认档——不写回则芯片显示档位与引擎
        // 实际搜索参数脱钩（显示"深度 20"实际按遗留值跑）
        val idx = analysisState.strengthLevels.indexOfFirst { it.second == config.searchDepth }
        analysisState.strengthIndex = if (idx >= 0) idx else 1
        if (idx < 0) config.searchDepth = analysisState.strengthLevels[1].second
        // Hash 档位与持久化设置对齐（从 256 起步循环）
        val hidx = analysisState.hashLevels.indexOfFirst { it == config.hashMb }
        analysisState.hashIndex = if (hidx >= 0) hidx else 0
        if (hidx < 0) config.hashMb = analysisState.hashLevels[0]
        // 变招路数与持久化设置对齐（1-3；1 路算力最全，默认 3 保留候选展示）
        analysisState.multiPv = config.multiPv
        // 显示大小档（#20）：窄屏机型首次默认紧凑，由 AssistConfig 智能决策
        overlayState.overlayScale = config.overlayScale
        // 空闲预计算（β）开关对齐持久化配置（默认开；连线页设置行热切换）
        analysisState.precomputeEnabled = config.precomputeEnabled
        // 思考制式与时间档位对齐持久化配置（不在表内取默认 3 秒档并写回）
        analysisState.searchModeIsTime = config.searchMode == "time"
        val tidx = analysisState.timeLevels.indexOfFirst { it.second == config.searchTimeMs }
        analysisState.timeIndex = if (tidx >= 0) tidx else 2
        if (tidx < 0) config.searchTimeMs = analysisState.timeLevels[2].second
        // YOLO 棋子检测：直接检测 14 类棋子 + 棋盘框，免校准、跨 App 泛化。
        // 初始化失败（含 JVM 测试环境无 TFLite 原生库的 UnsatisfiedLinkError）只提示，不阻塞服务
        analysisState.yoloDetector = try {
            YoloBoardDetector(this)
        } catch (t: Throwable) {
            Log.w(TAG, "yolo detector init failed", t)
            null
        }
        Log.i(TAG, "yolo detector: ${if (analysisState.yoloDetector != null) "ready" else "unavailable"}")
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
        overlayState.foregroundActive = true
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(CHANNEL_ID, "连线·屏幕识别", NotificationManager.IMPORTANCE_LOW)
        ch.description = "屏幕识别与悬浮窗指导运行中"
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(contentText: String? = null): Notification = overlay.buildNotification(contentText)

    // ==================== 截屏 ====================

    private fun startCapture(resultCode: Int, data: Intent?) {
        if (data == null) {
            // 保持原 onStartCommand 行为：无授权数据时仍以前台服务启动（避免 FGS 超时）
            startForegroundInternal()
            return
        }
        // 新会话代际：上一会话在途的录屏停止回调作废（不得把刚起的新会话收掉）。
        // "查重 + 取新代际"与 releaseCapture 的自增同在 captureLock 内：代际单调唯一
        val session = synchronized(captureState.captureLock) {
            // 前台启动与会话自增同锁：worker 的系统停止收场在锁内 stopForeground 并
            // 复位 foregroundActive，无锁则新会话通知/门闩可能被旧会话收场清掉
            startForegroundInternal()
            if (captureState.mediaProjection != null) return
            // 新会话复位系统停止标记：与代际自增同锁（与 stopGuidance 的复位、
            // handleProjectionStopped 的置位保持同一把锁，消除锁外写交错）
            captureState.projectionStoppedBySystem = false
            ++captureState.captureSession
        }
        // 重新启动时允许再次显示悬浮窗
        overlayState.overlayClosed = false
        // 新会话的状态文本归位：上一会话末尾的文案（如"录屏已被系统停止"）不得在
        // 引擎就绪前被连线页当作当前状态显示
        overlayState.lastStatusText = "识别中"
        sessionState.paused = false
        // 会话态复位：CLOSE 后重新授权是新会话——旧会话的手动模式（拦截识别，不复位则
        // 重启后识别永不工作）、旧裁剪网格与计数（首帧自愈噪声）不能带入
        sessionState.manualMode = false
        sessionState.sessionGrid = null
        sessionState.invalidStreak = 0
        sessionState.recMissStreak = 0
        sessionState.cropUnstableStreak = 0
        // 新会话不得带入上一局的盘面/建议/确认基线（2026-12-20：此前只清网格与计数，
        // 重开后首帧直接渲染上一局棋子与旧建议）；悔棋历史是 worker 独占，经队列清。
        // 本任务先于建屏入队：帧回调必在其后执行，不会被在途旧任务回填
        workerHandler.post {
            clearBoardDisplayState()
            sessionState.history.clear()
            // 帧管线整体作废（补帧帧/帧差签名/重放预算/节拍器退避）：新会话首帧到达前
            // frameTick 不得重放上一会话的最后一帧
            resetFramePipeline()
            // 清盘面后补一次渲染：主线程可能已抢在本任务之前渲染过上一局盘面
            postRender()
        }
        // 预判缓存/预计算局面随会话作废（与 stopGuidance 同口径，扫描 P2-2）：
        // 录屏被系统侧停止再重连这条重启路径原实现会漏，旧局面的预判线不带入新会话
        analysisState.ponderCache.clear()
        analysisState.lastPreFen = null
        // 通知去重状态重置：旧会话最后通知文本残留会吞掉新会话的首条状态通知
        //（通知栏停在上一会话文案，体检 P2）
        overlayState.lastNotifiedText = null
        // 建屏在 captureLock 内：与 worker 侧的几何重建、两侧的释放互斥
        if (!capture.establishCapture(resultCode, data, session)) return

        // 帧循环兜底 tick：画面静止回调停摆时推进多帧确认（见 frameTick 注释）
        workerHandler.removeCallbacks(frameTick)
        workerHandler.postDelayed(frameTick, FRAME_TICK_MS)

        // 提前启动分析引擎（后台准备，不阻塞识别）。重建前经统一出口关停旧引擎：
        // 同时清引用与就绪态，避免新引擎预热期 UI 误报"识别中"并向未就绪引擎发请求。
        // 引擎的安装/启动统一经 AnalysisCoordinator.installAnalysisEngine（锁内赋值与
        // 启动、带本会话代际校验），不在壳外裸写 analysisEngine。
        shutdownAnalysisEngine()
        // 每个引擎绑定独立的会话监听器：旧引擎迟到回调按引擎实例+会话代际比对丢弃，
        // 不得改写新一轮会话的 engineReady/错误文案/搜索状态
        val listener = analysis.newSessionListener(session)
        val engine = AnalysisEngine(
            this, listener, config.searchDepth, config.multiPv,
            searchMode = if (config.searchMode == "time") AnalysisEngine.SearchMode.TIME
            else AnalysisEngine.SearchMode.DEPTH,
            searchTimeMs = config.searchTimeMs)
        listener.bind(engine)
        analysisState.searchModeIsTime = config.searchMode == "time"
        engine.setHash(config.hashMb)
        if (analysis.installAnalysisEngine(engine, session)) {
            postRender()
        } else {
            // 建屏完成后会话已被系统停止/用户关闭（代际已变）：引擎已由 install 关停，不再渲染
            Log.i(TAG, "analysis engine discarded: capture session $session no longer active")
        }
    }

    private fun screenMetrics(): DisplayMetrics = capture.screenMetrics()

    // ==================== 显示几何变化 → 重建采集表面（2026-12-20） ====================

    /**
     * 帧几何变化后的识别复位（worker 线程）：所有以旧帧尺寸/旧画面坐标为前提的缓存
     * 全部作废，重走多帧确认。AnalysisEngine 不重启——旧 FEN 的在途搜索结果由
     * onSearchUpdate/onSearchDone 的 result.fen != currentFen 守卫丢弃。
     * 手动模式与暂停态下盘面保留：手动盘面由用户维护、暂停态的盘面（如刚悔棋回退
     * 的局面）是用户正要看的局面，都与屏幕几何无关——只作废识别侧锚点；自动识别
     * 态才清盘面并提示重新识别。（2026-12-20 红队验收：此前无条件清盘面又不退出
     * 手动模式，手动录入的局面一旋转就没了，而识别又被 manualMode 拦着永不接手。）
     */
    private fun resetRecognitionForGeometryChange() {
        val keepBoard = sessionState.manualMode || sessionState.paused
        if (keepBoard) {
            // 旧网格坐标随旧帧失效（遮挡提示用）；盘面、建议与状态文案保持不动
            sessionState.sessionGrid = null
        } else {
            clearBoardDisplayState() // 旧盘面/建议立即下屏，避免用旧坐标继续出建议
            setStatus("显示尺寸变化\n正在重新识别棋盘")
        }
        sessionState.recMissStreak = 0
        sessionState.invalidStreak = 0
        sessionState.cropUnstableStreak = 0
        resetFramePipeline()
        // 角点缓存以旧帧坐标为准，必须强制全图重定位；读侧与释放/赋值同持
        // onnxEngineLock（本函数在 worker 上执行，且可能处于 captureLock 内）
        synchronized(analysisState.onnxEngineLock) {
            analysisState.onnxEngine?.invalidateCorners()
        }
        analysisState.ponderCache.clear()
        analysisState.lastPreFen = null
        // 悬浮窗位置按新屏幕重钳：贴底/贴边停靠的面板可能整块落在屏外拖不回来
        mainHandler.post { clampOverlayToScreen() }
    }

    private fun resetFramePipeline() = pipeline.resetFramePipeline()

    private fun clampOverlayToScreen() = overlay.clampOverlayToScreen()

    private fun onImageAvailable(reader: ImageReader) = pipeline.onImageAvailable(reader)

    private val frameTick: Runnable get() = pipeline.frameTick

    private fun resetReplayBudget() = pipeline.resetReplayBudget()

    // ==================== 识别与分析 ====================

    /** 主页切换识别引擎（worker 帧循环里应用；切换后局面重新确认） */
    fun setRecognizerEngine(name: String) = analysis.setRecognizerEngine(name)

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
    fun setBenchProfiling(on: Boolean): String? = analysis.setBenchProfiling(on)

    /**
     * 空闲预计算（β）开关（连线页设置行，热生效）：开启后对方回合预案搜索的结果
     * 进预判缓存，我方回合命中预判线零等待出着；关闭立即清缓存并回落常规行为
     * （不记预计算局面、不喂缓存）。主线程调用（按钮点击路径）。
     */
    fun setPrecomputeEnabled(on: Boolean) = analysis.setPrecomputeEnabled(on)

    private fun initEngine(name: String) = analysis.initEngine(name)

    private fun switchEngine(want: String) = analysis.switchEngine(want)

    private fun onBoardConfirmed() = boardSession.onBoardConfirmed()

    private fun resetSuggestionState() = analysis.resetSuggestionState()

    private fun scheduleAnalysis() = analysis.scheduleAnalysis()

    // ==================== 悬浮窗 ====================

    private fun ensureOverlay(): OverlayPanelView? = overlay.ensureOverlay()

    /** 切换悬浮窗主题（连线页"悬浮窗主题"按钮循环调用）：持久化 + 已建面板/教练窗即时换肤 */
    fun applyOverlayTheme(theme: OverlayTheme) = overlay.applyOverlayTheme(theme)

    /**
     * 切换悬浮窗显示大小档（连线页"悬浮窗大小"按钮循环调用）：持久化 + 已建
     * 主面板/教练窗即时等比缩放。#20 修正：窗口仍 WRAP_CONTENT，两窗测量上报
     * 缩放后尺寸、frame 自动收缩；这里按新档位的估算尺寸重钳位置，遮挡判定由
     * 后续帧/tick 按实测宽高自愈。
     */
    fun applyOverlayScale(scale: OverlayScale) = overlay.applyOverlayScale(scale)

    private fun cycleCandidate() = overlay.cycleCandidate()

    private fun onTripleTap() = overlay.onTripleTap()

    private fun onOverlayAction(action: OverlayAction) {
        when (action) {
            OverlayAction.PAUSE -> {
                sessionState.paused = !sessionState.paused
                if (sessionState.paused) coachReset() // 停止指导=教练窗同步静默（三态协议：paused→清空）
                else resetReplayBudget() // 恢复指导：静止画面重新获得补帧额度（本分支跑在 worker）
                setStatus(if (sessionState.paused) "已停止指导\n点『继续』恢复" else "继续指导")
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
                sessionState.tracker.redGo = !sessionState.tracker.redGo
                resetSuggestionState()
                coachReset() // 轮次翻转：旧基准与解读按错误归属作废
                val canonical = sessionState.currentCanonical
                if (canonical != null) {
                    sessionState.currentFen = AssistBoard.toFen(canonical, sessionState.tracker.redGo)
                }
                postRender()
                scheduleAnalysis()
                setStatus("棋局已更新\n现${if (sessionState.tracker.redGo == mySideIsRed()) "轮到我方走" else "轮到对方走"}")
            }
            OverlayAction.CYCLE_STRENGTH -> cycleStrength()
            OverlayAction.CYCLE_TIME -> cycleTime()
            OverlayAction.CYCLE_HASH -> cycleHash()
            OverlayAction.CYCLE_ENGINE -> {
                // 识别引擎热切换：经 pendingEngine 在 worker 帧循环应用（不在 UI 线程
                // 释放/加载会话），切换后 tracker 重置、局面重新确认。
                // 同步落盘：悬浮窗热切换不写回配置的话，重开连线页（AssistActivity
                // onServiceConnected 按配置下发）会把热切换静默回滚
                val want = if (analysisState.engineName == ENGINE_ONNX) ENGINE_YOLO else ENGINE_ONNX
                AssistConfig(this).recognizerEngine = want
                setRecognizerEngine(want)
                setStatus("切换识别引擎：${if (want == ENGINE_ONNX) "ONNX 角点式" else "YOLO 检测式"}\n切换后重新确认棋盘")
            }
            OverlayAction.CYCLE_MULTIPV -> cycleMultiPv()
            OverlayAction.FLASH_STOP -> {
                // 闪电出着：打断当前搜索立即采纳最优；空闲/新局面排队中为 no-op，
                // 按实际结果提示（无脑提示"已出着"会误导用户等待一个不会来的 bestmove）
                val flashed = analysisState.analysisEngine?.flashStop() == true
                setStatus(if (flashed) "闪电出着：已打断搜索，采纳当前最优"
                else "闪电出着：当前没有思考中的搜索")
            }
            OverlayAction.TOGGLE_COACH -> {
                // 见招拆招开关：会话级不持久化（重开会话默认关）；关闭态零开销
                //（两处触发点 early-return，主面板行为零变化）。无棋盘时开窗被
                // coachAutoShown 门槛挡住（窗口 hidden 直到首次棋盘确认）
                coachState.coachVisible = !coachState.coachVisible
                analysisState.diagLog?.appendEvent("教练窗", if (coachState.coachVisible) "开启" else "关闭")
                if (coachState.coachVisible) {
                    coachState.coachAutoShown = true
                    mainHandler.post { ensureCoachWindow() }
                } else {
                    mainHandler.post { removeCoachWindow() }
                }
                postRender()
            }
        }
    }

    // ==================== 见招拆招教练窗（窗口与触发，2026-11-30） ====================

    private fun coachOnConfirm() = coach.coachOnConfirm()

    private fun coachOnSearchDone(result: AnalysisResult) = coach.coachOnSearchDone(result)

    private fun coachReset() = coach.coachReset()

    private fun ensureCoachWindow(): OverlayCoachView? = coach.ensureCoachWindow()

    private fun removeCoachWindow() = coach.removeCoachWindow()

    private fun undoOneStep() = boardSession.undoOneStep()

    private fun toggleManualMode() = boardSession.toggleManualMode()

    private fun onManualCellTap(x: Int, y: Int) = boardSession.onManualCellTap(x, y)

    private fun cycleStrength() = analysis.cycleStrength()

    private fun cycleHash() = analysis.cycleHash()

    private fun cycleTime() = analysis.cycleTime()

    /**
     * 连线页切换思考制式（深度制/时间制）：热更新引擎 + 刷新悬浮窗芯片——
     * 悬浮窗深度/时间芯片按本标记二选一显示（OverlayModel 的 depthText/timeText 互斥）。
     * 调用线程主线程（AssistActivity 监听），volatile 写 + postRender 均线程安全。
     */
    fun setSearchMode(isTime: Boolean) = analysis.setSearchMode(isTime)

    private fun cycleMultiPv() = analysis.cycleMultiPv()

    /** 我方颜色（随动自动判定：屏幕下方阵营=我方，红在下=我方执红） */
    private fun mySideIsRed(): Boolean = sessionState.currentOrientation == Orientation.STANDARD

    private fun setStatus(text: String) = overlay.setStatus(text)

    private fun postRender() = overlay.postRender()

    private fun renderOverlay(statusOverride: String? = null) {
        // 用户点“关闭”后不重建（直到重新启动服务）
        if (overlayState.overlayClosed) return
        // 无录屏会话时 ensureOverlay 拒绝"新建"（雷区注释见其函数头）：bind-only
        // 服务的全部 postRender 在此安全变 no-op，悬浮窗只在点击"开始屏幕识别"
        // （ACTION_START 拿到录屏授权）之后出现
        val panel = ensureOverlay() ?: return
        panel.render(buildOverlayModel(OverlaySnapshot(
            currentFen = sessionState.currentFen,
            currentPieces = sessionState.currentPieces,
            currentOrientation = sessionState.currentOrientation,
            mySideIsRed = mySideIsRed(),
            tracker = sessionState.tracker,
            lastAnalysis = analysisState.lastAnalysis,
            manualMode = sessionState.manualMode,
            paused = sessionState.paused,
            engineErrorText = analysisState.engineErrorText,
            engineReady = analysisState.engineReady,
            selectedCandidate = analysisState.selectedCandidate,
            replayStalled = pipelineState.replayStalled,
            recMissStreak = sessionState.recMissStreak,
            bookMoves = analysisState.bookMoves,
            precomputeHit = analysisState.precomputeHit,
            searchSettled = analysisState.searchSettled,
            stableSince = analysisState.stableSince,
            panelOccluded = overlayState.panelOccluded,
            coachOccluded = overlayState.coachOccluded,
            statusOverrideText = overlayState.statusOverrideText,
            manualSelected = sessionState.manualSelected,
            searchModeIsTime = analysisState.searchModeIsTime,
            strengthLevels = analysisState.strengthLevels,
            strengthIndex = analysisState.strengthIndex,
            timeLevels = analysisState.timeLevels,
            timeIndex = analysisState.timeIndex,
            hashLevels = analysisState.hashLevels,
            hashIndex = analysisState.hashIndex,
            engineName = analysisState.engineName,
            multiPv = analysisState.multiPv,
            coachVisible = coachState.coachVisible,
        ), statusOverride, System.currentTimeMillis()))
    }

    override fun onDestroy() {
        Log.i(TAG, "service destroyed")
        // 幽灵窗口守卫：销毁后 cleanup 与在途回调（引擎 onSearchDone/worker setStatus →
        // postRender）存在竞态，renderOverlay 见 overlayClosed=false 会重新 addView+重发
        // 通知——服务已死窗口却挂在屏上。置位后 renderOverlay 直接放弃渲染。
        overlayState.overlayClosed = true
        // 教练窗随服务销毁移除（主线程收尾在 removeCallbacks 之前完成——窗口操作
        // 必须 UI 线程，与主面板"幽灵窗口守卫"同款时序）
        coachState.coachVisible = false
        coachState.coachView?.let { v -> runCatching { overlayState.windowManager?.removeView(v) } }
        coachState.coachView = null
        coachState.coachParams = null
        releaseCapture()
        // 先清主线程在途回调（渲染/节流补绘）：否则残留的 renderOverlay 可能重新 addView
        mainHandler.removeCallbacksAndMessages(null)
        // 先停 worker 再释放识别器：worker 可能仍在 detect/recognize 中途，
        // close 与 run 并发会让识别静默停摆至销毁
        workerThread.quitSafely()
        // 诊断文件封口（worker 已停，不会再有写行并发；开着开关被系统杀服务时
        // 文件仍以"结束行"收尾，用户取到的数据完整）
        analysisState.diagLog?.appendEvent("服务停止", "onDestroy")
        analysisState.diagLog?.close()
        analysisState.diagLog = null
        analysisState.yoloDetector?.close()
        analysisState.yoloDetector = null
        // 与 loader 线程同锁：loader 在 synchronized(onnxEngineLock) 内赋值 onnxEngine，
        // 裸读裸释放会漏掉"release 之后 loader 才完成赋值"的时序 → 21.5MB native 会话泄漏。
        // ⚠ engineGen++（代际失效）是体检 P0 配套：本块只处理"已赋值"的会话；在途
        // loader 随后到达赋值点时 gen != engineGen 必然成立 → 自行 release。缺此行时
        // "onCreate 起加载、加载窗口内销毁服务"（点开 App 立即退出，高频操作）的窗口里
        // OrtSession 照常赋值，泄漏至进程死且 bind-only 场景下反复开关逐次累计
        synchronized(analysisState.onnxEngineLock) {
            analysisState.engineGen++
            analysisState.onnxEngine?.release()
            analysisState.onnxEngine = null
        }
        // 引擎收场与 stopGuidance/录屏停止同出口（幂等：会话内已收过则为空操作）
        shutdownAnalysisEngine()
        // 桔库 SQLite 句柄兜底关闭（worker 已 quitSafely；会话收场时已在 worker 关过，
        // 此处为 bind-only 期间从未收场等路径的最后一道）：服务反复启停每次泄漏一个
        // SQLiteDatabase，累计触发系统 SQLite 缓存上限
        val book = analysisState.openBook
        analysisState.openBook = null
        try {
            book?.close()
        } catch (t: Throwable) {
            Log.w(TAG, "openbook close failed", t)
        }
        overlayState.overlayPanel?.let { p ->
            // 窗口可能已被系统先行移除：runCatching（与 CLOSE 路径同款）
            runCatching { overlayState.windowManager?.removeView(p) }
        }
        overlayState.overlayPanel = null
        // 通知兜底撤除（幂等）：前台路径 stopForeground 已撤；其余一切路径（含
        // 门闩生效前的历史遗漏）在此封死（体检 P1）
        runCatching { getSystemService(NotificationManager::class.java).cancel(NOTIF_ID) }
        super.onDestroy()
    }

    private fun releaseCapture() = capture.releaseCapture()

    /**
     * 录屏被系统停止（投屏开关/状态栏"停止"/系统收回授权）：会话收场（worker 线程）。
     * 2026-12-20 修复：此前只停采集 + 置 paused + 改文案，面板带着旧盘面/旧建议留在
     * 屏上（文案只覆盖一轮渲染，之后 headline 回到"已停止指导"而棋子与建议行照常
     * 绘制）。现在按用户关窗同口径收场——收面板、清盘面、停引擎、关开局库；停止
     * 原因留给连线页（refreshStatus 读 [isProjectionStoppedBySystem]）。
     * [session] 为进入时的会话代际：期间若已重新授权则本次回调作废。
     */
    internal fun handleProjectionStopped(session: Int) {
        var detached: CaptureController.DetachedCapture?
        synchronized(captureState.captureLock) {
            if (session != captureState.captureSession) return
            // 1) 先置会话结束标志：在途 renderOverlay/notifyStatusChanged 立即失效
            overlayState.overlayClosed = true
            sessionState.paused = true
            coachState.coachVisible = false
            captureState.projectionStoppedBySystem = true
            // 3) 摘除采集（会话状态在锁内推进：代际自增/字段清空/stopForeground/前台
            //    门闩；旧 VirtualDisplay/ImageReader/投影的硬件拆除出锁后执行）。
            //    与入口的代际校验同锁：startCapture 取新代际必在本临界区之后，不会
            //    出现"校验通过后新会话已建屏、却被这里释放"的窗口
            detached = capture.detachCaptureLocked(projectionStopped = true)
            // 4) 清盘面/建议/悔棋历史与状态文本：与代际校验同锁。放到锁外的话，下面的
            //    停机窗口（最长 ~250ms）内用户已重新授权时，旧收场尾段会把新会话的
            //    盘面/预判缓存清掉、状态文案覆盖成"录屏已被系统停止"（红队验收）。
            //    旧坐标/旧局面不得参与任何后续渲染；预判缓存随会话作废（与 stopGuidance 同口径）
            clearBoardDisplayState()
            sessionState.history.clear()
            analysisState.ponderCache.clear()
            analysisState.lastPreFen = null
            // 状态文本留给连线页轮询；overlayClosed 之后 notify/render 都不会再发
            setStatus("录屏已被系统停止\n可在连线页重新授权启动")
            // 6) 服务退回 bind-only：连线页关闭即随绑定消亡（已加载的 ONNX 会话等
            //    随之释放）；此前录屏被系统停止后服务仍是"已启动"态，页面关了也常驻
            stopSelf()
        }
        // 3b) 锁外拆除已摘除的旧采集资源（release/close/stop 可能阻塞，不占 captureLock）
        capture.releaseDetached(detached)
        // 2) 主线程收窗口（WindowManager 操作必须 UI 线程；coachVisible 已先置位，
        //    防在途 updateCoachWindow 在收窗后又重建）。只在没有更新会话时执行：
        //    用户若已重新授权（代际再 +1），新会话的面板不得被这里收掉
        mainHandler.post {
            if (captureState.captureSession != session + 1) return@post
            removeCoachWindow()
            overlayState.overlayPanel?.let { p -> runCatching { overlayState.windowManager?.removeView(p) } }
            overlayState.overlayPanel = null
            overlayState.overlayParams = null
        }
        // 5) 停引擎、关开局库（与关窗同一出口）：按会话代际摘引擎（锁外，避免
        //    captureLock→engineStateLock 嵌套；只停本会话实例，与期间重新授权建起的
        //    新会话引擎互不相干）；开局库句柄只在本线程访问，新会话的开库请求排在本任务之后
        shutdownEngine(analysis.takeAnalysisEngineForSession(session))
        closeOpenBookOnWorker()
    }

    /**
     * 录屏系统侧回调（startCapture 为每个会话新建并注册、releaseCapture 注销）。
     * 实例在创建时绑定会话代际：系统迟到的 onStop 只能结束它所属的那个会话——
     * 若等到执行时才读代际，worker 忙碌（单帧推理可达秒级）时"停止→重新授权"之后，
     * 排队中的 onStop 会读成新会话，把刚起的新会话收掉（2026-12-20 红队验收）。
     * 两个回调都注册在 workerHandler 上（已在 worker 线程）；再 post 一次是为了与
     * 在途帧任务按队列顺序串行。
     */
    private inner class SessionProjectionCallback(private val session: Int) : MediaProjection.Callback() {
        /** 录屏被系统停止（系统界面的停止操作、被其他录屏会话取代等）：会话收场 */
        override fun onStop() {
            workerHandler.post { handleProjectionStopped(session) }
        }

        /**
         * API 34+ 才有的回调：被捕获内容的尺寸（整屏录屏=显示器尺寸；"单个应用"
         * 录屏=该应用窗口尺寸）。以它给出的宽高为准换表面并 resize——单应用录屏时
         * 它可能与显示器尺寸不一致，按显示器尺寸重建会把内容缩成一小块。经防抖
         * 合并后再重建（见 [scheduleGeometryRebuild]）。与 onStop 同样绑定本会话代际。
         */
        override fun onCapturedContentResize(width: Int, height: Int) {
            // 回调里不得抛异常：未捕获异常会打死 assist-worker 线程（进程随之崩溃）
            runCatching {
                scheduleGeometryRebuild(authoritative = true, w = width, h = height, session = session)
            }
        }
    }
}

/** 是否需要重建采集表面（纯函数，便于单测；0/负数一律拒绝，同尺寸为 no-op） */
internal fun shouldRebuildCapture(oldW: Int, oldH: Int, newW: Int, newH: Int): Boolean =
    newW > 0 && newH > 0 && (newW != oldW || newH != oldH)
