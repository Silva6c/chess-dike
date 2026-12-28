/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess.guide

/** 引导跨的三个页面 */
enum class GuidePage { LAUNCHER, LEARN, ASSIST }

/** 页面信号快照（纯数据）：步骤据此判断自己是否还适用 */
data class GuideSignals(
    val overlayGranted: Boolean = false,
    /** 通知权限已授权（Android 13 以下视为已授权） */
    val notificationGranted: Boolean = false,
)

/** 悬浮窗预览种类（NONE=不显示舞台） */
enum class GuidePreviewKind { NONE, PANEL }

/** 说明卡主按钮的行为 */
enum class GuideAction {
    /** 进下一步 */
    NEXT,
    /** 打开学习模式页并进下一步 */
    ENTER_LEARN,
    /** 打开连线页并进下一步 */
    ENTER_ASSIST,
    /** 结束当前页回到分流落地页并进下一步 */
    BACK_TO_LAUNCHER,
    /** 引导结束，记为已看过 */
    FINISH,
}

data class GuideStep(
    val key: String,
    val page: GuidePage,
    val title: String,
    val body: String,
    /** 挖洞目标的 view id（空=不挖洞，说明卡居中偏下） */
    val targets: List<Int> = emptyList(),
    /** 在首个目标下画点按手指 */
    val finger: Boolean = false,
    /** 洞内触摸穿透到真控件（"跟着做"：点到真按钮即算做完） */
    val interactive: Boolean = false,
    val preview: GuidePreviewKind = GuidePreviewKind.NONE,
    val button: String = "下一步",
    val action: GuideAction = GuideAction.NEXT,
    /**
     * 不适用即自动越过（如权限已授予）。当前步中途变为不适用等同"跟着做完了"
     * （去系统设置授权回来即自动续接），见 [GuideEngine.tick]。
     */
    val applies: (GuideSignals) -> Boolean = { true },
)

/** 按钮说明的一行：目标按顺序取第一个可见的（深度/时间芯片互斥） */
data class TourItem(
    val key: String,
    /** 面板上按钮的字样（列表行里的小芯片） */
    val chip: String,
    val name: String,
    val desc: String,
    val targets: List<Int>,
)

/**
 * 新手引导 / 按钮说明的状态机（纯逻辑，无 Android 依赖，参照皮卡鱼象棋
 * MainView 的引导 composable：固定步骤 + 跳过 + "做过即下一步"）。
 *
 * - 引导（[Mode.GUIDE]）：按下标推进；步不再适用即越过；页面接入时若当前步
 *   不属于该页，跳到下标不小于当前的第一个该页步，没有则结束。
 * - 按钮说明（[Mode.TOUR]）：自选节奏的列表，选中项由 [selectTour] 驱动。
 * - 结束口径与皮卡鱼一致：「完成」或「跳过」才算看过；中途离开不标记
 *   （会话只活在内存里，进程没了下次冷启动从头再演）。
 */
class GuideEngine(
    val steps: List<GuideStep>,
    val tourItems: List<TourItem>,
    private val listener: Listener,
) {

    enum class Mode { IDLE, GUIDE, TOUR }

    interface Listener {
        /** 换步 / 需要重测重画 */
        fun onStepChanged()

        /** 引导或按钮说明结束；seen=true 表示应记为"看过" */
        fun onFinished(seen: Boolean)

        /** 跨页导航，由宿主执行（打开页面 / 结束当前页） */
        fun onNavigate(action: GuideAction)
    }

    var mode: Mode = Mode.IDLE
        private set

    /** 当前步下标（-1=未激活） */
    var index: Int = -1
        private set

    val step: GuideStep?
        get() = steps.getOrNull(index)?.takeIf { mode == Mode.GUIDE }

    var tourIndex: Int = 0
        private set

    val tourItem: TourItem?
        get() = tourItems.getOrNull(tourIndex)?.takeIf { mode == Mode.TOUR }

    /** 宿主在每次操作前刷新的页面信号 */
    var signals: GuideSignals = GuideSignals()

    fun startGuide() {
        mode = Mode.GUIDE
        index = -1
        advanceTo(0)
    }

    fun startTour() {
        mode = Mode.TOUR
        tourIndex = 0
        listener.onStepChanged()
    }

    /** 说明卡主按钮 / 按钮说明的「知道了」 */
    fun pressPrimary() {
        when (mode) {
            Mode.IDLE -> Unit
            Mode.TOUR -> finish(seen = false)
            Mode.GUIDE -> {
                val s = step ?: return finish(seen = true)
                when (s.action) {
                    GuideAction.NEXT -> advanceTo(index + 1)
                    GuideAction.FINISH -> finish(seen = true)
                    else -> {
                        listener.onNavigate(s.action)
                        advanceTo(index + 1)
                    }
                }
            }
        }
    }

    /** 「跳过引导」：任意步结束并记为看过 */
    fun skip() {
        if (mode == Mode.IDLE) return
        finish(seen = mode == Mode.GUIDE)
    }

    /** 页面状态变化：当前步不再适用即进下一步 */
    fun tick(signals: GuideSignals) {
        this.signals = signals
        if (mode != Mode.GUIDE || index < 0) return
        if (!steps[index].applies(signals)) advanceTo(index + 1)
    }

    /**
     * 页面接入。返回本页是否承接了引导；本页没有可显示的步（都越过或都走完）
     * 则结束并记为看过。
     */
    fun onPageAttached(page: GuidePage, signals: GuideSignals): Boolean {
        this.signals = signals
        if (mode != Mode.GUIDE || index < 0) return false
        var i = index
        while (i < steps.size && !steps[i].applies(signals)) i++
        if (i >= steps.size) {
            finish(seen = true)
            return false
        }
        index = i
        if (steps[i].page != page) {
            // 当前步在别的页（点真卡片进来 / 返回键退回来）：只向前找本页的步
            var j = i
            while (j < steps.size && steps[j].page != page) j++
            while (j < steps.size && !steps[j].applies(signals)) j++
            if (j >= steps.size || steps[j].page != page) {
                finish(seen = true)
                return false
            }
            index = j
        }
        listener.onStepChanged()
        return true
    }

    fun selectTour(i: Int) {
        if (mode != Mode.TOUR || i !in tourItems.indices || i == tourIndex) return
        tourIndex = i
        listener.onStepChanged()
    }

    /** 中止且不标记（宿主销毁 / 单测收尾） */
    fun abort() {
        mode = Mode.IDLE
        index = -1
    }

    private fun advanceTo(from: Int) {
        var i = from
        while (i < steps.size && !steps[i].applies(signals)) i++
        if (i >= steps.size) {
            finish(seen = true)
            return
        }
        index = i
        listener.onStepChanged()
    }

    private fun finish(seen: Boolean) {
        mode = Mode.IDLE
        index = -1
        listener.onFinished(seen)
    }
}
