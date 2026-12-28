/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess.assist

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.os.Handler
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import com.xqdk.chess.R
import com.xqdk.chess.assist.ui.OverlayAction
import com.xqdk.chess.assist.ui.OverlayPanelView
import com.xqdk.chess.assist.ui.OverlayScale
import com.xqdk.chess.assist.ui.OverlayTheme

/** 建议渲染节流：info 流（depth/bestmove 变化即推）高频到达时合并悬浮窗重绘——
 *  每条全量重绘会刷爆主线程（Cabinet 同款 120ms 节流 + 补绘排队），节流窗口内只安排一次补绘 */
private const val SUGGEST_RENDER_THROTTLE_MS = 120L

internal fun OverlayPanelView.dp(v: Int): Int =
    (v * resources.displayMetrics.density).toInt()

/**
 * 悬浮窗主面板的状态（只放字段，无方法、无行为）。
 *
 * 线程归属：窗口句柄与布局参数由主线程写入（建窗/移除/拖动/缩放），worker 的遮挡重算（recomputeOcclusion）只读它们——两者跨线程读写，均标 @Volatile；缩放档主线程写、worker 遮挡重算读，同样标 @Volatile；用户拖动标志主线程写、worker 遮挡重算读；overlayClosed、遮挡标志、状态文案三件套、前台门闩与渲染节流标志是跨线程字段（主线程/worker/引擎线程），均保持原 @Volatile——setStatus/postRender 可在 worker 与引擎线程调用，渲染本身只在主线程（postRender 统一投递）。
 *
 * 出处：自 ScreenAssistService 迁出（声明、初值与注释随迁；2026-12-27 补齐窗口字段/缩放档的 @Volatile）。
 */
internal class OverlayState {
    /** 用户已点击“关闭”：不再重建悬浮窗，直到重新启动服务 */
    @Volatile internal var overlayClosed = false

    /** 用户正在拖动面板（拖动期间取帧不隐藏面板） */
    @Volatile internal var userDragging = false

    @Volatile internal var coachOccluded = false

    /** 悬浮窗显示大小档（#20，2026-12-13）：主面板/教练窗同步；建窗前从配置读取 */
    @Volatile internal var overlayScale: OverlayScale = OverlayScale.STANDARD

    // 窗口句柄与布局参数：主线程建窗/移除/拖动/缩放写，worker 遮挡重算读（跨线程，@Volatile）
    @Volatile internal var windowManager: WindowManager? = null

    @Volatile internal var overlayPanel: OverlayPanelView? = null

    @Volatile internal var overlayParams: WindowManager.LayoutParams? = null

    /** 面板是否压住已定位棋盘（FLAG_SECURE 后不影响识别，黄字纯属引导用户移开） */
    @Volatile internal var panelOccluded = false

    @Volatile internal var lastStatusText = "未启动"

    /** setStatus 的瞬时提示文案：只在随后一次渲染中生效（此后回到常规状态文案），由主线程消费后清空 */
    @Volatile internal var statusOverrideText: String? = null

    /** 最近一次已推送到通知栏的状态文本（通知去重：内容不变不 notify，根因 10） */
    @Volatile internal var lastNotifiedText: String? = null

    /** 服务是否处于前台（startForegroundInternal 置位 / releaseCapture 复位）：
     *  notifyStatusChanged 的门闩——非前台一律不 notify。stopForeground 不会取消
     *  非前台服务自行 notify 的同 ID ongoing 通知，无门闩则 bind-only 服务的
     *  setStatus（如引擎加载失败）会挂出滑不掉的"运行中"僵尸通知（体检 P1） */
    @Volatile internal var foregroundActive = false

    /** 渲染合并去重（根因 4）：主线程消息队列里已有待执行渲染时不再排队 */
    @Volatile internal var renderPending = false

    /** 建议渲染节流窗口：info 流高频到达时窗口内只渲染一次，其余安排一次补绘（Cabinet 同款） */
    @Volatile internal var lastRenderAt = 0L

    @Volatile internal var renderThrottlePending = false
}

/**
 * 悬浮窗主面板控制器：建窗、位置钳制、遮挡重算、主题与显示大小、渲染合并与节流、状态文案与通知栏、
 * 候选切换与三连击。
 *
 * 线程归属：建窗 / 换肤 / 缩放 / 钳位仅主线程；setStatus、postRender、throttledPostRender、
 * recomputeOcclusion 可在 worker 与引擎线程调用（方法体只做字段读写与 Handler 投递，窗口操作一律 post 到主线程）。
 *
 * 依赖：自己的状态对象 [state]；其他模块的状态对象由壳在构造时传入（只读写字段，语义同原来的裸字段）；
 * 仍在壳里的成员经 [host]；两个 Handler 由壳传入（方法体里的投递语句原样）。
 */
internal class OverlayWindowController(
    private val context: Context,
    private val host: AssistHost,
    private val mainHandler: Handler,
    private val workerHandler: Handler,
    val state: OverlayState,
    private val captureState: CaptureState,
    private val sessionState: BoardSessionState,
    private val coachState: CoachState,
    private val analysisState: AnalysisState,
) {
    private val config: AssistConfig get() = host.config
    private val displayManager: DisplayManager get() = host.displayManager

    internal fun buildNotification(contentText: String? = null): Notification {
        val pi = PendingIntent.getActivity(
            context, 0,
            Intent(context, com.xqdk.chess.assist.ui.AssistActivity::class.java),
            // UPDATE_CURRENT：通知随状态文本重复构建，intent 不可变但描述需可覆盖；
            // 配合 launcher 页 singleTask，点通知回到既有实例而非叠加双实例
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(context, ScreenAssistService.CHANNEL_ID)
            .setContentTitle("象棋迪克·连线识别运行中")
            .setContentText(contentText ?: "仅识别局面并给出走法建议，不会自动走子")
            .setSmallIcon(R.drawable.ic_launcher)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    /**
     * 按当前屏幕尺寸重钳主面板/教练窗位置（主线程）。尺寸用显示上下文现取：服务在
     * 后台时自身 Resources 可能仍是旋转前的值；口径与 ensureOverlay 落位一致（内容区）。
     */
    internal fun clampOverlayToScreen() {
        val display = displayManager.getDisplay(Display.DEFAULT_DISPLAY) ?: return
        val dm = context.createDisplayContext(display).resources.displayMetrics
        val availW = dm.widthPixels
        val availH = dm.heightPixels
        state.overlayPanel?.let { panel ->
            val p = state.overlayParams ?: return@let
            clampWindow(panel, p, 392, 222, availW, availH)
        }
        coachState.coachView?.let { view ->
            val p = coachState.coachParams ?: return@let
            clampWindow(view, p, 360, 150, availW, availH)
        }
    }

    /** 把一个悬浮窗的位置钳回给定可用区域（与 applyOverlayScale 的重钳同口径） */
    private fun clampWindow(
        view: View, params: WindowManager.LayoutParams, wDp: Int, hDp: Int,
        availW: Int, availH: Int,
    ) {
        val density = context.resources.displayMetrics.density
        val dp = { v: Int -> (v * density).toInt() }
        val w = (dp(wDp) * state.overlayScale.factor).toInt()
        val h = (dp(hDp) * state.overlayScale.factor).toInt()
        params.x = OverlayPanelView.clampX(params.x, w, availW, dp(OverlayPanelView.PARK_KEEP_DP))
        params.y = OverlayPanelView.clampY(params.y, h, availH, dp(OverlayPanelView.PARK_KEEP_DP))
        runCatching { state.windowManager?.updateViewLayout(view, params) }
    }

    internal fun ensureOverlay(): OverlayPanelView? {
        if (state.overlayPanel != null) return state.overlayPanel
        // ⚠⚠ 雷区（用户实测两轮的顽固 bug 根因，勿删此守卫）：面板只允许在录屏会话
        // 内"新建"。本服务是 bind-only 也会被创建（连线页 bindService，未授权录屏），
        // 此时 overlayClosed=false（字段初值）、悬浮窗权限已授予（首次使用后），任何
        // postRender——onServiceConnected 的 setSearchMode、引擎加载失败的 setStatus——
        // 都会走到这里把悬浮窗建出来：用户重开 App，悬浮窗"自动跳出"，而非点击
        // "开始屏幕识别"后出现。不变量：面板生命周期 ⊆ 录屏会话生命周期
        // （startCapture 拿到 mediaProjection 后第一帧建窗；stopGuidance/releaseCapture
        // 收会话）。已存在面板的"更新"不受此守卫影响（录屏被系统停止时由
        // handleProjectionStopped 主动收面板，2026-12-20 起不再保留带旧盘面的面板）。
        if (captureState.mediaProjection == null) return null
        if (!android.provider.Settings.canDrawOverlays(context)) return null
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val panel = OverlayPanelView(context)
        // 显示大小档（#20）：子根整体等比缩放，窗口仍 WRAP_CONTENT 自适应
        panel.contentScale = state.overlayScale.factor
        val dm = host.screenMetrics()
        // ⚠ 坐标系：TYPE_APPLICATION_OVERLAY 的 x/y 原点在"内容区"顶部（不含状态栏），
        // 而 screenMetrics() 返回物理整屏（realMetrics）——用物理高度落位会把面板底部
        // 裁出屏（模拟器实测底部差 66px）。落位/钳制/位置归一化统一用内容区尺寸；
        // dm（物理尺寸）仅用于 config.frameSize 的识别坐标系语义（勿混用）
        val availW = context.resources.displayMetrics.widthPixels
        val availH = context.resources.displayMetrics.heightPixels
        // 面板标准档尺寸（对齐 Cabinet 392dp 三列契约）：总宽 392dp
        // （6+114+4+171+2+90+6），高约 222dp（2026-11-30 由 197→222dp：左列新增
        // "见招拆招"行；与 overlay_panel.xml 头注释、OverlayPanelViewRenderTest
        // 高度断言三处同步不得漂移）。显示大小档在此乘系数，仅用于建窗默认落位/
        // 钳制——窗口本体 WRAP_CONTENT，真实 frame 由视图测量（含 contentScale）决定。
        // ⚠ 注释算式加和是 393，以代码值 dp(392) 为准
        val panelW = (panel.dp(392) * state.overlayScale.factor).toInt()
        val panelH = (panel.dp(222) * state.overlayScale.factor).toInt()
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
            if (action == OverlayAction.CLOSE) host.onOverlayAction(action)
            else workerHandler.post { host.onOverlayAction(action) }
        }
        // 手动点格 post 到 worker（与 onAction 同策略）：onManualCellTap 写
        // currentCanonical/history/tracker，与帧循环并发会撕裂 ArrayDeque（原实现
        // 在 UI 线程原地改，与 post 到 worker 的 UNDO/FLIP 双线程并发写）
        panel.onCellTap = { x, y -> workerHandler.post { host.onManualCellTap(x, y) } }
        panel.onDragStateChange = { dragging ->
            state.userDragging = dragging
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
        state.overlayPanel = panel
        state.overlayParams = params
        state.windowManager = wm
        return panel
    }

    /**
     * 遮挡几何重算（worker 线程）：沿变化才 postRender（渲染事件驱动，无 TTL 无计时器）。
     * 调用点：onImageAvailable 入口（每真实帧）、frameTick（每 700ms 兜底——合成器
     * 停帧后 ImageReader 不再回调，网格由 tick 重放路径更新时本函数是唯一刷新通道，
     * 缺它则黄字冻结在旧值；2026-11-20 误报轮补齐）、拖动结束（松手即刷新）。
     */
    internal fun recomputeOcclusion() {
        val occ = !state.userDragging && overlayIntersectsBoard()
        val cocc = !coachState.coachDragging && coachIntersectsBoard()
        if (occ != state.panelOccluded || cocc != state.coachOccluded) {
            state.panelOccluded = occ
            state.coachOccluded = cocc
            Log.i(ScreenAssistService.TAG, "board occlusion: panel=$occ coach=$cocc")
            postRender()
        }
    }

    /** 切换悬浮窗主题（连线页"悬浮窗主题"按钮循环调用）：持久化 + 已建面板/教练窗即时换肤 */
    internal fun applyOverlayTheme(theme: OverlayTheme) {
        config.overlayTheme = theme.key
        state.overlayPanel?.applyTheme(theme)
        coachState.coachView?.applyTheme(theme)
    }

    /**
     * 切换悬浮窗显示大小档（连线页"悬浮窗大小"按钮循环调用）：持久化 + 已建
     * 主面板/教练窗即时等比缩放。#20 修正：窗口仍 WRAP_CONTENT，两窗测量上报
     * 缩放后尺寸、frame 自动收缩；这里按新档位的估算尺寸重钳位置，遮挡判定由
     * 后续帧/tick 按实测宽高自愈。
     */
    internal fun applyOverlayScale(scale: OverlayScale) {
        config.overlayScale = scale
        state.overlayScale = scale
        val wm = state.windowManager ?: return
        val availW = context.resources.displayMetrics.widthPixels
        val availH = context.resources.displayMetrics.heightPixels
        state.overlayPanel?.let { panel ->
            panel.contentScale = scale.factor
            val p = state.overlayParams ?: return@let
            val keepPx = panel.dp(OverlayPanelView.PARK_KEEP_DP)
            val w = (panel.dp(392) * scale.factor).toInt()
            val h = (panel.dp(222) * scale.factor).toInt()
            p.x = OverlayPanelView.clampX(p.x, w, availW, keepPx)
            p.y = OverlayPanelView.clampY(p.y, h, availH, keepPx)
            wm.updateViewLayout(panel, p)
        }
        coachState.coachView?.let { view ->
            view.contentScale = scale.factor
            val p = coachState.coachParams ?: return@let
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
        val panel = state.overlayPanel ?: return false
        val params = state.overlayParams ?: return false
        val (fw, fh) = config.frameSize
        return BoardGrid.panelOccludesBoard(
            params.x, params.y, panel.width, panel.height, sessionState.sessionGrid, fw, fh,
        )
    }

    /** 切换候选着法（变招按钮/点迷你棋盘/库命中态三连击的共用入口） */
    internal fun cycleCandidate() {
        val n = maxOf(analysisState.bookMoves?.size ?: 0, analysisState.lastAnalysis?.lines?.size ?: 0)
        if (n > 0) {
            analysisState.selectedCandidate = (analysisState.selectedCandidate + 1) % n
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
    internal fun onTripleTap() {
        if (sessionState.paused || sessionState.manualMode) return
        val fen = sessionState.currentFen
        if (fen.isEmpty() || !analysisState.engineReady) return
        if (sessionState.tracker.redGo == host.mySideIsRed() && !analysisState.bookMoves.isNullOrEmpty()) {
            cycleCandidate()
            return
        }
        analysisState.selectedCandidate = 0
        analysisState.analysisEngine?.requestOneShotPv(fen, 3)
        analysisState.diagLog?.appendEvent("档位", "三连击三变：临时 MultiPV=3 重搜当前局面")
        setStatus("临时三变解析…")
    }

    /** 教练窗是否压住已定位棋盘（BoardGrid.panelOccludesBoard 同口径 ≥1/4 面积） */
    private fun coachIntersectsBoard(): Boolean {
        val v = coachState.coachView ?: return false
        val p = coachState.coachParams ?: return false
        val (fw, fh) = config.frameSize
        return BoardGrid.panelOccludesBoard(
            p.x, p.y, v.width, v.height, sessionState.sessionGrid, fw, fh,
        )
    }

    /**
     * 状态更新（统一渲染入口，根因 4）：只更新文本 + 走 postRender 管线，不再自己
     * 直接 renderOverlay——与 onSearchDone 等处的 postRender 合并，消灭双渲染。
     */
    internal fun setStatus(text: String) {
        state.lastStatusText = text
        state.statusOverrideText = text
        notifyStatusChanged(text)
        postRender()
        // 渲染消费后失效：下一次 postRender（引擎 info/棋盘确认等）回到常规状态文案。
        // post 到主线程队尾，保证在本次渲染之后执行（FIFO）
        mainHandler.post { state.statusOverrideText = null }
    }

    /** 通知栏只在新状态文本变化时 notify（根因 10：原来每次 setStatus 都刷通知栏） */
    private fun notifyStatusChanged(text: String) {
        // 僵尸通知守卫：onDestroy 先 stopForeground 移除通知再 quitSafely（不等待队列
        // 清空），worker 在途回调仍可能 setStatus 重新 notify——挂出服务已死却不可
        // 滑动清除的 ongoing 通知。与 renderOverlay/onEngineError 的守卫同口径。
        if (state.overlayClosed) return
        // 非前台门闩（体检 P1）：bind-only 服务从未 startForeground，其 setStatus
        //（引擎加载失败等）不得挂通知；stopForeground 不会取消非前台服务的自行
        // notify，漏出即滑不掉的僵尸 ongoing 通知
        if (!state.foregroundActive) return
        if (text == state.lastNotifiedText) return
        state.lastNotifiedText = text
        runCatching {
            val nm = context.getSystemService(NotificationManager::class.java)
            nm.notify(ScreenAssistService.NOTIF_ID, buildNotification(text))
        }
    }

    internal fun postRender() {
        if (state.renderPending) return
        state.renderPending = true
        mainHandler.post {
            state.renderPending = false
            host.renderOverlay(statusOverride = state.statusOverrideText)
        }
    }

    /** 120ms 渲染节流（引擎 info 行专用）：窗口内只渲染一次 + 补绘排队，防搜索高峰期刷爆主线程 */
    internal fun throttledPostRender() {
        val now = System.currentTimeMillis()
        if (now - state.lastRenderAt >= SUGGEST_RENDER_THROTTLE_MS) {
            state.lastRenderAt = now
            postRender()
        } else if (!state.renderThrottlePending) {
            state.renderThrottlePending = true
            val delay = SUGGEST_RENDER_THROTTLE_MS - (now - state.lastRenderAt)
            mainHandler.postDelayed({
                state.renderThrottlePending = false
                state.lastRenderAt = System.currentTimeMillis()
                postRender()
            }, delay)
        }
    }
}
