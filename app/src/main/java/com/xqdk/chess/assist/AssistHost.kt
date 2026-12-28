/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess.assist

import android.hardware.display.DisplayManager
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.util.DisplayMetrics
import com.xqdk.chess.assist.ui.OverlayAction

/**
 * 各控制器回调壳（ScreenAssistService）的入口：控制器需要用到、但仍留在壳里的成员。
 *
 * 壳内用一个私有适配对象实现本接口：每个成员都是一行对壳内同名成员的委托
 * （壳内方法保持 private，对现有调用方零影响）。接口本身 internal——成员随接口
 * 同一模块可见。后面几步会按需往里加成员（stopSelf / stopForeground 等），已加的
 * 成员不改名、不改签名。
 *
 * 线程归属：随各成员在壳里的实现（见它们的注释）；接口本身不引入线程切换。
 */
internal interface AssistHost {
    /** 连线配置（壳里按需初始化；控制器经它读写，持久化语义不变） */
    val config: AssistConfig
    /** 默认显示器的管理器（壳里按需初始化） */
    val displayManager: DisplayManager
    /** 物理整屏尺寸（realMetrics） */
    fun screenMetrics(): DisplayMetrics
    /** 悬浮窗面板动作分发（除 CLOSE 外，调用方已 post 到 worker） */
    fun onOverlayAction(action: OverlayAction)
    /** 手动模式点格（调用方已 post 到 worker） */
    fun onManualCellTap(x: Int, y: Int)
    /** 渲染悬浮窗（仅主线程调用；读各模块状态对象） */
    fun renderOverlay(statusOverride: String? = null)
    /** 我方颜色（随动自动判定） */
    fun mySideIsRed(): Boolean
    /** 重置建议状态（局面/轮次变化后旧分析结果作废；仍在壳里） */
    fun resetSuggestionState()
    /** 重置补帧预算（静止画面重新获得补帧额度；仍在壳里） */
    fun resetReplayBudget()
    /** 调度一次分析（worker 线程；仍在壳里） */
    fun scheduleAnalysis()
    /** 教练基准与内容作废（壳里委托给 CoachWindowController） */
    fun coachReset()
    /** 确认点教练解读触发（worker 线程；壳里委托给 CoachWindowController） */
    fun coachOnConfirm()
    /** 引擎搜索收敛回调（引擎回调线程；壳里转发到 CoachWindowController.coachOnSearchDone） */
    fun coachOnSearchDone(result: AnalysisResult)
    /** 引擎切换应用（worker 线程；壳里转发到 AnalysisCoordinator.switchEngine） */
    fun switchEngine(want: String)
    /** 棋盘确认回调（worker 线程；壳里转发到 BoardSession.onBoardConfirmed） */
    fun onBoardConfirmed()
    /** 帧循环兜底 tick（释放采集时注销；壳里转发到 FramePipeline.frameTick） */
    val frameTick: Runnable
    /** 帧回调入口（ImageReader 监听与几何重建挂接；壳里转发到 FramePipeline.onImageAvailable） */
    fun onImageAvailable(reader: ImageReader)
    /** 新建绑定本次会话代际的录屏回调（壳里创建 SessionProjectionCallback） */
    fun createProjectionCallback(session: Int): MediaProjection.Callback
    /** 几何变化后的识别复位（worker 线程；仍在壳里） */
    fun resetRecognitionForGeometryChange()
    /** 停止服务（建屏失败路径；壳里调用 Service.stopSelf） */
    fun stopSelf()
    /** 退出前台并撤通知（释放采集；壳里调用 Service.stopForeground） */
    fun stopForeground(flags: Int)
}
