package com.xqdk.chess.learn.concept

import com.xqdk.chess.gamelogic.Board
import com.xqdk.chess.gamelogic.Move
import com.xqdk.chess.gamelogic.Piece
import com.xqdk.chess.gamelogic.Position

/**
 * 威胁叙事单源层（2026-11-30 见招拆招提取）：学习模式 threatPhrase 整体迁出，
 * 学习模式与连线模式（见招拆招教练窗）共用同一套授权句式机器——词汇与结构
 * 完全同威胁句白名单（吃无根子/将军/捉双/招式棋形/空头炮/炮瞄"只是瞄准"），
 * 仅主语经 [subject] 参数化（学习模式="皮卡鱼"引擎对手；连线模式="对方"真人
 * 对手，2026-11-30 用户拍板"复用白名单+主语换对方"，账本记档待研究侧例行确认）。
 *
 * 两个入口的驱动源不同、语义场景互补：
 * - [threat]（未来预告）：输入=走后盘面+引擎线 PV（首手=对方最佳应着），回答
 *   "对方接下来会做什么"——学习模式纠正态主句素材 / 连线批评态次句素材；
 * - [interpretOpponentMove]（回述）：输入=走前/走后盘面+对方实际着法，回答
 *   "对方刚做的这步是什么"——连线指导态（对方每次走后解读）。
 *
 * 铁律不变：只翻译不发明（解析失败/起点无子 → null，绝不造句）；平淡着法
 * [interpretOpponentMove] 返回 null，平淡句与否由调用方按频控与分数门槛决定。
 * 零引擎请求：数据源=已有搜索结果或已确认盘面。
 *
 * 【2026-12-01 见招拆招 v2 扩源】回述层从"威胁六分支"扩为"威胁 ∪ 位置形态
 * 十形 ∪ 肋车识别"三分支族（用户拍板"三合一全面拆解+放宽白名单"）：
 * - 位置形态十形（PositionPatterns 全量）按 K-39 镜像裁定（纯模式命名句覆盖
 *   对方侧）上对方侧回述——差量口径（走前不在场→走后在场）复用空头炮同款；
 * - 肋车识别句（J-Q16 第⑬笔，状态级带混杂注记）：对方车占肋道（宫心两侧线）
 *   回述"肋车"，量级不上屏；
 * - 效果量化/开局库定式句/应着行由调用方组装（本层只管几何叙事）；
 * - 平淡着法仍返回 null（调用方按 v2 三联门槛裁决平淡句）。
 */
object ThreatNarrative {

    /** 主语常量：学习模式=引擎对手"皮卡鱼"；连线模式=真人对手"对方"（2026-11-30 拍板） */
    const val SUBJECT_ENGINE = "皮卡鱼"
    const val SUBJECT_OPPONENT = "对方"


    /**
     * 威胁句（未来预告，2026-11-20 提示重设计 / 2026-11-21 按 M7/M8 打磨，纠正态主句
     * 素材，只翻译不发明）：评估线 PV 首手（引擎应着）的威胁语义分层——
     * ①吃子句仅在目标**无根**时出现（研究仓 M7"威胁定价执行力条件化：有防守靶
     * +11.7 vs 无防守靶 −47.3"、M8"威胁定价集中在悬挂可净得靶"的状态级消费：
     * 有根=兑换不是真威胁，威胁句只在有分量时说话）；②将军句（恒为真威胁，
     * 优先于捉双——攻击含将帅时"将军"语义更重；炮形杀法棋形用专名：马后炮/
     * 重炮/闷宫）；③捉双句=首手落点子同时
     * 攻击 ≥2 高价值目标（研究仓 C6"攻击冗余方向性稳定"的着法形态，状态级白
     * 名单只述状态）。平淡着法 → null（不强调）；
     * 解析失败/起点无子 → null（绝不发明文案，与变着链翻译同纪律）。
     * 数据源=已有搜索结果的 PV，零新引擎请求。
     */
    fun threat(
        boardAfter: Board,
        pv: List<String>,
        myRed: Boolean,
        subject: String = SUBJECT_ENGINE,
    ): String? {
        val ucci = pv.firstOrNull() ?: return null
        val parsed = moveFromUcci(ucci, boardAfter.toFENString()) ?: return null
        if (!Piece.isValid(boardAfter.getPieceByPosition(parsed.fromPosition))) return null
        // 吃子：首手落点原有我方子且无根（真威胁）——有根的兑换不占主句
        val captured = boardAfter.getPieceByPosition(parsed.toPosition)
        if (Piece.isValid(captured) && Piece.isRed(captured) == myRed) {
            val name = Piece.pieceNameMap[captured]?.toString() ?: ""
            if (name.isNotEmpty() && isTargetHanging(boardAfter, parsed.toPosition, myRed)) {
                return "${subject}接下来吃你的$name"
            }
        }
        // 首手演进盘（P″=对方应着落盘后）：将军与捉双都在"走完之后"判定
        val afterReply = applyMoveToScratch(boardAfter, parsed)
        // 将军：演进后我方正被照将（恒为真威胁，优先于捉双——攻击含将帅时
        // "将军"语义更重）；杀法棋形专名变体（2026-11-29 第二批）：应着形成炮形
        // 将军（马后炮/重炮/闷宫——架位几何命名，零量级主张）用专名替代通用句，
        // 集合差量对照走前状态（跳马作架成形同覆盖，空头炮威胁分支同款）
        if (ConceptRules.inCheck(afterReply, myRed)) {
            val cannonFormDiff = MatePatterns.checkForms(afterReply, !myRed) -
                MatePatterns.checkForms(boardAfter, !myRed)
            val named = MatePatterns.Pattern.entries.firstOrNull { it in cannonFormDiff }?.let { f ->
                when (f) {
                    MatePatterns.Pattern.CANNON_HORSE -> "马后炮"
                    MatePatterns.Pattern.DOUBLE_CANNON -> "重炮"
                    MatePatterns.Pattern.SMOTHERED -> "闷宫"
                    else -> null // 不可达：炮形差量只含三炮形
                }
            }
            if (named != null) return "${subject}接下来摆$named"
            return "${subject}接下来将军"
        }
        // 捉双：首手落点子（P″ 上已就位）攻击 ≥2 高价值目标（车/炮/马/将，
        // isForkTarget 同值阈值）
        val forkTargets = ConceptRules.attackTargets(
            afterReply, parsed.toPosition.x, parsed.toPosition.y,
        ).count { t ->
            val q = afterReply.getPieceByPosition(t.x, t.y)
            Piece.isValid(q) && ConceptRules.pieceValue(q) >= ConceptRules.pieceValue(Piece.WMA)
        }
        if (forkTargets >= 2) return "${subject}接下来捉双"
        // 招式棋形（2026-11-23 招式命名层）：首手落点马（P″）成非将军型棋形——
        // 挂角带将军已被上方将军句覆盖；差量对照=对方马起点不在任何形位（同
        // establishedTactics 口径，走前已成形的棋形不重报）
        val oppPattern = MatePatterns.at(afterReply, parsed.toPosition, !myRed)
        if (oppPattern != null && oppPattern != MatePatterns.Pattern.CORNER &&
            MatePatterns.at(boardAfter, parsed.fromPosition, !myRed) == null
        ) {
            return "${subject}接下来" + when (oppPattern) {
                MatePatterns.Pattern.ELBOW -> "摆卧槽马"
                MatePatterns.Pattern.FISHING -> "摆钓鱼马"
                MatePatterns.Pattern.PALACE -> "摆宫心马"
                MatePatterns.Pattern.CORNER -> "" // 不可达：CORNER 已被将军句接走
                // 不可达：at() 只判定马形位（四马形），三炮形由将军分支专名接走
                MatePatterns.Pattern.CANNON_HORSE, MatePatterns.Pattern.DOUBLE_CANNON,
                MatePatterns.Pattern.SMOTHERED -> ""
            }
        }
        // 对方空头炮（2026-11-28 J-Q7 授权消费）：首手落点炮与将零屏同线且走前
        // 不成立——将门暴露几何的资产向威胁（+33.9≈1/3 兵；定价机制非"瞄准"语义，
        // 句式不与炮瞄等效句混淆；零屏炮将同线打不到将非将军——将军句不覆盖）
        if (PositionPatterns.Pattern.ZERO_SCREEN !in PositionPatterns.activePatterns(boardAfter, !myRed) &&
            PositionPatterns.Pattern.ZERO_SCREEN in PositionPatterns.activePatterns(afterReply, !myRed)
        ) {
            return "${subject}接下来摆空头炮"
        }
        // 炮瞄等效句（2026-11-23 研究仓授权消费，J-X2 炮瞄族 FAIL=等效——映射表
        // 2026-11-23"瞄准本身不构成静态负担"诚实反向授权）：平淡着法若是对方炮
        // 挪至瞄准我方子的位置 → "只是瞄准"（纯状态句宽慰，威胁句白名单内；
        // 真威胁已被上方分支接走）。困子等效句与量级句记档不上屏
        val movedPiece = afterReply.getPieceByPosition(parsed.toPosition.x, parsed.toPosition.y)
        if (Piece.isValid(movedPiece) && Piece.isRed(movedPiece) != myRed &&
            (movedPiece == Piece.BPAO || movedPiece == Piece.WPAO)
        ) {
            val aim = ConceptRules.attackTargets(
                afterReply, parsed.toPosition.x, parsed.toPosition.y,
            ).firstOrNull { t ->
                val q = afterReply.getPieceByPosition(t.x, t.y)
                Piece.isValid(q) && Piece.isRed(q) == myRed
            }
            if (aim != null) {
                val name = Piece.pieceNameMap[
                    afterReply.getPieceByPosition(aim.x, aim.y)]?.toString() ?: ""
                if (name.isNotEmpty()) return "${subject}接下来只是瞄准$name"
            }
        }
        return null
    }

    /**
     * 对方着法回述（连线指导态，2026-11-30 见招拆招新增；2026-12-01 v2 扩源）：
     * 对方**实际走出**的着法解读——分支顺序：威胁族六分支（吃子→将军→捉双→
     * 棋形→空头炮→炮瞄，与 [threat] 同构）→ 位置形态十形差量（K-39 镜像裁定
     * 纯命名句覆盖对方侧）→ 肋车识别（J-Q16 状态级）。驱动源从"引擎线预测的
     * 应着"换成"识别还原的真实着法"，时态从"接下来X"翻为回述（"吃掉了/摆出/
     * 将军"——2026-11-30 用户拍板句式字面表）。词汇全在授权白名单族内
     * （威胁白名单+位置形态族状态句+肋车识别句），零量级零归因
     * （因果句豁免仅『亏在悬挂』，由调用方在量化行组装，不经本入口）。
     * 平淡句"这步没有直接威胁"由调用方持有并记档。
     *
     * 分支口径的回述化调整：
     * - 吃子判**走前**落点（被吃子尚在盘上）且目标无根=白吃真损失；有根兑换盘面
     *   可见但非单方面损失，不占主句（"真威胁才说话"的回述版）；
     * - 捉双/棋形/炮瞄判**走后**落点子（已就位），与 threat 的 P″ 判定同构；
     * - 空头炮/棋形/十形用 before/after 集合差量，走前已成不重报；
     * - 十形在对方侧只报**负担向+资产向识别**（士位族带极性禁用：花心士句
     *   不上——状态句不带极性的既有拍板在对方侧同样生效）。
     *
     * 返回 null = 平淡着法（调用方按"说一次后静默+分数门槛"决定是否出平淡句）；
     * 解析失败/起点无子 → null（绝不发明文案）。
     */
    fun interpretOpponentMove(
        before: Board,
        after: Board,
        oppUcci: String,
        myRed: Boolean,
        subject: String = SUBJECT_OPPONENT,
    ): String? {
        val parsed = moveFromUcci(oppUcci, before.toFENString()) ?: return null
        if (!Piece.isValid(before.getPieceByPosition(parsed.fromPosition))) return null
        // 吃子回述：走前落点是我方子且无根（白吃真损失）
        val captured = before.getPieceByPosition(parsed.toPosition)
        if (Piece.isValid(captured) && Piece.isRed(captured) == myRed) {
            val name = Piece.pieceNameMap[captured]?.toString() ?: ""
            if (name.isNotEmpty() && isTargetHanging(before, parsed.toPosition, myRed)) {
                return "${subject}吃掉了你的$name"
            }
        }
        // 将军：走后我方正被照将；炮形专名=集合差量对照走前（跳马作架成形同覆盖）
        if (ConceptRules.inCheck(after, myRed)) {
            val cannonFormDiff = MatePatterns.checkForms(after, !myRed) -
                MatePatterns.checkForms(before, !myRed)
            val named = MatePatterns.Pattern.entries.firstOrNull { it in cannonFormDiff }?.let { f ->
                when (f) {
                    MatePatterns.Pattern.CANNON_HORSE -> "马后炮"
                    MatePatterns.Pattern.DOUBLE_CANNON -> "重炮"
                    MatePatterns.Pattern.SMOTHERED -> "闷宫"
                    else -> null // 不可达：炮形差量只含三炮形
                }
            }
            if (named != null) return "${subject}摆出$named"
            return "${subject}将军"
        }
        // 捉双：走后落点子攻击 ≥2 高价值目标
        val forkTargets = ConceptRules.attackTargets(
            after, parsed.toPosition.x, parsed.toPosition.y,
        ).count { t ->
            val q = after.getPieceByPosition(t.x, t.y)
            Piece.isValid(q) && ConceptRules.pieceValue(q) >= ConceptRules.pieceValue(Piece.WMA)
        }
        if (forkTargets >= 2) return "${subject}捉双"
        // 招式棋形：走后落点马成非将军型棋形，走前起点不在形位（差量口径）
        val oppPattern = MatePatterns.at(after, parsed.toPosition, !myRed)
        if (oppPattern != null && oppPattern != MatePatterns.Pattern.CORNER &&
            MatePatterns.at(before, parsed.fromPosition, !myRed) == null
        ) {
            return "${subject}摆出" + when (oppPattern) {
                MatePatterns.Pattern.ELBOW -> "卧槽马"
                MatePatterns.Pattern.FISHING -> "钓鱼马"
                MatePatterns.Pattern.PALACE -> "宫心马"
                MatePatterns.Pattern.CORNER -> "" // 不可达：CORNER 已被上方排除
                // 不可达：at() 只判定马形位（四马形），三炮形由将军分支专名接走
                MatePatterns.Pattern.CANNON_HORSE, MatePatterns.Pattern.DOUBLE_CANNON,
                MatePatterns.Pattern.SMOTHERED -> ""
            }
        }
        // 对方空头炮：走前不成立、走后成立（差量口径，J-Q7 授权消费同源）
        if (PositionPatterns.Pattern.ZERO_SCREEN !in PositionPatterns.activePatterns(before, !myRed) &&
            PositionPatterns.Pattern.ZERO_SCREEN in PositionPatterns.activePatterns(after, !myRed)
        ) {
            return "${subject}摆出空头炮"
        }
        // 炮瞄：走后落点炮瞄准我方子（"只是瞄准"状态句宽慰，J-X2 授权消费同源）
        val movedPiece = after.getPieceByPosition(parsed.toPosition.x, parsed.toPosition.y)
        if (Piece.isValid(movedPiece) && Piece.isRed(movedPiece) != myRed &&
            (movedPiece == Piece.BPAO || movedPiece == Piece.WPAO)
        ) {
            val aim = ConceptRules.attackTargets(
                after, parsed.toPosition.x, parsed.toPosition.y,
            ).firstOrNull { t ->
                val q = after.getPieceByPosition(t.x, t.y)
                Piece.isValid(q) && Piece.isRed(q) == myRed
            }
            if (aim != null) {
                val name = Piece.pieceNameMap[
                    after.getPieceByPosition(aim.x, aim.y)]?.toString() ?: ""
                if (name.isNotEmpty()) return "${subject}只是瞄准$name"
            }
        }
        // 位置形态十形差量回述（2026-12-01 v2 扩源，K-39 镜像裁定：纯模式命名句
        // 覆盖对方侧；量级不上屏——句式只述"形态在场"）：走前不在场→走后在场的
        // 新增形态，与空头炮分支同款差量口径（空头炮已被上方分支接走，差量集
        // 剩余形态按固定优先序取第一）。士位族不带极性：花心士（ADVISOR_CENTER）
        // 不设句（J-F1 状态句不带极性拍板，对方侧同生效）；其余负担向/资产向
        // 全量消费，句式借 PhraseTemplates.positionPattern 去掉主语化后缀。
        val beforePatterns = PositionPatterns.activePatterns(before, !myRed)
        val newPattern = (PositionPatterns.activePatterns(after, !myRed) - beforePatterns)
            .firstOrNull { it != PositionPatterns.Pattern.ZERO_SCREEN && it != PositionPatterns.Pattern.ADVISOR_CENTER }
        if (newPattern != null) {
            val wording = when (newPattern) {
                PositionPatterns.Pattern.HORSE_EDGE -> "走出边马"
                PositionPatterns.Pattern.KING_FORWARD -> "将帅前出（高将多危）"
                PositionPatterns.Pattern.ROOK_CENTER -> "车入窝心"
                PositionPatterns.Pattern.HORSE_CENTER -> "马入窝心"
                PositionPatterns.Pattern.GOAT_ADVISORS -> "羊角士编队成形"
                PositionPatterns.Pattern.CANNON_BOTTOM -> "炮已沉底"
                PositionPatterns.Pattern.PAWN_CROSSED -> "兵已过河"
                PositionPatterns.Pattern.PAWN_PALACE -> "兵深入九宫"
                // 不可达：差量已排除 ZERO_SCREEN（空头炮分支）/ADVISOR_CENTER（不带极性不设句）
                PositionPatterns.Pattern.ZERO_SCREEN, PositionPatterns.Pattern.ADVISOR_CENTER -> ""
            }
            if (wording.isNotEmpty()) return "${subject}$wording"
        }
        // 肋车识别（2026-11-30 J-Q16 第⑬笔授权消费，状态级带混杂注记）：对方车
        // 落占我方肋道（宫心两侧线 x∈{3,5} 且深入 y≥宫区）→ 回述"占肋道"纯命名；
        // 量级不授权（静态边缘 −19.3 / M1 反向+机动混杂——映射表明写，不上屏）。
        // 判定=走后落点车进我方宫区列（几何与 PositionPatterns 同坐标系口径）
        val movedAfter = after.getPieceByPosition(parsed.toPosition.x, parsed.toPosition.y)
        val isRook = movedAfter == (if (myRed) Piece.BJU else Piece.WJU)
        val inMyPalaceColumn = parsed.toPosition.x == 3 || parsed.toPosition.x == 5
        val inMyPalaceDepth = if (myRed) parsed.toPosition.y >= 7 else parsed.toPosition.y <= 2
        if (isRook && inMyPalaceColumn && inMyPalaceDepth) {
            return "${subject}车占肋道"
        }
        return null
    }

    // ==================== 同源纯工具 ====================
    // 与 LearnGameController 同名私有函数同源（学习模式调用点未迁，零行为变化
    // 优先；此处为威胁叙事层的独立副本，逻辑逐字一致）

    /** UCCI → Move（挂上 fen 对应盘面，供中文描述），非法返回 null */
    private fun moveFromUcci(ucci: String, fen: String): Move? {
        val scratch = Board().apply { restoreFromFEN(fen) }
        val mv = Move(Position(0, 0), Position(0, 0), scratch)
        if (!mv.fromUCCIString(ucci)) return null
        return mv
    }

    private fun applyMoveToScratch(src: Board, mv: Move): Board {
        val scratch = Board(src)
        val piece = scratch.getPieceByPosition(mv.fromPosition)
        scratch.setPieceByPosition(mv.fromPosition, Piece.EMPTY)
        scratch.setPieceByPosition(mv.toPosition, piece)
        scratch.bRedGo = !src.bRedGo
        return scratch
    }

    /** 目标位是否无根（被敌伪攻击 ≥1 且无己方伪防守——快照 hangingSquares 的
     *  单点口径，攻击者与被攻击子异色=敌攻） */
    private fun isTargetHanging(b: Board, pos: Position, myRed: Boolean): Boolean {
        var attackedByEnemy = false
        var defendedByOwn = false
        for (y in 0..9) for (x in 0..8) {
            val p = b.getPieceByPosition(x, y)
            if (!Piece.isValid(p)) continue
            val red = Piece.isRed(p)
            for (t in ConceptRules.pseudoAttackSquares(b, x, y)) {
                if (t.x == pos.x && t.y == pos.y) {
                    if (red != myRed) attackedByEnemy = true else defendedByOwn = true
                }
            }
        }
        return attackedByEnemy && !defendedByOwn
    }
}
