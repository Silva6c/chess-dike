/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess.guide

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 帮助页引导入口的地址解析：只认两个完整地址，形似地址一律不认 */
class GuideLinksTest {

    @Test
    fun `两个入口地址各自解析`() {
        assertEquals(GuideLink.START_GUIDE, GuideLinks.parse("xqdk://guide/start"))
        assertEquals(GuideLink.START_TOUR, GuideLinks.parse("xqdk://guide/tour"))
    }

    @Test
    fun `形似地址一律不认（大小写、尾斜杠、查询串、其他主机或 scheme、空值）`() {
        val rejected = listOf(
            "xqdk://guide/start/", "xqdk://guide/tour/", "xqdk://guide/start?x=1",
            "XQDK://guide/start", "xqdk://Guide/start", "xqdk://guides/start",
            "xqdk://guide/other", "https://guide/start", "file:///xqdk/guide/start",
            " xqdk://guide/start", "xqdk://guide/started", "", null,
        )
        rejected.forEach { assertNull("应拒绝：$it", GuideLinks.parse(it)) }
    }

    @Test
    fun `入口地址常量与解析互为逆`() {
        assertEquals(GuideLink.START_GUIDE, GuideLinks.parse(GuideLinks.START_GUIDE_URL))
        assertEquals(GuideLink.START_TOUR, GuideLinks.parse(GuideLinks.START_TOUR_URL))
    }
}
