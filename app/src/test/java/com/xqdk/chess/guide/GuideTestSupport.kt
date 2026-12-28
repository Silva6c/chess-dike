/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess.guide

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.TextView
import com.xqdk.chess.BuildConfig
import com.xqdk.chess.LauncherActivity
import com.xqdk.chess.assist.UpdateReminder
import com.xqdk.chess.assist.UpdateResult
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowAlertDialog
import java.time.Duration
import java.util.concurrent.Executor

/**
 * 引导 Robolectric 用例的公共件：不触网的更新检查注入、GuideHost 的偏好/权限出口
 * 注入、排空主线程（含一帧布局）、点按分发、免责弹窗同意。
 */
internal object GuideTestSupport {

    val prefs
        get() = app().getSharedPreferences(GuidePrefs.PREFS_NAME, Context.MODE_PRIVATE)

    private fun app() = org.robolectric.RuntimeEnvironment.getApplication()

    /** 落地页冷启动会静默检查更新：JVM 里不得真联网 */
    fun injectNoNetworkUpdateCheck() {
        LauncherActivity.reminderFactory = { ctx ->
            UpdateReminder(
                ctx.getSharedPreferences(UpdateReminder.PREFS_NAME, Context.MODE_PRIVATE),
                BuildConfig.BUILD_DATE,
                check = { UpdateResult.Failure("单测不联网") },
                executor = Executor { it.run() },
            )
        }
    }

    /** 引导状态按"全新安装 / 升级安装"落决定；权限信号取定值 */
    fun injectGuide(freshInstall: Boolean, signals: GuideSignals) {
        injectGuide({ freshInstall }, { signals })
    }

    fun injectGuide(freshInstall: () -> Boolean, signals: () -> GuideSignals) {
        GuideHost.prefsFactory = { ctx ->
            GuidePrefs(ctx.getSharedPreferences(GuidePrefs.PREFS_NAME, Context.MODE_PRIVATE), freshInstall)
        }
        GuideHost.signalsProvider = { signals() }
    }

    fun resetAll() {
        GuideHost.resetForTest()
        LauncherActivity.resetReminderFactoryForTest()
    }

    /** 排空主线程并推进几帧：挂载、布局、全局布局监听的重测都跑完 */
    fun settle() {
        val looper = shadowOf(Looper.getMainLooper())
        looper.idle()
        looper.idleFor(Duration.ofMillis(80))
        looper.idle()
    }

    /** 在窗口坐标 (x, y) 处点一下（走 Activity 的真实分发链） */
    fun tap(activity: Activity, x: Float, y: Float) {
        val now = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0)
        activity.dispatchTouchEvent(down)
        down.recycle()
        val up = MotionEvent.obtain(now, now + 50, MotionEvent.ACTION_UP, x, y, 0)
        activity.dispatchTouchEvent(up)
        up.recycle()
    }

    /** 视图矩形换算到窗口坐标（与 Activity.dispatchTouchEvent 同一坐标系） */
    fun windowRect(v: View): GuideRect {
        val loc = IntArray(2)
        v.getLocationInWindow(loc)
        return GuideRect(loc[0], loc[1], loc[0] + v.width, loc[1] + v.height)
    }

    /** 找到启动必弹的免责声明并点「同意并继续」 */
    fun agreeDisclaimer() {
        val d: Dialog = ShadowAlertDialog.getShownDialogs().firstOrNull {
            it.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)?.text?.toString() == "免责声明"
        } ?: error("免责声明弹窗未出现")
        d.findViewById<Button>(android.R.id.button1).performClick()
    }
}
