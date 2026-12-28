/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess.guide

import android.animation.ValueAnimator
import android.app.Activity
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewTreeObserver
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.Animation
import android.view.animation.LinearInterpolator
import android.view.animation.TranslateAnimation
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.xqdk.chess.R
import kotlin.math.min

/**
 * 新手引导 / 按钮说明的蒙层容器（加在 Activity 的 android.R.id.content 末位，
 * 盖住整页内容区）。自下而上：蒙层（挖洞 + 洞沿目标环）→ 点按手指 → 悬浮窗
 * 预览舞台 → 舞台上方目标环 → 说明卡 → 按钮说明列表卡。
 *
 * 触摸口径（参照皮卡鱼）：洞内触摸穿透到下层真控件——"跟着做"的步（洞内
 * interactive）点到真按钮即算做完；其余步的洞与洞外一律由本层消费，洞外点
 * 一下只是让说明卡抖一下。说明卡与预览舞台是本容器的子 View，各自照常收触摸。
 *
 * 重测时机：挂载、换步、整窗布局变化、页面滚动、宿主 pageChanged()——不做
 * 定时轮询（皮卡鱼 300ms 一测；这里用监听换掉空转）。
 */
internal class GuideOverlayView(
    val activity: Activity,
    private val page: GuidePage,
    private val engine: GuideEngine,
    private val signals: () -> GuideSignals,
    tourFromGuide: Boolean,
    private val callbacks: Callbacks,
) : FrameLayout(activity) {

    interface Callbacks {
        /** 收尾步说明卡上的「悬浮窗按钮说明」次级按钮 */
        fun onOpenTour()

        /** 按钮说明页脚的「跟着做一遍新手引导」次级按钮 */
        fun onOpenGuide()
    }

    /** 按钮说明是否从引导收尾步进入（是则页脚不再放"跟着做一遍新手引导"） */
    internal var tourFromGuide: Boolean = tourFromGuide

    private val density = resources.displayMetrics.density
    private val edge = dp(EDGE_DP)
    private val gap = dp(GAP_DP)
    private val cardMaxWidth = dp(CARD_MAX_WIDTH_DP)
    private val holePad = dp(HOLE_PAD_DP)
    private val fingerSize = dp(FINGER_DP)
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop / 2

    private val mask = GuideMaskView(context)
    private val finger: ImageView
    private val stageRings = GuideRingView(context)
    private var preview: GuidePreview? = null

    private val card: View
    private val tvProgress: TextView
    private val tvTitle: TextView
    private val tvBody: TextView
    private val btnPrimary: Button
    private val btnSkip: Button
    private val btnTourLink: Button

    private var tourCard: View? = null
    private var tourRows: LinearLayout? = null
    private var tourRowKeys: List<String> = emptyList()
    private var tourRowItemIndex: List<Int> = emptyList()

    /** 呼吸脉冲：单 ValueAnimator 驱动全部目标环（有脉冲目标时才运行） */
    private val pulse = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = PULSE_DURATION_MS
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            pulseProgress = it.animatedValue as Float
            applyPulse()
        }
    }
    private var pulseProgress = 0f

    private var mounted = false
    private var passThrough = false
    private var nudgeCount = 0
    private var currentHoles: List<GuideRect> = emptyList()
    private var stageRingRects: List<GuideRect> = emptyList()
    private var maskPulseIndex = -1
    private var stagePulseIndex = -1
    private var interactive = false
    private var lastStepKey: String? = null
    private var lastTourIndex = -1
    private var pendingForce = false

    private val globalLayout = ViewTreeObserver.OnGlobalLayoutListener {
        if (mounted) refresh(force = false)
    }
    private val scrollChanged = ViewTreeObserver.OnScrollChangedListener {
        if (mounted) refresh(force = false)
    }

    init {
        addView(mask, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        finger = ImageView(context).apply {
            setImageResource(R.drawable.ic_guide_hand)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            visibility = GONE
        }
        addView(finger, LayoutParams(fingerSize, fingerSize, Gravity.TOP or Gravity.START))

        addView(stageRings, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        card = LayoutInflater.from(context).inflate(R.layout.guide_card, this, false)
        addView(card, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START))
        tvProgress = card.findViewById(R.id.guide_progress)
        tvTitle = card.findViewById(R.id.guide_title)
        tvBody = card.findViewById(R.id.guide_body)
        btnPrimary = card.findViewById(R.id.guide_primary)
        btnSkip = card.findViewById(R.id.guide_skip)
        btnTourLink = card.findViewById(R.id.guide_tour_link)
        btnPrimary.setOnClickListener { engine.pressPrimary() }
        btnSkip.setOnClickListener { engine.skip() }
        btnTourLink.setOnClickListener { callbacks.onOpenTour() }
        card.visibility = GONE
    }

    // ==================== 生命周期 ====================

    /** 页面接入：把本页交给状态机（承接 / 前跳到本页的步 / 无步则结束），再首测 */
    fun mount() {
        mounted = true
        engine.signals = signals()
        if (engine.mode == GuideEngine.Mode.GUIDE && !engine.onPageAttached(page, engine.signals)) return
        refresh(force = true)
    }

    fun onStepChanged() {
        if (!mounted) return
        refresh(force = true)
    }

    /** 页面状态变化（权限授予、教练卡显隐等）：当前步不再适用即前进，否则只重测 */
    fun pageChanged() {
        if (!mounted) return
        val before = engine.index
        engine.tick(signals())
        if (engine.mode == GuideEngine.Mode.IDLE) return
        if (engine.index == before) refresh(force = false)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        val vto = viewTreeObserver
        vto.addOnGlobalLayoutListener(globalLayout)
        vto.addOnScrollChangedListener(scrollChanged)
        updateAnimations()
    }

    override fun onDetachedFromWindow() {
        mounted = false
        val vto = viewTreeObserver
        if (vto.isAlive) {
            vto.removeOnGlobalLayoutListener(globalLayout)
            vto.removeOnScrollChangedListener(scrollChanged)
        }
        pulse.cancel()
        finger.clearAnimation()
        super.onDetachedFromWindow()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        updateAnimations()
    }

    // ==================== 刷新 ====================

    private fun refresh(force: Boolean) {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) {
            // 蒙层刚挂上还没走布局：记下这次是换步，布局完成后补一次带滚动的重测
            if (force) pendingForce = true
            return
        }
        val f = force || pendingForce
        pendingForce = false
        val mode = engine.mode
        val step = engine.step
        val showGuide = mode == GuideEngine.Mode.GUIDE && step != null && step.page == page
        val showTour = mode == GuideEngine.Mode.TOUR
        if (!showGuide && !showTour) {
            hideAll()
            return
        }
        val inPreview = showGuide && step!!.preview == GuidePreviewKind.PANEL
        val needPreview = showTour || inPreview
        if (needPreview && preview == null) {
            // 舞台压在蒙层与手指之上、舞台目标环与说明卡之下
            preview = GuidePreview(context).also {
                addView(it, indexOfChild(stageRings), stageLayoutParams())
            }
            requestLayout()
        }
        if (!needPreview && preview != null) {
            removeView(preview)
            preview = null
            requestLayout()
        }
        preview?.visibility = if (needPreview) VISIBLE else GONE
        mask.visibility = VISIBLE
        stageRings.visibility = VISIBLE

        card.visibility = if (showGuide) VISIBLE else GONE
        if (showGuide) bindGuideCard(step!!)
        if (showTour) bindTour() else tourCard?.visibility = GONE

        // 目标矩形（目标与蒙层各自的 global 可见矩形相减，换算到蒙层坐标系）
        val pv = preview
        val targetViews: List<View> = when {
            showGuide -> step!!.targets.mapNotNull { findTarget(it, pv) }
            else -> listOfNotNull(currentTourTarget(pv))
        }
        if (f && !needPreview) {
            // 目标被滚出视口（学习页/连线页都是 ScrollView）先滚回来再量
            var scrolled = false
            for (v in targetViews) scrolled = scrollIntoView(v) || scrolled
            if (scrolled) post { if (mounted) refresh(force = false) }
        }
        val rects = targetViews.mapNotNull { rectOf(it) }
        currentHoles = if (needPreview) emptyList()
        else rects.mapNotNull { GuideGeometry.hole(it, holePad, w, h) }
        interactive = showGuide && step!!.interactive

        val fingerOn = showGuide && step!!.finger && currentHoles.isNotEmpty()
        val fingerSpot = if (fingerOn) {
            GuideGeometry.finger(currentHoles[0], fingerSize, w, h, dp(FINGER_NUDGE_DP))
        } else null
        maskPulseIndex = if (fingerOn) 0 else -1
        stageRingRects = if (needPreview) rects.mapNotNull { GuideGeometry.hole(it, holePad, w, h) } else emptyList()
        stagePulseIndex = if (showTour && stageRingRects.isNotEmpty()) 0 else -1
        applyPulse()

        if (fingerSpot != null) {
            val lp = finger.layoutParams as LayoutParams
            val rotation = if (fingerSpot.pointsUp) 0f else 180f
            if (lp.leftMargin != fingerSpot.left || lp.topMargin != fingerSpot.top) {
                lp.leftMargin = fingerSpot.left
                lp.topMargin = fingerSpot.top
                finger.layoutParams = lp
            }
            finger.rotation = rotation
            finger.visibility = VISIBLE
        } else {
            finger.visibility = GONE
        }

        // 说明卡避开的地方：页面目标（含手指）或整个预览舞台
        var anchor: GuideRect? = when {
            needPreview -> preview?.let { rectOf(it) }
            currentHoles.isNotEmpty() -> currentHoles.reduce { acc, r -> acc.union(r) }
            else -> null
        }
        if (fingerSpot != null && anchor != null) {
            anchor = anchor.union(
                GuideRect(fingerSpot.left, fingerSpot.top, fingerSpot.left + fingerSize, fingerSpot.top + fingerSize),
            )
        }
        placeCard(card, anchor, maxHeight = null)
        if (showTour) {
            val maxH = (h - edge - (anchor?.bottom ?: 0) - gap).coerceAtLeast(dp(TOUR_MIN_HEIGHT_DP))
            tourCard?.let { placeCard(it, anchor, maxHeight = maxH) }
        }
        updateAnimations()
    }

    private fun hideAll() {
        mask.visibility = GONE
        stageRings.visibility = GONE
        finger.visibility = GONE
        card.visibility = GONE
        tourCard?.visibility = GONE
        preview?.visibility = GONE
        currentHoles = emptyList()
        stageRingRects = emptyList()
        maskPulseIndex = -1
        stagePulseIndex = -1
        interactive = false
        updateAnimations()
    }

    private fun bindGuideCard(step: GuideStep) {
        tvProgress.text = "${engine.index + 1} / ${engine.steps.size}"
        tvTitle.text = step.title
        tvBody.text = step.body
        btnPrimary.text = step.button
        // 末步不显示"跳过"（已是最后一步，只有"完成"）
        btnSkip.visibility = if (engine.index == engine.steps.size - 1) GONE else VISIBLE
        btnTourLink.visibility =
            if (step.key == GuideScript.STEP_WITH_TOUR_LINK) VISIBLE else GONE
        if (lastStepKey != step.key) {
            lastStepKey = step.key
            card.announceForAccessibility(step.title)
        }
    }

    /** 按钮说明：只列预览面板上实际存在的按钮（不可见的目标不占行，序号按可见项重排） */
    private fun bindTour() {
        if (tourCard == null) {
            val v = LayoutInflater.from(context).inflate(R.layout.guide_tour_card, this, false)
            addView(v, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START))
            tourCard = v
            tourRows = v.findViewById(R.id.guide_tour_rows)
            v.findViewById<Button>(R.id.guide_tour_done).setOnClickListener { engine.pressPrimary() }
            val toGuide = v.findViewById<Button>(R.id.guide_tour_to_guide)
            toGuide.visibility = if (tourFromGuide) GONE else VISIBLE
            toGuide.setOnClickListener { callbacks.onOpenGuide() }
        }
        tourCard!!.visibility = VISIBLE
        // 每次都回填：同一蒙层可能先承接独立按钮说明、后承接引导收尾步进来的
        tourCard!!.findViewById<Button>(R.id.guide_tour_to_guide).visibility =
            if (tourFromGuide) GONE else VISIBLE
        val pv = preview ?: return
        val items = engine.tourItems
        val visible: List<Int> = items.indices.filter { i ->
            items[i].targets.any { findTarget(it, pv)?.isShown == true }
        }
        if (visible.map { items[it].key } != tourRowKeys) {
            val rows = tourRows!!
            rows.removeAllViews()
            tourRowKeys = visible.map { items[it].key }
            tourRowItemIndex = visible
            visible.forEachIndexed { n, itemIndex ->
                val item = items[itemIndex]
                val row = LayoutInflater.from(context).inflate(R.layout.guide_tour_row, rows, false)
                row.findViewById<TextView>(R.id.guide_tour_num).text = (n + 1).toString()
                row.findViewById<TextView>(R.id.guide_tour_chip).text = item.chip
                row.findViewById<TextView>(R.id.guide_tour_name).text = item.name
                row.findViewById<TextView>(R.id.guide_tour_desc).text = item.desc
                row.setOnClickListener { engine.selectTour(itemIndex) }
                rows.addView(row)
            }
            lastTourIndex = -1
        }
        // 选中项没有可见目标（如制式切换后芯片互斥）时退到第一个可见项
        if (engine.tourIndex !in tourRowItemIndex && tourRowItemIndex.isNotEmpty()) {
            engine.selectTour(tourRowItemIndex.first())
            return
        }
        if (lastTourIndex == engine.tourIndex) return
        lastTourIndex = engine.tourIndex
        val rows = tourRows ?: return
        val zhu = ContextCompat.getColor(context, R.color.xq_zhu)
        val muted = ContextCompat.getColor(context, R.color.xq_muted)
        val line = ContextCompat.getColor(context, R.color.xq_line)
        val surface = ContextCompat.getColor(context, R.color.xq_surface)
        for (n in 0 until rows.childCount) {
            val active = tourRowItemIndex.getOrNull(n) == engine.tourIndex
            val row = rows.getChildAt(n)
            row.setBackgroundResource(if (active) R.drawable.guide_row_active_bg else 0)
            val num = row.findViewById<TextView>(R.id.guide_tour_num)
            num.setTextColor(if (active) surface else muted)
            num.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (active) zhu else line)
            }
            if (active && row.width > 0 && row.height > 0) {
                row.requestRectangleOnScreen(Rect(0, 0, row.width, row.height), true)
            }
        }
    }

    private fun currentTourTarget(pv: GuidePreview?): View? {
        val item = engine.tourItem ?: return null
        return item.targets.firstNotNullOfOrNull { id -> findTarget(id, pv)?.takeIf { it.isShown } }
    }

    private fun findTarget(id: Int, pv: GuidePreview?): View? =
        activity.findViewById<View>(id) ?: pv?.findViewById(id)

    /** 目标矩形换算到蒙层坐标系；不可见 / 无尺寸 / 全被裁掉返回 null */
    private fun rectOf(v: View): GuideRect? {
        if (!v.isShown || v.width <= 0 || v.height <= 0) return null
        val r = Rect()
        if (!v.getGlobalVisibleRect(r)) return null
        val o = Rect()
        if (!getGlobalVisibleRect(o)) return null
        return GuideRect(r.left - o.left, r.top - o.top, r.right - o.left, r.bottom - o.top)
    }

    /** 把目标滚进视口（只在换步时做）；返回是否发生了滚动 */
    private fun scrollIntoView(v: View): Boolean =
        v.requestRectangleOnScreen(Rect(0, 0, v.width, v.height), true)

    /** 量出卡片自然高度后按 GuideGeometry.placeCard 落位；与现状相同不重排 */
    private fun placeCard(view: View, anchor: GuideRect?, maxHeight: Int?) {
        val cardW = GuideGeometry.cardWidth(width, cardMaxWidth, edge)
        view.measure(
            MeasureSpec.makeMeasureSpec(cardW, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
        )
        val natural = view.measuredHeight
        val maxH = (maxHeight ?: (height - 2 * edge)).coerceAtLeast(1)
        val cardH = min(natural, maxH)
        val p = GuideGeometry.placeCard(width, height, cardW, cardH, anchor, edge, gap)
        val lp = view.layoutParams as LayoutParams
        val wantHeight = if (maxHeight != null) cardH else LayoutParams.WRAP_CONTENT
        if (lp.width != cardW || lp.leftMargin != p.left || lp.topMargin != p.top || lp.height != wantHeight) {
            lp.width = cardW
            lp.height = wantHeight
            lp.leftMargin = p.left
            lp.topMargin = p.top
            view.layoutParams = lp
        }
    }

    /** 落地页顶部有标题 + 副标题 + 分隔线（约 120dp）：舞台让到分隔线下方，不压标题 */
    private fun stageLayoutParams() = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
        topMargin = dp(if (page == GuidePage.LAUNCHER) STAGE_TOP_LAUNCHER_DP else STAGE_TOP_DP)
    }

    // ==================== 动画 ====================

    private fun applyPulse() {
        mask.setHoles(currentHoles, maskPulseIndex, pulseProgress)
        stageRings.setRings(stageRingRects, stagePulseIndex, pulseProgress)
    }

    /** 动画只在挂载且窗口可见时运行；系统关闭动画时不播 */
    private fun updateAnimations() {
        val pulseOn = maskPulseIndex >= 0 || stagePulseIndex >= 0
        val on = mounted && isAttachedToWindow && windowVisibility == VISIBLE &&
            ValueAnimator.areAnimatorsEnabled()
        if (on && pulseOn && !pulse.isRunning) pulse.start()
        if ((!on || !pulseOn) && pulse.isRunning) pulse.cancel()
        val fingerAnimOn = on && finger.visibility == VISIBLE
        if (fingerAnimOn && finger.animation == null) {
            finger.startAnimation(
                TranslateAnimation(0f, 0f, dp(FINGER_TAP_DP).toFloat(), 0f).apply {
                    duration = FINGER_TAP_DURATION_MS
                    repeatMode = Animation.REVERSE
                    repeatCount = Animation.INFINITE
                    interpolator = AccelerateDecelerateInterpolator()
                },
            )
        } else if (!fingerAnimOn && finger.animation != null) {
            finger.clearAnimation()
        }
    }

    // ==================== 触摸 ====================

    /**
     * 洞内触摸穿透（仅"跟着做"的步）：DOWN 返回 false，父容器随即把事件分发给
     * 下层页面；其余触摸由本层消费，抬起时让说明卡抖一下提示。
     */
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val x = event.x.toInt()
                val y = event.y.toInt()
                val inHole = currentHoles.any {
                    x >= it.left - touchSlop && x < it.right + touchSlop &&
                        y >= it.top - touchSlop && y < it.bottom + touchSlop
                }
                passThrough = interactive && inHole
                return !passThrough
            }
            MotionEvent.ACTION_UP -> {
                if (!passThrough) {
                    nudge()
                    performClick()
                }
                return !passThrough
            }
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_CANCEL -> return !passThrough
        }
        return !passThrough
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    /** 说明卡左右抖一下（皮卡鱼 first-guide-nudge） */
    private fun nudge() {
        nudgeCount++
        val target = if (card.visibility == VISIBLE) card else tourCard ?: return
        if (!ValueAnimator.areAnimatorsEnabled()) return
        val dx = dp(NUDGE_DP).toFloat()
        target.startAnimation(
            TranslateAnimation(-dx, dx, 0f, 0f).apply {
                duration = NUDGE_DURATION_MS
                repeatMode = Animation.REVERSE
                repeatCount = 3
            },
        )
    }

    // ==================== 测试锚点 ====================

    internal fun holesForTest(): List<GuideRect> = currentHoles
    internal fun nudgeCountForTest(): Int = nudgeCount
    internal fun titleForTest(): String = tvTitle.text.toString()
    internal fun progressForTest(): String = tvProgress.text.toString()
    internal fun primaryLabelForTest(): String = btnPrimary.text.toString()
    internal fun primaryButtonForTest(): Button = btnPrimary
    internal fun skipButtonForTest(): Button = btnSkip
    internal fun tourLinkForTest(): Button = btnTourLink
    internal fun previewForTest(): GuidePreview? = preview
    internal fun isMaskShownForTest(): Boolean = mask.visibility == VISIBLE
    internal fun isCardShownForTest(): Boolean = card.visibility == VISIBLE
    internal fun isSkipShownForTest(): Boolean = btnSkip.visibility == VISIBLE
    internal fun isTourLinkShownForTest(): Boolean = btnTourLink.visibility == VISIBLE
    internal fun isTourCardShownForTest(): Boolean = tourCard?.visibility == VISIBLE
    internal fun tourRowCountForTest(): Int = tourRows?.childCount ?: 0
    internal fun tourRowNamesForTest(): List<String> =
        tourRows?.let { rows ->
            (0 until rows.childCount).map { n ->
                rows.getChildAt(n).findViewById<TextView>(R.id.guide_tour_name).text.toString()
            }
        } ?: emptyList()
    internal fun tourRowAtForTest(n: Int): View? = tourRows?.getChildAt(n)
    internal fun activeTourRowForTest(): Int =
        tourRows?.let { rows ->
            (0 until rows.childCount).firstOrNull { n ->
                rows.getChildAt(n).findViewById<TextView>(R.id.guide_tour_num)
                    .currentTextColor == ContextCompat.getColor(context, R.color.xq_surface)
            } ?: -1
        } ?: -1
    internal fun isGuideLinkShownForTest(): Boolean =
        tourCard?.findViewById<Button>(R.id.guide_tour_to_guide)?.visibility == VISIBLE
    internal fun tourDoneButtonForTest(): Button? = tourCard?.findViewById(R.id.guide_tour_done)
    internal fun tourGuideButtonForTest(): Button? = tourCard?.findViewById(R.id.guide_tour_to_guide)
    internal fun isFingerShownForTest(): Boolean = finger.visibility == VISIBLE
    internal fun isFingerAboveTargetForTest(): Boolean? =
        if (finger.visibility != VISIBLE) null else finger.rotation == 180f
    internal fun stageRingForTest(): GuideRect? = stageRingRects.firstOrNull()
    internal fun previewFrameForTest(): GuideRect? = preview?.let { rectOf(it) }
    internal fun rectInOverlayForTest(v: View): GuideRect? = rectOf(v)
    internal fun engineIndexForTest(): Int = engine.index
    internal fun modeForTest(): GuideEngine.Mode = engine.mode
    internal fun cardFrameForTest(): GuideRect =
        GuideRect(card.left, card.top, card.right, card.bottom)
    internal fun cardWidthForTest(): Int = card.width
    internal fun tourCardFrameForTest(): GuideRect? = tourCard?.let { GuideRect(it.left, it.top, it.right, it.bottom) }

    private fun dp(v: Float): Int = (v * density).toInt()

    private companion object {
        const val EDGE_DP = 12f
        const val GAP_DP = 14f
        const val CARD_MAX_WIDTH_DP = 360f
        const val HOLE_PAD_DP = 4f
        const val FINGER_DP = 40f
        const val FINGER_NUDGE_DP = 6f
        const val FINGER_TAP_DP = 6f
        const val FINGER_TAP_DURATION_MS = 1200L
        const val PULSE_DURATION_MS = 1600L
        const val NUDGE_DP = 6f
        const val NUDGE_DURATION_MS = 90L
    /** 预览舞台距内容区顶部 */
    const val STAGE_TOP_DP = 48f

    /** 预览舞台距内容区顶部（落地页：让开标题 + 副标题 + 分隔线） */
    const val STAGE_TOP_LAUNCHER_DP = 124f
        /** 按钮说明列表卡的最小高度（舞台下方剩余空间再小也保住标题与页脚） */
        const val TOUR_MIN_HEIGHT_DP = 160f
    }
}
