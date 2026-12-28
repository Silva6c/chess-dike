/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess.assist

import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.util.Log
import kotlin.math.max
import kotlin.math.min

/**
 * 帧管线的状态（只放字段，无方法、无行为）。
 *
 * 线程归属：帧缓冲、帧差签名、运动尾窗、补帧额度与节拍器仅 worker 线程（帧回调、补帧、帧 tick）读写；replayStalled 由 worker 写、主线程渲染读取（跨线程）；其余 @Volatile 均随字段原样保留。
 *
 * 出处：自 ScreenAssistService 原样迁出（声明、初值与注释逐字不变，仅 private → internal）。
 */
internal class FramePipelineState {
    internal var lastFrameTs = 0L

    internal var pendingFrame = false

    /**
     * 最近一帧的引用（像素数组来自下方双缓冲池）：画面静止后合成器不再产帧
     * （acquireLatestImage 为 null），frameTick 兜底重放它推进多帧确认——已确认
     * 稳态下棋盘未动，其内容即当前屏幕。
     * 不保存 lastFrame 会出现走子后永远"正在识别棋盘…"（Cabinet kept 机制教训）。
     */
    @Volatile internal var lastFrame: Frame? = null

    /**
     * 单帧兜底重放预算（仅 worker 线程，见 ReplayBudget 类注释）：同一帧的补帧分
     * "识别失败/进了跟踪器"两路计账，各自有上限。无棋盘画面下重放条件的两个标志
     * 永不清零，此前只有节拍器退避（上限 8s）限频，静止的桌面/主菜单上仍每 8 秒
     * 烧一次全图推理。上限在 onCreate 按配置的确认帧数接线（2026-12-20 无限重放修复）。
     */
    internal var replayBudget = ReplayBudget.forConfirmCount(3)

    /** 单帧重放额度耗尽而条件未消解：渲染侧据此隐藏旧建议（新帧到达/各复位点清零） */
    @Volatile internal var replayStalled = false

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
    internal val frameBufs = arrayOfNulls<IntArray>(2)

    internal var frameBufFlip = 0

    /**
     * 自上次识别消费以来画面是否出现过变化（累积标志，非瞬时值）：
     * 帧差判真变化置位；识别成功消费（tracker 有结论）后清位。
     * frameTick 只在"有未消费变化"或"确认链未完成"时重放，稳态零冗余推理。
     */
    @Volatile internal var screenChangedSinceRec = true

    /** 帧差签名槽（上帧采样点像素值）：与上帧逐点比较即更新，零分配复用 */
    internal var frameSig: IntArray? = null

    /**
     * 上次"真实画面变化"帧的签名（基线，仅 worker 线程）：帧差只与上一采样帧逐帧比较
     * 时，平滑走子动画/小棋子落子会被拆成每帧都不足阈值的小增量——累计变化再大也
     * 判不出"新画面"，慢路径补帧额度耗尽后识别就冻结在旧帧上（2026-12-20 红队验收）。
     * 每帧同时与它比较，任一差异达阈值即为真实变化，并把本帧记为新基线。
     */
    internal var admitSig: IntArray? = null

    /**
     * 上次"漂移探针"推理所用的帧签名（仅 worker 线程）：探针针对的是一次零星变化，
     * 与它逐位相同的后续帧不再重复探（否则同一次走字会在退避期前后被探两次，
     * 额度花在没变化的同一画面上——2026-12-20 模拟器实测）
     */
    internal var probeSig: IntArray? = null

    /** 兜底重放帧（lastFrame）存帧时的帧差签名副本（仅 worker 线程）：运动尾窗据此判断
     *  画面相对已存帧是否还在变——不能拿 frameSig 比，节流路径取走的帧只更新 frameSig */
    internal var lastFrameSig: IntArray? = null

    /** 最近一次"画面有变化"（帧差占比 > 0）的采样时刻，与该段运动的起点时刻（仅 worker
     *  线程）：相邻两次变化间隔不足 [MOTION_TAIL_MS] 算同一段，见 [markMoving] */
    internal var motionSeenTs = 0L

    internal var motionRunStart = 0L

    /** 慢路径非真实变化帧的放行决策（补帧额度之外的漂移探针计数，仅 worker 线程） */
    internal val slowAdmission = SlowPathAdmission()

    // ==================== 识别节拍器（Cabinet RecognizePacer 同款，见类 KDoc）====================
    // 两次识别最短间隔 = max(下限, 上次实际成本×2) × 失败退避(≤8s)，burst 期收紧 cost×1.1。
    // ONNX 下限 1000 / YOLO 下限 500：全图定位帧真机 ~1s，固定小间隔等于背靠背满载。
    internal val onnxPacer = RecognizePacer(minFloorMs = 1000L)

    internal val yoloPacer = RecognizePacer(minFloorMs = 500L)

    /**
     * 最近一次画面运动（帧差判真变化）时刻：停稳门槛依据（见 MOTION_SETTLE_MS）。
     * 仅 worker 线程读写（帧回调/识别/兜底 tick 全串行）。
     */
    internal var lastMotionTs = 0L

    /** 停稳等待开始时刻（常驻闪烁源导致等不到停稳时，按 MOTION_SETTLE_MAX_MS 兜底放行） */
    internal var motionWaitStart = 0L

    internal var frameRowBytes: ByteArray? = null
}

/**
 * 帧管线控制器：帧回调入口与帧差分流（快慢路径、重放兜底帧、运动尾窗）、兜底重放 tick、
 * 补帧预算与漂移探针、YOLO/ONNX 双引擎识别入口与确认链回调、裁剪提示与像素解码。
 *
 * 线程归属：全部成员仅在 worker 线程调用（ImageReader 帧回调、workerHandler 投递的帧任务
 * 与 frameTick 都在 assist-worker 上串行）；frameTick 经 workerHandler 自续期。
 *
 * 依赖：自己的状态对象 [state]（FramePipelineState）；其他状态对象（BoardSessionState、
 * AnalysisState、CaptureState）由壳在构造时传入（只读写字段）；悬浮窗控制器 [overlay]
 * （setStatus / postRender / recomputeOcclusion）；仍在壳里的成员（switchEngine、
 * onBoardConfirmed）经 [host]；workerHandler 由壳传入。
 */
internal class FramePipeline(
    private val host: AssistHost,
    private val overlay: OverlayWindowController,
    private val workerHandler: Handler,
    val state: FramePipelineState,
    private val sessionState: BoardSessionState,
    private val analysisState: AnalysisState,
    private val captureState: CaptureState,
) {
    /** 从双缓冲池取一块像素缓冲（尺寸变化如转屏时惰性重建） */
    private fun obtainFrameBuf(size: Int): IntArray {
        state.frameBufFlip = 1 - state.frameBufFlip
        var buf = state.frameBufs[state.frameBufFlip]
        if (buf == null || buf.size != size) {
            buf = IntArray(size)
            state.frameBufs[state.frameBufFlip] = buf
        }
        return buf
    }

    /** 按当前引擎取节拍器（帧回调/兜底 tick/识别闸口共用；仅 worker 线程访问） */
    private fun recognizePacer(): RecognizePacer =
        if (analysisState.engineName == ScreenAssistService.ENGINE_ONNX) state.onnxPacer else state.yoloPacer

    /**
     * 帧管线作废（仅 worker 线程；新会话与几何变化共用）：兜底重放用的补帧帧、帧差
     * 签名与放行基线（采样区随尺寸变化，旧签名长度不再匹配）、各时间戳（含运动
     * 尾窗）、重放预算、漂移探针计数与节拍器退避一并复位。
     */
    internal fun resetFramePipeline() {
        state.screenChangedSinceRec = true
        state.frameSig = null
        state.admitSig = null
        state.probeSig = null
        state.slowAdmission.reset()
        state.lastFrame = null
        state.lastFrameSig = null
        state.lastFrameTs = 0L
        state.lastMotionTs = 0L
        state.motionWaitStart = 0L
        state.motionSeenTs = 0L
        state.motionRunStart = 0L
        resetReplayBudget()
        state.onnxPacer.reset()
        state.yoloPacer.reset()
    }

    internal fun onImageAvailable(reader: ImageReader) {
        val now = System.currentTimeMillis()
        // 遮挡黄字重算（每真实帧，沿变化才重绘）：FLAG_SECURE 后遮挡不影响识别，
        // 黄字纯属引导用户把面板移开棋盘
        overlay.recomputeOcclusion()
        // FLAG_SECURE（任务书根因 3 根治）：悬浮窗已从录屏合成中整体剔除——画面里
        // 永远没有自家面板，抓帧全程无需"隐藏-恢复"动作，原 alpha=0 → sleep(60) →
        // 抓帧 → alpha=1 机制整体删除（那是悬浮窗每 1.4s 消失重现闪烁的本体，
        // 也曾阻塞 assist-worker 线程并存在隐藏/抓帧无栅栏的识别污染）。
        // 慢路径保留降频语义（遮挡条件删除——FLAG_SECURE 后遮挡与识别无关）：
        // 棋盘未定位/识别不稳定时全图定位推理很重，低频采样
        val trackingUnstable = sessionState.tracker.unstableStreak > 0
        val slowPath = sessionState.sessionGrid == null || trackingUnstable
        val interval = if (slowPath) ScreenAssistService.OVERLAY_FRAME_INTERVAL_MS else ScreenAssistService.MIN_FRAME_INTERVAL_MS
        if (now - state.lastFrameTs < interval) {
            // 必须取走帧，否则 ImageReader 缓冲池占满后不再派发回调；
            // 取走后做轻量帧差（稀疏采样毫秒级）：真变化才标记（screenChangedSinceRec）
            takeFrameForDiff(reader, now)
            return
        }
        state.lastFrameTs = now
        try {
            // 上一帧还在识别队列时本帧注定被覆盖：转帧差采样（真变化不丢标志）
            if (state.pendingFrame) {
                takeFrameForDiff(reader, now)
                return
            }
            val image = reader.acquireLatestImage() ?: return
            try {
                // 旧 reader 的迟到帧守卫：采集表面重建后已关闭的旧 reader 可能还有排队中
                // 的回调，其缓冲是旧尺寸——丢弃，不进帧差也不存为重放帧。（新 reader 的
                // 帧必为新尺寸，且本回调与重建同在 worker 串行、必在 captureW/H 更新之后
                // 执行，不受本守卫影响）
                if (image.width != captureState.captureW || image.height != captureState.captureH) return
                admitFrame(image, now)
            } finally {
                image.close()
            }
        } catch (e: Exception) {
            Log.w(ScreenAssistService.TAG, "onImageAvailable failed", e)
        }
    }

    /**
     * 采样路径的帧处理（仅 worker 线程；[onImageAvailable] 取到当前尺寸的帧后调用）：
     * 帧差判定真实画面变化——变化帧推理；快路径非真实变化的帧只做运动尾窗跟进
     * （整帧丢弃，省下整屏解码与推理）；慢路径（未定位/确认期）的非真实变化帧按
     * 补帧额度与漂移探针放行，定位与多帧确认每帧都要推理。
     */
    internal fun admitFrame(image: Image, now: Long) {
        // 快速路径第一道帧差：全帧稀疏采样，窗口外背景静止即整帧丢弃
        val ratio = frameChangeRatio(image)
        // 真实画面变化：与上一采样帧的差异、或相对上次放行帧的累计漂移任一达
        // 阈值（见 isRealChange——只逐帧比较会漏掉平滑动画与小棋子落子）
        val changed = isRealChange(ratio)
        if (changed) {
            state.lastMotionTs = now
            markMoving(now)
            state.screenChangedSinceRec = true
            recognizePacer().requestBurst()
            // 切页级大变化（用户主动切 App/弹窗）：清退避，新页面立即全速定位
            if (ratio >= ScreenAssistService.CHANGE_RATIO_PAGE) {
                recognizePacer().clearBackoff()
                analysisState.diagLog?.appendEvent("切页", "清退避（画面变化 ${(ratio * 100).toInt()}%）")
            }
        }
        val slowPath = sessionState.sessionGrid == null || sessionState.tracker.unstableStreak > 0
        if (!changed && !slowPath) {
            // 快路径：不足阈值的帧不推理，但走子动画的尾帧要顶替过渡帧成为兜底重放帧
            // （见 trackMotionTail——否则停稳后重放的是动画中途的过渡帧）
            trackMotionTail(ratio, image, now)
            return
        }
        // 慢路径下非真实变化的帧按"同画面补帧"对待：不重置补帧预算、推理计入
        // 额度。额度已尽时只对"有零星漂移"的帧保留有限次探针推理（小棋子落子/
        // 时钟数字这类低于阈值的累计变化），其余雷同帧不再触发推理，等真实画面
        // 变化。否则周期性重绘产出的雷同帧会把补帧上限反复清零，静止的无棋盘
        // 画面上仍按退避节奏（上限 8s）一直烧全图推理（2026-12-20 模拟器实测残留）。
        // 真实变化帧（changed）不走这里：admission 为 null，按新帧处理
        val admission: FrameAdmission? = if (changed) null else {
            // "零星漂移"：相对基线有变化、且相对上次探过的画面也有变化——一次小变化
            // 只探一次（同一次走字的后续帧不再重复探）；探针须等节拍器就绪，退避期
            // 的探针帧直接丢（放行也只会被闸口拦下，白转一帧）
            val drift = state.frameSig?.let { signatureDrift(it, state.admitSig) } ?: 1f
            val a = state.slowAdmission.decide(
                drifted = drift > 0f && (state.frameSig?.let { signatureDrift(it, state.probeSig) } ?: 1f) > 0f,
                replayAvailable = state.replayBudget.canReplay(),
                probeReady = recognizePacer().canRecognizeNow(),
            )
            Log.v(ScreenAssistService.TAG, "slow frame: drift=$drift -> $a")
            a
        }
        if (admission == FrameAdmission.DROP) {
            trackMotionTail(ratio, image, now)
            return
        }
        val frame = keepFrame(image)
        // 真实画面变化：同一帧的补帧额度重新计算
        if (changed) resetReplayBudget()
        val gen = state.replayBudget.generation
        // 探针帧的签名须在放行瞬间取副本：图像回调与帧任务同在 worker 队列，
        // 本任务执行前后到的帧的回调可能已把 frameSig 改写（见 finishProbe）
        val probeSigAtAdmit = if (admission == FrameAdmission.PROBE) state.frameSig?.copyOf() else null
        state.pendingFrame = true
        workerHandler.post {
            state.pendingFrame = false
            val outcome = handleFrame(frame)
            if (admission != null) {
                when (outcome) {
                    FrameOutcome.MISS -> state.replayBudget.record(ReplayBudget.Kind.MISS, gen)
                    FrameOutcome.TRACKED -> state.replayBudget.record(ReplayBudget.Kind.TRACKED, gen)
                    FrameOutcome.SKIPPED -> Unit
                }
                // 探针只在真正推理后计数：放行后被节拍闸口/停稳等待拦下（未推理）
                // 的不算，否则退避期一到探针额度就被白扣（2026-12-20 模拟器实测）
                if (admission == FrameAdmission.PROBE && outcome != FrameOutcome.SKIPPED) {
                    finishProbe(probeSigAtAdmit, gen)
                }
                markReplayStalledIfExhausted()
            }
        }
    }

    /** 节流/丢弃路径的帧处理：取走并关闭帧，做稀疏采样帧差；真变化才置位标志并保存像素 */
    private fun takeFrameForDiff(reader: ImageReader, now: Long) {
        try {
            reader.acquireLatestImage()?.use { img ->
                // 旧 reader 的迟到帧守卫：与当前采集尺寸不符的帧丢弃（同 onImageAvailable）
                if (img.width != captureState.captureW || img.height != captureState.captureH) return
                diffOnlyFrame(img, now)
            }
        } catch (e: Exception) {
            Log.w(ScreenAssistService.TAG, "frame diff failed", e)
        }
    }

    /**
     * 仅帧差路径的帧处理（仅 worker 线程；节流期与帧任务在途时的帧都走这里，不推理）：
     * 与上一采样帧比较并更新签名。真实画面变化：置位标志并即刻保存像素；否则只做
     * 运动尾窗跟进——节流期的帧恰是走子动画的尾帧所在，兜底重放帧必须跟上它们。
     */
    internal fun diffOnlyFrame(img: Image, now: Long) {
        val ratio = frameChangeRatio(img)
        if (!isRealChange(ratio)) {
            trackMotionTail(ratio, img, now)
            return
        }
        markMoving(now)
        state.lastMotionTs = now
        state.screenChangedSinceRec = true
        recognizePacer().requestBurst()
        if (ratio >= ScreenAssistService.CHANGE_RATIO_PAGE) {
            recognizePacer().clearBackoff()
            analysisState.diagLog?.appendEvent("切页", "清退避（画面变化 ${(ratio * 100).toInt()}%）")
        }
        // 变化帧像素即刻保存（Cabinet kept 机制）：录屏帧"取走即焚"，
        // 不保存则兜底重放拿到的永远是更旧的画面（走子后冻结的根源）
        keepFrame(img)
        resetReplayBudget()
    }

    /** 把当前采样帧存为兜底重放帧，并记下它的帧差签名（须在 [frameChangeRatio] 之后调用） */
    private fun keepFrame(image: Image): Frame {
        val f = imageToFrame(image)
        state.lastFrame = f
        state.lastFrameSig = state.frameSig?.copyOf()
        return f
    }

    /**
     * 记一次"画面有变化"（帧差占比 > 0，不必达真实变化阈值）；返回本帧是否为一段
     * 运动的首帧——距上一次变化已超过 [MOTION_TAIL_MS] 即开新段（仅 worker 线程）
     */
    private fun markMoving(now: Long): Boolean {
        val first = now - state.motionSeenTs >= ScreenAssistService.MOTION_TAIL_MS
        if (first) state.motionRunStart = now
        state.motionSeenTs = now
        return first
    }

    /**
     * 运动尾窗跟进（仅 worker 线程；非真实画面变化的采样帧调用）：[ratio] > 0 说明
     * 画面相对上一采样帧仍在变。只认"真实画面变化"时，走子动画中途累计漂移跨阈值
     * 的那一帧会成为新基线并存为兜底重放帧，之后的尾帧相对新基线的残余不足阈值
     * 而被整帧丢弃——画面一停合成器不再产帧，停稳后兜底重放的就是那帧过渡帧
     * （识成旧盘面则这步棋丢，非法则重放到卡帧；2026-12-21 红队复核）。所以同一段
     * 运动里仍在变的帧顶替已存的重放帧，停稳后识别到的才是终帧。
     *
     * 开销有界：一段运动的首帧不跟进（单帧跳变——走时数字/图标——后面没有动画，
     * 存了只是多一次整屏解码）；静止画面逐位相同的帧直接返回；一段运动持续超过
     * [MOTION_RUN_MAX_MS] 的是常驻动画（加载圈/走时），此后不再跟进。跟进的尾帧
     * 同时刷新停稳门槛：它在途时不识别，识别目标本就是停稳后的终帧。
     */
    private fun trackMotionTail(ratio: Float, image: Image, now: Long) {
        if (ratio <= 0f) return
        if (markMoving(now)) return // 段首帧
        if (now - state.motionRunStart > ScreenAssistService.MOTION_RUN_MAX_MS) return
        val sig = state.frameSig ?: return
        val saved = state.lastFrameSig
        if (saved != null && signatureDrift(sig, saved) == 0f) return
        keepFrame(image)
        state.lastMotionTs = now
    }

    /**
     * 帧循环兜底 tick（Cabinet FRAME_TICK_MS 同款）：画面静止后合成器不再产帧、
     * ImageReader 回调停摆，多帧确认链会饿死（走子后永远"正在识别棋盘…"）。
     * 仅在"有未消费的画面变化"或"确认链未完成"时重放 lastFrame 推进；
     * 稳态（已确认且无变化）零冗余推理。
     */
    internal val frameTick = object : Runnable {
        override fun run() {
            // 录屏已释放：不再续期（releaseCapture 的 removeCallbacks 与在途 tick 并发时会重新入队空转）
            if (captureState.mediaProjection == null) return
            // 遮挡黄字重算放守卫外（Cabinet 同款口径）：paused/manualMode/灭屏下也持续
            // 重算——识别停摆时网格可能刚被更新/清空，黄字若冻结在旧值会"提示行照显示"
            overlay.recomputeOcclusion()
            if (!sessionState.paused && !sessionState.manualMode) {
                val unstable = sessionState.tracker.unstableStreak > 0
                val needReplay = state.screenChangedSinceRec || unstable
                if (!needReplay) {
                    // 条件已消解（确认成功/画面已消费）而画面静止——不会再有新帧来清：
                    // 归还额度并撤销卡帧标记，否则刚确认的局面会被永久判为"识别不可信"
                    if (state.replayStalled || state.replayBudget.isExhausted()) resetReplayBudget()
                } else if (!state.pendingFrame &&
                    // 重放也过识别节拍器：退避期重放是白做一轮完整处理（闸口反正拦下）
                    recognizePacer().canRecognizeNow()) {
                    val f = state.lastFrame
                    if (f != null) {
                        // 只判定不记账：一次补帧推理完成后按去向记账（见 ReplayBudget）
                        val gen = state.replayBudget.generation
                        if (state.replayBudget.canReplay()) {
                            state.pendingFrame = true
                            workerHandler.post {
                                state.pendingFrame = false
                                // 未真正执行推理的放行（模型加载中/停稳等待/节拍闸口）不占
                                // 额度——否则加载期就把同一帧的补帧额度白烧光，静止画面
                                // 反而永远确认不了
                                when (val o = handleFrame(f)) {
                                    FrameOutcome.MISS -> state.replayBudget.record(ReplayBudget.Kind.MISS, gen)
                                    FrameOutcome.TRACKED -> state.replayBudget.record(ReplayBudget.Kind.TRACKED, gen)
                                    FrameOutcome.SKIPPED -> Unit
                                }
                                markReplayStalledIfExhausted()
                            }
                        } else {
                            // 同一帧已补满仍不稳定/未消费：停止烧推理，等真实新帧；
                            // 同时置卡帧标记隐藏旧建议（见 markReplayStalledIfExhausted）
                            markReplayStalledIfExhausted()
                        }
                    }
                }
            }
            // burst 快速确认期用 150ms 细粒度：间隔下限 300ms 时 tick 相位损失减半，
            // 走子→确认链每一环都省一截；稳态仍 700ms（闸口反正会拦，粒度只影响响应延迟）
            workerHandler.postDelayed(this, if (recognizePacer().isBursting()) 150L else ScreenAssistService.FRAME_TICK_MS)
        }
    }

    /** 重放预算复位（仅 worker 线程；主线程侧的复位须经 workerHandler.post 投递） */
    internal fun resetReplayBudget() {
        state.replayBudget.reset()
        if (state.replayStalled) {
            state.replayStalled = false
            // 撤销卡帧标记即重绘：否则"旧建议已隐藏"要等下一次渲染事件才解除
            overlay.postRender()
        }
    }

    /**
     * 补帧额度用尽且重放条件仍在 → 置卡帧标记，渲染侧据此隐藏旧建议（仅 worker 线程）。
     * 识别持续失败/局面非法路径下 recMissStreak 已能压住建议，但"合法局面被跟踪器
     * 拒收"等路径只有本标记能兜住。最后一次补帧结束即判，不等下一 tick——退避期
     * 下一次 tick 可能在数秒后。
     */
    internal fun markReplayStalledIfExhausted() {
        if (!state.replayBudget.isExhausted()) {
            // 补帧翻盘（识别失败路耗尽后，漂移探针/后续补帧把同一帧送进了跟踪路）：
            // 额度又有余额，卡帧标记随之撤销并重绘
            if (state.replayStalled) {
                state.replayStalled = false
                overlay.postRender()
            }
            return
        }
        if (!(state.screenChangedSinceRec || sessionState.tracker.unstableStreak > 0)) return
        if (!state.replayStalled) {
            state.replayStalled = true
            // 置位即重绘：recHealthy 只在渲染时生效，静止画面没有新帧/引擎回调来触发
            overlay.postRender()
        }
        if (state.replayBudget.consumeExhaustedNotice()) {
            analysisState.diagLog?.appendEvent("重放上限", "本帧补帧已达上限，等待画面变化")
        }
    }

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
            var row = state.frameRowBytes
            if (row == null || row.size < w * 4) row = ByteArray(w * 4)
            state.frameRowBytes = row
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
     * 比较即更新签名槽（frameSig），零分配复用。"是否有变化"的最终判定在
     * [isRealChange]（另与上次放行帧的签名比较，防逐帧小增量漏判）。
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
        val cols = ((x1 - x0) / ScreenAssistService.FRAME_DIFF_STEP).coerceAtLeast(1)
        val rows = ((y1 - y0) / ScreenAssistService.FRAME_DIFF_STEP).coerceAtLeast(1)
        val cur = state.frameSig?.takeIf { it.size == cols * rows }
            ?: IntArray(cols * rows).also { state.frameSig = it }
        var diff = 0
        var idx = 0
        if (pixelStride == 4) {
            // 快路径：逐行批量 JNI 读（复用 frameRowBytes），行内稀疏采样
            var row = state.frameRowBytes
            if (row == null || row.size < w * 4) row = ByteArray(w * 4)
            state.frameRowBytes = row
            for (ry in 0 until rows) {
                val y = min(h - 1, y0 + ry * ScreenAssistService.FRAME_DIFF_STEP)
                buffer.position(y * rowStride)
                buffer.get(row, 0, w * 4)
                for (cx in 0 until cols) {
                    val x = min(w - 1, x0 + cx * ScreenAssistService.FRAME_DIFF_STEP)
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
                val y = min(h - 1, y0 + ry * ScreenAssistService.FRAME_DIFF_STEP)
                for (cx in 0 until cols) {
                    val x = min(w - 1, x0 + cx * ScreenAssistService.FRAME_DIFF_STEP)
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

    /**
     * 本帧是否"真实画面变化"（仅 worker 线程；须在 [frameChangeRatio] 之后调用——
     * 此时 frameSig 即本帧签名）：与上一采样帧的差异占比 [ratio]、或相对上次放行帧
     * 签名（admitSig）的累计漂移任一达 [CHANGE_RATIO_MIN] 即为真。为真时本帧签名
     * 成为新基线，慢路径漂移探针计数复位。
     */
    private fun isRealChange(ratio: Float): Boolean {
        val sig = state.frameSig ?: return true
        val real = ratio >= ScreenAssistService.CHANGE_RATIO_MIN || signatureDrift(sig, state.admitSig) >= ScreenAssistService.CHANGE_RATIO_MIN
        if (real) {
            state.admitSig = (state.admitSig?.takeIf { it.size == sig.size } ?: IntArray(sig.size)).also { sig.copyInto(it) }
            state.probeSig = null
            state.slowAdmission.reset()
        }
        return real
    }

    /**
     * 探针帧推理完成后的记账（仅 worker 线程）：[signature] 为放行瞬间取的探针帧
     * 签名副本，[generation] 为当时的预算代际。不能在任务里现取 frameSig——图像
     * 回调与帧任务同在 worker 队列，探针帧的任务执行前后到的帧的回调可能已把
     * frameSig 改写，现取会把"没探过的那一帧"记成已探，它此后被判为重复漂移而
     * 一直丢弃（2026-12-21 红队复核：走子动画结束后的最终画面正是这样的帧，
     * 建议会停在动画中间的旧盘面）。代际已变（期间换了帧）则整笔作废：这次探针
     * 属于旧的放行决策，不扣新代际的额度，也不留已探签名。
     */
    internal fun finishProbe(signature: IntArray?, generation: Int) {
        analysisState.diagLog?.appendEvent("漂移探针", "补帧额度已尽，画面相对基线有零星变化，探测一次")
        if (state.replayBudget.generation != generation) return
        state.slowAdmission.onProbeConsumed()
        if (signature == null) return
        state.probeSig = (state.probeSig?.takeIf { it.size == signature.size }
            ?: IntArray(signature.size)).also { signature.copyInto(it) }
    }

    /**
     * 裁剪推理提示（像素尺寸版本，帧差采样区共用）：已知棋盘位置时只取棋盘外扩约
     * 1.2 格的区域；尺寸向下取 16 的倍数。返回 null 表示整帧。
     */
    private fun cropHint(frameW: Int, frameH: Int): DoubleArray? {
        val g = sessionState.sessionGrid ?: return null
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

    /**
     * 一帧识别的去向（真实帧与 frameTick 兜底重放的共用返回值）。
     * [SKIPPED] = 未真正推理（被暂停/手动/旧尺寸帧/停稳等待/模型加载/节拍闸口拦下），
     * 兜底重放的调用方不记账；[MISS] = 推理了但没拿到合法棋盘；[TRACKED] = 合法局面
     * 进了跟踪器。后两种按去向计入 ReplayBudget 对应那一路的额度。
     */
    internal enum class FrameOutcome { SKIPPED, MISS, TRACKED }

    /** 识别一帧（worker 线程；真实帧与 frameTick 兜底重放的共用入口），返回见 [FrameOutcome] */
    internal fun handleFrame(frame: Frame): FrameOutcome {
        // 引擎切换请求在 worker 帧循环里应用（不在 UI 线程释放/加载会话）；
        // 置于 paused/manual 早退之前——暂停/手动期间的切换请求不被无限推迟
        // （状态栏已提示"切换成功"而实际未生效）
        analysisState.pendingEngine?.let { want ->
            analysisState.pendingEngine = null
            if (want != analysisState.engineName) host.switchEngine(want)
        }
        if (sessionState.paused || sessionState.manualMode) return FrameOutcome.SKIPPED
        // 旧尺寸的在途帧（几何变化前已入队的补帧/真实帧）：坐标与新采集尺寸不符，
        // 丢弃——不得回写 lastFrame，也不得用旧画面确认盘面
        if (frame.width != captureState.captureW || frame.height != captureState.captureH) return FrameOutcome.SKIPPED
        // 停稳门槛：画面刚运动过（走子动画/切页过渡）时先等 MOTION_SETTLE_MS 静默
        // 再识别——过渡帧推理出来的是错误局面，白烧一轮还污染确认；常驻闪烁源
        // 导致永远等不到停稳时按 MOTION_SETTLE_MAX_MS 兜底放行（Cabinet 同款）
        val nowTs = System.currentTimeMillis()
        if (nowTs - state.lastMotionTs < ScreenAssistService.MOTION_SETTLE_MS) {
            if (state.motionWaitStart == 0L) state.motionWaitStart = nowTs
            if (nowTs - state.motionWaitStart < ScreenAssistService.MOTION_SETTLE_MAX_MS) return FrameOutcome.SKIPPED
        } else {
            state.motionWaitStart = 0L
        }
        // 保存最近一帧引用（Frame 像素独立分配，保存引用安全）：
        // 画面静止回调停摆时由 frameTick 重放它推进多帧确认
        state.lastFrame = frame
        if (analysisState.engineName == ScreenAssistService.ENGINE_ONNX) {
            return handleFrameOnnx(frame)
        }
        val yolo = analysisState.yoloDetector ?: run {
            sessionState.recMissStreak++
            if (sessionState.recMissStreak == 1 || sessionState.recMissStreak % 20 == 0) {
                overlay.setStatus("识别引擎初始化失败：请尝试重启应用（重装可修复）")
            }
            return FrameOutcome.SKIPPED
        }
        val now = System.currentTimeMillis()
        // 节拍器闸口：成本自适应间隔 + 失败退避（此前固定 250ms 在画面持续变化时
        // 背靠背整屏推理，真机热节流拖垮全系统——Cabinet 同款教训）
        if (!state.yoloPacer.canRecognizeNow(now)) return FrameOutcome.SKIPPED
        val pace = state.yoloPacer.describe()
        val crop = cropHint(frame)
        val t0 = System.currentTimeMillis()
        val mapped = try {
            yolo.detect(frame, crop)
        } catch (e: Exception) {
            Log.w(ScreenAssistService.TAG, "yolo detect failed", e)
            null
        }
        val cost = System.currentTimeMillis() - t0
        if (mapped == null || mapped.pieceCount < ScreenAssistService.MIN_RECOGNIZED_PIECES) {
            // 诊断识别行（YOLO 无五段计时，段耗时全 0；定位列标 yolo）
            analysisState.diagLog?.appendRecognize(now, "yolo", ScreenAssistService.SEG_NS_ZERO, cost, pace, ok = false,
                failReason = if (mapped == null) "检出失败" else "棋子过少(${mapped.pieceCount})")
            // 对局中已定位棋盘的首次失败多为走子动画过渡帧：不退避不烧 burst（Cabinet
            // 同款语义）；连续 3 次失败才判定棋盘真挪走/被遮挡——清会话网格回全屏重定位
            // （自愈。原实现失败即清网格：动画期每帧回全屏，反复全屏重定位白烧 CPU）
            val transient = sessionState.sessionGrid != null && sessionState.recMissStreak == 0
            state.yoloPacer.markEnd(now = System.currentTimeMillis(), costMs = cost,
                ok = false, transient = transient)
            sessionState.recMissStreak++
            if (sessionState.recMissStreak >= ReplayBudget.MISS_SELF_HEAL_STREAK) sessionState.sessionGrid = null
            if (!transient && (sessionState.recMissStreak == 1 || sessionState.recMissStreak % 10 == 0)) {
                overlay.setStatus("正在识别棋盘…\n请让棋盘完整无遮挡")
            }
            return FrameOutcome.MISS // 推理已执行（检出失败也是一次真实识别）
        }
        state.yoloPacer.markEnd(now = System.currentTimeMillis(), costMs = cost,
            ok = mapped.grid != null, transient = mapped.grid != null || sessionState.sessionGrid != null)
        sessionState.recMissStreak = 0
        // 悬浮窗遮挡判断沿用网格语义：用 YOLO 棋盘框更新会话网格（同时作为裁剪推理提示）
        sessionState.sessionGrid = mapped.grid
        val result = RecognitionResult(
            mapped.canonical, mapped.screenRaw, mapped.orientation,
            AssistBoard.validate(mapped.canonical), 0, mapped.pieceCount, mapped.avgScore)
        // 诊断识别行（YOLO 成功路径；结果合法性沿用 issues 语义）
        analysisState.diagLog?.appendRecognize(now, "yolo", ScreenAssistService.SEG_NS_ZERO, cost, pace,
            ok = result.issues.isEmpty(),
            failReason = if (result.issues.isEmpty()) null else "非法×${result.issues.size}")
        Log.d(ScreenAssistService.TAG, "rec(yolo): pieces=${mapped.pieceCount} orient=${mapped.orientation} " +
            "issue=${result.issues.size} dropped=${mapped.dropped}")
        when (sessionState.tracker.onFrame(result)) {
            BoardTracker.Event.NEW_BOARD, BoardTracker.Event.NEW_GAME -> {
                sessionState.cropUnstableStreak = 0
                // 画面变化已被识别成功消费：兜底 tick 不再重放（等下一次真实变化）
                state.screenChangedSinceRec = false
                host.onBoardConfirmed()
            }
            BoardTracker.Event.UNSTABLE -> {
                // 裁剪框内长时间不稳定（棋盘挪动后残框自锁）：回退全屏重新定位
                if (crop != null) {
                    sessionState.cropUnstableStreak++
                    if (sessionState.cropUnstableStreak >= 10) {
                        sessionState.cropUnstableStreak = 0
                        sessionState.sessionGrid = null
                    }
                } else {
                    sessionState.cropUnstableStreak = 0
                }
                if (sessionState.tracker.unstableStreak >= 15) {
                    overlay.setStatus("识别不稳定\n请让棋盘完整无遮挡\n画面稳定后自动恢复")
                }
            }
            BoardTracker.Event.SAME_BOARD -> {
                // 已确认局面与屏幕一致：本帧画面已消费，兜底 tick 可停重放
                state.screenChangedSinceRec = false
            }
        }
        // 同 ONNX：成功但仍未确认时续 burst，保持 300ms 级确认节奏（见 handleFrameOnnx）
        if (mapped.grid != null && sessionState.tracker.confirmed == null) state.yoloPacer.requestBurst(4)
        return FrameOutcome.TRACKED
    }

    /**
     * ONNX 引擎识别一帧（主力引擎）：RTMPose 角点定位 + 全盘分类，产出后走与
     * YOLO 相同的确认链（tracker.onFrame）。帧管线（帧差/lastFrame/frameTick）不动，
     * 引擎替换只发生在本函数的"识别调用"层。
     */
    /** ONNX 引擎识别一帧（返回值约定见 [FrameOutcome]） */
    private fun handleFrameOnnx(frame: Frame): FrameOutcome {
        val eng = analysisState.onnxEngine
        if (eng == null || !eng.loaded) return FrameOutcome.SKIPPED // 模型加载中/已回退：跳帧
        val now = System.currentTimeMillis()
        // 节拍器闸口：间隔 = max(1s, 上次成本×2) × 失败退避。真机全图定位帧 ~1s 时
        // 自动拉长到 2~4s，杜绝背靠背推理；burst 期收紧为 cost×1.1 保持确认节奏
        if (!state.onnxPacer.canRecognizeNow(now)) return FrameOutcome.SKIPPED
        // 放行节拍快照：此刻的 pacer 状态即本帧被放行依据（识别行"节拍"列）
        val pace = state.onnxPacer.describe()
        val t0 = System.currentTimeMillis()
        val r = try {
            eng.recognize(frame)
        } catch (t: Throwable) {
            Log.w(ScreenAssistService.TAG, "onnx recognize error", t)
            null
        }
        val cost = System.currentTimeMillis() - t0
        if (r == null) {
            // 诊断识别行（失败帧同样写，带定位标签/五段耗时/失败原因）
            analysisState.diagLog?.appendRecognize(now, eng.lastPoseTag, eng.lastSegmentsNs(), cost,
                pace, ok = false, failReason = eng.lastFailReason ?: "未知")
            Log.d(ScreenAssistService.TAG, "onnx recognize -> null (cost=$cost)")
            // 已定位棋盘下的失败多为走子动画过渡帧（悬空子/计数抖动）：按瞬时失败
            // 记账（不退避不烧 burst）、保留会话网格（棋盘没动，角点缓存与遮挡判断
            // 继续有效）；连续 3 次失败才判定棋盘真挪走/切了 App，强制角点重定位 +
            // 回全屏（自愈，Cabinet 同款语义）
            val transient = sessionState.sessionGrid != null && sessionState.recMissStreak == 0
            state.onnxPacer.markEnd(now = System.currentTimeMillis(), costMs = cost,
                ok = false, transient = transient)
            sessionState.recMissStreak++
            if (sessionState.recMissStreak >= ReplayBudget.MISS_SELF_HEAL_STREAK) {
                if (sessionState.recMissStreak == ReplayBudget.MISS_SELF_HEAL_STREAK)
                    analysisState.diagLog?.appendEvent("自愈", "连续 3 帧识别失败→清角点缓存回全屏")
                eng.invalidateCorners()
                sessionState.sessionGrid = null
            }
            if (!transient && (sessionState.recMissStreak == 1 || sessionState.recMissStreak % 10 == 0)) {
                overlay.setStatus("正在识别棋盘…\n请让棋盘完整无遮挡")
            }
            return FrameOutcome.MISS
        }
        sessionState.recMissStreak = 0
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
        analysisState.diagLog?.appendRecognize(now, eng.lastPoseTag, eng.lastSegmentsNs(), cost, pace,
            ok = issuesEmpty, failReason = if (issuesEmpty) null else "非法×${result.issues.size}")
        // 记账：合法帧成功；非法帧在已定位棋盘下按过渡帧记账（不退避不烧 burst，
        // Cabinet 同款——悬空子被错读的过渡帧是确认路上的必要重试而非画面异常）
        state.onnxPacer.markEnd(now = System.currentTimeMillis(), costMs = cost,
            ok = issuesEmpty, transient = issuesEmpty || sessionState.sessionGrid != null)
        if (issuesEmpty) {
            sessionState.invalidStreak = 0
            sessionState.sessionGrid = grid
            // 合法帧即视为画面已消费（frameTick 是否继续重放由 unstableStreak 决定）
            state.screenChangedSinceRec = false
        } else {
            sessionState.invalidStreak++
            if (sessionState.invalidStreak >= ReplayBudget.MISS_SELF_HEAL_STREAK) {
                if (sessionState.invalidStreak == ReplayBudget.MISS_SELF_HEAL_STREAK)
                    analysisState.diagLog?.appendEvent("自愈", "连续 3 帧局面非法→强制全图重定位")
                // 幂等操作：连续非法期间每帧强制一次全图重定位（Cabinet 同款不清零）
                eng.invalidateCorners()
            }
        }
        Log.d(ScreenAssistService.TAG, "rec(onnx): pieces=${r.pieceCount} orient=${r.orientation} " +
            "issue=${result.issues.size} ${r.elapsedMs}ms")
        when (sessionState.tracker.onFrame(result)) {
            BoardTracker.Event.NEW_BOARD, BoardTracker.Event.NEW_GAME -> {
                sessionState.cropUnstableStreak = 0
                host.onBoardConfirmed()
            }
            BoardTracker.Event.UNSTABLE -> {
                if (sessionState.tracker.unstableStreak >= 15) {
                    overlay.setStatus("识别不稳定\n请让棋盘完整无遮挡\n画面稳定后自动恢复")
                }
            }
            BoardTracker.Event.SAME_BOARD -> {
                state.screenChangedSinceRec = false
            }
        }
        // 成功但仍未确认（候选累积中）：续 burst 保持 300ms 级确认节奏——角点缓存
        // 复用帧很便宜（实测 ~180ms），常规下限 1s 会把开局首次确认拖到 2s+；
        // 确认完成后不再续，burst 逐帧耗尽自然回归稳态（无空转风险）
        if (issuesEmpty && sessionState.tracker.confirmed == null) state.onnxPacer.requestBurst(4)
        // 非法局面与定位失败同类：同一帧的重放结果确定性相同，只有"连续非法→回全屏"
        // 那一次自愈可能翻盘——补帧额度走识别失败那一路（小上限），不占跟踪额度
        return if (issuesEmpty) FrameOutcome.TRACKED else FrameOutcome.MISS
    }
}
