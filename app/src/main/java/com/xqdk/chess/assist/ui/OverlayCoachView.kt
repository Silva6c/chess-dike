/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess.assist.ui

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.xqdk.chess.R
import kotlin.math.abs
import kotlin.math.ceil

/**
 * 见招拆招教练窗显示模型（三行结构，2026-12-01 v2 三合一拆解）：
 * - 行1 主句（对方着法概念回述 / 批评徽章），档位色由 [line1Tone] 决定；
 * - 行2 量化行（胜率变化 / 我方应着建议 / 开局库定式统计），muted 弱显；
 * - 行3 补充句（批评威胁预告 / 悬挂因果句），null/GONE 隐藏。
 * 内容契约"精简直达要害"：每行 maxLines=2 省略截断，无历史滚动（新事件覆盖旧内容）。
 */
class CoachModel(
    val line1: String,
    val line1Tone: QiTone = QiTone.NONE,
    /** 量化行：胜率变化 / 我方应着 / 定式统计（muted 弱显）；null 隐藏 */
    val line2: String? = null,
    /** 补充句：威胁预告 / 悬挂因果句；null 隐藏 */
    val line3: String? = null,
)

/**
 * 悬浮窗窗口2（见招拆招教练窗）：第二 WindowManager 窗口（对齐 Cabinet 详情窗
 * 机制），主面板"见招拆招"按钮开关，默认隐藏。全区域可拖动；描边色随内容档位
 * （威胁红 / 批评琥珀 / 平淡常规描边）——文字按需说话、颜色常驻提示档位。
 *
 * 数据同步契约（同 Cabinet 详情窗）：本窗无独立数据通道，服务端在指导/批评触发
 * 与清状态时全量派生 [CoachModel] 重渲染；视图内不缓存跨帧业务状态——lastModel
 * 仅用于换肤重绘，不是数据源。
 */
class OverlayCoachView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : LinearLayout(context, attrs), OverlayScalable {

    private val line1: TextView
    private val line2: TextView
    private val line3: TextView

    /** 真正的背景层 = XML 里的 coach_root（悬浮窗 root 背景运行期替换不生效，
     *  同 OverlayPanelView.bgLayer 教训） */
    private lateinit var bgLayer: View

    /** 当前主题（applyTheme 注入；render 按语义取色 + 描边材质按 tone 重建） */
    private var theme: OverlayTheme = OverlayTheme.DARK
    private var palette: QiPalette = OverlayTheme.DARK.palette

    /** 最近一次模型（换肤后重绘），不是数据源 */
    private var lastModel: CoachModel? = null

    /** 背景材质缓存（按 tone 各一份 Drawable 实例——禁止跨 view 共享；换肤清空重建） */
    private val bgCache = HashMap<QiTone, GradientDrawable>()

    private var wm: WindowManager? = null
    private var params: WindowManager.LayoutParams? = null
    private var onMove: (() -> Unit)? = null
    /** 拖动状态回调（服务端据此抑制识别管线取帧，避免拖动中悬浮窗被隐藏闪烁） */
    var onDragStateChange: ((Boolean) -> Unit)? = null

    /**
     * 显示大小档系数（#20，2026-12-13）：与主面板同口径，1.0 = 标准。
     * 只缩放 XML 子根（coach_root），本 View 上报缩放后尺寸给 WRAP_CONTENT 窗口。
     */
    override var contentScale: Float = 1f
        set(value) {
            val v = value.coerceIn(0.5f, 1f)
            if (field == v) return
            field = v
            requestLayout()
        }
    private var downX = 0f
    private var downY = 0f
    private var startX = 0
    private var startY = 0
    private var dragging = false
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    init {
        LayoutInflater.from(context).inflate(R.layout.overlay_coach, this, true)
        bgLayer = findViewById(R.id.coach_root)
        line1 = findViewById(R.id.coach_line1)
        line2 = findViewById(R.id.coach_line2)
        line3 = findViewById(R.id.coach_line3)
    }

    fun render(model: CoachModel) {
        lastModel = model
        line1.text = model.line1
        line1.setTextColor(toneTextColor(model.line1Tone))
        val l2 = model.line2
        if (l2.isNullOrEmpty()) {
            line2.visibility = View.GONE
        } else {
            line2.visibility = View.VISIBLE
            line2.text = l2
            line2.setTextColor(palette.muted)
        }
        val l3 = model.line3
        if (l3.isNullOrEmpty()) {
            line3.visibility = View.GONE
        } else {
            line3.visibility = View.VISIBLE
            line3.text = l3
            line3.setTextColor(palette.fg)
        }
        bgLayer.background = coachBackground(model.line1Tone)
    }

    /** 拖动支持：与主面板同款（拖动结束回调 onMove 持久化位置） */
    fun setDragHandle(params: WindowManager.LayoutParams, wm: WindowManager, onMove: () -> Unit) {
        this.params = params
        this.wm = wm
        this.onMove = onMove
    }

    /** 应用背景主题（背景层子 View coach_root）：换肤清材质缓存按新调色板重建 */
    fun applyTheme(theme: OverlayTheme) {
        this.theme = theme
        palette = theme.palette
        line2.setTextColor(palette.muted)
        line3.setTextColor(palette.fg)
        bgCache.clear()
        bgLayer.background = coachBackground(lastModel?.line1Tone ?: QiTone.NONE)
        lastModel?.let { render(it) }
    }

    /** 档位 → 行1 文字色（NONE=平淡弱显 muted，BAD=威胁红，WARN=批评琥珀，GOOD=玉备用） */
    private fun toneTextColor(tone: QiTone): Int = when (tone) {
        QiTone.GOOD -> palette.jade
        QiTone.BAD -> palette.danger
        QiTone.WARN -> palette.amber
        QiTone.NONE -> palette.muted
    }

    /** 档位 → 描边色：威胁红/批评琥珀抢眼，平淡回落面板常规描边不抢眼 */
    private fun toneStrokeColor(tone: QiTone): Int = when (tone) {
        QiTone.BAD -> palette.danger
        QiTone.WARN -> palette.amber
        QiTone.GOOD -> palette.jade
        QiTone.NONE -> palette.panelStroke
    }

    /** 教练窗背景：玻璃底 + 1dp 档位描边（每个 tone 一份实例，禁止共享） */
    private fun coachBackground(tone: QiTone): GradientDrawable {
        val cached = bgCache[tone]
        if (cached != null) return cached
        val d = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 20f * resources.displayMetrics.density
            setColor(palette.panel)
            setStroke(
                (1f * resources.displayMetrics.density).toInt(),
                toneStrokeColor(tone),
            )
        }
        bgCache[tone] = d
        return d
    }

    /**
     * 整体等比缩放（同主面板）：XML 子根自然尺寸测量 + 整体 scale，本 View 按
     * 缩放后尺寸上报；子根按自然尺寸布局，视觉收进自身边界。
     *
     * ⚠ 裁边修复（2026-12-13，与 OverlayPanelView.onMeasure 同一根因）：WRAP_CONTENT
     * 窗口的 measureHierarchy 会先用"对话框首选宽度"试测，靠 MEASURED_STATE_TOO_SMALL
     * 判断放不放得下；旧实现用 resolveSize 吞掉超宽状态，窄试测被误判"够用"，
     * 窗口 frame 被钉死在试测宽度而内容仍按自然尺寸绘制 → 右侧裁边。修复：
     * 上报改用 resolveSizeAndState；同时按可用宽高把实际缩放系数钳到
     * min(档位系数, 可用/自然)，[onLayout] 再按最终窗口尺寸钳一次，绝不裁边。
     */
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val child = getChildAt(0)
        if (child == null) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            return
        }
        child.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        val naturalW = child.measuredWidth
        val naturalH = child.measuredHeight
        val specW = View.MeasureSpec.getMode(widthMeasureSpec) != View.MeasureSpec.UNSPECIFIED
        val specH = View.MeasureSpec.getMode(heightMeasureSpec) != View.MeasureSpec.UNSPECIFIED
        applyChildScale(
            child,
            fitScale(
                naturalW, naturalH,
                if (specW) View.MeasureSpec.getSize(widthMeasureSpec) else Int.MAX_VALUE,
                if (specH) View.MeasureSpec.getSize(heightMeasureSpec) else Int.MAX_VALUE,
            ),
        )
        setMeasuredDimension(
            View.resolveSizeAndState(ceil(naturalW * contentScale).toInt(), widthMeasureSpec, 0),
            View.resolveSizeAndState(ceil(naturalH * contentScale).toInt(), heightMeasureSpec, 0),
        )
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val child = getChildAt(0)
        if (child == null) {
            super.onLayout(changed, l, t, r, b)
            return
        }
        applyChildScale(child, fitScale(child.measuredWidth, child.measuredHeight, width, height))
        child.layout(0, 0, child.measuredWidth, child.measuredHeight)
    }

    /** 系数 = min(档位系数, 可用宽/自然宽, 可用高/自然高)；可用宽高 ≤0 视为不限 */
    private fun fitScale(naturalW: Int, naturalH: Int, maxW: Int, maxH: Int): Float {
        var s = contentScale
        if (naturalW > 0 && maxW in 1 until naturalW) s = minOf(s, maxW.toFloat() / naturalW)
        if (naturalH > 0 && maxH in 1 until naturalH) s = minOf(s, maxH.toFloat() / naturalH)
        return s
    }

    private fun applyChildScale(child: View, scale: Float) {
        child.pivotX = 0f
        child.pivotY = 0f
        child.scaleX = scale
        child.scaleY = scale
    }

    /** MOVE 超过阈值后拦截事件，交给 onTouchEvent 移动整个窗口。
     *  必须拦截：布局根节点 clickable=true 会消费全部触摸，父容器 onTouchEvent
     *  永远收不到 DOWN 之后的序列（与主面板同款机制） */
    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.rawX
                downY = ev.rawY
                startX = params?.x ?: 0
                startY = params?.y ?: 0
                dragging = false
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging && (abs(ev.rawX - downX) > touchSlop || abs(ev.rawY - downY) > touchSlop)) {
                    dragging = true
                    onDragStateChange?.invoke(true)
                    return true
                }
                return dragging
            }
        }
        return false
    }

    @Suppress("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_MOVE) {
            val p = params
            if (dragging && p != null) {
                p.x = startX + (ev.rawX - downX).toInt()
                p.y = startY + (ev.rawY - downY).toInt()
                // 贴边停靠钳制：与主面板同款（四向均可贴边，保留 keepPx 可抓取条）
                if (width > 0 && height > 0) {
                    val availW = resources.displayMetrics.widthPixels
                    val availH = resources.displayMetrics.heightPixels
                    val keepPx = (OverlayPanelView.PARK_KEEP_DP * resources.displayMetrics.density).toInt()
                    p.x = OverlayPanelView.clampX(p.x, width, availW, keepPx)
                    p.y = OverlayPanelView.clampY(p.y, height, availH, keepPx)
                }
                wm?.updateViewLayout(this, p)
                return true
            }
        } else if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
            if (dragging) {
                dragging = false
                onDragStateChange?.invoke(false)
                onMove?.invoke()
                return true
            }
        }
        return super.onTouchEvent(ev)
    }
}
