/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess.guide

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import com.xqdk.chess.LauncherActivity
import com.xqdk.chess.R
import com.xqdk.chess.assist.ui.AssistActivity
import com.xqdk.chess.learn.LearnActivity
import com.xqdk.chess.ui.LauncherDecorLayout

/**
 * 新手引导 / 按钮说明的进程级入口：持有状态机 [GuideEngine]，在当前 resumed 的
 * 页面上挂/卸蒙层，执行跨页导航，结束时落"已看过"。
 *
 * 三个页面的接入各只两行：onResume → [attach]，onPause → [detach]；
 * 页面状态变化（权限、教练卡）再调一行 [pageChanged]。
 *
 * 入口：
 * - 全新安装首次冷启动：落地页免责弹窗「同意并继续」后 [autoStart]；
 * - 帮助页链接 xqdk://guide/start（WebviewActivity）→ [startGuide]；
 * - 帮助页链接 xqdk://guide/tour、连线页「面板按钮说明」芯片、引导收尾步链接
 *   → [startTour]。
 *
 * 不联网、不新增权限、不触碰任何服务——预览面板只是 Activity 内的 View。
 */
object GuideHost {

    private var engineInstance: GuideEngine? = null
    private val engine: GuideEngine
        get() = engineInstance
            ?: GuideEngine(GuideScript.steps, GuideScript.tourItems, listener).also { engineInstance = it }

    private var overlay: GuideOverlayView? = null
    private var prefsInstance: GuidePrefs? = null

    /** 偏好构造出口（生产读 PackageInfo 判新装；单测注入定值） */
    internal var prefsFactory: (Context) -> GuidePrefs = { ctx -> defaultPrefs(ctx) }

    /** 权限信号出口（生产读系统；单测注入定值，不依赖 Robolectric 影子） */
    internal var signalsProvider: (Context) -> GuideSignals = { ctx -> systemSignals(ctx) }

    private val listener = object : GuideEngine.Listener {
        override fun onStepChanged() {
            overlay?.onStepChanged()
        }

        override fun onFinished(seen: Boolean) {
            // 引导「完成」或「跳过」才记为看过（按钮说明结束不记）
            if (seen) {
                val p = prefsInstance ?: overlay?.activity?.let { prefs(it) }
                p?.markSeen()
            }
            teardown()
        }

        override fun onNavigate(action: GuideAction) {
            val a = overlay?.activity ?: return
            when (action) {
                GuideAction.ENTER_LEARN -> a.startActivity(Intent(a, LearnActivity::class.java))
                GuideAction.ENTER_ASSIST -> a.startActivity(Intent(a, AssistActivity::class.java))
                GuideAction.BACK_TO_LAUNCHER -> if (a !is LauncherActivity) a.finish()
                GuideAction.NEXT, GuideAction.FINISH -> Unit
            }
        }
    }

    private val overlayCallbacks = object : GuideOverlayView.Callbacks {
        override fun onOpenTour() {
            overlay?.activity?.let { startTour(it, fromGuide = true) }
        }

        override fun onOpenGuide() {
            // 按钮说明可能在连线页打开：引导的起点在落地页，先结束当前页再从头开始
            val a = overlay?.activity ?: return
            startGuide(a)
            if (a !is LauncherActivity) a.finish()
        }
    }

    // ==================== 入口 ====================

    /** 落地页冷启动：落一次"新装 / 升级"决定（已有决定则零写入） */
    fun decideAutoStart(context: Context) {
        prefs(context).ensureDecided()
    }

    /** 免责弹窗「同意并继续」之后调用：待自动演示才启动 */
    fun autoStart(activity: Activity) {
        if (prefs(activity).shouldAutoStart()) startGuide(activity)
    }

    fun startGuide(activity: Activity) {
        val e = engine
        e.signals = signalsProvider(activity)
        e.startGuide()
        attach(activity, tourFromGuide = false)
    }

    /** @param fromGuide 从引导收尾步进入（页脚不再放"跟着做一遍新手引导"） */
    fun startTour(activity: Activity, fromGuide: Boolean = false) {
        val e = engine
        e.signals = signalsProvider(activity)
        e.startTour()
        attach(activity, fromGuide)
    }

    // ==================== 页面接入 ====================

    /** 页面 resumed：引导/按钮说明进行中则在 content 顶层挂蒙层（否则零开销） */
    fun attach(activity: Activity) {
        attach(activity, tourFromGuide = false)
    }

    private fun attach(activity: Activity, tourFromGuide: Boolean) {
        val e = engineInstance ?: return
        if (e.mode == GuideEngine.Mode.IDLE) return
        val page = pageOf(activity) ?: return
        overlay?.let { cur ->
            if (cur.activity === activity) {
                cur.tourFromGuide = tourFromGuide
                cur.onStepChanged()
                return
            }
            teardown()
        }
        e.signals = signalsProvider(activity)
        val content = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
        val view = GuideOverlayView(activity, page, e, { signalsProvider(activity) }, tourFromGuide, overlayCallbacks)
        content.addView(
            view,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        overlay = view
        // 落地页点阵在蒙层下继续 30fps 重绘纯属空转，挂载期间暂停
        activity.findViewById<LauncherDecorLayout>(R.id.launcher_decor)?.setDecorPaused(true)
        view.post { if (overlay === view) view.mount() }
    }

    /** 页面 paused：卸蒙层（会话保留在内存，回到任一页面时续接） */
    fun detach(activity: Activity) {
        val cur = overlay ?: return
        if (cur.activity === activity) teardown()
    }

    /** 页面状态变化（权限授予 / 教练卡显隐）：当前步不再适用即前进 */
    fun pageChanged() {
        overlay?.pageChanged()
    }

    // ==================== 测试锚点 ====================

    internal fun isActive(): Boolean =
        (engineInstance?.mode ?: GuideEngine.Mode.IDLE) != GuideEngine.Mode.IDLE

    internal fun overlayForTest(): GuideOverlayView? = overlay

    internal fun engineForTest(): GuideEngine = engine

    /** 单测收尾：清会话与注入的出口（object 状态跨用例跨测试类存活） */
    internal fun resetForTest() {
        engineInstance?.abort()
        teardown()
        prefsInstance = null
        prefsFactory = { ctx -> defaultPrefs(ctx) }
        signalsProvider = { ctx -> systemSignals(ctx) }
    }

    // ==================== 内部 ====================

    private fun teardown() {
        val cur = overlay ?: return
        overlay = null
        cur.activity.findViewById<LauncherDecorLayout>(R.id.launcher_decor)?.setDecorPaused(false)
        (cur.parent as? ViewGroup)?.removeView(cur)
    }

    private fun prefs(context: Context): GuidePrefs =
        prefsInstance ?: prefsFactory(context.applicationContext).also { prefsInstance = it }

    private fun pageOf(activity: Activity): GuidePage? = when (activity) {
        is LauncherActivity -> GuidePage.LAUNCHER
        is LearnActivity -> GuidePage.LEARN
        is AssistActivity -> GuidePage.ASSIST
        else -> null
    }

    private fun defaultPrefs(context: Context): GuidePrefs = GuidePrefs(
        context.getSharedPreferences(GuidePrefs.PREFS_NAME, Context.MODE_PRIVATE),
        freshInstall = { isFreshInstall(context) },
    )

    private fun systemSignals(context: Context): GuideSignals = GuideSignals(
        overlayGranted = Settings.canDrawOverlays(context),
        notificationGranted = Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED,
    )

    /** 全新安装：首次安装时间与最近更新时间几乎相同（判定见 GuidePrefs.isFreshInstall）；查询失败按升级处理（不打扰） */
    private fun isFreshInstall(context: Context): Boolean = runCatching {
        val pi = context.packageManager.getPackageInfo(context.packageName, 0)
        GuidePrefs.isFreshInstall(pi.firstInstallTime, pi.lastUpdateTime)
    }.getOrDefault(false)
}
