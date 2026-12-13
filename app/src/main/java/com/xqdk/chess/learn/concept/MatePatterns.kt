package com.xqdk.chess.learn.concept

import com.xqdk.chess.gamelogic.Board
import com.xqdk.chess.gamelogic.Piece
import com.xqdk.chess.gamelogic.Position

/**
 * 招式棋形判定（2026-11-23 招式命名层，马类四形先行）：几何命名型状态概念——
 * 判定 100% 确定（纯几何），句式同"捉双成立"族（命名事实，不定价不归因）。
 *
 * 【快照零改动纪律】本文件为产品侧扩展件，不进研究仓快照 ConceptRules；
 * 几何定义以象棋术语公认语义在本仓坐标系（x 0-8 列 / y 0-9 行，红底线 y9）
 * 推导（学皮卡鱼"马类棋形"语义，不抄其坐标常量）。四形（对黑方宫城口径，
 * 打红方 = y 镜像 9−y）：
 * - **挂角马**：马在宫城角点且正在将军——角点 (3,0)/(5,0)/(3,2)/(5,2)，
 *   马跳宫内将位将军（术语"挂角"）
 * - **卧槽马**：马在宫侧卧槽位 (2,2)/(6,2)——跳宫心/宫角可达的将军位，
 *   纯位置命名（马腿是否通不影响命名——卧的是"槽"位）
 * - **钓鱼马**：马在宫侧底线位 (2,1)/(6,1) 且攻击 ≥2 个宫内目标（勒将门双攻）
 * - **宫心马**：马占宫心 (4,1)
 *
 * 杀法棋形第二批（2026-11-29，炮形将军命名）：判据外命名事实路径（同马类四形
 * 纪律——研究侧对杀法棋形判"不设独立判据"（Q-15 马后炮=炮瞄将≡将军逻辑空缺/
 * Q-16 天地炮重炮将=已判域组合），本层**零量级主张**，命名句同"捉双成立"族）：
 * - **马后炮**：炮将军且炮将之间恰一架、架为己方马（将—马—炮序，马作架）
 * - **重炮**：炮将军且恰一架、架为己方另一炮（前炮作架后炮将军）
 * - **闷宫**：炮将军且恰一架、架为**对方士**（对方士作架将军——宽松口径：
 *   是否成杀由对局终局判定另行呈现，本句不作杀势主张）
 */
object MatePatterns {

    /** 棋形种类（[PhraseTemplates.patternEstablished] 命名句一一对应） */
    enum class Pattern { CORNER, ELBOW, FISHING, PALACE, CANNON_HORSE, DOUBLE_CANNON, SMOTHERED }

    /** y 镜像：形位坐标以对黑方宫城书写（宫 y0-2），打红方宫（y7-9）= 9−y */
    private fun mir(y: Int, oppRed: Boolean): Int = if (oppRed) 9 - y else y

    /** 对方宫城角点（挂角位） */
    private fun cornerSpots(oppRed: Boolean): List<Position> = listOf(
        Position(3, mir(0, oppRed)), Position(5, mir(0, oppRed)),
        Position(3, mir(2, oppRed)), Position(5, mir(2, oppRed)),
    )

    /** 宫侧卧槽位 */
    private fun elbowSpots(oppRed: Boolean): List<Position> = listOf(
        Position(2, mir(2, oppRed)), Position(6, mir(2, oppRed)),
    )

    /** 宫侧底线位（钓鱼位） */
    private fun fishingSpots(oppRed: Boolean): List<Position> = listOf(
        Position(2, mir(1, oppRed)), Position(6, mir(1, oppRed)),
    )

    /** 宫心位 */
    private fun palaceSpot(oppRed: Boolean): Position = Position(4, mir(1, oppRed))

    /** pos 是否我方马（色随 myRed） */
    private fun isMyHorseAt(b: Board, pos: Position, myRed: Boolean): Boolean {
        val p = b.getPieceByPosition(pos.x, pos.y)
        return Piece.isValid(p) && Piece.isRed(p) == myRed &&
            (p == Piece.WMA || p == Piece.BMA)
    }

    /** 单点棋形判定：pos 处我方马成何种形（null=非马或不成形）。四形位置互斥：
     *  角点/卧槽/钓鱼/宫心坐标集两两不相交。挂角要求将军成立（对方被照将），
     *  钓鱼要求宫内双攻，卧槽/宫心纯位置 */
    fun at(b: Board, pos: Position, myRed: Boolean): Pattern? {
        if (!isMyHorseAt(b, pos, myRed)) return null
        val oppRed = !myRed
        val at = { spot: Position -> spot.x == pos.x && spot.y == pos.y }
        return when {
            cornerSpots(oppRed).any(at) && ConceptRules.inCheck(b, oppRed) -> Pattern.CORNER
            fishingSpots(oppRed).any(at) &&
                fishingAttackCount(b, pos, oppRed) >= 2 -> Pattern.FISHING
            elbowSpots(oppRed).any(at) -> Pattern.ELBOW
            at(palaceSpot(oppRed)) -> Pattern.PALACE
            else -> null
        }
    }

    /** 钓鱼马双攻计数：该马的攻击目标中落在对方宫城内的数量（勒将门） */
    private fun fishingAttackCount(b: Board, pos: Position, oppRed: Boolean): Int {
        val minY = mir(0, oppRed)
        val maxY = mir(2, oppRed)
        return ConceptRules.attackTargets(b, pos.x, pos.y).count { t ->
            t.x in 3..5 && t.y in minY..maxY
        }
    }

    /**
     * 炮形将军命名集合（2026-11-29 第二批，全局扫描——差量对照用）：
     * 走后新增 = checkForms(after) − checkForms(before)。消费点为
     * ConceptDiff.establishedTactics（妙手句）与 LearnGameController.threatPhrase
     * 将军分支（威胁句专名变体）——集合差量同时覆盖"摆炮成形"与"跳马作架成形"
     * 两种形成路径（空头炮块同款先例，不绑定落点子身份）。
     * 命名=架位几何事实（炮将同线恰一架，炮打将=将军本身成立），预置对方被
     * 将军 gate 与快照 is_attacked 口径一致性校验；其余架位（普通己/对方子）
     * =无名将军，零屏=空头炮域（位置形态族，非将军），多屏=不将军。
     */
    fun checkForms(b: Board, myRed: Boolean): Set<Pattern> {
        val out = HashSet<Pattern>()
        if (!ConceptRules.inCheck(b, !myRed)) return out
        val kingPiece = if (myRed) Piece.BJIANG else Piece.WSHUAI
        var kingX = -1
        var kingY = -1
        for (y in 0..9) for (x in 0..8) {
            if (b.getPieceByPosition(x, y) == kingPiece) { kingX = x; kingY = y }
        }
        if (kingX < 0) return out
        for (y in 0..9) for (x in 0..8) {
            val p = b.getPieceByPosition(x, y)
            if (!Piece.isValid(p) || Piece.isRed(p) != myRed) continue
            if (p != Piece.WPAO && p != Piece.BPAO) continue
            cannonCheckForm(b, x, y, kingX, kingY, myRed)?.let { out.add(it) }
        }
        return out
    }

    /** 单炮命名判定：炮与对方将同线且恰一架，按架位分类（null=无名将军/不将军） */
    private fun cannonCheckForm(
        b: Board, px: Int, py: Int, kx: Int, ky: Int, myRed: Boolean,
    ): Pattern? {
        if (px != kx && py != ky) return null
        val vertical = px == kx
        val lo = (if (vertical) minOf(py, ky) else minOf(px, kx)) + 1
        val hi = (if (vertical) maxOf(py, ky) else maxOf(px, kx)) - 1
        var screen: Position? = null
        for (m in lo..hi) {
            val sx = if (vertical) px else m
            val sy = if (vertical) m else py
            if (b.getPieceByPosition(sx, sy) != Piece.EMPTY) {
                if (screen != null) return null // 多屏=不将军
                screen = Position(sx, sy)
            }
        }
        val s = screen ?: return null // 零屏=打不到将（空头炮域，非将军）
        val sp = b.getPieceByPosition(s.x, s.y)
        if (!Piece.isValid(sp)) return null
        return when {
            Piece.isRed(sp) == myRed && (sp == Piece.WMA || sp == Piece.BMA) -> Pattern.CANNON_HORSE
            Piece.isRed(sp) == myRed && (sp == Piece.WPAO || sp == Piece.BPAO) -> Pattern.DOUBLE_CANNON
            Piece.isRed(sp) != myRed && (sp == Piece.WSHI || sp == Piece.BSHI) -> Pattern.SMOTHERED
            else -> null
        }
    }
}
