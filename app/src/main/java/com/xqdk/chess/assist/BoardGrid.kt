package com.xqdk.chess.assist

/**
 * 棋盘格点映射：由"棋盘左上角交点"与"右下角交点"两个对角交点的屏幕坐标（归一化 0..1）表达
 * 9×10 网格的覆盖范围。纯 JVM，无 Android 依赖。
 *
 * 连线功能中由 YOLO 检出的棋盘外框换算而来，用于悬浮窗遮挡判断等场景。
 */
class BoardGrid(
    val nx0: Double,
    val ny0: Double,
    val nx1: Double,
    val ny1: Double,
) {
    init {
        validateOrThrow()
    }

    private fun validateOrThrow() {
        if (nx0 < 0 || ny0 < 0 || nx1 > 1 || ny1 > 1) {
            throw IllegalArgumentException("grid points must be inside normalized screen: ($nx0,$ny0)-($nx1,$ny1)")
        }
        if (nx1 <= nx0 || ny1 <= ny0) {
            throw IllegalArgumentException("grid corners reversed: ($nx0,$ny0)-($nx1,$ny1)")
        }
    }

    companion object {
        /**
         * 由两个对角交点的像素坐标构建（左上/右下、右上/左下等任意组合都可，内部统一为左上/右下）。
         */
        fun fromPxCorners(xa: Double, ya: Double, xb: Double, yb: Double,
                          frameW: Int, frameH: Int): BoardGrid {
            val x0 = minOf(xa, xb)
            val x1 = maxOf(xa, xb)
            val y0 = minOf(ya, yb)
            val y1 = maxOf(ya, yb)
            return BoardGrid(x0 / frameW, y0 / frameH, x1 / frameW, y1 / frameH)
        }

        /**
         * 悬浮窗是否"明显压在棋盘上"（遮挡黄字判据，纯几何，纯 JVM 可测）。
         *
         * 【口径（2026-11-20 移植自 Cabinet d5cc48ad，同款误报根治）】相交面积 /
         * **面板面积** ≥ [OCCLUSION_AREA_RATIO]（1/4）才算挡——旧判定是矩形任意
         * 相交（1px 擦边即报）：棋盘外接框含网格边距与阴影余量，贴边悬浮常触发
         * "明明没挡住棋盘却亮黄字"（用户实测误报）。面积占比同时吸收了悬浮窗
         * 内容区坐标与物理整屏帧坐标之间的 inset 偏差（不单独补偿，避免过度加固）。
         * 【分母取舍】分母取面板面积：提示语义是"面板挡住棋盘，移开即可"——面板
         * 90% 悬在棋盘外时即使罩住小棋盘也不打扰；极端小棋盘全罩场景（占比 <1/4
         * 漏报）实际不存在（面板标准档 392×222dp，显示大小档可整体缩放；判据
         * 一律用实测宽高，对局棋盘通常占屏过半）。
         */
        fun panelOccludesBoard(
            panelX: Int,
            panelY: Int,
            panelW: Int,
            panelH: Int,
            grid: BoardGrid?,
            frameW: Int,
            frameH: Int,
        ): Boolean {
            // 未知棋盘框/帧尺寸非法/面板未 attach 一律静默：识别没跑出来不提示，
            // 而不是拿旧值或半初始化数据误报（Cabinet 同款防御）
            if (grid == null || frameW <= 0 || frameH <= 0) return false
            if (panelW <= 0 || panelH <= 0) return false
            // 棋盘像素矩形（归一化框 × 识别帧尺寸）
            val bx0 = grid.nx0 * frameW
            val by0 = grid.ny0 * frameH
            val bx1 = grid.nx1 * frameW
            val by1 = grid.ny1 * frameH
            // 相交宽高各钳非负后相乘；空不相交 = 0 面积（统一 Double 运算——
            // Int 与归一化换算出的 Double 混算无 minOf/maxOf 重载）
            val px0 = panelX.toDouble()
            val py0 = panelY.toDouble()
            val px1 = px0 + panelW
            val py1 = py0 + panelH
            val ix = minOf(px1, bx1) - maxOf(px0, bx0)
            val iy = minOf(py1, by1) - maxOf(py0, by0)
            if (ix <= 0 || iy <= 0) return false
            val ratio = (ix * iy) / (panelW.toDouble() * panelH)
            return ratio >= OCCLUSION_AREA_RATIO
        }

        /** 遮挡判定的面积占比阈值（相交/面板 ≥1/4 才算挡；见 [panelOccludesBoard] 口径注释） */
        const val OCCLUSION_AREA_RATIO = 0.25
    }
}
