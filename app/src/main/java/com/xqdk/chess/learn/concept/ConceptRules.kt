package com.xqdk.chess.learn.concept

import com.xqdk.chess.gamelogic.Board
import com.xqdk.chess.gamelogic.Move
import com.xqdk.chess.gamelogic.Piece
import com.xqdk.chess.gamelogic.Position
import com.xqdk.chess.gamelogic.Rule

/**
 * 棋规概念标注器（2026-11-12 学术转向产出）：用 GPL 同源棋规引擎（gamelogic/Rule）
 * 为盘面生成**人类概念的地面真值标签**。
 *
 * 【快照溯源（单向消费纪律，2026-11-19 E2 迁回）】本文件为研究仓 xiangqi-xai
 * （D:\AI-works\xiangqi-xai）annotator/src/main/java/com/xiangqixai/annotator/
 * ConceptRules.kt 的版本快照：源 commit 18c16bb（2026-11-18，gradlew test 110 例
 * 全绿），仅改包名/导入并补本头注，正文与研究仓逐行一致。方法演进唯一主仓在
 * 研究仓，产品仓消费新版需重新快照并重跑锚点测试（docs/研究-可解释性指导-设计.md
 * §6.1）。产品侧挂接见 ConceptDiff（差量口径）与 PhraseTemplates（文案模板）。
 *
 * 【学术定位】NNUE 概念探针（立项书 L3）需要"概念是否存在"的监督信号——
 * 国际象棋侧 AlphaZero 探针（PNAS 2022）靠人工标注/引擎辅助，**象棋侧零工作**；
 * 本类用纯规则检测（无需引擎评估、纯 JVM 零依赖）批量生成标签，是探针数据
 * 管线的地面真值生成器（详见 chess-dike 仓 docs/研究-遮蔽归因与概念探针.md（研究底稿，本机文件） Part B）。
 * 【产品边界】这是研究工具：标签未来可用于教学素材库，但**不构成任何着法
 * 建议**（只描述盘面概念状态，不预测着法），全离线。
 *
 * 【攻击语义】attackTargets 基于 Rule.PossibleToPositions（含送将过滤）——
 * "吃了目标后己方送将"的吃法不算攻击（极罕见，教学语义反而自然：送将的
 * "攻击"确实不是威胁）。研究文档记录此口径。
 */
object ConceptRules {

    /** 教学粗价值表（研究锚点用，非引擎真值）：将万倍计避免与将杀混淆语义 */
    fun pieceValue(piece: Int): Int = when (piece) {
        Piece.WSHUAI, Piece.BJIANG -> 10000
        Piece.WJU, Piece.BJU -> 900
        Piece.WPAO, Piece.BPAO -> 450
        Piece.WMA, Piece.BMA -> 400
        Piece.WXIANG, Piece.BXIANG, Piece.WSHI, Piece.BSHI -> 200
        Piece.WBING, Piece.BZU -> 100
        else -> 0
    }

    /** 捉双目标阈值：车/炮/马/将（士象兵不计入"捉双"目标——教学保守定义） */
    private fun isForkTarget(piece: Int): Boolean =
        pieceValue(piece) >= pieceValue(Piece.WMA)

    /** (x,y) 处子的攻击目标（合法吃子着法的终点；空格不算攻击目标） */
    fun attackTargets(board: Board, x: Int, y: Int): List<Position> {
        val p = board.getPieceByPosition(x, y)
        if (!Piece.isValid(p)) return emptyList()
        val red = Piece.isRed(p)
        return Rule.PossibleToPositions(p, x, y, board).filter { to ->
            val t = board.getPieceByPosition(to.x, to.y)
            Piece.isValid(t) && Piece.isRed(t) != red
        }
    }

    /** 某方是否正被将军 */
    fun inCheck(board: Board, redSide: Boolean): Boolean {
        val king = if (redSide) Piece.WSHUAI else Piece.BJIANG
        val pos = Rule.findJiangShuaiPos(king, board) ?: return false
        return Rule.isJiangShuaiInDanger(king, pos, board)
    }

    /**
     * 车牵制（第一版只做直线车牵制，炮牵制记 TODO 见研究文档）：
     * 攻击车 R 与对方子 M 共线且中间无子，M 之后同线还有对方子 K，
     * 且 K 为将（绝对牵制：M 动开即被将杀）或价值高于 M（相对牵制）→ M 被牵制。
     * @param byRed true = 红方发动的牵制（返回被牵制的黑子）
     */
    fun pinnedPieces(board: Board, byRed: Boolean): List<Position> {
        val result = mutableListOf<Position>()
        for (y in 0..9) for (x in 0..8) {
            val p = board.getPieceByPosition(x, y)
            if (p != Piece.WJU && p != Piece.BJU) continue
            if (Piece.isRed(p) != byRed) continue
            // 四方向直线扫描：第一个对方子 M、第二个对方子 K
            for (d in arrayOf(intArrayOf(1, 0), intArrayOf(-1, 0), intArrayOf(0, 1), intArrayOf(0, -1))) {
                var mx = x + d[0]; var my = y + d[1]
                var m: Position? = null
                var k: Position? = null
                while (mx in 0..8 && my in 0..9) {
                    val q = board.getPieceByPosition(mx, my)
                    if (Piece.isValid(q)) {
                        if (Piece.isRed(q) == byRed) break // 己方子阻断
                        if (m == null) m = Position(mx, my)
                        else { k = Position(mx, my); break }
                    }
                    mx += d[0]; my += d[1]
                }
                val mm = m ?: continue
                val kk = k ?: continue
                val pieceM = board.getPieceByPosition(mm.x, mm.y)
                val pieceK = board.getPieceByPosition(kk.x, kk.y)
                val isKing = pieceK == Piece.WSHUAI || pieceK == Piece.BJIANG
                if (isKing || pieceValue(pieceK) > pieceValue(pieceM)) {
                    result.add(mm)
                }
            }
        }
        // 去重按坐标对（Position 覆写 equals 而无 hashCode——distinct() 的
        // identity 哈希会击跑去重，双车同牵一子时重复计数；2026-11-15 修正）
        return result.distinctBy { it.x to it.y }
    }

    /**
     * 捉双：返回 (着法, 攻击目标列表)——该着走完后，行棋子同时攻击 ≥2 个
     * 高价值对方子（车/炮/马/将）。枚举某方全部合法着法逐一检验。
     */
    fun forkMoves(board: Board, redSide: Boolean): List<Pair<Move, List<Position>>> {
        val result = mutableListOf<Pair<Move, List<Position>>>()
        for (y in 0..9) for (x in 0..8) {
            val p = board.getPieceByPosition(x, y)
            if (!Piece.isValid(p) || Piece.isRed(p) != redSide) continue
            for (to in Rule.PossibleToPositions(p, x, y, board)) {
                val scratch = Board(board)
                val moved = scratch.getPieceByPosition(x, y)
                scratch.setPieceByPosition(x, y, Piece.EMPTY)
                scratch.setPieceByPosition(to.x, to.y, moved)
                val targets = attackTargets(scratch, to.x, to.y).filter {
                    isForkTarget(scratch.getPieceByPosition(it.x, it.y))
                }
                if (targets.size >= 2) {
                    result.add(Move(Position(x, y), to, board) to targets)
                }
            }
        }
        return result
    }

    /** 困子：合法着法为空的我方子（窝心马/堵死车——注意底线卒只能平移的语义自动成立） */
    fun trappedPieces(board: Board, redSide: Boolean): List<Position> {
        val result = mutableListOf<Position>()
        for (y in 0..9) for (x in 0..8) {
            val p = board.getPieceByPosition(x, y)
            if (!Piece.isValid(p) || Piece.isRed(p) != redSide) continue
            if (p == Piece.WSHUAI || p == Piece.BJIANG) continue // 将帅的"无着"是终局判定，非困子
            if (Rule.PossibleToPositions(p, x, y, board).isEmpty()) {
                result.add(Position(x, y))
            }
        }
        return result
    }

    // ---- 概念特征扩展（2026-11-15 C 档：炮架/马腿/将军压力——可执行函数 口径，
    // 与 scripts/concepts.py 的 Python 复现构成"复现门槛"配对，语义逐条对齐） ----

    /** 马 8 跳点方向与腿位（与 Rule.MA_DX/MA_LEG_DX 同值：跳 (±1,±2) 腿=(0,±1)，跳 (±2,±1) 腿=(±1,0)） */
    private val MA_JUMP = arrayOf(
        intArrayOf(1, 2, 0, 1), intArrayOf(1, -2, 0, -1), intArrayOf(-1, 2, 0, 1), intArrayOf(-1, -2, 0, -1),
        intArrayOf(2, 1, 1, 0), intArrayOf(2, -1, 1, 0), intArrayOf(-2, 1, -1, 0), intArrayOf(-2, -1, -1, 0),
    )

    /** 四方向（与 Rule.KING_DX/DY 同值序：上/下/右/左） */
    private val DIRS = arrayOf(intArrayOf(0, 1), intArrayOf(0, -1), intArrayOf(1, 0), intArrayOf(-1, 0))

    /**
     * 炮架计数（pov 方视角）：Σ每门己方炮 Σ4方向 1[沿方向第一个子存在]。
     * 架=第一阻挡子，无论敌我（炮架概念的纯结构口径）。
     */
    fun cannonScreens(board: Board, redSide: Boolean): Int {
        val pao = if (redSide) Piece.WPAO else Piece.BPAO
        var n = 0
        for (y in 0..9) for (x in 0..8) {
            if (board.getPieceByPosition(x, y) != pao) continue
            for (d in DIRS) {
                var cx = x + d[0]; var cy = y + d[1]
                while (cx in 0..8 && cy in 0..9) {
                    if (board.getPieceByPosition(cx, cy) != Piece.EMPTY) { n++; break }
                    cx += d[0]; cy += d[1]
                }
            }
        }
        return n
    }

    /**
     * 载弹炮几何计数（pov 方视角）：Σ炮 Σ方向 1[第一子存在（架）且隔架后第一个子为对方子]。
     * 纯几何威胁（不带送将过滤——与 Rule.PossibleToPositions 的合法吃法口径区分，
     * 后者由 cannonCaptures 承担）。
     */
    fun loadedCannons(board: Board, redSide: Boolean): Int {
        val pao = if (redSide) Piece.WPAO else Piece.BPAO
        var n = 0
        for (y in 0..9) for (x in 0..8) {
            if (board.getPieceByPosition(x, y) != pao) continue
            for (d in DIRS) {
                val dx = d[0]; val dy = d[1]
                var cx = x + dx; var cy = y + dy
                // 第一子（架）
                while (cx in 0..8 && cy in 0..9 && board.getPieceByPosition(cx, cy) == Piece.EMPTY) { cx += dx; cy += dy }
                if (cx !in 0..8 || cy !in 0..9) continue
                cx += dx; cy += dy
                // 第二子（目标）
                while (cx in 0..8 && cy in 0..9 && board.getPieceByPosition(cx, cy) == Piece.EMPTY) { cx += dx; cy += dy }
                if (cx !in 0..8 || cy !in 0..9) continue
                val t = board.getPieceByPosition(cx, cy)
                if (Piece.isRed(t) != redSide) n++
            }
        }
        return n
    }

    /** 马腿阻塞计数（pov 方视角）：Σ己方马 Σ8跳点 1[跳点界内且腿位有子]。纯几何占位口径。 */
    fun horseLegsBlocked(board: Board, redSide: Boolean): Int {
        val ma = if (redSide) Piece.WMA else Piece.BMA
        var n = 0
        for (y in 0..9) for (x in 0..8) {
            if (board.getPieceByPosition(x, y) != ma) continue
            for (j in MA_JUMP) {
                val tx = x + j[0]; val ty = y + j[1]
                if (tx !in 0..8 || ty !in 0..9) continue
                if (board.getPieceByPosition(x + j[2], y + j[3]) != Piece.EMPTY) n++
            }
        }
        return n
    }

    /**
     * 攻击对方将的己方子数（将军压力的"瞄准"口径）。替身法：对方将临时换成对方车
     * （同为占格敌子，炮架/马腿/直线几何不变），数 attackTargets 命中替身格的己方子
     * （含送将过滤口径=吃替身后己方送将的"攻击"不计，同攻击语义头注）。
     */
    fun attackersOnKing(board: Board, redSide: Boolean): Int {
        val enemyKing = if (redSide) Piece.BJIANG else Piece.WSHUAI
        val kp = Rule.findJiangShuaiPos(enemyKing, board) ?: return 0
        val decoy = if (redSide) Piece.BJU else Piece.WJU
        val scratch = Board(board)
        scratch.setPieceByPosition(kp, decoy)
        var n = 0
        for (y in 0..9) for (x in 0..8) {
            if (x == kp.x && y == kp.y) continue
            val p = scratch.getPieceByPosition(x, y)
            if (!Piece.isValid(p) || Piece.isRed(p) != redSide) continue
            if (p == Piece.WSHUAI || p == Piece.BJIANG) continue // 己方将不参与（合法局面照面恒 0）
            if (attackTargets(scratch, x, y).any { it.x == kp.x && it.y == kp.y }) n++
        }
        return n
    }

    // ==== M8 悬挂口径（2026-11-15 升格；scripts/concepts.py pseudo_attack_squares /
    // hanging_values 同构，复现门槛覆盖；与 Rule 攻击语义刻意不同——伪攻击不管
    // 落点占据者颜色、无送将过滤、无照面） ====

    /** 区域表（Python AREA 表逐值同构的解析式）：越界=0 */
    private fun areaAt(x: Int, y: Int): Int = when {
        x < 0 || x > 8 || y < 0 || y > 9 -> 0
        y < 3 -> if (x in 3..5) 2 else 1
        y < 5 -> 1
        y < 7 -> 3
        else -> if (x in 3..5) 4 else 3
    }

    /** 伪攻击集：不管落点占据者颜色（车/炮射线首/次占据格、马腿检查、
     *  兵前+过河横、宫/相位格） */
    fun pseudoAttackSquares(board: Board, x: Int, y: Int): List<Position> {
        val p = board.getPieceByPosition(x, y)
        if (!Piece.isValid(p)) return emptyList()
        val red = Piece.isRed(p)
        val out = mutableListOf<Position>()
        val palace = if (red) 4 else 2
        val lo = if (red) 3 else 1
        val cross = listOf(0 to 1, 0 to -1, 1 to 0, -1 to 0)
        when (p) {
            Piece.WSHUAI, Piece.BJIANG -> for ((dx, dy) in cross) {
                val tx = x + dx; val ty = y + dy
                if (areaAt(tx, ty) == palace) out.add(Position(tx, ty))
            }
            Piece.WSHI, Piece.BSHI -> for ((dx, dy) in listOf(1 to 1, 1 to -1, -1 to 1, -1 to -1)) {
                val tx = x + dx; val ty = y + dy
                if (areaAt(tx, ty) == palace) out.add(Position(tx, ty))
            }
            Piece.WXIANG, Piece.BXIANG -> for ((dx, dy) in listOf(2 to 2, 2 to -2, -2 to 2, -2 to -2)) {
                val tx = x + dx; val ty = y + dy
                val a = areaAt(tx, ty)
                if (a != 0 && a in lo..lo + 1 &&
                    board.getPieceByPosition(x + dx / 2, y + dy / 2) == Piece.EMPTY) {
                    out.add(Position(tx, ty))
                }
            }
            Piece.WMA, Piece.BMA -> {
                val dxs = intArrayOf(1, 1, -1, -1, 2, 2, -2, -2)
                val dys = intArrayOf(2, -2, 2, -2, 1, -1, 1, -1)
                val lxs = intArrayOf(0, 0, 0, 0, 1, 1, -1, -1)
                val lys = intArrayOf(1, -1, 1, -1, 0, 0, 0, 0)
                for (i in dxs.indices) {
                    val tx = x + dxs[i]; val ty = y + dys[i]
                    if (areaAt(tx, ty) != 0 &&
                        board.getPieceByPosition(x + lxs[i], y + lys[i]) == Piece.EMPTY) {
                        out.add(Position(tx, ty))
                    }
                }
            }
            Piece.WJU, Piece.BJU -> for ((dx, dy) in cross) {
                var cx = x + dx; var cy = y + dy
                while (cx in 0..8 && cy in 0..9) {
                    out.add(Position(cx, cy))
                    if (board.getPieceByPosition(cx, cy) != Piece.EMPTY) break
                    cx += dx; cy += dy
                }
            }
            Piece.WPAO, Piece.BPAO -> for ((dx, dy) in cross) {
                var cx = x + dx; var cy = y + dy
                var screened = false
                while (cx in 0..8 && cy in 0..9) {
                    if (screened) {
                        if (board.getPieceByPosition(cx, cy) != Piece.EMPTY) {
                            out.add(Position(cx, cy))
                            break
                        }
                    } else if (board.getPieceByPosition(cx, cy) != Piece.EMPTY) screened = true
                    cx += dx; cy += dy
                }
            }
            else -> {
                val fwd = if (red) -1 else 1
                if (areaAt(x, y + fwd) != 0) out.add(Position(x, y + fwd))
                val crossed = if (red) y <= 4 else y >= 5
                if (crossed) for (dx in intArrayOf(-1, 1)) {
                    if (areaAt(x + dx, y) != 0) out.add(Position(x + dx, y))
                }
            }
        }
        return out
    }

    /** 悬挂子价值和（悬挂=被敌伪攻击≥1 且己方伪防守=0）：返回 (红, 黑) */
    fun hangingValues(board: Board): Pair<Int, Int> {
        val atk = HashMap<Pair<Int, Int>, Int>()
        val dfd = HashMap<Pair<Int, Int>, Int>()
        for (y in 0..9) for (x in 0..8) {
            val p = board.getPieceByPosition(x, y)
            if (!Piece.isValid(p)) continue
            val red = Piece.isRed(p)
            for (t in pseudoAttackSquares(board, x, y)) {
                val occ = board.getPieceByPosition(t.x, t.y)
                if (!Piece.isValid(occ)) continue
                val key = t.x to t.y
                if (Piece.isRed(occ) != red) atk[key] = (atk[key] ?: 0) + 1
                else dfd[key] = (dfd[key] ?: 0) + 1
            }
        }
        var vr = 0
        var vb = 0
        for (y in 0..9) for (x in 0..8) {
            val p = board.getPieceByPosition(x, y)
            if (!Piece.isValid(p)) continue
            val key = x to y
            if ((atk[key] ?: 0) >= 1 && (dfd[key] ?: 0) == 0) {
                if (Piece.isRed(p)) vr += pieceValue(p) else vb += pieceValue(p)
            }
        }
        return vr to vb
    }
}
