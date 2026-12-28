/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess.guide

import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import com.xqdk.chess.assist.AssistBoard
import com.xqdk.chess.assist.AssistConfig
import com.xqdk.chess.assist.ui.CoachModel
import com.xqdk.chess.assist.ui.OverlayAction
import com.xqdk.chess.assist.ui.OverlayCoachView
import com.xqdk.chess.assist.ui.OverlayModel
import com.xqdk.chess.assist.ui.OverlayPanelView
import com.xqdk.chess.assist.ui.OverlayStateKind
import com.xqdk.chess.assist.ui.OverlayTheme
import com.xqdk.chess.assist.ui.QiTone
import kotlin.math.min

/**
 * 预览用的样例状态：面板按钮点一下变一样，再交给真实视图重渲染。只改"看得见
 * 的字段"，不碰任何服务/引擎——预览里没有局面来源，数据全是写死的样例。
 */
internal class GuideDemo(timeMode: Boolean) {

    /** 三条候选：着法名 + 箭头起止（canonical 坐标，红恒在 y=9） */
    private val candidates = listOf(
        Triple("炮二平五", 7 to 7, 4 to 7),
        Triple("马二进三", 7 to 9, 6 to 7),
        Triple("车一平二", 8 to 9, 7 to 9),
    )
    private val depths = listOf(12, 20, 24)
    private val times = listOf(1, 2, 3, 5, 10, 30)
    private val hashes = listOf(256, 512, 1024, 2048)
    private val engines = listOf("ONNX", "YOLO")

    private var candidate = 0
    private var multiPv = 1
    private var coach = false
    private var paused = false
    private var manual = false
    private var depthIdx = 1
    private var timeIdx = 2
    private var hashIdx = 0
    private var engineIdx = 0

    /** 思考制式（深度制/时间制）跟随用户在连线页的设置，芯片显示与真面板一致 */
    private val timeMode = timeMode

    val coachVisible: Boolean get() = coach

    fun apply(action: OverlayAction) {
        when (action) {
            OverlayAction.CYCLE_CANDIDATE -> candidate = (candidate + 1) % candidates.size
            OverlayAction.CYCLE_MULTIPV -> multiPv = multiPv % 3 + 1
            OverlayAction.TOGGLE_COACH -> coach = !coach
            OverlayAction.PAUSE -> paused = !paused
            OverlayAction.MANUAL -> manual = !manual
            OverlayAction.CYCLE_STRENGTH -> depthIdx = (depthIdx + 1) % depths.size
            OverlayAction.CYCLE_TIME -> timeIdx = (timeIdx + 1) % times.size
            OverlayAction.CYCLE_HASH -> hashIdx = (hashIdx + 1) % hashes.size
            OverlayAction.CYCLE_ENGINE -> engineIdx = (engineIdx + 1) % engines.size
            // 悔棋/更新/闪电/关闭/三连点：预览里没有可演示的效果，保持不动
            else -> Unit
        }
    }

    fun model(): OverlayModel {
        val (name, from, to) = candidates[candidate]
        return OverlayModel(
            stateText = if (manual) "手动模式" else "识别中",
            stateKind = when {
                paused -> OverlayStateKind.IDLE
                manual -> OverlayStateKind.MANUAL
                else -> OverlayStateKind.RUNNING
            },
            headlineText = when {
                paused -> "已停止指导"
                manual -> "手动模式"
                else -> "轮到我方走"
            },
            advantageText = "红方优势 0.35 深18",
            advantageTone = QiTone.GOOD,
            candidateText = if (candidate == 0) "建议 $name ✓" else "建议 $name",
            candidateTone = QiTone.GOOD,
            candidateIndex = candidate + 1,
            candidateCount = candidates.size,
            pieces = startPieces,
            arrowFrom = from,
            arrowTo = to,
            mature = candidate == 0,
            paused = paused,
            manualMode = manual,
            depthText = if (timeMode) null else depths[depthIdx].toString(),
            timeText = if (timeMode) "${times[timeIdx]}s" else null,
            hashText = hashes[hashIdx].toString(),
            engineText = engines[engineIdx],
            multiPv = multiPv,
            coachActive = coach,
        )
    }

    companion object {
        /** 初始局面 90 子（canonical 布局），与真面板开局识别结果同构 */
        val startPieces: IntArray by lazy {
            val start = AssistBoard.canonicalStart()
            IntArray(90) { i -> start[i / 9][i % 9] }
        }
    }
}

/**
 * 悬浮窗预览舞台（新手引导 / 按钮说明共用）：一份真实的 [OverlayPanelView]，
 * 开启见招拆招时在其下方再放一份真实的 [OverlayCoachView]。两者只要普通
 * Context、不建窗口，所以不需要悬浮窗权限，按钮也能真点——点按经
 * [OverlayPanelView.onAction] 改写 [GuideDemo] 后重渲染，用户在预览里就能
 * 看到变招、N变、见招拆招等按钮的真实效果。
 *
 * 尺寸：面板自然宽 392dp，舞台内容区更窄时整体等比缩小（复用 contentScale
 * 机制，与真面板"窄屏不裁边"同一套代码）。舞台是竖向线性布局：面板在上，
 * 教练窗开起来时排在它下方（与真窗口的默认落位一致），舞台随之长高，说明卡
 * 由蒙层容器按新高度重新落位。
 */
class GuidePreview @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : LinearLayout(context, attrs) {

    private val panel: OverlayPanelView
    private val coach: OverlayCoachView
    private val demo: GuideDemo
    private val density = resources.displayMetrics.density

    init {
        val config = AssistConfig(context)
        val theme = OverlayTheme.fromKey(config.overlayTheme)
        demo = GuideDemo(timeMode = config.searchMode == "time")
        val pad = (PADDING_DP * density).toInt()
        setPadding(pad, pad, pad, pad)
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL

        panel = OverlayPanelView(context).apply {
            applyTheme(theme)
            onAction = { action ->
                demo.apply(action)
                render()
            }
        }
        coach = OverlayCoachView(context).apply {
            applyTheme(theme)
            visibility = View.GONE
        }
        addView(panel, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        addView(coach, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = (COACH_GAP_DP * density).toInt()
        })
        render()
    }

    /** 按样例状态重渲染面板与教练窗 */
    fun render() {
        panel.render(demo.model())
        coach.visibility = if (demo.coachVisible) View.VISIBLE else View.GONE
        if (demo.coachVisible) {
            coach.render(
                CoachModel(
                    line1 = "对方：炮8平5，摆出空头炮",
                    line1Tone = QiTone.BAD,
                    line2 = "我方应着 马8进7",
                    line3 = "将门暴露，留意对方车炮",
                ),
            )
        }
    }

    /** 舞台宽度就绪后按内容区宽度给面板/教练窗定缩放系数（内容区放不下才缩） */
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val inner = w - paddingLeft - paddingRight
        if (inner <= 0) return
        panel.contentScale = min(1f, inner / (PANEL_NATURAL_WIDTH_DP * density))
        coach.contentScale = min(1f, inner / (COACH_NATURAL_WIDTH_DP * density))
    }

    internal fun panelForTest(): OverlayPanelView = panel

    /** 见招拆招预览窗是否可见 */
    internal fun isCoachShownForTest(): Boolean = coach.visibility == View.VISIBLE

    /** 教练窗上沿（舞台坐标）：应在主面板下沿之下 */
    internal fun coachTopForTest(): Int = coach.top
    internal fun panelBottomForTest(): Int = panel.bottom

    private companion object {
        const val PADDING_DP = 8f
        /** overlay_panel.xml 的列宽契约（392dp）；教练窗 360dp 见 overlay_coach.xml */
        const val PANEL_NATURAL_WIDTH_DP = 392f
        const val COACH_NATURAL_WIDTH_DP = 360f
        /** 教练窗在主面板正下方 8dp（与真窗口默认落位一致） */
        const val COACH_GAP_DP = 8f
    }
}
