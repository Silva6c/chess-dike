/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess.ui

import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 首页装饰层几何与涟漪锚定（mdpi 下 1dp=1px，便于直接写像素断言）：
 * - 点阵铺满整个页面（2026-12-13 用户反馈：不再只放底部空白带）；
 * - 空白处点按注册涟漪；clickable 子 View（卡片/按钮）自己消费点击、不产生涟漪；
 * - measure/layout 全路径无异常（含无子 View 场景）；单点半径锁定不缩回 1.x dp。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w400dp-h800dp-mdpi")
class LauncherDecorLayoutTest {

    private fun buildLayout(heightPx: Int, childHeights: List<Int>): LauncherDecorLayout {
        val ctx = RuntimeEnvironment.getApplication()
        val layout = LauncherDecorLayout(ctx)
        layout.orientation = LinearLayout.VERTICAL
        layout.setPadding(24, 40, 24, 24)
        childHeights.forEach { h ->
            layout.addView(View(ctx), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, h))
        }
        layout.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY),
        )
        layout.layout(0, 0, 400, heightPx)
        return layout
    }

    private fun tap(layout: LauncherDecorLayout, x: Float, y: Float) {
        val down = MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_DOWN, x, y, 0)
        val up = MotionEvent.obtain(0L, 16L, MotionEvent.ACTION_UP, x, y, 0)
        layout.dispatchTouchEvent(down)
        layout.dispatchTouchEvent(up)
        down.recycle()
        up.recycle()
    }

    @Test
    fun dotsCoverWholePage() {
        val layout = buildLayout(800, listOf(100, 500))
        val band = layout.decorBandForTest()
        assertNotNull(band)
        assertEquals(0f, band!!.left, 0.5f)
        assertEquals(0f, band.top, 0.5f)
        assertEquals(400f, band.right, 0.5f)
        assertEquals(800f, band.bottom, 0.5f)
        assertTrue(layout.dotCountForTest() > 0)
    }

    @Test
    fun dotRadiusIsEnlarged() {
        // 用户反馈"单点略小"：半径由 1.8dp 加大到 2.6dp（mdpi 下 1dp=1px）
        val radius = LauncherDecorLayout(RuntimeEnvironment.getApplication()).baseRadiusForTest()
        assertTrue("baseRadius=$radius 应 ≥2.5dp", radius >= 2.5f)
    }

    @Test
    fun tapOnBlankAreaAnywhereAddsRipple() {
        val layout = buildLayout(800, listOf(100, 500))
        tap(layout, 200f, 700f) // 页脚下方空白
        assertEquals(1, layout.rippleCountForTest())
        tap(layout, 200f, 10f) // 顶部空白
        assertEquals(2, layout.rippleCountForTest())
    }

    @Test
    fun tapOnClickableChildDoesNotAddRipple() {
        val ctx = RuntimeEnvironment.getApplication()
        val layout = LauncherDecorLayout(ctx)
        layout.orientation = LinearLayout.VERTICAL
        layout.setPadding(24, 40, 24, 24)
        val card = View(ctx).apply {
            isClickable = true
            setOnClickListener { }
            setBackgroundColor(0xFFEEEEEE.toInt())
        }
        layout.addView(card, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 200))
        layout.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
        )
        layout.layout(0, 0, 400, 800)
        tap(layout, 200f, 140f) // 落在卡片内：卡片消费，父容器不收
        assertEquals(0, layout.rippleCountForTest())
    }

    @Test
    fun layoutWithoutChildrenStillDrawsDots() {
        val ctx = RuntimeEnvironment.getApplication()
        val layout = LauncherDecorLayout(ctx)
        layout.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
        )
        layout.layout(0, 0, 400, 800)
        assertNotNull(layout.decorBandForTest())
        assertTrue(layout.dotCountForTest() > 0)
    }
}
