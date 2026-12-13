/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess.assist.ui

/**
 * 悬浮窗根视图的显示大小档契约（#20，2026-12-13）：主面板 [OverlayPanelView]
 * 与教练窗 [OverlayCoachView] 共同实现。取值约定 0.5..1.0（1.0=标准档），
 * 变更后由实现方 requestLayout，窗口 WRAP_CONTENT 的 frame 随测量自适应。
 */
interface OverlayScalable {
    var contentScale: Float
}
