/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess.guide

/** 帮助页里的引导入口（help.html 用自定义地址触发原生动作） */
enum class GuideLink { START_GUIDE, START_TOUR }

/**
 * 帮助页链接解析：只认两个完整地址，其余一律 null——调用方（WebviewActivity）
 * 对 null 保持 WebView 默认行为，自定义地址只触发本地动作、从不发生导航。
 * 整串精确匹配（区分大小写、不带尾斜杠、不带查询串），避免把形似的地址也
 * 当成入口。
 */
object GuideLinks {
    const val START_GUIDE_URL = "xqdk://guide/start"
    const val START_TOUR_URL = "xqdk://guide/tour"

    fun parse(url: String?): GuideLink? = when (url) {
        START_GUIDE_URL -> GuideLink.START_GUIDE
        START_TOUR_URL -> GuideLink.START_TOUR
        else -> null
    }
}
