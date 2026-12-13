package com.xqdk.chess.learn.concept

/**
 * 概念提示的中文模板层（E2 可解释性指导）：概念检测数据 → 成品短句的唯一入口。
 *
 * 【句式铁律（红队约束，docs/研究-可解释性指导-设计.md §4.1）】只允许"走后状态"
 * 陈述——因果句式（"因为/所以/亏在"）、定量定价（电池系数/判据数字）、预测应对
 * （"你若 X"）在本层结构性不存在：模板只吃概念与棋子名两个无状态参数，无从发明。
 * 【白名单纪律（§4.2）】禁用级概念（将军压力定量/牵制解除收益/解腿收益/一切定价
 * 数字）不设模板——ConceptDiff 也不产出，双保险。
 * 【悬挂措辞】M8 伪攻击口径（不管落点占据者颜色/无送将过滤/无照面）≠真实吃法，
 * 措辞用"瞄准/无根"，禁"必丢/白送"绝对化。
 */
object PhraseTemplates {

    /** 事实级：悬挂（我方子被敌伪攻击且无己方伪防守） */
    fun hanging(piece: String): String = "${piece}无根（正被对方瞄准）"

    /** 状态级：困子（无合法着法；将帅恒不在统计内——快照口径） */
    fun trapped(piece: String): String = "${piece}已无路可走"

    /** 状态级：车牵制（研究仓口径=车直线牵制，故可明说"对方车"） */
    fun pinned(piece: String): String = "${piece}被对方车牵制"

    /** 状态级：载弹炮瞄准（架后第一占据格=我方子的纯几何威胁） */
    fun cannonAimed(piece: String): String = "${piece}被对方炮瞄准"

    /** 状态级：马腿蹩（新增蹩腿跳点；禁"解腿赚分"类因果——研究仓 C3 判据否证） */
    fun horseLeg(piece: String): String = "${piece}被蹩了腿"

    // ==== 改善面（E3 正向评语点缀素材：P 有而 P′ 无；只述解除/保持，禁因果禁定量）====

    /** 改善：悬挂解除（同位子仍在） */
    fun hangingCleared(piece: String): String = "${piece}不再无根"

    /** 改善：困子解除（同位子仍在） */
    fun trappedCleared(piece: String): String = "${piece}不再被困"

    /** 改善：牵制解除（对方对我方的车牵制消失） */
    fun pinnedCleared(piece: String): String = "${piece}不再被牵制"

    /** 改善：炮瞄解除 */
    fun cannonAimedCleared(piece: String): String = "${piece}不再被炮瞄准"

    /** 改善：马腿松动（同马蹩腿数减少） */
    fun horseLegCleared(piece: String): String = "${piece}不再被蹩腿"

    /** 改善：我方车牵制保持（快照口径=车直线牵制，牵制子恒为车） */
    fun pinSteady(): String = "车牵制稳固"

    // ==== 战术成立面（评语"妙手"点缀素材：我方本手新形成的主动战术，只述成立）====

    /** 战术成立：本手落点子同时攻击 ≥2 高价值目标（快照 forkMoves 同口径） */
    fun forkEstablished(): String = "捉双成立"

    /** 战术成立：本手形成对对方子的车牵制（快照口径=车直线牵制，发动子恒为车） */
    fun pinEstablished(): String = "牵制成立"

    /** 战术成立：招式棋形命名句（2026-11-23 马类四形 / 2026-11-29 杀法棋形第二批
     *  三炮形——几何命名型状态句，判定 100% 确定；研究仓判据外的命名事实，与
     *  "捉双成立"同句式族，零量级主张，禁用词扫描过） */
    fun patternEstablished(pattern: MatePatterns.Pattern): String = when (pattern) {
        MatePatterns.Pattern.CORNER -> "挂角马成立"
        MatePatterns.Pattern.ELBOW -> "卧槽马成立"
        MatePatterns.Pattern.FISHING -> "钓鱼马成立"
        MatePatterns.Pattern.PALACE -> "宫心马成立"
        MatePatterns.Pattern.CANNON_HORSE -> "马后炮成立"
        MatePatterns.Pattern.DOUBLE_CANNON -> "重炮成立"
        MatePatterns.Pattern.SMOTHERED -> "闷宫成立"
    }

    // ==== 位置形态族（2026-11-28 研究仓 J-Q/S/G/F 系列授权消费——纯几何状态句，
    //      量级数字不上屏只入文档；负担向禁"亏在 X"归因句、士位族不带极性）====

    /** 位置形态状态句（[PositionPatterns.Pattern] 一一对应；措辞三重校验过：
     *  方向=判据实测、机制=将门暴露/活动空间等判据语义、量级=不上屏交给分差行） */
    fun positionPattern(pattern: PositionPatterns.Pattern): String = when (pattern) {
        PositionPatterns.Pattern.HORSE_EDGE -> "边马受限"
        PositionPatterns.Pattern.KING_FORWARD -> "将帅前出（高将多危）"
        PositionPatterns.Pattern.ZERO_SCREEN -> "空头炮成立"
        PositionPatterns.Pattern.ROOK_CENTER -> "车入窝心"
        PositionPatterns.Pattern.HORSE_CENTER -> "马入窝心"
        PositionPatterns.Pattern.ADVISOR_CENTER -> "士居花心"
        PositionPatterns.Pattern.GOAT_ADVISORS -> "羊角士编队成形"
        PositionPatterns.Pattern.CANNON_BOTTOM -> "炮已沉底"
        PositionPatterns.Pattern.PAWN_CROSSED -> "兵已过河"
        PositionPatterns.Pattern.PAWN_PALACE -> "兵深入九宫"
    }

    /** 等效披露（2026-11-28 J-X2c 解锁上屏，须带形态限定语）：困子全类型平均
     *  无独立静态定价（J-X2 +8.3 等效），窝心形态除外（J-X2c 窝心组 +24.8 负担） */
    fun trappedAverages(): String = "被困本身不构成普遍静态负担（窝心形态除外）"

    /** top-1 子排名叙述句（2026-11-28 J-A1 降级路径授权——排序语义非主导语义：
     *  top-1=最大单点载体，实际语义"该着后 X 子处境恶化最多"；无 N cp 量级
     *  无百分比，限损失 ≥30cp 的着法显示） */
    fun lossCarrier(piece: String): String = "该着损失主要来自$piece"
}
