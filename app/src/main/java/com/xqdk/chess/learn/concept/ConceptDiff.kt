package com.xqdk.chess.learn.concept

import com.xqdk.chess.gamelogic.Board
import com.xqdk.chess.gamelogic.Piece
import com.xqdk.chess.gamelogic.Position

/**
 * 概念差量计算（E2 可解释性指导）：P（走前）→ P′（走后对方行棋）双局面各跑一次
 * 概念标注，**差量（新增/恶化才报）**即纠正态"走后状态"文案素材。
 *
 * 【白名单口径（红队约束，docs/研究-可解释性指导-设计.md §4.2）】
 * - 事实级：悬挂新增（M8 伪攻击口径，"无根"）
 * - 状态级：困子新增 / 车牵制新增 / 载弹炮瞄准新增 / 马腿新增（只述状态，禁定量禁因果）
 * - 禁用级概念（将军压力 attackersOnKing 等）不产出：其"真实单步着法差量"结论被
 *   研究仓判据 C2/C3/C4/C10 否证或无判据（correlational 显著 ≠ interventional
 *   可测）——本类结构上不调用它们，PhraseTemplates 也无对应模板
 * 【实现纪律】全部基于迁移快照 ConceptRules 的公开口径组装，不重定义攻击语义；
 * 逐马蹩腿表与研究仓 ConceptRules.MA_JUMP 同值（产品仓 Rule.MA_DX/MA_LEG_* 为
 * private 故本地对齐并注明）。
 */
object ConceptDiff {

    /** 单条概念提示（isFact=事实级优先展示；text 为模板成品短句） */
    data class Note(
        val isFact: Boolean,
        val text: String,
    )

    /**
     * 马跳点与腿位偏移（与研究仓 ConceptRules.MA_JUMP 同值：跳 (±1,±2) 腿=(0,±1)，
     * 跳 (±2,±1) 腿=(±1,0)；同值声明见研究仓"与 Rule.MA_DX/MA_LEG_DX 同值"注释）
     */
    private val MA_JUMP = arrayOf(
        intArrayOf(1, 2, 0, 1), intArrayOf(1, -2, 0, -1), intArrayOf(-1, 2, 0, 1), intArrayOf(-1, -2, 0, -1),
        intArrayOf(2, 1, 1, 0), intArrayOf(2, -1, 1, 0), intArrayOf(-2, 1, -1, 0), intArrayOf(-2, -1, -1, 0),
    )

    /** 最多提示条数（防文字墙；事实级优先、同文去重后截断） */
    private const val MAX_NOTES = 3

    /**
     * P→P′ 概念差量（我方视角）。只报"走后新增/恶化"：P′ 有而 P 无（或同位
     * 恶化）的概念状态。空列表=没有值得提示的新增状态（指导行隐藏，分值行已有
     * 实测损失分，不重复刷屏）。
     */
    fun diff(before: Board, after: Board, myRed: Boolean): List<Note> {
        val notes = mutableListOf<Note>()

        // 事实级：我方悬挂子新增
        val hangBefore = hangingSquares(before, myRed)
        for (pos in hangingSquares(after, myRed)) {
            if (pos !in hangBefore) {
                notes.add(Note(true, PhraseTemplates.hanging(pieceName(after, pos.first, pos.second))))
            }
        }

        // 状态级：困子新增
        val trappedBefore = trappedSquares(before, myRed)
        for (pos in trappedSquares(after, myRed)) {
            if (pos !in trappedBefore) {
                notes.add(Note(false, PhraseTemplates.trapped(pieceName(after, pos.first, pos.second))))
            }
        }

        // 状态级：车牵制新增（对方发动 → 牵制我方子；快照口径=车直线牵制）
        val pinnedBefore = pinnedSquares(before, myRed)
        for (pos in pinnedSquares(after, myRed)) {
            if (pos !in pinnedBefore) {
                notes.add(Note(false, PhraseTemplates.pinned(pieceName(after, pos.first, pos.second))))
            }
        }

        // 状态级：对方载弹炮瞄准我方子新增（炮伪攻击=架后第一占据格，同 loadedCannons 口径）
        val aimedBefore = cannonAimedSquares(before, myRed)
        for (pos in cannonAimedSquares(after, myRed)) {
            if (pos !in aimedBefore) {
                notes.add(Note(false, PhraseTemplates.cannonAimed(pieceName(after, pos.first, pos.second))))
            }
        }

        // 状态级：马腿新增（逐马比较蹩腿数：P 走前同位无马按 0 起算——新落点的马从零计）
        for (pos in horseSquares(after, myRed)) {
            val afterBlocked = blockedLegs(after, pos)
            val beforeBlocked = if (isHorse(before, pos, myRed)) blockedLegs(before, pos) else 0
            if (afterBlocked > beforeBlocked) {
                notes.add(Note(false, PhraseTemplates.horseLeg(pieceName(after, pos))))
            }
        }

        // 位置形态族新增（2026-11-28 研究仓授权消费：边马/高将/窝心车/沉底炮/
        // 过河兵+深入九宫/花心士/羊角士——全局集合差量，我方子位变化才可能新增；
        // 空头炮走 establishedTactics 资产句不入 diff）
        val patternsBefore = PositionPatterns.activePatterns(before, myRed)
        for (p in PositionPatterns.activePatterns(after, myRed)) {
            if (p !in patternsBefore) {
                notes.add(Note(false, PhraseTemplates.positionPattern(p)))
            }
        }

        // 困子等效句（2026-11-28 J-X2c 解锁上屏，须带形态限定语）：跟随新困子
        // 差量（before 没有的），且存在宫域外的新困子（普通形态）才追加等效披露
        // ——窝心形态有真实定价（J-X2c 窝心组 +24.8）不加，防止错误宽慰；
        // 同文去重保证多子被困只出现一次
        val hasOrdinaryTrap = trappedSquares(after, myRed).any { it !in trappedBefore &&
            (it.first !in 3..5 || it.second !in (if (myRed) 7..9 else 0..2)) }
        if (hasOrdinaryTrap) {
            notes.add(Note(false, PhraseTemplates.trappedAverages()))
        }

        // 事实级优先展示，同文去重（不同子同概念文案相同时只留一条），防文字墙
        return notes.sortedByDescending { it.isFact }
            .distinctBy { it.text }
            .take(MAX_NOTES)
    }

    /**
     * P→P′ 我方状态改善（E3 正向评语点缀素材）：P 有而 P′ 无的概念状态。
     * 【口径】解除类要求该子仍在原位——子逃走的改善不在此报（子在新位若仍差，
     * [diff] 已报；单纯逃走不值得表扬）。只述解除/保持，禁因果禁定量。
     */
    fun improvements(before: Board, after: Board, myRed: Boolean): List<Note> {
        val notes = mutableListOf<Note>()

        // 悬挂解除（同位我方子仍在）
        val hangAfter = hangingSquares(after, myRed)
        for (pos in hangingSquares(before, myRed)) {
            if (pos !in hangAfter && isMyPieceAt(after, pos, myRed)) {
                notes.add(Note(true, PhraseTemplates.hangingCleared(pieceName(before, pos.first, pos.second))))
            }
        }

        // 困子解除
        val trappedAfter = trappedSquares(after, myRed)
        for (pos in trappedSquares(before, myRed)) {
            if (pos !in trappedAfter && isMyPieceAt(after, pos, myRed)) {
                notes.add(Note(false, PhraseTemplates.trappedCleared(pieceName(before, pos.first, pos.second))))
            }
        }

        // 牵制解除（对方对我方的牵制消失）
        val pinnedAfter = pinnedSquares(after, myRed)
        for (pos in pinnedSquares(before, myRed)) {
            if (pos !in pinnedAfter && isMyPieceAt(after, pos, myRed)) {
                notes.add(Note(false, PhraseTemplates.pinnedCleared(pieceName(before, pos.first, pos.second))))
            }
        }

        // 炮瞄解除
        val aimedAfter = cannonAimedSquares(after, myRed)
        for (pos in cannonAimedSquares(before, myRed)) {
            if (pos !in aimedAfter && isMyPieceAt(after, pos, myRed)) {
                notes.add(Note(false, PhraseTemplates.cannonAimedCleared(pieceName(before, pos.first, pos.second))))
            }
        }

        // 马腿松动（同马蹩腿数减少）
        for (pos in horseSquares(after, myRed)) {
            if (isHorse(before, pos, myRed) && blockedLegs(after, pos) < blockedLegs(before, pos)) {
                notes.add(Note(false, PhraseTemplates.horseLegCleared(pieceName(after, pos))))
            }
        }

        // 我方牵制保持（稳固类：两态同有牵制同一子——车直线牵制，牵制子恒为车）
        val myPinsAfter = ConceptRules.pinnedPieces(after, myRed).map { it.x to it.y }.toSet()
        if (myPinsAfter.isNotEmpty() &&
            ConceptRules.pinnedPieces(before, myRed).any { (it.x to it.y) in myPinsAfter }
        ) {
            notes.add(Note(false, PhraseTemplates.pinSteady()))
        }

        return notes.sortedByDescending { it.isFact }
            .distinctBy { it.text }
            .take(MAX_NOTES)
    }

    /** 我方子是否仍在 pos（改善面"同位仍在"守卫） */
    private fun isMyPieceAt(b: Board, pos: Pair<Int, Int>, myRed: Boolean): Boolean {
        val p = b.getPieceByPosition(pos.first, pos.second)
        return Piece.isValid(p) && Piece.isRed(p) == myRed
    }

    /**
     * 我方本手新形成的主动战术（评语"妙手"档素材，2026-11-20 提示重设计）：
     * P→P′ 差量中的**我方进攻面**——本手捉双 / 我方对对方的牵制新增。
     *
     * 【口径】
     * - 捉双=本手落点子同时攻击 ≥2 高价值目标：只看 [movedTo] 落点子（天然排除
     *   盘面其他子原有的捉双姿态——那些不是本手形成的），并对照该子在 [from]
     *   起点的姿态（起点已捉双则走到落点再捉不重复表扬）。目标阈值复刻快照
     *   forkMoves 的 isForkTarget（车/炮/马/将，pieceValue ≥ 马；研究仓
     *   ConceptRules.kt:44-46 同值，快照内为 private 故本地复刻并注明）。
     * - 牵制=快照 pinnedPieces(byRed=发动方) 口径（研究仓 :70），byRed=myRed
     *   即"我方发动的牵制（被牵的是对方子）"，与 before 差量取新增（坐标 Pair 键）。
     * 事实级优先、同文去重、[MAX_NOTES] 截断，与 [diff]/[improvements] 同纪律。
     */
    fun establishedTactics(
        before: Board,
        after: Board,
        from: Position,
        movedTo: Position,
        myRed: Boolean,
    ): List<Note> {
        val notes = mutableListOf<Note>()

        // 本手捉双：落点子攻击 ≥2 高价值对方子，且该子在起点未已有同等捉双
        val moved = after.getPieceByPosition(movedTo.x, movedTo.y)
        if (Piece.isValid(moved) && Piece.isRed(moved) == myRed &&
            forkTargetCount(after, movedTo.x, movedTo.y) >= 2 &&
            forkTargetCount(before, from.x, from.y) < 2
        ) {
            notes.add(Note(false, PhraseTemplates.forkEstablished()))
        }

        // 我方牵制对方新增（发动方=我方 → 被牵的是对方子；差量按坐标键）
        val pinsBefore = ConceptRules.pinnedPieces(before, myRed).map { it.x to it.y }.toSet()
        if (ConceptRules.pinnedPieces(after, myRed).any { (it.x to it.y) !in pinsBefore }) {
            notes.add(Note(false, PhraseTemplates.pinEstablished()))
        }

        // 招式棋形（2026-11-23 招式命名层马类四形）：落点马成形（挂角需将军/
        // 钓鱼需宫内双攻/卧槽宫心纯位置）且起点不在任何形位——同捉双对照口径，
        // 走前已成形不重复表扬
        val movedPiece = after.getPieceByPosition(movedTo.x, movedTo.y)
        if (Piece.isValid(movedPiece) && Piece.isRed(movedPiece) == myRed &&
            (movedPiece == Piece.WMA || movedPiece == Piece.BMA) &&
            MatePatterns.at(before, from, myRed) == null
        ) {
            MatePatterns.at(after, movedTo, myRed)?.let {
                notes.add(Note(false, PhraseTemplates.patternEstablished(it)))
            }
        }

        // 位置形态资产（2026-11-28 J-Q7 授权消费）：本手形成空头炮（炮与对方将
        // 零屏同线，将门暴露几何）且走前不成立——资产向战术成立句
        val zeroBefore =
            PositionPatterns.Pattern.ZERO_SCREEN in PositionPatterns.activePatterns(before, myRed)
        if (!zeroBefore &&
            PositionPatterns.Pattern.ZERO_SCREEN in PositionPatterns.activePatterns(after, myRed)
        ) {
            notes.add(Note(false, PhraseTemplates.positionPattern(PositionPatterns.Pattern.ZERO_SCREEN)))
        }

        // 杀法棋形（2026-11-29 第二批）：本手形成炮形将军命名（马后炮/重炮/闷宫
        // ——架位几何事实，研究侧"不设独立判据"零量级主张）。集合差量对照走前
        // 状态，同时覆盖"摆炮成形"与"跳马作架成形"两种形成路径（空头炮块同款
        // 先例）；与马形块（落点子是马）、空头炮块（零屏）几何互斥不重叠。
        // 差量多形时按枚举序取首个（HashSet 无序，取序确定性）
        val cannonFormDiff = MatePatterns.checkForms(after, myRed) -
            MatePatterns.checkForms(before, myRed)
        MatePatterns.Pattern.entries.firstOrNull { it in cannonFormDiff }?.let {
            notes.add(Note(false, PhraseTemplates.patternEstablished(it)))
        }

        return notes.sortedByDescending { it.isFact }
            .distinctBy { it.text }
            .take(MAX_NOTES)
    }

    /** (x,y) 处子的攻击目标中高价值（≥马，快照 isForkTarget 同值阈值）的数量 */
    private fun forkTargetCount(b: Board, x: Int, y: Int): Int =
        ConceptRules.attackTargets(b, x, y).count { t ->
            val q = b.getPieceByPosition(t.x, t.y)
            Piece.isValid(q) && ConceptRules.pieceValue(q) >= ConceptRules.pieceValue(Piece.WMA)
        }

    // ==== 内部辅助（全部组装自迁移快照 ConceptRules 的公开函数，不重定义语义）====

    private fun pieceName(b: Board, pos: Position): String =
        Piece.pieceNameMap[b.getPieceByPosition(pos)]?.toString() ?: ""

    private fun pieceName(b: Board, x: Int, y: Int): String =
        Piece.pieceNameMap[b.getPieceByPosition(x, y)]?.toString() ?: ""

    /**
     * 我方悬挂子坐标集（逐格复刻快照 hangingValues 口径：被敌伪攻击≥1 且
     * 己方伪防守=0——hangingValues 只回总和，定位到子需按坐标重算）
     */
    private fun hangingSquares(b: Board, myRed: Boolean): Set<Pair<Int, Int>> {
        val attackedByEnemy = HashSet<Pair<Int, Int>>()
        val defendedByOwn = HashSet<Pair<Int, Int>>()
        for (y in 0..9) for (x in 0..8) {
            val p = b.getPieceByPosition(x, y)
            if (!Piece.isValid(p)) continue
            val red = Piece.isRed(p)
            for (t in ConceptRules.pseudoAttackSquares(b, x, y)) {
                val occ = b.getPieceByPosition(t.x, t.y)
                if (!Piece.isValid(occ)) continue
                val key = t.x to t.y
                if (Piece.isRed(occ) != red) attackedByEnemy.add(key) else defendedByOwn.add(key)
            }
        }
        val out = HashSet<Pair<Int, Int>>()
        for (y in 0..9) for (x in 0..8) {
            val p = b.getPieceByPosition(x, y)
            if (!Piece.isValid(p) || Piece.isRed(p) != myRed) continue
            val key = x to y
            if (attackedByEnemy.contains(key) && !defendedByOwn.contains(key)) out.add(key)
        }
        return out
    }

    /** 我方困子坐标集（无合法着法；将帅恒被快照口径排除） */
    private fun trappedSquares(b: Board, myRed: Boolean): Set<Pair<Int, Int>> =
        ConceptRules.trappedPieces(b, myRed).map { it.x to it.y }.toSet()

    /** 被牵制的我方子坐标集（对方发动牵制 → 被牵的是我方子） */
    private fun pinnedSquares(b: Board, myRed: Boolean): Set<Pair<Int, Int>> =
        ConceptRules.pinnedPieces(b, byRed = !myRed).map { it.x to it.y }.toSet()

    /** 被对方炮伪攻击瞄准的我方子坐标集（炮=架后第一占据格，不管占据者颜色的口径） */
    private fun cannonAimedSquares(b: Board, myRed: Boolean): Set<Pair<Int, Int>> {
        val out = HashSet<Pair<Int, Int>>()
        val enemyPao = if (myRed) Piece.BPAO else Piece.WPAO
        for (y in 0..9) for (x in 0..8) {
            if (b.getPieceByPosition(x, y) != enemyPao) continue
            for (t in ConceptRules.pseudoAttackSquares(b, x, y)) {
                val occ = b.getPieceByPosition(t.x, t.y)
                if (Piece.isValid(occ) && Piece.isRed(occ) == myRed) out.add(t.x to t.y)
            }
        }
        return out
    }

    private fun horsePiece(myRed: Boolean): Int = if (myRed) Piece.WMA else Piece.BMA

    private fun isHorse(b: Board, pos: Position, myRed: Boolean): Boolean =
        b.getPieceByPosition(pos) == horsePiece(myRed)

    private fun horseSquares(b: Board, myRed: Boolean): List<Position> {
        val ma = horsePiece(myRed)
        val out = mutableListOf<Position>()
        for (y in 0..9) for (x in 0..8) {
            if (b.getPieceByPosition(x, y) == ma) out.add(Position(x, y))
        }
        return out
    }

    /** 马 pos 的蹩腿跳点数（界内跳点中腿位被占——与快照 horseLegsBlocked 逐马口径同值） */
    private fun blockedLegs(b: Board, pos: Position): Int {
        var n = 0
        for (j in MA_JUMP) {
            val tx = pos.x + j[0]; val ty = pos.y + j[1]
            if (tx !in 0..8 || ty !in 0..9) continue
            if (b.getPieceByPosition(pos.x + j[2], pos.y + j[3]) != Piece.EMPTY) n++
        }
        return n
    }
}
