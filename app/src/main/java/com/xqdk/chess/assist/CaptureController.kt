/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess.assist

import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.WindowManager

/**
 * 录屏采集的状态（只放字段，无方法、无行为）。
 *
 * 线程归属：会话代际、MediaProjection、VirtualDisplay、ImageReader 与采集尺寸（captureW/H、contentW/H）的写侧由 captureLock 互斥（建屏在主线程、几何重建在 worker、释放两侧都有），读侧多处不加锁、靠 @Volatile 保证可见；跨线程字段保持原 @Volatile；防抖登记（resizePending/pendingResize*）仅 worker 线程读写；2026-12-27 起锁内只推进状态/摘除资源引用，旧资源硬件拆除与界面提示出锁执行（见 detachCaptureLocked / releaseDetached）。
 *
 * 出处：自 ScreenAssistService 迁出（声明、初值与注释随迁；2026-12-27 补齐 projectionStoppedBySystem 写侧锁注与释放拆分）。
 */
internal class CaptureState {
    // 跨线程三字段 @Volatile 补标（体检 P2）：写侧跨主线程（startCapture/stopGuidance/
    // onDestroy）与 worker 线程（projectionCallback.onStop），读侧两侧都有——文件头
    // 线程模型不变量"跨线程字段全部 @Volatile"的对齐；引用读写原子 + releaseCapture
    // 幂等，双路径并发释放最坏多做一次空安全释放
    @Volatile internal var mediaProjection: MediaProjection? = null

    @Volatile internal var virtualDisplay: VirtualDisplay? = null

    @Volatile internal var imageReader: ImageReader? = null

    /** 采集会话代际：startCapture/releaseCapture 自增（均在 [captureLock] 内）；在途的停止/几何回调据此作废 */
    @Volatile internal var captureSession = 0

    /** 上一次录屏会话是被系统侧收回的（非用户关闭）：连线页停止原因的依据，新会话/用户关闭时复位；写侧统一持 captureLock */
    @Volatile internal var projectionStoppedBySystem = false

    /**
     * 采集资源的互斥锁（会话代际、MediaProjection、VirtualDisplay、ImageReader、采集
     * 尺寸）：建屏在主线程（startCapture）、重建在 worker（几何变化回调）、释放两侧
     * 都有（stopGuidance/onDestroy 在主线程，录屏被系统停止在 worker）。不同步则
     * "重建成功后、换引用前被释放"的新 reader 无人关闭，还会把新会话的引用盖掉
     * （2026-12-20 红队验收意见）。锁内只做会话状态/资源引用推进与必要的框架状态调用
     * （注销监听、stopForeground）；旧 VirtualDisplay/reader/投影的硬件拆除与界面
     * 状态提示放在锁外（见 detachCaptureLocked / releaseDetached）。
     */
    internal val captureLock = Any()

    /** 当前采集表面的像素尺寸（与 config.frameSize 同步）：几何变化的 no-op 判定依据 */
    @Volatile internal var captureW = 0

    @Volatile internal var captureH = 0

    /**
     * 本会话由 API 34+ 的 onCapturedContentResize 给出的被捕获内容尺寸（>0 = 已收到）。
     * "单个应用"录屏时内容尺寸 ≠ 显示器尺寸：此时显示器几何变化不再作为重建依据
     * ——内容没变就不必重建，按显示器尺寸重建反而会把内容缩成一小块塞中间。
     */
    @Volatile internal var contentW = 0

    @Volatile internal var contentH = 0

    // 几何变化防抖（仅 worker 线程）：旋转/折叠过渡期显示器回调与内容尺寸回调可能
    // 各连发多次，合并为延迟后的一次重建；延迟期间的登记按"权威覆盖非权威"合并
    internal var resizePending = false

    internal var pendingResizeAuthoritative = false

    internal var pendingResizeW = 0

    internal var pendingResizeH = 0

    internal var pendingResizeSession = 0
}

/**
 * 录屏采集控制器：建屏（startCapture 的建屏段）、物理屏幕尺寸读取、显示器几何变化防抖
 * 与采集表面重建、采集资源释放。
 *
 * 线程归属：建屏段在主线程（startCapture）；几何变化回调与重建在 worker（assist-worker）；
 * 释放两侧都会调用（stopGuidance/onDestroy 主线程，handleProjectionStopped 的 worker 收场）；
 * 对采集资源的读写由 [CaptureState.captureLock] 互斥（见 CaptureState 字段注释）。
 *
 * 依赖：自己的状态对象 [state]（CaptureState）；OverlayState 与 AnalysisState 只读写字段；
 * 悬浮窗控制器 [overlay]（setStatus）；仍在壳里的成员（displayManager、stopSelf、
 * stopForeground、createProjectionCallback、resetRecognitionForGeometryChange 等）经 [host]；
 * context 与 workerHandler 由壳传入。
 */
internal class CaptureController(
    private val context: Context,
    private val host: AssistHost,
    private val overlay: OverlayWindowController,
    private val workerHandler: Handler,
    val state: CaptureState,
    private val overlayState: OverlayState,
    private val analysisState: AnalysisState,
) {
    private val config: AssistConfig get() = host.config
    private val displayManager: DisplayManager get() = host.displayManager

    /** 当前会话登记的录屏回调：每个会话一个实例并绑定该会话代际（见 SessionProjectionCallback） */
    @Volatile private var projectionCallback: MediaProjection.Callback? = null

    private val projectionManager by lazy {
        context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
    }

    /** 帧回调入口（ImageReader 监听与几何重建都经 `::onImageAvailable` 挂接；经 [host] 转发回帧管线） */
    private fun onImageAvailable(reader: ImageReader) = host.onImageAvailable(reader)

    /**
     * 默认显示器的几何变化监听（startCapture 注册、releaseCapture 注销；回调落在
     * workerHandler）。整屏镜像的虚拟屏尺寸在创建时固定，旋转/折叠/改分辨率后内容
     * 被缩放或补黑边塞进旧尺寸——检测分类精度下降、遮挡判定与真实屏幕几何失配。
     * 角色随系统版本而异：API<34 没有内容尺寸回调，本监听是唯一触发源；API 34+ 起
     * 内容尺寸由 onCapturedContentResize 权威通知，本监听只在本会话从未收到过内容
     * 尺寸回调的设备上兜底（见 [scheduleGeometryRebuild]）。
     */
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY) return
            // 回调里不得抛异常：未捕获异常会打死 assist-worker 线程（进程随之崩溃）
            runCatching { scheduleGeometryRebuild(authoritative = false, w = 0, h = 0) }
        }
    }

    private val applyPendingResize = object : Runnable {
        override fun run() {
            state.resizePending = false
            val session = state.pendingResizeSession
            if (session != state.captureSession) return // 防抖期间会话已释放/重开
            if (state.pendingResizeAuthoritative) {
                applyCapturedContentResize(session, state.pendingResizeW, state.pendingResizeH, fromContentCallback = true)
                return
            }
            // 显示器变了、但内容尺寸已由回调权威给出：内容没变就不重建
            if (Build.VERSION.SDK_INT >= 34 && state.contentW > 0) return
            rebuildCaptureForCurrentDisplay(session)
        }
    }

    /**
     * 登记一次几何变化并防抖（worker 线程）。[authoritative]=true 表示 (w,h) 是 API 34+
     * 内容尺寸回调给出的权威值；false 表示只观察到默认显示器变化，执行时现取显示器尺寸。
     * [session] 为触发源的会话代际（显示器监听取当前代际；内容尺寸回调取其所属会话）：
     * 与当前代际不符即在登记时丢弃——回调在 worker 队列里滞留到"停止→重新授权"之后
     * 时，旧会话的尺寸若按新会话登记，防抖到期后的代际校验必然通过，新会话会被按旧
     * 尺寸重建（2026-12-20 红队验收：上一轮只把 onStop 绑了会话，这里漏了一半）。
     */
    internal fun scheduleGeometryRebuild(authoritative: Boolean, w: Int, h: Int, session: Int = state.captureSession) {
        if (session != state.captureSession) return // 迟到的旧会话回调
        if (state.pendingResizeSession != session) state.resizePending = false // 换了会话：旧待办不再计入
        // 已有权威登记时，显示器事件不覆盖它
        if (state.resizePending && state.pendingResizeAuthoritative && !authoritative) return
        state.pendingResizeSession = session
        state.pendingResizeAuthoritative = authoritative
        if (authoritative) {
            state.pendingResizeW = w
            state.pendingResizeH = h
        }
        workerHandler.removeCallbacks(applyPendingResize)
        state.resizePending = true
        workerHandler.postDelayed(applyPendingResize, ScreenAssistService.GEOMETRY_SETTLE_MS)
    }

    /**
     * 建屏段（主线程；原 startCapture 的 captureLock 临界区）：登记采集尺寸、获取
     * MediaProjection 并绑定本次会话回调、建 ImageReader/VirtualDisplay、注册显示器几何监听。
     * 失败路径按原有文案提示并停服后返回 false；成功返回 true。
     * 与几何重建、两侧的释放同在 [CaptureState.captureLock] 内互斥（[state]）。
     * 锁内只做会话状态/框架资源构建与字段提交；旧资源拆除、界面状态提示、诊断事件
     * 与停服都在锁外执行，避免在采集锁内做阻塞调用。
     */
    internal fun establishCapture(resultCode: Int, data: Intent, session: Int): Boolean {
        var failureText: String? = null
        var detachToRelease: DetachedCapture? = null
        var startedDiag: Triple<Int, Int, Int>? = null
        synchronized(state.captureLock) {
            val metrics = screenMetrics()
            val w = metrics.widthPixels
            val h = metrics.heightPixels
            val dpi = metrics.densityDpi
            state.captureW = w
            state.captureH = h
            state.contentW = 0
            state.contentH = 0

            // 授权结果被系统判失效（部分 ROM 对授权一次性/时效的私有限制、授权到取用
            // 之间被回收）会抛 SecurityException/IllegalStateException——此时前台通知已
            // 挂出，不接住即进程崩溃（体检 P1）：降级为状态提示 + 停服，用户重新授权即可
            val mp = try {
                projectionManager.getMediaProjection(resultCode, data)
            } catch (t: Throwable) {
                Log.w(ScreenAssistService.TAG, "getMediaProjection failed", t)
                failureText = "录屏授权已失效\n请回连线页重新点击开始"
                null
            }
            if (mp == null) {
                // getMediaProjection 返回 null（系统拒绝/授权数据无效）与抛异常同口径收场；
                // 必须走 detach 收尾：复位 foregroundActive 并移除前台通知（否则绑定未解时
                // stopSelf 不触发 onDestroy，前台通知/门闩会残留）
                failureText = failureText ?: "录屏授权已失效\n请回连线页重新点击开始"
                detachToRelease = detachCaptureLocked()
            } else {
                // 录屏回调按会话绑定：实例在创建时记住本次会话代际，系统迟到的 onStop 只能
                // 结束它所属的那个会话（2026-12-20 红队验收：原实现执行时才读代际，worker
                // 忙碌时"停止→重新授权"之后，排队中的 onStop 会读成新会话而误杀）
                val callback = host.createProjectionCallback(session)
                state.mediaProjection = mp
                projectionCallback = callback
                mp.registerCallback(callback, workerHandler)
                // 记录帧尺寸：悬浮窗遮挡判断把归一化棋盘框换算回像素时需要
                config.frameSize = w to h
                // 建屏失败（内存不足/投影已失效）不得让进程崩溃：按"授权失效"同口径收场
                val reader = try {
                    ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
                } catch (t: Throwable) {
                    Log.w(ScreenAssistService.TAG, "capture reader create failed", t)
                    failureText = "录屏启动失败\n请回连线页重新点击开始"
                    null
                }
                if (reader == null) {
                    detachToRelease = detachCaptureLocked()
                } else {
                    reader.setOnImageAvailableListener(::onImageAvailable, workerHandler)
                    state.imageReader = reader
                    try {
                        val vd = mp.createVirtualDisplay(
                            "assist-capture", w, h, dpi,
                            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                            reader.surface, null, workerHandler
                        )
                        if (vd == null) {
                            // 部分 ROM/投影实现失败时返回 null 而非抛异常：与异常同口径收场
                            Log.w(ScreenAssistService.TAG, "capture display create returned null")
                            failureText = "录屏启动失败\n请回连线页重新点击开始"
                            detachToRelease = detachCaptureLocked()
                        } else {
                            state.virtualDisplay = vd
                            // 只有建屏真正成功后才记录“录屏启动”诊断（失败路径不得误记）
                            startedDiag = Triple(w, h, dpi)
                            Log.i(ScreenAssistService.TAG, "capture started: ${w}x$h")
                            // 显示几何变化即重建采集表面（监听随会话注册/注销，bind-only 期间不监听）
                            runCatching { displayManager.registerDisplayListener(displayListener, workerHandler) }
                        }
                    } catch (t: Throwable) {
                        Log.w(ScreenAssistService.TAG, "capture display create failed", t)
                        failureText = "录屏启动失败\n请回连线页重新点击开始"
                        detachToRelease = detachCaptureLocked()
                    }
                }
            }
        }
        startedDiag?.let { (w, h, dpi) ->
            analysisState.diagLog?.appendEvent("录屏启动", "${w}×$h @${dpi}dpi")
        }
        releaseDetached(detachToRelease)
        failureText?.let { text ->
            overlay.setStatus(text)
            host.stopSelf()
            return false
        }
        return true
    }

    @Suppress("DEPRECATION")
    internal fun screenMetrics(): DisplayMetrics {
        val dm = DisplayMetrics()
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        return dm
    }

    /**
     * 按默认显示器当前实测尺寸重建采集表面（worker 线程）：API<34 的唯一路径；API 34+
     * 只在本会话从未收到过内容尺寸回调的设备上兜底（见 [displayListener]）。
     */
    private fun rebuildCaptureForCurrentDisplay(session: Int) {
        val dm = screenMetrics()
        applyCapturedContentResize(session, dm.widthPixels, dm.heightPixels)
    }

    /**
     * 按新的内容尺寸重建采集表面（worker 线程；[session] 为触发时的会话代际）。
     * ImageReader 的缓冲尺寸在 newInstance 时固定，只对 VirtualDisplay 调 resize()
     * 拿到的仍是旧尺寸缓冲——必须换 reader：先切到新表面再 resize（旧 reader 不再
     * 接新尺寸内容），再关旧 reader（其在途回调会因 close 抛异常，由
     * onImageAvailable 的 catch 接住）。切换/缩放失败则回滚到旧表面，维持旧尺寸采集
     * （识别自洽于旧帧几何，好过断流）。
     * 与建屏（startCapture）、释放（releaseCapture）同在 [CaptureState.captureLock] 内，见字段注释。
     * 旧 ImageReader 的 close 是可阻塞的框架调用，摘换提交出锁后再执行。
     * @param fromContentCallback 尺寸来自 API 34+ 的 onCapturedContentResize（被捕获
     *   内容的权威尺寸）；显示器兜底路径传 false——不得把显示器尺寸冒记为内容尺寸
     * @return 是否完成了重建
     */
    internal fun applyCapturedContentResize(
        session: Int, newW: Int, newH: Int, fromContentCallback: Boolean = false,
    ): Boolean {
        if (newW <= 0 || newH <= 0) return false
        var diag = ""
        var oldReaderToClose: ImageReader? = null
        try {
            synchronized(state.captureLock) {
                if (session != state.captureSession) return false // stop/重启后的在途回调
                val vd = state.virtualDisplay ?: return false     // 录屏已释放
                if (fromContentCallback) {
                    state.contentW = newW
                    state.contentH = newH
                }
                if (!shouldRebuildCapture(state.captureW, state.captureH, newW, newH)) return false
                val oldW = state.captureW
                val oldH = state.captureH
                val oldReader = state.imageReader
                var reader: ImageReader? = null
                try {
                    reader = ImageReader.newInstance(newW, newH, PixelFormat.RGBA_8888, 2)
                        .also { it.setOnImageAvailableListener(::onImageAvailable, workerHandler) }
                    vd.setSurface(reader.surface)
                    vd.resize(newW, newH, screenMetrics().densityDpi)
                    state.imageReader = reader
                    state.captureW = newW
                    state.captureH = newH
                    // 悬浮窗遮挡判断把归一化棋盘框换算回像素时要用新帧尺寸
                    config.frameSize = newW to newH
                    diag = "${oldW}×${oldH} → ${newW}×${newH}"
                } catch (t: Throwable) {
                    Log.w(ScreenAssistService.TAG, "capture resize failed", t)
                    if (reader != null) {
                        // 回滚到旧表面并关掉新建的 reader（新建本身失败时无需回滚）
                        runCatching { oldReader?.let { vd.setSurface(it.surface) } }
                        runCatching { reader?.close() }
                    }
                    return false
                }
                // 提交成功后才记待关旧 reader：回滚早退时不能把它也关掉（旧表面还在用）
                oldReaderToClose = oldReader
                // 识别复位与重建同锁：放到锁外的话，从释放锁到复位之间若主线程已停掉并
                // 重开新会话，这里会把新会话的盘面/预判缓存/状态文案清成"显示尺寸变化"
                // （2026-12-20 红队验收）
                host.resetRecognitionForGeometryChange()
            }
        } finally {
            // 复位若抛异常也必须关闭已被替换的旧 reader（try/finally 兜底）
            runCatching { oldReaderToClose?.close() }
        }
        analysisState.diagLog?.appendEvent("采集尺寸", diag)
        return true
    }

    /** 已从采集状态摘除、待在锁外释放的旧采集资源（见 [detachCaptureLocked]） */
    internal class DetachedCapture(
        internal val virtualDisplay: VirtualDisplay?,
        internal val imageReader: ImageReader?,
        internal val projectionCallback: MediaProjection.Callback?,
        internal val mediaProjection: MediaProjection?,
        internal val projectionStopped: Boolean,
    )

    /**
     * 在 [CaptureState.captureLock] 内摘下当前采集资源并完成会话状态推进（代际自增、共享
     * displayListener 注销、防抖/帧 tick 取消、字段清空、前台门闩复位与 stopForeground）。
     * 旧 VirtualDisplay/ImageReader/MediaProjection 的硬件拆除（release/close/stop 等
     * 可能阻塞的框架调用）不在锁内做，由调用方出锁后交给 [releaseDetached]。
     * @param projectionStopped 录屏已是系统侧停止（[ScreenAssistService.handleProjectionStopped] 路径）：
     *   投影在系统侧已失效，不再调 stop——对已停投影再 stop 只是让系统记一条
     *   "Attempted to stop inactive MediaProjection" 警告（2026-12-20 模拟器实测）
     */
    internal fun detachCaptureLocked(projectionStopped: Boolean = false): DetachedCapture {
        // 会话代际先行自增：此后到达的在途停止/几何回调一律作废
        state.captureSession++
        runCatching { displayManager.unregisterDisplayListener(displayListener) }
        // 防抖中的几何重建一并取消（会话已换代，即便漏网也会被代际校验丢弃）
        workerHandler.removeCallbacks(host.frameTick)
        workerHandler.removeCallbacks(applyPendingResize)
        val vd = state.virtualDisplay
        val reader = state.imageReader
        val callback = projectionCallback
        val mp = state.mediaProjection
        state.virtualDisplay = null
        state.imageReader = null
        projectionCallback = null
        state.mediaProjection = null
        state.contentW = 0
        state.contentH = 0
        host.stopForeground(Service.STOP_FOREGROUND_REMOVE)
        // 前台门闩复位：此后 setStatus 不再 notify（非前台 notify 是僵尸通知来源）
        overlayState.foregroundActive = false
        return DetachedCapture(vd, reader, callback, mp, projectionStopped)
    }

    /**
     * 释放由 [detachCaptureLocked] 摘下的旧采集资源（锁外调用）：VirtualDisplay.release /
     * ImageReader.close / 注销录屏回调 / MediaProjection.stop（系统已停止时跳过）。每个
     * 调用独立兜底，不互相影响；[d] 为 null 时 no-op。
     */
    internal fun releaseDetached(d: DetachedCapture?) {
        if (d == null) return
        try { d.virtualDisplay?.release() } catch (e: Exception) { }
        try { d.imageReader?.close() } catch (e: Exception) { }
        runCatching { if (d.projectionCallback != null) d.mediaProjection?.unregisterCallback(d.projectionCallback) }
        if (!d.projectionStopped) {
            try { d.mediaProjection?.stop() } catch (e: Exception) { }
        }
    }

    /** 释放采集（主线程 / worker 均可调用；幂等）：锁内摘除状态、锁外拆除旧资源 */
    internal fun releaseCapture() {
        val detached = synchronized(state.captureLock) { detachCaptureLocked() }
        releaseDetached(detached)
    }
}
