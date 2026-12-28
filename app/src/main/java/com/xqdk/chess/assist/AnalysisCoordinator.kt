/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess.assist

import android.content.Context
import android.os.Handler
import android.util.Log
import com.xqdk.chess.gamelogic.Zobrist
import com.xqdk.chess.openbook.BHOpenBook
import com.xqdk.chess.openbook.BookData
import com.xqdk.chess.openbook.OpenBook

/**
 * 识别与分析的状态（只放字段，无方法、无行为）。
 *
 * 线程归属：主线程（startCapture/stopGuidance/onDestroy/连线页设置）、worker 线程与引擎回调线程共用——analysisEngine 等跨线程字段保持原 @Volatile；两把锁（engineStateLock、onnxEngineLock）保护引擎与识别器引用；engineStateLock 保护"安装/摘下引擎实例"并串行化会话回调的校验与转发（回调链内不获取 captureLock/onnxEngineLock），onnxEngine 写侧与几何复位的角点失效均持 onnxEngineLock、读侧（handleFrameOnnx 跳帧判断）无锁，均按字段原注释；锁序固定为 captureLock → onnxEngineLock → 识别器实例监视器（OnnxBoardRecognizer 的 @Synchronized load/release/invalidateCorners），onnxEngineLock 临界区只做引用赋值/释放与角点失效、不获取 captureLock/engineStateLock，无反向获取路径；档位表与 ponderCache（内部 @Volatile 快照换入换出）为线程安全结构。
 *
 * 出处：自 ScreenAssistService 迁出（声明、初值与注释随迁；2026-12-27 补齐跨线程字段 yoloDetector 的 @Volatile）。
 */
internal class AnalysisState {
    /** 引擎引用的换出/安装锁：保护 analysisEngine 与 engineSession（两侧并发收场时不重复拿到同一实例） */
    internal val engineStateLock = Any()

    // 跨线程字段 @Volatile：主线程 onCreate 写入、worker 帧循环读取（onDestroy 兜底置空）
    @Volatile internal var yoloDetector: YoloBoardDetector? = null

    // ==================== 识别引擎状态机（ONNX 主力 + YOLO 回退，对齐 Cabinet）====================
    /** 当前生效引擎；worker 帧循环读写、主页经 pendingEngine 请求切换 */
    @Volatile internal var engineName = ScreenAssistService.ENGINE_YOLO

    /** ONNX 加载代际计数（initEngine 递增；loader 完成时比对，过期者自行释放） */
    @Volatile internal var engineGen = 0

    /** 主页请求切换的目标引擎：worker 帧循环里应用（不在 UI 线程做重活） */
    @Volatile internal var pendingEngine: String? = null

    /** ONNX 两步式识别器（模型 ~21.5MB 加载重，后台线程初始化，期间帧走跳过逻辑） */
    // @Volatile：写侧持 onnxEngineLock，读侧（handleFrameOnnx 跳帧判断）无锁
    @Volatile internal var onnxEngine: OnnxBoardRecognizer? = null

    /** onnxEngine 的赋值/释放锁：后台加载线程与 switchEngine 并发，无锁会泄漏 native 会话 */
    internal val onnxEngineLock = Any()

    /**
     * 性能诊断落盘文件（性能诊断开关开启时非空）：setBenchProfiling 主线程创建/
     * 封口，loader 线程注入识别器，识别线程写行——DiagLogWriter 内部 synchronized。
     */
    @Volatile internal var diagLog: DiagLogWriter? = null

    /** 分析引擎实例：主线程（startCapture/stopGuidance/onDestroy）与 worker（scheduleAnalysis/onTripleTap）都读写 */
    @Volatile internal var analysisEngine: AnalysisEngine? = null

    /** analysisEngine 所属的采集会话代际（写侧 engineStateLock 保护，@Volatile 供引擎回调无锁校验；-1=当前无引擎）：系统停止按会话停引擎，不误停新会话 */
    @Volatile internal var engineSession = -1

    @Volatile internal var engineReady = false

    /** 最近一次引擎错误（显示于状态栏，onEngineReady 时清除） */
    @Volatile internal var engineErrorText: String? = null

    /** 建议成熟度跟踪：最佳着法连续 SUGGEST_STABLE_MS 未变（或本次搜索已结束）=> 定着（绿箭头） */
    @Volatile internal var stableUcci: String? = null

    @Volatile internal var stableSince = 0L

    @Volatile internal var searchSettled = false

    /** 上次触发渲染的 info 行特征（深度/最佳着）：不变则不渲染（根因 4） */
    @Volatile internal var lastRenderedDepth = -1

    @Volatile internal var lastRenderedBest: String? = null

    @Volatile internal var lastAnalysis: AnalysisResult? = null

    @Volatile internal var selectedCandidate = 0

    /** 开局库候选（我方回合命中时非空；随 selectedCandidate 循环展示） */
    @Volatile internal var bookMoves: List<BookData>? = null

    /** 开局库（与对弈同款）；查询与关闭都在 worker 线程（onDestroy 在 worker 停止后兜底直关） */
    @Volatile internal var openBook: BHOpenBook? = null

    internal var openBookFailed = false

    /** 引擎强度档位（固定深度，与深度制搜索一致） */
    internal val strengthLevels = listOf("快速·深度12" to 12, "标准·深度20" to 20, "强劲·深度24" to 24)

    @Volatile internal var strengthIndex = 0

    /** 引擎 Hash 档位（与搜索设置同口径）：从 256 起步循环 */
    internal val hashLevels = listOf(256, 512, 1024, 2048)

    @Volatile internal var hashIndex = 0

    /** 引擎变招路数（MultiPV 1-3，悬浮窗左列"变招档"按钮循环；默认 1 路算力最全） */
    @Volatile internal var multiPv: Int = 1

    /** 时间制时长档位（时间制"时间"芯片循环；与 AnalysisEngine 的 500-30000ms 界一致） */
    internal val timeLevels = listOf("1秒" to 1000, "2秒" to 2000, "3秒" to 3000, "5秒" to 5000, "10秒" to 10000, "30秒" to 30000)

    @Volatile internal var timeIndex = 2

    /**
     * 当前思考制式（true=时间制）：悬浮窗深度/时间芯片二选一显示的依据。
     * 只在 onCreate / createEngine / 连线页 setSearchMode 三处写，其余只读。
     */
    @Volatile internal var searchModeIsTime = false

    // ==================== 空闲预计算（β，v3.3） ====================

    /**
     * 开关（连线页设置行热切换；onCreate 自 config 对齐初值，默认开）。关闭 =
     * 不记预计算局面、不喂缓存、命中查询跳过——行为与 v3.2 完全一致。
     */
    @Volatile internal var precomputeEnabled = true

    /**
     * 最近一次对方回合（预计算）请求的 FEN：onSearchDone 据此把该次搜索的最终
     * 结果喂进预判缓存。@Volatile 跨线程（worker 写 / 引擎线程读，与 currentFen
     * 同款约定）。
     */
    @Volatile internal var lastPreFen: String? = null

    /** 预判命中标记：命中路径给候选文案加"（预判β）"后缀；resetSuggestionState 清零 */
    @Volatile internal var precomputeHit = false

    internal val ponderCache = PonderCache()

    // 诊断引擎行的局面级计时（诊断开关关闭时仅空转赋值，开销可忽略）
    @Volatile internal var engineRowFen: String? = null

    @Volatile internal var engineRowStartTs = 0L

    @Volatile internal var engineRowDepth = -1
}

/**
 * 分析协调控制器：引擎句柄摘除/停机与就绪态、开局库惰性打开与关闭、识别引擎初始化与热切换、
 * 建议状态重置、分析调度（开局库 → 预判缓存 → 引擎）、档位与制式切换（强度/Hash/时间/变招/
 * 搜索制式）、引擎回调监听器（就绪/搜索更新/收敛/异常）。
 *
 * 线程归属：set* 公开开关与 setSearchMode 在主线程（按钮/连线页回调）；scheduleAnalysis 在
 * worker 线程（内部再 post workerHandler）；switchEngine 在 worker 帧循环应用；resetSuggestionState
 * 在 worker；queryBook 仅 worker；initEngine 的 ONNX 加载在后台 Thread；analysisListener（经
 * SessionListener 实例/会话代际守卫）回调在引擎回调线程；shutdownAnalysisEngine/takeAnalysisEngine/takeAnalysisEngineForSession/
 * installAnalysisEngine/shutdownEngine 任意线程（engineStateLock 保护引用安装/摘除与
 * engineSession，并串行化 SessionListener 的校验+转发；安装/摘除锁内只做字段读写与
 * start 提交，shutdownEngine 一律在锁外；回调委派链不获取 captureLock/onnxEngineLock）；
 * closeOpenBookOnWorker 仅 worker。
 *
 * 依赖：自己的状态对象 [state]（AnalysisState）；其他状态对象由壳在构造时传入（只读写字段）；
 * 悬浮窗控制器 [overlay]（setStatus / postRender / throttledPostRender）；仍在壳里的成员
 * （mySideIsRed、resetReplayBudget、coachOnSearchDone）经 [host]；config 取自 host；两个 Handler
 * 与 context 由壳传入。
 */
internal class AnalysisCoordinator(
    private val context: Context,
    private val host: AssistHost,
    private val overlay: OverlayWindowController,
    private val mainHandler: Handler,
    private val workerHandler: Handler,
    val state: AnalysisState,
    private val sessionState: BoardSessionState,
    private val coachState: CoachState,
    private val pipelineState: FramePipelineState,
    private val overlayState: OverlayState,
    private val captureState: CaptureState,
) {
    private val config: AssistConfig get() = host.config
    /**
     * 停分析引擎（幂等；主线程 / worker 均可调用）。AnalysisEngine.shutdown() 内部只置
     * 标志、关进程、shutdownNow，重复调用安全；这里额外清掉服务侧引用与就绪态，避免
     * 旧引擎的晚到回调/状态残留到下一次会话（原 startCapture 只覆盖引用不清
     * engineReady：旧引擎已就绪时新引擎预热期 UI 会误报"识别中"）。
     */
    internal fun shutdownAnalysisEngine() {
        shutdownEngine(takeAnalysisEngine())
    }

    /** 摘下当前引擎引用并清就绪态（任意线程）；返回被摘下的实例，由调用方决定在哪条线程停机 */
    internal fun takeAnalysisEngine(): AnalysisEngine? = synchronized(state.engineStateLock) {
        val eng = state.analysisEngine
        state.analysisEngine = null
        state.engineSession = -1
        state.engineReady = false
        state.engineErrorText = null
        eng
    }

    /**
     * 安装并启动新分析引擎（startCapture 主线程）：赋值与 start 同在 engineStateLock 内，
     * 使 handleProjectionStopped/stopGuidance 的摘除要么看到未安装、要么拿到已启动实例。
     * 会话代际校验防止"建屏后系统立即停止、主线程随后才装引擎"留下无人回收的孤儿引擎。
     * 被拒绝的引擎不会启动，并在锁外统一 shutdown 释放其执行器（不产生引擎线程）。
     * @return true=已安装并启动；false=会话已失效，引擎已关停丢弃
     */
    internal fun installAnalysisEngine(engine: AnalysisEngine, session: Int): Boolean {
        val installed = synchronized(state.engineStateLock) {
            if (captureState.captureSession != session) {
                false
            } else {
                state.engineSession = session
                state.analysisEngine = engine
                state.engineReady = false
                state.engineErrorText = null
                engine.start()
                true
            }
        }
        if (!installed) shutdownEngine(engine)
        return installed
    }

    /**
     * 按会话代际摘除引擎（系统停止录屏 worker 路径）：只摘下属于 [session] 的实例，
     * 期间用户若已重新授权建起新会话引擎（engineSession 不同）则不受影响。
     */
    internal fun takeAnalysisEngineForSession(session: Int): AnalysisEngine? =
        synchronized(state.engineStateLock) {
            if (state.engineSession != session || state.analysisEngine == null) return null
            val eng = state.analysisEngine
            state.analysisEngine = null
            state.engineSession = -1
            state.engineReady = false
            state.engineErrorText = null
            eng
        }

    internal fun shutdownEngine(eng: AnalysisEngine?) {
        try {
            eng?.shutdown()
        } catch (t: Throwable) {
            Log.w(ScreenAssistService.TAG, "engine shutdown failed", t)
        }
    }

    /**
     * 关闭开局库句柄（仅 worker 线程调用）：openBook 的全部查询都在 worker
     * （queryBook），SQLite close 与在途 query 放同一线程串行，避免 close 打断查询。
     * 失败哨兵一并复位：新会话允许重试首次解包/打开（原失败哨兵不跨会话）。
     */
    internal fun closeOpenBookOnWorker() {
        val book = state.openBook
        state.openBook = null
        try {
            book?.close()
        } catch (t: Throwable) {
            Log.w(ScreenAssistService.TAG, "openbook close failed", t)
        }
        state.openBookFailed = false
    }

    /** 主页切换识别引擎（worker 帧循环里应用；切换后局面重新确认） */
    internal fun setRecognizerEngine(name: String) { state.pendingEngine = name }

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
    internal fun setBenchProfiling(on: Boolean): String? {
        config.benchProfiling = on
        Log.i(ScreenAssistService.TAG, "bench profiling -> $on")
        // 诊断文件随开关新建/封口（连续切换时先封口旧文件防句柄泄漏）
        state.diagLog?.close()
        val newLog = if (on) DiagLogWriter(context) else null
        state.diagLog = newLog
        // 会话参数快照 + 开关事件：诊断回来先看这两行，参数对不对/何时开关一目了然
        newLog?.appendConfig(
            recognizer = state.engineName.uppercase(),
            searchDesc = if (state.searchModeIsTime) "时间制 ${config.searchTimeMs}ms" else "深度制 ${config.searchDepth} 层",
            multiPv = config.multiPv,
            hashMb = config.hashMb,
            confirmCount = config.confirmCount)
        newLog?.appendEvent("诊断开关", if (on) "开启" else "关闭")
        if (state.engineName != ScreenAssistService.ENGINE_ONNX) return newLog?.displayPath
        synchronized(state.onnxEngineLock) {
            state.onnxEngine?.release()
            state.onnxEngine = null
        }
        initEngine(ScreenAssistService.ENGINE_ONNX)
        return newLog?.displayPath
    }

    /**
     * 空闲预计算（β）开关（连线页设置行，热生效）：开启后对方回合预案搜索的结果
     * 进预判缓存，我方回合命中预判线零等待出着；关闭立即清缓存并回落常规行为
     * （不记预计算局面、不喂缓存）。主线程调用（按钮点击路径）。
     */
    internal fun setPrecomputeEnabled(on: Boolean) {
        config.precomputeEnabled = on
        state.precomputeEnabled = on
        Log.i(ScreenAssistService.TAG, "precompute -> $on")
        if (!on) {
            state.ponderCache.clear()
            state.lastPreFen = null
        }
    }

    /** 按配置初始化识别引擎；onnx 模型加载重（~21.5MB），放后台线程，期间帧走跳过逻辑 */
    internal fun initEngine(name: String) {
        state.engineName = name
        if (name != ScreenAssistService.ENGINE_ONNX) return
        // 加载代际：ONNX→YOLO→ONNX 快速切换时两个 loader 都可能通过 engineName 校验，
        // 旧 loader 会覆盖新 loader 的会话（旧者永不 release 泄漏 native 内存）；
        // 以代际标识让过期 loader 自行释放。自增持锁：与 onDestroy 的代际失效
        // （engineGen++，体检 P0）并发时不丢增——丢增会让两个 loader 同代际、
        // 旧者覆盖新者且永不 release
        val gen = synchronized(state.onnxEngineLock) { ++state.engineGen }
        Thread {
            // profiling 由 AssistConfig.benchProfiling 控制（诊断开关，连线页"性能
            // 诊断"按钮切换，切换经 setBenchProfiling 重建引擎后生效）；诊断识别行
            // 的写行收口在服务层（handleFrameOnnx），识别器只暴露分段耗时快照
            val eng = OnnxBoardRecognizer(context.assets, profiling = config.benchProfiling)
            val loadStart = System.currentTimeMillis()
            val ok = try { eng.load() } catch (t: Throwable) {
                Log.w(ScreenAssistService.TAG, "onnx load threw", t); false
            }
            synchronized(state.onnxEngineLock) {
                // 期间已被切换走或已有更新的加载批次：释放会话（二次校验与赋值同锁）
                if (state.engineName != ScreenAssistService.ENGINE_ONNX || gen != state.engineGen) {
                    eng.release()
                    return@Thread
                }
                state.onnxEngine = if (ok) eng else null
            }
            if (!ok) {
                state.engineName = ScreenAssistService.ENGINE_YOLO
                overlay.setStatus("ONNX 引擎加载失败\n已回退 YOLO 识别")
            }
            state.diagLog?.appendEvent("ONNX加载",
                if (ok) "成功，${System.currentTimeMillis() - loadStart}ms"
                else "失败（${System.currentTimeMillis() - loadStart}ms）→ 回退 YOLO")
            Log.i(ScreenAssistService.TAG, "onnx engine: ${if (ok) "ready" else "load failed, fallback to yolo"}")
        }.start()
    }

    /** 切换引擎：释放旧 ONNX 会话、重置跟踪状态（两引擎输出细节有差异，重新确认更稳） */
    internal fun switchEngine(want: String) {
        Log.i(ScreenAssistService.TAG, "switch engine: ${state.engineName} -> $want")
        state.diagLog?.appendEvent("识别引擎切换", "${state.engineName} → $want")
        sessionState.tracker.reset()
        resetSuggestionState()
        // 节拍器归零：新引擎首识别立即放行，旧引擎的成本历史/退避不带入
        pipelineState.onnxPacer.reset()
        pipelineState.yoloPacer.reset()
        synchronized(state.onnxEngineLock) {
            state.onnxEngine?.release()
            state.onnxEngine = null
        }
        sessionState.sessionGrid = null
        sessionState.recMissStreak = 0
        sessionState.cropUnstableStreak = 0
        sessionState.invalidStreak = 0
        pipelineState.screenChangedSinceRec = true
        host.resetReplayBudget() // 新引擎重新确认：同一帧的补帧额度重新计算
        state.engineName = want
        if (want == ScreenAssistService.ENGINE_ONNX) initEngine(want)
    }

    /** 重置建议状态：局面/轮次变化后，旧的分析结果与成熟度跟踪全部作废 */
    internal fun resetSuggestionState() {
        state.lastAnalysis = null
        state.selectedCandidate = 0
        state.bookMoves = null
        state.stableUcci = null
        state.stableSince = 0L
        state.searchSettled = false
        state.precomputeHit = false
        // 渲染特征值一并作废：新局面的第一条 info 行必须触发渲染
        state.lastRenderedDepth = -1
        state.lastRenderedBest = null
    }

    /**
     * 分析调度（worker 线程）：我方回合先查开局库（与对弈同款，命中即秒出且不占用
     * 引擎），未命中先查预判缓存（空闲预计算 β），再走引擎深度搜索；对方回合引擎
     * 预案（预计算开 = 搜索结果进预判缓存，供对方落子命中时零等待出着）。
     */
    internal fun scheduleAnalysis() {
        workerHandler.post {
            val canonical = sessionState.currentCanonical ?: return@post
            val fen = sessionState.currentFen
            if (fen.isEmpty()) return@post
            val redGo = sessionState.tracker.redGo
            val myTurn = redGo == host.mySideIsRed()
            if (myTurn) {
                val moves = queryBook(canonical, redGo)
                if (!moves.isNullOrEmpty()) {
                    state.bookMoves = moves
                    // 开局库命中回合无 cp 基准（库路径不发引擎搜索）——显式清空，
                    // 防批评读到上一回合残留基准把账算错（2026-11-30 红队/完备性审查）
                    coachState.coachBaselineCp = null
                    coachState.coachBaselineMate = null
                    coachState.coachBaselineDepth = 0
                    mainHandler.post { overlay.postRender() }
                    return@post
                }
                // 空闲预计算（β）：桔库未命中后查预判缓存——对方思考期同参搜索过的
                // 预判线，若其首着 applyUcci 后与识别确认 FEN 全串相等，说明对方走了
                // 预判着：我方建议零等待直接显示且**不再发引擎请求**（缓存即同参完整
                // 搜索结果，等价于"这次搜索已提前完成"，省一次搜索即省发热）。分数/
                // 深度沿用预判线（预判着法就是该线假设的对方应着，评估对我方局面直接
                // 有效）；识别误读的局面自然套不中 → miss 走常规搜索，无误报空间
                if (state.precomputeEnabled) {
                    val hit = state.ponderCache.pick(fen)
                    if (hit != null && hit.pv.size >= 2) {
                        val ourPv = hit.pv.drop(1)
                        val best = ourPv.first()
                    state.lastAnalysis = AnalysisResult(fen, redGo, best,
                        listOf(AnalysisLine(1, hit.depth, hit.redScoreCp, hit.mateIn, ourPv)))
                    // 深算结果直接成熟定着（✓），无需走 SUGGEST_STABLE_MS 等待
                    state.searchSettled = true
                    state.stableUcci = best
                    state.stableSince = System.currentTimeMillis()
                    state.precomputeHit = true
                    // 教练批评基准同点记录：预判线分数="对方走预判着后"的评估，换算
                    // 我方视角即我方回合合法基线（β命中回合批评可用）
                    coachState.coachBaselineCp = (if (host.mySideIsRed()) hit.redScoreCp else -hit.redScoreCp)
                        .coerceIn(-COACH_MATE_CLAMP, COACH_MATE_CLAMP)
                    coachState.coachBaselineMate = hit.mateIn?.let { if (host.mySideIsRed()) it else -it }
                    coachState.coachBaselineDepth = hit.depth
                    state.diagLog?.appendEvent("预判命中", fen)
                        mainHandler.post { overlay.postRender() }
                        return@post
                    }
                }
            }
            state.bookMoves = null
            if (!state.engineReady) {
                mainHandler.post { overlay.setStatus(state.engineErrorText ?: "引擎预热中…") }
                return@post
            }
            // 对方回合预案搜索（同参）：记住局面 FEN，onSearchDone 据此把最终结果
            // 喂进预判缓存（预计算关闭时不记，缓存也不消费）
            if (!myTurn && state.precomputeEnabled) state.lastPreFen = fen
            state.analysisEngine?.request(fen)
            if (myTurn) mainHandler.post { overlay.setStatus("引擎思考中…") }
        }
    }

    /** 查询开局库（惰性初始化；仅 worker 线程调用）。异常时降级为 null（走引擎）。 */
    private fun queryBook(canonical: Array<IntArray>, redGo: Boolean): List<BookData>? {
        if (state.openBookFailed) return null
        val book = state.openBook ?: try {
            BHOpenBook(context).also { state.openBook = it }
        } catch (t: Throwable) {
            Log.w(ScreenAssistService.TAG, "openbook init failed", t)
            state.openBookFailed = true
            return null
        }
        return try {
            book.query(Zobrist.getZobristFromBoard(canonical, redGo), redGo, OpenBook.SortRule.BEST_SCORE)
        } catch (t: Throwable) {
            Log.w(ScreenAssistService.TAG, "book query failed", t)
            null
        }
    }

    /** 引擎强度：固定深度三档循环（同款制式），持久化并对下一次搜索生效 */
    internal fun cycleStrength() {
        state.strengthIndex = (state.strengthIndex + 1) % state.strengthLevels.size
        val (name, depth) = state.strengthLevels[state.strengthIndex]
        config.searchDepth = depth
        state.analysisEngine?.setSearchDepth(depth)
        state.diagLog?.appendEvent("档位", "引擎强度→$name（深度 $depth）")
        overlay.postRender()
        overlay.setStatus("引擎强度：$name")
    }

    /** Hash 档位循环（256→512→1024→2048），持久化并对下一次搜索生效 */
    internal fun cycleHash() {
        state.hashIndex = (state.hashIndex + 1) % state.hashLevels.size
        val mb = state.hashLevels[state.hashIndex]
        config.hashMb = mb
        state.analysisEngine?.setHash(mb)
        state.diagLog?.appendEvent("档位", "Hash→${mb}MB")
        overlay.postRender()
        overlay.setStatus("引擎 Hash：${mb}MB")
    }

    /** 时间制时长档位循环（1→2→3→5→10→30 秒），持久化并对下一次搜索生效 */
    internal fun cycleTime() {
        state.timeIndex = (state.timeIndex + 1) % state.timeLevels.size
        val (name, ms) = state.timeLevels[state.timeIndex]
        config.searchTimeMs = ms
        state.analysisEngine?.setSearchMode(AnalysisEngine.SearchMode.TIME, ms)
        state.diagLog?.appendEvent("档位", "思考时长→$name")
        overlay.postRender()
        // 提示机制性代价：时间制每步固定烧满设定时长（与深度制"简单局面秒收"体感
        // 差异大，曾有用户误判为"推理变慢"故障）
        overlay.setStatus("思考时长：$name（时间制每步固定烧满该时长，深度制可秒收）")
    }

    /**
     * 连线页切换思考制式（深度制/时间制）：热更新引擎 + 刷新悬浮窗芯片——
     * 悬浮窗深度/时间芯片按本标记二选一显示（OverlayModel 的 depthText/timeText 互斥）。
     * 调用线程主线程（AssistActivity 监听），volatile 写 + postRender 均线程安全。
     */
    internal fun setSearchMode(isTime: Boolean) {
        state.searchModeIsTime = isTime
        config.searchMode = if (isTime) "time" else "depth"
        state.analysisEngine?.setSearchMode(
            if (isTime) AnalysisEngine.SearchMode.TIME else AnalysisEngine.SearchMode.DEPTH,
            config.searchTimeMs)
        state.diagLog?.appendEvent("档位", "搜索制式→${if (isTime) "时间制" else "深度制"}")
        // ⚠ 本函数是连线页 onServiceConnected 的无条件回调（冷启动必经），这里的
        // postRender 曾是"重开 App 悬浮窗自动跳出"的直接触发链——现由 ensureOverlay
        // 的录屏会话守卫拦截（无会话时 renderOverlay 为 no-op），勿回退该守卫
        overlay.postRender()
    }

    /**
     * 变招路数循环（1→2→3→1），持久化并对下一次搜索生效。
     * 1 路（无变招）算力全部集中于最佳着——最强；2-3 路附带备选候选但摊薄算力。
     * 路数=1 时旧候选消失、"变招"按钮自然无备选可切（符合预期）。
     */
    internal fun cycleMultiPv() {
        state.multiPv = state.multiPv % 3 + 1
        config.multiPv = state.multiPv
        state.analysisEngine?.setMultiPv(state.multiPv)
        state.diagLog?.appendEvent("档位", "变招→${state.multiPv} 路")
        overlay.postRender()
        overlay.setStatus(
            if (state.multiPv == 1) "变招：1 路（算力最全）"
            // 量化代价：MultiPV>1 根节点多路并行展开，同深度搜索明显变慢（引擎机制，
            // Cabinet 引擎层注释同口径），供用户在"候选展示"与"出招速度"间权衡
            else "变招：${state.multiPv} 路（附${state.multiPv - 1}个备选，同深度搜索约慢一半）"
        )
    }

    internal val analysisListener = object : AnalysisEngine.Listener {
        override fun onEngineReady() {
            state.engineReady = true
            state.engineErrorText = null
            overlay.setStatus("识别中")
            scheduleAnalysis()
        }

        override fun onSearchUpdate(result: AnalysisResult) {
            if (result.fen != sessionState.currentFen) return
            state.lastAnalysis = result
            // 成熟度跟踪：最佳着法连续未变化超过阈值 => 定着（绿箭头）
            val best = result.lines.firstOrNull()?.pv?.firstOrNull() ?: result.bestUcci
            val prevSettled = state.searchSettled
            if (best != state.stableUcci) {
                state.stableUcci = best
                state.stableSince = System.currentTimeMillis()
                state.searchSettled = false
            }
            // 引擎 info 行节流（根因 4）：每条含分数的 info 行不再无条件全量渲染，
            // 只在深度变化 / 最佳着变化 / 成熟度翻转时渲染，另配 120ms 节流兜底。
            // 深度取第一线（与渲染展示的 line.depth 语义一致，多线深度同步爬升）
            val depth = result.lines.firstOrNull()?.depth ?: 0
            if (depth != state.lastRenderedDepth || best != state.lastRenderedBest || prevSettled != state.searchSettled) {
                state.lastRenderedDepth = depth
                state.lastRenderedBest = best
                overlay.throttledPostRender()
            }
            // 诊断引擎行：同局面深度每推进一档写一行（与渲染节流同口径，不会刷屏）
            if (result.fen != state.engineRowFen) {
                state.engineRowFen = result.fen
                state.engineRowStartTs = System.currentTimeMillis()
                state.engineRowDepth = -1
            }
            if (depth != state.engineRowDepth) {
                state.engineRowDepth = depth
                state.diagLog?.appendEngine(result.fen, depth,
                    System.currentTimeMillis() - state.engineRowStartTs, result.bestUcci, done = false)
            }
        }

        override fun onSearchDone(result: AnalysisResult) {
            // 空闲预计算（β）：对方回合预计算搜索的最终结果进预判缓存。必须在下方
            // currentFen 同局面守卫**之前**——bestmove 返回时局面多半已推进（对方落子
            // 已被确认），守卫会把预计算结果当过期挡掉。只喂**完整跑完**的搜索：
            // interrupted=对方秒落子/闪电出着打断了它，行数浅不值得缓存（扫描 P2-1，
            // 此门槛同时覆盖深度制与时间制）
            if (state.precomputeEnabled && result.fen == state.lastPreFen && !result.interrupted) {
                state.ponderCache.feed(result.fen, result)
            }
            if (result.fen != sessionState.currentFen) return
            state.lastAnalysis = result
            // 常规搜索结果落定即覆盖命中种子（扫描 P3-2）：此后展示的是真实搜索，
            // "（预判β）"标记不得残留张冠李戴
            state.precomputeHit = false
            state.searchSettled = true
            state.diagLog?.appendEngine(result.fen, result.bestLine?.depth ?: 0,
                System.currentTimeMillis() - state.engineRowStartTs, result.bestUcci, done = true)
            // 状态文案回"识别中"并渲染（成熟度翻转暂定→定着由渲染体现）；
            // setStatus 内部统一走 postRender 管线，重复 postRender 已合并，无双渲染
            overlay.setStatus("识别中")
            host.coachOnSearchDone(result)
        }

        override fun onEngineError(message: String) {
            Log.w(ScreenAssistService.TAG, "engine error: $message")
            state.diagLog?.appendEvent("引擎异常", if (message.length > 40) message.take(40) + "…" else message)
            if (overlayState.overlayClosed) return
            // 引擎已不可用：错误显示到状态栏与通知栏，不再静默（超长信息截断，避免占满左列）
            state.engineReady = false
            val short = if (message.length > 40) message.take(40) + "…" else message
            state.engineErrorText = short
            overlay.setStatus("引擎异常：$short")
        }
    }

    /** 为新一轮采集会话创建绑定到具体引擎实例的监听器（[SessionListener.bind] 需在 install 前调用） */
    internal fun newSessionListener(session: Int): SessionListener = SessionListener(session)

    /**
     * 引擎回调身份守卫（2026-12-28 红队审查）：每个 AnalysisEngine 配独立监听器，只有
     * 绑定的引擎实例仍是当前 analysisEngine 且会话代际匹配时才放行回调；旧引擎 shutdown
     * 不 join，晚到的 onEngineReady/onEngineError/搜索回调不得污染新会话状态。
     * 校验与转发放同一 engineStateLock 内（与 install/take 互斥），消除 TOCTOU：
     * 旧回调不可能通过校验后被新会话安装抢占、再恢复写入新会话状态。
     * 锁内委派链只读写状态/投递 Handler，不获取 captureLock/onnxEngineLock。
     */
    internal inner class SessionListener(private val session: Int) : AnalysisEngine.Listener {
        @Volatile private var boundEngine: AnalysisEngine? = null

        fun bind(engine: AnalysisEngine) {
            boundEngine = engine
        }

        private fun isCurrent(): Boolean {
            val engine = boundEngine ?: return false
            return state.analysisEngine === engine && state.engineSession == session
        }

        override fun onEngineReady() {
            synchronized(state.engineStateLock) {
                if (isCurrent()) analysisListener.onEngineReady()
            }
        }

        override fun onSearchUpdate(result: AnalysisResult) {
            synchronized(state.engineStateLock) {
                if (isCurrent()) analysisListener.onSearchUpdate(result)
            }
        }

        override fun onSearchDone(result: AnalysisResult) {
            synchronized(state.engineStateLock) {
                if (isCurrent()) analysisListener.onSearchDone(result)
            }
        }

        override fun onEngineError(message: String) {
            synchronized(state.engineStateLock) {
                if (isCurrent()) analysisListener.onEngineError(message)
            }
        }
    }
}
