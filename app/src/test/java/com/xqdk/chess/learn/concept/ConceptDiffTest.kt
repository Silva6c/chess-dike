package com.xqdk.chess.learn.concept

import com.xqdk.chess.gamelogic.Board
import com.xqdk.chess.gamelogic.Piece
import com.xqdk.chess.gamelogic.Position
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 概念差量锚点（E2）：P→P′ 双局面差量的判定边界。摆子 DSL 与概念锚点测试同构
 * （残局板先 clear() 再摆子；坐标 canonical：红帅 (4,9)、黑将 (4,0)/(3,0)）。
 * 差量口径=只报"走后新增/恶化"（P′ 有而 P 无），事实级优先展示。
 */
class ConceptDiffTest {

    /** 摆子 DSL：vararg 三元组 (x, y, piece) */
    private fun boardOf(vararg pieces: Triple<Int, Int, Int>): Board {
        val b = Board().apply { clear() }
        for ((x, y, p) in pieces) b.setPieceByPosition(Position(x, y), p)
        return b
    }

    private fun texts(notes: List<ConceptDiff.Note>) = notes.map { it.text }

    @Test
    fun `悬挂新增_撤走防守子`() {
        // P：兵(4,4) 有红车(4,8) 同列防守 → 不悬挂；P′：车移 (3,8) → 兵新增悬挂
        val before = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 0, Piece.BJIANG),
            Triple(4, 4, Piece.WBING), Triple(4, 8, Piece.WJU), Triple(4, 0, Piece.BJU),
        )
        val after = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 0, Piece.BJIANG),
            Triple(4, 4, Piece.WBING), Triple(3, 8, Piece.WJU), Triple(4, 0, Piece.BJU),
        )
        assertEquals(listOf("兵无根（正被对方瞄准）"), texts(ConceptDiff.diff(before, after, true)))
    }

    @Test
    fun `同局面无新增则空`() {
        // 兵两态同悬挂（非新增）→ 差量空（分值行已有损失分，不重复刷屏）
        val b = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 0, Piece.BJIANG),
            Triple(4, 4, Piece.WBING), Triple(4, 0, Piece.BJU),
        )
        assertEquals(emptyList<String>(), texts(ConceptDiff.diff(b, b, true)))
    }

    @Test
    fun `困子新增_前进路被己马占`() {
        // P：黑卒(4,0) 前路 (4,1) 空 → 有着法；P′：己象补位 → 卒新增困子
        //（挡子刻意用象——宫心位 (4,1) 上车/士/马（2026-11-29 窝心马）/炮（空头炮）
        // 全都有形态概念会混入单条锚定，象无形态概念且跳点通畅不困）
        val before = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 0, Piece.BJIANG),
            Triple(4, 0, Piece.BZU),
        )
        val after = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 0, Piece.BJIANG),
            Triple(4, 0, Piece.BZU), Triple(4, 1, Piece.BXIANG),
        )
        assertEquals(listOf("卒已无路可走"), texts(ConceptDiff.diff(before, after, false)))
    }

    @Test
    fun `牵制新增_事实级悬挂同子并报且事实优先`() {
        // P：红车(2,5) 无牵制；P′：车移 (4,5) → 黑马(4,3) 被绝对牵制（马-将共线）
        // 同一匹马同时新增悬挂（车直瞄无防守）→ 事实级排序在前，两概念并报
        val before = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 0, Piece.BJIANG),
            Triple(4, 3, Piece.BMA), Triple(2, 5, Piece.WJU),
        )
        val after = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 0, Piece.BJIANG),
            Triple(4, 3, Piece.BMA), Triple(4, 5, Piece.WJU),
        )
        assertEquals(
            listOf("马无根（正被对方瞄准）", "马被对方车牵制"),
            texts(ConceptDiff.diff(before, after, false)),
        )
    }

    @Test
    fun `载弹炮瞄准新增_炮移入架位`() {
        // P：红炮(2,7) 无架无瞄准；P′：炮移 (4,7) 借兵(4,5)架瞄准黑车(4,3)——
        // 同一黑车同帧新增悬挂（炮伪攻击+无防守）与炮瞄（纯几何威胁）两概念
        val before = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 0, Piece.BJIANG),
            Triple(2, 7, Piece.WPAO), Triple(4, 5, Piece.WBING), Triple(4, 3, Piece.BJU),
        )
        val after = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 0, Piece.BJIANG),
            Triple(4, 7, Piece.WPAO), Triple(4, 5, Piece.WBING), Triple(4, 3, Piece.BJU),
        )
        assertEquals(
            listOf("车无根（正被对方瞄准）", "车被对方炮瞄准"),
            texts(ConceptDiff.diff(before, after, false)),
        )
    }

    @Test
    fun `马腿新增_同马蹩腿数恶化`() {
        // P：马(4,3) 八腿全空；P′：己车(4,4) 补位 → 蹩 Δ(1,2)/(−1,2) 两跳 = 恶化
        //（挡子刻意用车不用兵——兵 (4,4) 恰过河会新增"兵已过河"形态句混入锚定）
        val before = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 0, Piece.BJIANG),
            Triple(4, 3, Piece.WMA),
        )
        val after = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 0, Piece.BJIANG),
            Triple(4, 3, Piece.WMA), Triple(4, 4, Piece.WJU),
        )
        assertEquals(listOf("马被蹩了腿"), texts(ConceptDiff.diff(before, after, true)))
    }

    @Test
    fun `禁用级概念不产出_攻击将场景零将军压力文案`() {
        // 攻击将（C2 FAIL 概念）在 diff 的调用面上结构性不存在：构造"炮瞄准将"
        // 场景（可测 P′），断言产出不含任何将军压力表述、且炮瞄按白名单口径报
        val before = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 0, Piece.BJIANG),
            Triple(2, 7, Piece.WPAO), Triple(4, 2, Piece.BZU),
        )
        val after = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 0, Piece.BJIANG),
            Triple(4, 7, Piece.WPAO), Triple(4, 2, Piece.BZU),
        )
        // P′：红炮借黑卒(架)瞄准黑将——我方视角（红）不报"对方子被瞄"
        //（cannonAimed 只报对方炮瞄我方），黑将被瞄属禁用级 → 全空
        assertEquals(emptyList<String>(), texts(ConceptDiff.diff(before, after, true)))
    }

    // ==== 改善面（E3 正向评语点缀素材：P 有而 P′ 无）====

    @Test
    fun `改善_悬挂解除_防守子到位`() {
        // P：兵(4,4) 无根（黑车沿文件瞄、无己方防守）；P′：红车(4,8) 到位防守
        val before = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 0, Piece.BJIANG),
            Triple(4, 4, Piece.WBING), Triple(3, 8, Piece.WJU), Triple(4, 0, Piece.BJU),
        )
        val after = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 0, Piece.BJIANG),
            Triple(4, 4, Piece.WBING), Triple(4, 8, Piece.WJU), Triple(4, 0, Piece.BJU),
        )
        assertEquals(listOf("兵不再无根"), texts(ConceptDiff.improvements(before, after, true)))
    }

    @Test
    fun `改善_我方牵制保持`() {
        // 两态同有：红车(4,5) 绝对牵制黑马(4,3)（马-将共线）→ 稳固类点缀
        val b = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 0, Piece.BJIANG),
            Triple(4, 5, Piece.WJU), Triple(4, 3, Piece.BMA),
        )
        assertEquals(listOf("车牵制稳固"), texts(ConceptDiff.improvements(b, b, true)))
    }

    // ==== 战术成立面（2026-11-20 提示重设计：妙手档素材，我方本手新形成的主动战术）====

    @Test
    fun `战术成立_本手捉双`() {
        // P：马(2,3) 跳点无高价值目标；P′：马到 (4,4) 同时攻击黑车(3,2)+黑马(5,2)
        //（腿 (4,3) 空）→ 本手捉双成立（只看落点子，盘面其他子的捉双不算）
        val before = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 0, Piece.BJIANG),
            Triple(2, 3, Piece.WMA), Triple(3, 2, Piece.BJU), Triple(5, 2, Piece.BMA),
        )
        val after = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 0, Piece.BJIANG),
            Triple(4, 4, Piece.WMA), Triple(3, 2, Piece.BJU), Triple(5, 2, Piece.BMA),
        )
        assertEquals(
            listOf("捉双成立"),
            texts(ConceptDiff.establishedTactics(before, after, Position(2, 3), Position(4, 4), true)),
        )
    }

    @Test
    fun `战术成立_起点已捉双不重复表扬`() {
        // P：马(2,3) 已攻击黑车(4,2)+黑炮(0,2)（腿 (3,3)/(1,3) 空）→ 起点已有捉双；
        // P′：马到 (4,4) 再攻击黑车(3,2)+黑马(5,2) → 落点捉双但非"本手形成"→ 不报
        val before = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 0, Piece.BJIANG),
            Triple(2, 3, Piece.WMA), Triple(4, 2, Piece.BJU), Triple(0, 2, Piece.BPAO),
            Triple(3, 2, Piece.BJU), Triple(5, 2, Piece.BMA),
        )
        val after = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 0, Piece.BJIANG),
            Triple(4, 4, Piece.WMA), Triple(4, 2, Piece.BJU), Triple(0, 2, Piece.BPAO),
            Triple(3, 2, Piece.BJU), Triple(5, 2, Piece.BMA),
        )
        assertEquals(
            emptyList<String>(),
            texts(ConceptDiff.establishedTactics(before, after, Position(2, 3), Position(4, 4), true)),
        )
    }

    @Test
    fun `战术成立_本手车牵制新增`() {
        // P：红车(2,5) 无牵制；P′：车移 (4,5) → 绝对牵制黑马(4,3)（马-将共线）
        // 牵制发动方=我方（byRed=myRed 口径）→ "牵制成立"；车攻击目标仅 1 个
        //（黑马）不满足捉双 → 单条干净锚定
        val before = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 0, Piece.BJIANG),
            Triple(4, 3, Piece.BMA), Triple(2, 5, Piece.WJU),
        )
        val after = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 0, Piece.BJIANG),
            Triple(4, 3, Piece.BMA), Triple(4, 5, Piece.WJU),
        )
        assertEquals(
            listOf("牵制成立"),
            texts(ConceptDiff.establishedTactics(before, after, Position(2, 5), Position(4, 5), true)),
        )
    }

    @Test
    fun `战术成立_卧槽马成形`() {
        // P：红马(3,4) 普通位；P′：马 (3,4)→(2,2)（卧槽位，黑将 (4,0) 不被将军）
        // → "卧槽马成立"（几何命名型状态句，挂角/钓鱼/宫心同口径）
        val before = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 0, Piece.BJIANG), Triple(3, 4, Piece.WMA),
        )
        val after = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 0, Piece.BJIANG), Triple(2, 2, Piece.WMA),
        )
        assertEquals(
            listOf("卧槽马成立"),
            texts(ConceptDiff.establishedTactics(before, after, Position(3, 4), Position(2, 2), true)),
        )
    }

    @Test
    fun `战术成立_棋形走后离位不出新句`() {
        // 马本在卧槽位 (2,2)，走开到普通位 (3,4)——起点已成形、落点不成形 → 无棋形句
        //（对照口径双向锁：起点成形拦截重报，落点成形才命名）
        val before = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 0, Piece.BJIANG),
            Triple(2, 2, Piece.WMA), Triple(2, 4, Piece.WBING),
        )
        val after = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 0, Piece.BJIANG),
            Triple(3, 4, Piece.WMA), Triple(2, 4, Piece.WBING),
        )
        assertEquals(
            emptyList<String>(),
            texts(ConceptDiff.establishedTactics(before, after, Position(2, 2), Position(3, 4), true)),
        )
    }

    // ==== 位置形态族差量（2026-11-28 研究仓 J-Q/S/G/F 系列授权消费）====

    @Test
    fun `位置形态差量_马跳边线新增`() {
        // P：马 (1,7) 无形态；P′：马 (0,7) 边线 → 新增"边马受限"
        val before = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 0, Piece.BJIANG),
            Triple(1, 7, Piece.WMA),
        )
        val after = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 0, Piece.BJIANG),
            Triple(0, 7, Piece.WMA),
        )
        assertEquals(listOf("边马受限"), texts(ConceptDiff.diff(before, after, true)))
    }

    @Test
    fun `位置形态差量_已有形态不重复报`() {
        // 马两态都在边线 → 无新增（形态不是本手形成，不重复刷）
        val b = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 0, Piece.BJIANG),
            Triple(0, 7, Piece.WMA),
        )
        assertEquals(emptyList<String>(), texts(ConceptDiff.diff(b, b, true)))
    }

    @Test
    fun `位置形态差量_过河兵进宫升深入九宫`() {
        // P：兵 (4,4) 过河在场；P′：兵 (4,2) 进宫 → 只报"深入九宫"（过河已报过）
        val before = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 0, Piece.BJIANG),
            Triple(4, 4, Piece.WBING),
        )
        val after = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 0, Piece.BJIANG),
            Triple(4, 2, Piece.WBING),
        )
        assertEquals(listOf("兵深入九宫"), texts(ConceptDiff.diff(before, after, true)))
    }

    @Test
    fun `困子等效句_宫域外普通困子追加`() {
        // P：黑卒 (4,4) 未过河（前路 (4,5) 空，未过河不能横移）；P′：象 (4,5) 补位
        // → 卒被困（黑宫域 y0..2 外=普通形态）→ 追加等效披露（J-X2c 解锁，
        // 须带形态限定语）
        val before = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 0, Piece.BJIANG),
            Triple(4, 4, Piece.BZU),
        )
        val after = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 0, Piece.BJIANG),
            Triple(4, 4, Piece.BZU), Triple(4, 5, Piece.BXIANG),
        )
        assertEquals(
            listOf("卒已无路可走", "被困本身不构成普遍静态负担（窝心形态除外）"),
            texts(ConceptDiff.diff(before, after, false)),
        )
    }

    @Test
    fun `困子等效句_窝心困子不加_防错误宽慰`() {
        // 黑卒 (4,0) 在黑宫域（x4,y0）=窝心形态（J-X2c 窝心组 +24.8 有真实定价）
        // → 困子句照报、等效句不加（挡子用象同`困子新增`例——宫心位上车/士/马/
        // 炮全有形态概念，象无形态不混入）
        val before = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 0, Piece.BJIANG),
            Triple(4, 0, Piece.BZU),
        )
        val after = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 0, Piece.BJIANG),
            Triple(4, 0, Piece.BZU), Triple(4, 1, Piece.BXIANG),
        )
        assertEquals(listOf("卒已无路可走"), texts(ConceptDiff.diff(before, after, false)))
    }

    @Test
    fun `战术成立_本手形成空头炮`() {
        // P：炮 (4,7) 与黑将 (3,0) 异列；P′：炮 (3,7) 同列零屏 → "空头炮成立"
        //（J-Q7 资产向战术成立句——将门暴露几何）
        val before = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 0, Piece.BJIANG),
            Triple(4, 7, Piece.WPAO),
        )
        val after = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 0, Piece.BJIANG),
            Triple(3, 7, Piece.WPAO),
        )
        assertEquals(
            listOf("空头炮成立"),
            texts(ConceptDiff.establishedTactics(before, after, Position(4, 7), Position(3, 7), true)),
        )
    }

    @Test
    fun `战术成立_走前已有空头炮不重复`() {
        // P：炮 (3,7) 已零屏在场；P′：炮挪走 (4,7) → 不报（零屏还消失了，
        // 差量方向为负更不该报）
        val before = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 0, Piece.BJIANG),
            Triple(3, 7, Piece.WPAO),
        )
        val after = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 0, Piece.BJIANG),
            Triple(4, 7, Piece.WPAO),
        )
        assertEquals(
            emptyList<String>(),
            texts(ConceptDiff.establishedTactics(before, after, Position(3, 7), Position(4, 7), true)),
        )
    }

    // ==== 杀法棋形第二批（2026-11-29）：炮形将军命名（集合差量口径）====

    @Test
    fun `战术成立_本手摆炮成马后炮`() {
        // P：炮 (2,6) 异列无将军；P′：炮 (4,6) 上帅线，红马 (4,1) 已在线上作架
        //（将—马—炮序）→ 马后炮成立（摆炮成形路径）
        val before = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 0, Piece.BJIANG),
            Triple(2, 6, Piece.WPAO), Triple(4, 1, Piece.WMA),
        )
        val after = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 0, Piece.BJIANG),
            Triple(4, 6, Piece.WPAO), Triple(4, 1, Piece.WMA),
        )
        assertEquals(
            listOf("马后炮成立"),
            texts(ConceptDiff.establishedTactics(before, after, Position(2, 6), Position(4, 6), true)),
        )
    }

    @Test
    fun `战术成立_跳马作架成马后炮`() {
        // P：马 (3,5) 线外，炮 (4,6) 零屏在场；P′：马 (4,3) 跳入炮将之间作架
        // → 马后炮成立（集合差量同时覆盖跳马成形路径——空头炮块同款先例；
        // (4,3) 非马形位，"宫心马"等马形句不混入，单条干净锚定）
        val before = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 0, Piece.BJIANG),
            Triple(4, 6, Piece.WPAO), Triple(3, 5, Piece.WMA),
        )
        val after = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 0, Piece.BJIANG),
            Triple(4, 6, Piece.WPAO), Triple(4, 3, Piece.WMA),
        )
        assertEquals(
            listOf("马后炮成立"),
            texts(ConceptDiff.establishedTactics(before, after, Position(3, 5), Position(4, 3), true)),
        )
    }

    @Test
    fun `战术成立_走前已有马后炮不重复`() {
        // 两态同有马后炮（炮沿帅线挪一步仍成形）→ 差量空（走前已成形的棋形
        // 不重复表扬）
        val before = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 0, Piece.BJIANG),
            Triple(4, 6, Piece.WPAO), Triple(4, 3, Piece.WMA),
        )
        val after = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(4, 0, Piece.BJIANG),
            Triple(4, 5, Piece.WPAO), Triple(4, 3, Piece.WMA),
        )
        assertEquals(
            emptyList<String>(),
            texts(ConceptDiff.establishedTactics(before, after, Position(4, 6), Position(4, 5), true)),
        )
    }

    @Test
    fun `位置形态差量_马入窝心`() {
        // P：马 (4,6) 无形态；P′：马 (4,8) 己方宫心 → 新增"马入窝心"
        //（J-Q19 拍板消费，纯状态句不带极性）
        val before = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 0, Piece.BJIANG),
            Triple(4, 6, Piece.WMA),
        )
        val after = boardOf(
            Triple(4, 9, Piece.WSHUAI), Triple(3, 0, Piece.BJIANG),
            Triple(4, 8, Piece.WMA),
        )
        assertEquals(listOf("马入窝心"), texts(ConceptDiff.diff(before, after, true)))
    }
}
