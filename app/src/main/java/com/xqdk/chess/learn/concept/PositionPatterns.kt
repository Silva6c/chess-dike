package com.xqdk.chess.learn.concept

import com.xqdk.chess.gamelogic.Board
import com.xqdk.chess.gamelogic.Piece
import com.xqdk.chess.gamelogic.Position

/**
 * 位置形态族判定（2026-11-28 研究仓 J-Q/S/G/F 系列授权消费）：纯几何位置状态
 * 概念——研究侧判据均为形态"在场 vs 撤除"的差量定价（随机池构造域），产品侧
 * 只消费**状态级识别句**（在场与否），量级数字不上屏（只入产品文档，映射表
 * "量级描述可入产品文档"授权）。
 *
 * 【快照零改动纪律】本文件为产品侧扩展件，不进研究仓快照 ConceptRules；
 * 几何定义按映射表判据构造域在本仓坐标系推导（x 0-8 列 / y 0-9 行，红底线 y9；
 * 黑方视角 y 镜像 9−y，左右对称概念不镜像 x）。
 * 【措辞三重校验（映射表 2026-11-25 制度）】句式只述"位置状态在场"：
 * - 负担向：边马（J-Q5 +58.3）/高将（J-Q10 +61.6）/窝心车（J-Q12 +48.5）/
 *   窝心马（2026-11-29 J-Q19 拍板消费，+35.9 系帅位两层混合档——量级分层只入
 *   文档：帅正压 ≈1/2 兵 / 帅偏翼 ≈1/5 兵）/沉底炮（J-S1 +13.9）——「亏在 X」
 *   因果归因句维持禁用（归因句仅悬挂族）、跨子种对比措辞禁用（K-24）
 * - 资产向：空头炮（J-Q7 +33.9——定价机制=**将门暴露几何**非"瞄准"语义，
 *   句式不与炮瞄等效句混淆）/过河兵（J-G1 +34.7）——资产向不加"妙手"修辞
 *   （量级档位承载，防跳变修辞）
 * - 士位族：花心士（J-F1 +18.2——**状态句不带极性**，"弱点"方向句禁用）/
 *   羊角士（J-Q9 +13.5 边缘资产）
 * - 过河族扩展：兵进对方宫区附加"深入九宫"（J-Q2 条件=宫内列 x∈{3,4,5}，
 *   跳变修辞禁用——"保持过河量级"的列位条件措辞）
 * 【等效披露不设句】士位高低（J-Q17 等效）/窝心炮（J-Q8 等效）引擎不定价
 * ——无状态可报，不上屏（防"受困/弱点"错误暗示），只入产品文档。
 */
object PositionPatterns {

    /** 形态种类（[PhraseTemplates.positionPattern] 句式一一对应） */
    enum class Pattern {
        HORSE_EDGE,      // 边马（马在边线）
        KING_FORWARD,    // 高将（帅/将离开底线行）
        ZERO_SCREEN,     // 空头炮（我方炮与对方将零屏同线）
        ROOK_CENTER,     // 窝心车（车占己方宫心）
        ADVISOR_CENTER,  // 花心士（士居宫心）
        GOAT_ADVISORS,   // 羊角士（双士前角编队）
        CANNON_BOTTOM,   // 沉底炮（炮抵对方底线）
        PAWN_CROSSED,    // 过河兵
        PAWN_PALACE,     // 兵深入九宫（宫区宫内列）
        HORSE_CENTER,    // 窝心马（马占己方宫心——J-Q19 拍板消费）
    }

    /** y 镜像：几何以红方书写（宫 y7-9 / 黑宫 y0-2），我方执黑时 9−y */
    private fun mir(y: Int, myRed: Boolean): Int = if (myRed) y else 9 - y

    private fun isMy(b: Board, x: Int, y: Int, myRed: Boolean): Boolean {
        val p = b.getPieceByPosition(x, y)
        return Piece.isValid(p) && Piece.isRed(p) == myRed
    }

    /**
     * 我方当前在场的位置形态集合（全局扫描——差量对照用）：
     * 走后新增 = activePatterns(after) − activePatterns(before)。
     * 形态判定为纯几何（空头炮不判将军——零屏炮将同线本身打不到将，合法局面）；
     * 羊角士要求双士同时在前角（编队语义，缺一不成形）。
     */
    fun activePatterns(b: Board, myRed: Boolean): Set<Pattern> {
        val out = HashSet<Pattern>()
        var hasGoatLeft = false
        var hasGoatRight = false
        for (y in 0..9) for (x in 0..8) {
            val p = b.getPieceByPosition(x, y)
            if (!Piece.isValid(p) || Piece.isRed(p) != myRed) continue
            when (p) {
                Piece.WMA, Piece.BMA -> {
                    if (x == 0 || x == 8) out.add(Pattern.HORSE_EDGE)
                    // 窝心马（2026-11-29 J-Q19 拍板消费）：马占己方宫心（红 y8 /
                    // 黑 y1）——同窝心车几何（宫心占位），状态句纯状态不带极性
                    if (x == 4 && y == mir(8, myRed)) out.add(Pattern.HORSE_CENTER)
                }
                Piece.WSHUAI, Piece.BJIANG -> {
                    // 高将：离开己方底线行（红底线 y9 / 黑底线 y0，判据底/中宫/高三档
                    // 前两档均高于底——统一"非底线行"判定）
                    if (y != mir(9, myRed)) out.add(Pattern.KING_FORWARD)
                }
                Piece.WJU, Piece.BJU ->
                    if (x == 4 && y == mir(8, myRed)) out.add(Pattern.ROOK_CENTER)
                Piece.WSHI, Piece.BSHI -> {
                    if (x == 4 && y == mir(8, myRed)) out.add(Pattern.ADVISOR_CENTER)
                    if (x == 3 && y == mir(7, myRed)) hasGoatLeft = true
                    if (x == 5 && y == mir(7, myRed)) hasGoatRight = true
                }
                Piece.WPAO, Piece.BPAO -> {
                    if (y == mir(0, myRed)) out.add(Pattern.CANNON_BOTTOM)
                    if (zeroScreen(b, x, y, myRed)) out.add(Pattern.ZERO_SCREEN)
                }
                Piece.WBING, Piece.BZU -> {
                    // 过河=离开己方半场：红兵 y≤4（仓库惯例，J-G1 勘误同口径）/
                    // 黑卒 y≥5（河界在 y4/y5 之间，方向随执方翻转）
                    val crossed = if (myRed) y <= 4 else y >= 5
                    if (crossed) {
                        out.add(Pattern.PAWN_CROSSED)
                        // 深入九宫=进对方宫区宫内列（红 y≤2 / 黑 y≥7 且 x∈{3,4,5}，
                        // J-Q2 列位条件——跳变修辞禁用，句式只述"深入"）
                        val inPalace = if (myRed) y <= 2 else y >= 7
                        if (inPalace && x in 3..5) out.add(Pattern.PAWN_PALACE)
                    }
                }
            }
        }
        if (hasGoatLeft && hasGoatRight) out.add(Pattern.GOAT_ADVISORS)
        return out
    }

    /** 空头炮：炮与对方将同列且之间零棋子（零屏——将门暴露几何，非将军非"瞄准"） */
    private fun zeroScreen(b: Board, px: Int, py: Int, myRed: Boolean): Boolean {
        val kingPiece = if (myRed) Piece.BJIANG else Piece.WSHUAI
        for (ky in 0..9) {
            if (b.getPieceByPosition(px, ky) != kingPiece) continue
            // 同列确认（x 相同），线段 py..ky 之间（不含两端）须全空
            if (ky == py) continue
            val lo = minOf(py, ky) + 1
            val hi = maxOf(py, ky) - 1
            for (m in lo..hi) {
                if (b.getPieceByPosition(px, m) != Piece.EMPTY) return false
            }
            return true
        }
        return false
    }
}
