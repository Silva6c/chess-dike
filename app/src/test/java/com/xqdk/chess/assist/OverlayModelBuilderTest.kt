package com.xqdk.chess.assist

import com.xqdk.chess.assist.ui.OverlayStateKind
import com.xqdk.chess.assist.ui.QiTone
import com.xqdk.chess.openbook.BookData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * buildOverlayModel 纯函数单测（纯 JVM，无 Android / Robolectric 依赖）：
 * 锁定从只读快照到 OverlayModel 的纯计算行为——状态行与主标题优先级、
 * 开局库命中与分析建议文案、成熟度判定、对方回合预案、识别健康度降级、
 * 深度/时间/Hash 芯片与遮挡/透传字段。
 */
class OverlayModelBuilderTest {

    /** 构造测试快照：参数默认值照抄服务字段初值，每个用例只覆盖与断言相关的几项 */
    private fun snapshot(
        currentFen: String = "",
        currentPieces: IntArray? = null,
        currentOrientation: Orientation = Orientation.STANDARD,
        mySideIsRed: Boolean = true,
        tracker: BoardTracker = BoardTracker(3),
        lastAnalysis: AnalysisResult? = null,
        manualMode: Boolean = false,
        paused: Boolean = false,
        engineErrorText: String? = null,
        engineReady: Boolean = false,
        selectedCandidate: Int = 0,
        replayStalled: Boolean = false,
        recMissStreak: Int = 0,
        bookMoves: List<BookData>? = null,
        precomputeHit: Boolean = false,
        searchSettled: Boolean = false,
        stableSince: Long = 0L,
        panelOccluded: Boolean = false,
        coachOccluded: Boolean = false,
        statusOverrideText: String? = null,
        manualSelected: Pair<Int, Int>? = null,
        searchModeIsTime: Boolean = false,
        strengthLevels: List<Pair<String, Int>> = listOf(
            "快速·深度12" to 12, "标准·深度20" to 20, "强劲·深度24" to 24,
        ),
        strengthIndex: Int = 0,
        timeLevels: List<Pair<String, Int>> = listOf(
            "1秒" to 1000, "2秒" to 2000, "3秒" to 3000,
            "5秒" to 5000, "10秒" to 10000, "30秒" to 30000,
        ),
        timeIndex: Int = 2,
        hashLevels: List<Int> = listOf(256, 512, 1024, 2048),
        hashIndex: Int = 0,
        engineName: String = "yolo",
        multiPv: Int = 1,
        coachVisible: Boolean = false,
    ): OverlaySnapshot = OverlaySnapshot(
        currentFen = currentFen,
        currentPieces = currentPieces,
        currentOrientation = currentOrientation,
        mySideIsRed = mySideIsRed,
        tracker = tracker,
        lastAnalysis = lastAnalysis,
        manualMode = manualMode,
        paused = paused,
        engineErrorText = engineErrorText,
        engineReady = engineReady,
        selectedCandidate = selectedCandidate,
        replayStalled = replayStalled,
        recMissStreak = recMissStreak,
        bookMoves = bookMoves,
        precomputeHit = precomputeHit,
        searchSettled = searchSettled,
        stableSince = stableSince,
        panelOccluded = panelOccluded,
        coachOccluded = coachOccluded,
        statusOverrideText = statusOverrideText,
        manualSelected = manualSelected,
        searchModeIsTime = searchModeIsTime,
        strengthLevels = strengthLevels,
        strengthIndex = strengthIndex,
        timeLevels = timeLevels,
        timeIndex = timeIndex,
        hashLevels = hashLevels,
        hashIndex = hashIndex,
        engineName = engineName,
        multiPv = multiPv,
        coachVisible = coachVisible,
    )

    /** 扁平化 canonical 棋盘（与服务 flatten 同口径：out[y*9+x] = p[y][x]） */
    private fun flatten(p: Array<IntArray>): IntArray {
        val out = IntArray(90)
        for (y in 0 until 10) for (x in 0 until 9) out[y * 9 + x] = p[y][x]
        return out
    }

    private fun book(move: String, winRate: Double = 0.0, drawNum: Int = 0, loseNum: Int = 0): BookData =
        BookData().apply {
            this.move = move
            this.winRate = winRate
            this.drawNum = drawNum
            this.loseNum = loseNum
        }

    private fun trackerOf(redGo: Boolean): BoardTracker = BoardTracker(3).apply { this.redGo = redGo }

    @Test
    fun `无局面时状态行按引擎状态切换且主标题为识别中`() {
        // 引擎未就绪：预热中
        val warming = buildOverlayModel(snapshot(), null, 0L)
        assertEquals("引擎预热中", warming.stateText)
        assertEquals(OverlayStateKind.WAITING, warming.stateKind)
        assertEquals("识别中", warming.headlineText)
        assertNull(warming.candidateText)
        assertNull(warming.advantageText)
        assertNull(warming.pieces)

        // 引擎就绪：识别中
        val running = buildOverlayModel(snapshot(engineReady = true), null, 0L)
        assertEquals("识别中", running.stateText)
        assertEquals(OverlayStateKind.RUNNING, running.stateKind)
        assertEquals("识别中", running.headlineText)

        // 错误文案优先于就绪态：引擎异常
        val error = buildOverlayModel(
            snapshot(engineReady = true, engineErrorText = "引擎加载失败"),
            null, 0L,
        )
        assertEquals("引擎异常", error.stateText)
        assertEquals(OverlayStateKind.ERROR, error.stateKind)
    }

    @Test
    fun `手动模式与已停止状态行及有局面时已停止指导主标题`() {
        // 状态行优先级：手动模式优先于暂停与引擎异常
        val manual = buildOverlayModel(
            snapshot(manualMode = true, paused = true, engineErrorText = "x"),
            null, 0L,
        )
        assertEquals("手动模式", manual.stateText)
        assertEquals(OverlayStateKind.MANUAL, manual.stateKind)

        // 有局面 + 暂停：主标题"已停止指导"，不再按轮次展示
        val board = AssistBoard.canonicalStart()
        val paused = buildOverlayModel(
            snapshot(
                currentFen = AssistBoard.toFen(board, true),
                currentPieces = flatten(board),
                paused = true,
            ),
            null, 0L,
        )
        assertEquals("已停止", paused.stateText)
        assertEquals(OverlayStateKind.IDLE, paused.stateKind)
        assertEquals("已停止指导", paused.headlineText)
    }

    @Test
    fun `statusOverride入参优先于快照覆盖文案且皆空回到常规主标题`() {
        val board = AssistBoard.canonicalStart()
        val fen = AssistBoard.toFen(board, true)
        val pieces = flatten(board)

        // 入参优先于快照里的瞬时覆盖文案
        val both = buildOverlayModel(
            snapshot(currentFen = fen, currentPieces = pieces, statusOverrideText = "快照覆盖"),
            "入参覆盖", 0L,
        )
        assertEquals("入参覆盖", both.headlineText)

        // 入参为空时用快照覆盖文案
        val snapOnly = buildOverlayModel(
            snapshot(currentFen = fen, currentPieces = pieces, statusOverrideText = "快照覆盖"),
            null, 0L,
        )
        assertEquals("快照覆盖", snapOnly.headlineText)

        // 二者皆空：有局面我方回合 → 轮到我方走；无局面 → 识别中
        val normal = buildOverlayModel(
            snapshot(currentFen = fen, currentPieces = pieces),
            null, 0L,
        )
        assertEquals("轮到我方走", normal.headlineText)
        val empty = buildOverlayModel(snapshot(), null, 0L)
        assertEquals("识别中", empty.headlineText)
    }

    @Test
    fun `轮到我方走且开局库命中展示库着胜率与候选序号`() {
        val board = AssistBoard.canonicalStart()
        val pieces = flatten(board)
        val fen = AssistBoard.toFen(board, true)
        val hit = buildOverlayModel(
            snapshot(
                currentFen = fen,
                currentPieces = pieces,
                bookMoves = listOf(book("h2e2", winRate = 60.0, drawNum = 30, loseNum = 10)),
            ),
            null, 0L,
        )
        assertEquals("轮到我方走", hit.headlineText)
        assertEquals("开局库 炮二平五 (h2e2) ✓", hit.candidateText)
        assertEquals(QiTone.GOOD, hit.candidateTone)
        assertTrue(hit.mature)
        assertEquals(7 to 7, hit.arrowFrom)
        assertEquals(4 to 7, hit.arrowTo)
        assertEquals(1, hit.candidateIndex)
        assertEquals(1, hit.candidateCount)
        assertEquals("胜率约 60%", hit.advantageText)
        assertEquals(QiTone.GOOD, hit.advantageTone)

        // 备选位：idx>0 改"开局库备选N"；场数全 0 时不显示胜率
        val alt = buildOverlayModel(
            snapshot(
                currentFen = fen,
                currentPieces = pieces,
                bookMoves = listOf(
                    book("h2e2", winRate = 60.0, drawNum = 30, loseNum = 10),
                    book("e3e4"),
                ),
                selectedCandidate = 1,
            ),
            null, 0L,
        )
        assertEquals("开局库备选2 兵五进一 (e3e4) ✓", alt.candidateText)
        assertEquals(QiTone.GOOD, alt.candidateTone)
        assertTrue(alt.mature)
        assertEquals(4 to 6, alt.arrowFrom)
        assertEquals(4 to 5, alt.arrowTo)
        assertEquals(2, alt.candidateIndex)
        assertEquals(2, alt.candidateCount)
        assertNull(alt.advantageText)
        assertEquals(QiTone.NONE, alt.advantageTone)
    }

    @Test
    fun `开局库着法起点非我方棋子提示轮次可能识别有误`() {
        val board = AssistBoard.canonicalStart()
        val fen = AssistBoard.toFen(board, true)
        // h7e7 是黑炮着法：我方执红时起点不是我方棋子
        val model = buildOverlayModel(
            snapshot(
                currentFen = fen,
                currentPieces = flatten(board),
                bookMoves = listOf(book("h7e7", winRate = 50.0, drawNum = 50, loseNum = 0)),
            ),
            null, 0L,
        )
        assertEquals("轮次可能识别有误\n走一步后自动纠正", model.candidateText)
        assertEquals(QiTone.WARN, model.candidateTone)
        assertFalse(model.mature)
        assertNull(model.arrowFrom)
        assertNull(model.arrowTo)
        assertEquals(0, model.candidateIndex)
        assertEquals(0, model.candidateCount)
        assertNull(model.advantageText)
    }

    @Test
    fun `我方回合分析建议的暂定成熟预判文案与优势行`() {
        val board = AssistBoard.canonicalStart()
        val pieces = flatten(board)
        val fen = AssistBoard.toFen(board, true)
        val line = AnalysisLine(depth = 18, redScoreCp = 260, pv = listOf("h2e2"))
        val analysis = AnalysisResult(fen, true, null, listOf(line))

        fun model(
            nowMs: Long = 0L,
            stableSince: Long = 0L,
            searchSettled: Boolean = false,
            precomputeHit: Boolean = false,
        ) = buildOverlayModel(
            snapshot(
                currentFen = fen,
                currentPieces = pieces,
                lastAnalysis = analysis,
                stableSince = stableSince,
                searchSettled = searchSettled,
                precomputeHit = precomputeHit,
            ),
            null, nowMs,
        )

        val pending = model()
        assertEquals("建议 炮二平五 (h2e2)（暂定）", pending.candidateText)
        assertEquals(QiTone.NONE, pending.candidateTone)
        assertFalse(pending.mature)
        assertEquals(7 to 7, pending.arrowFrom)
        assertEquals(4 to 7, pending.arrowTo)
        assertEquals(1, pending.candidateIndex)
        assertEquals(1, pending.candidateCount)
        assertEquals("红方优势 2.60 深18", pending.advantageText)
        assertEquals(QiTone.GOOD, pending.advantageTone)

        // 成熟阈值边界：距 stableSince 满 1200ms 才算定着
        assertFalse(model(nowMs = 1299L, stableSince = 100L).mature)
        val mature = model(nowMs = 1300L, stableSince = 100L)
        assertTrue(mature.mature)
        assertEquals("建议 炮二平五 (h2e2) ✓", mature.candidateText)

        // searchSettled 直接成熟（不看时钟）
        val settled = model(nowMs = 0L, stableSince = 1000L, searchSettled = true)
        assertTrue(settled.mature)
        assertEquals("建议 炮二平五 (h2e2) ✓", settled.candidateText)

        // 预判β命中标记追加在候选文案末尾
        val precompute = model(precomputeHit = true)
        assertEquals("建议 炮二平五 (h2e2)（暂定）（预判β）", precompute.candidateText)
        val settledPrecompute = model(searchSettled = true, precomputeHit = true)
        assertEquals("建议 炮二平五 (h2e2) ✓（预判β）", settledPrecompute.candidateText)
    }

    @Test
    fun `selectedCandidate切换备选分析行与对应色调`() {
        val board = AssistBoard.canonicalStart()
        val fen = AssistBoard.toFen(board, true)
        val lines = listOf(
            AnalysisLine(depth = 18, redScoreCp = 260, pv = listOf("h2e2")),
            AnalysisLine(depth = 12, redScoreCp = -150, pv = listOf("e3e4")),
        )
        val model = buildOverlayModel(
            snapshot(
                currentFen = fen,
                currentPieces = flatten(board),
                lastAnalysis = AnalysisResult(fen, true, null, lines),
                selectedCandidate = 1,
            ),
            null, 0L,
        )
        assertEquals("备选2 兵五进一 (e3e4)（暂定）", model.candidateText)
        assertEquals(QiTone.NONE, model.candidateTone)
        assertEquals(4 to 6, model.arrowFrom)
        assertEquals(4 to 5, model.arrowTo)
        assertEquals(2, model.candidateIndex)
        assertEquals(2, model.candidateCount)
        assertEquals("红方劣势 1.50 深12", model.advantageText)
        assertEquals(QiTone.BAD, model.advantageTone)
    }

    @Test
    fun `优势行色调按我方视角翻转`() {
        val board = AssistBoard.canonicalStart()
        val pieces = flatten(board)
        val fen = AssistBoard.toFen(board, false)
        val tracker = trackerOf(redGo = false)

        fun model(redScoreCp: Int) = buildOverlayModel(
            snapshot(
                currentFen = fen,
                currentPieces = pieces,
                currentOrientation = Orientation.FLIPPED,
                mySideIsRed = false,
                tracker = tracker,
                lastAnalysis = AnalysisResult(
                    fen, false, null,
                    listOf(AnalysisLine(depth = 20, redScoreCp = redScoreCp, pv = listOf("h7e7"))),
                ),
            ),
            null, 0L,
        )

        // 我方执黑：红方占优 = 我方劣势（BAD）
        val redFavored = model(150)
        assertEquals("轮到我方走", redFavored.headlineText)
        assertEquals("建议 炮8平5 (h7e7)（暂定）", redFavored.candidateText)
        assertEquals("红方优势 1.50 深20", redFavored.advantageText)
        assertEquals(QiTone.BAD, redFavored.advantageTone)
        assertTrue(redFavored.flipped)
        assertFalse(redFavored.mySideIsRed)

        // 我方执黑：红方劣势 = 我方占优（GOOD）
        val blackFavored = model(-150)
        assertEquals("红方劣势 1.50 深20", blackFavored.advantageText)
        assertEquals(QiTone.GOOD, blackFavored.advantageTone)
    }

    @Test
    fun `引擎返回none提示无可用着法`() {
        val board = AssistBoard.canonicalStart()
        val fen = AssistBoard.toFen(board, true)
        val analysis = AnalysisResult(
            fen, true, null,
            listOf(AnalysisLine(depth = 20, pv = listOf("(none)"))),
        )
        val model = buildOverlayModel(
            snapshot(currentFen = fen, currentPieces = flatten(board), lastAnalysis = analysis),
            null, 0L,
        )
        assertEquals("无可用着法\n（困毙或已无着可走）", model.candidateText)
        assertEquals(QiTone.WARN, model.candidateTone)
        assertFalse(model.mature)
        assertNull(model.advantageText)
        assertNull(model.arrowFrom)
    }

    @Test
    fun `识别不健康时隐藏旧建议而手动模式照常展示`() {
        val board = AssistBoard.canonicalStart()
        val pieces = flatten(board)
        val fen = AssistBoard.toFen(board, true)
        val analysis = AnalysisResult(
            fen, true, null,
            listOf(AnalysisLine(depth = 18, redScoreCp = 260, pv = listOf("h2e2"))),
        )

        // 识别失败：不展示旧建议
        val unhealthy = buildOverlayModel(
            snapshot(
                currentFen = fen,
                currentPieces = pieces,
                lastAnalysis = analysis,
                recMissStreak = 1,
            ),
            null, 0L,
        )
        assertNull("识别失败时不得展示旧建议", unhealthy.candidateText)
        assertNull(unhealthy.advantageText)
        assertFalse(unhealthy.mature)

        // 引擎就绪时退到"思考中"兜底，同样不露旧建议
        val unhealthyReady = buildOverlayModel(
            snapshot(
                currentFen = fen,
                currentPieces = pieces,
                lastAnalysis = analysis,
                recMissStreak = 1,
                engineReady = true,
            ),
            null, 0L,
        )
        assertEquals("引擎思考中…", unhealthyReady.candidateText)
        assertNull(unhealthyReady.advantageText)

        // 卡帧标记同样按识别不健康处理
        val stalled = buildOverlayModel(
            snapshot(
                currentFen = fen,
                currentPieces = pieces,
                lastAnalysis = analysis,
                replayStalled = true,
            ),
            null, 0L,
        )
        assertNull(stalled.candidateText)

        // 手动模式由用户维护局面：不受识别健康度影响，照常展示建议
        val manual = buildOverlayModel(
            snapshot(
                currentFen = fen,
                currentPieces = pieces,
                lastAnalysis = analysis,
                recMissStreak = 5,
                manualMode = true,
            ),
            null, 0L,
        )
        assertEquals("手动模式", manual.stateText)
        assertEquals(OverlayStateKind.MANUAL, manual.stateKind)
        assertEquals("建议 炮二平五 (h2e2)（暂定）", manual.candidateText)
        assertEquals("红方优势 2.60 深18", manual.advantageText)
    }

    @Test
    fun `对方回合pv不少于两手时给出文字预案`() {
        val board = AssistBoard.canonicalStart()
        val pieces = flatten(board)
        val fen = AssistBoard.toFen(board, false)
        val tracker = trackerOf(redGo = false)
        val line = AnalysisLine(depth = 16, redScoreCp = 100, pv = listOf("h7e7", "h2e2"))
        val model = buildOverlayModel(
            snapshot(
                currentFen = fen,
                currentPieces = pieces,
                tracker = tracker,
                lastAnalysis = AnalysisResult(fen, false, null, listOf(line)),
            ),
            null, 0L,
        )
        assertEquals("轮到对方走", model.headlineText)
        assertEquals("若对方走炮8平5 (h7e7)\n我方应炮二平五 (h2e2)", model.candidateText)
        assertEquals(QiTone.NONE, model.candidateTone)
        assertEquals("红方优势 1.00 深16", model.advantageText)
        assertEquals(QiTone.GOOD, model.advantageTone)
        assertNull(model.arrowFrom)
        assertNull(model.arrowTo)
        assertFalse(model.mature)
        assertEquals(0, model.candidateIndex)
        assertEquals(0, model.candidateCount)

        // pv 不足两手（缺少我方应手）：不出预案
        val short = buildOverlayModel(
            snapshot(
                currentFen = fen,
                currentPieces = pieces,
                tracker = tracker,
                lastAnalysis = AnalysisResult(
                    fen, false, null,
                    listOf(AnalysisLine(depth = 16, redScoreCp = 100, pv = listOf("h7e7"))),
                ),
            ),
            null, 0L,
        )
        assertNull(short.candidateText)
        assertNull(short.advantageText)
    }

    @Test
    fun `我方回合引擎就绪尚无分析时提示引擎思考中`() {
        val board = AssistBoard.canonicalStart()
        val pieces = flatten(board)
        val fen = AssistBoard.toFen(board, true)
        val ready = buildOverlayModel(
            snapshot(currentFen = fen, currentPieces = pieces, engineReady = true),
            null, 0L,
        )
        assertEquals("识别中", ready.stateText)
        assertEquals(OverlayStateKind.RUNNING, ready.stateKind)
        assertEquals("轮到我方走", ready.headlineText)
        assertEquals("引擎思考中…", ready.candidateText)
        assertEquals(QiTone.WARN, ready.candidateTone)
        assertNull(ready.advantageText)
        assertFalse(ready.mature)

        // 引擎未就绪：既无建议也无思考中提示
        val warming = buildOverlayModel(
            snapshot(currentFen = fen, currentPieces = pieces),
            null, 0L,
        )
        assertNull(warming.candidateText)
        assertEquals("引擎预热中", warming.stateText)
        assertEquals(OverlayStateKind.WAITING, warming.stateKind)
    }

    @Test
    fun `深度与时间芯片按制式互斥且档位透传`() {
        val depth = buildOverlayModel(
            snapshot(searchModeIsTime = false, strengthIndex = 1, timeIndex = 3, hashIndex = 2),
            null, 0L,
        )
        assertEquals("20", depth.depthText)
        assertNull(depth.timeText)
        assertEquals("1024", depth.hashText)

        val time = buildOverlayModel(
            snapshot(searchModeIsTime = true, strengthIndex = 1, timeIndex = 3, hashIndex = 3),
            null, 0L,
        )
        assertNull(time.depthText)
        assertEquals("5s", time.timeText)
        assertEquals("2048", time.hashText)

        // 默认档：深度 12、Hash 256
        val defaults = buildOverlayModel(snapshot(), null, 0L)
        assertEquals("12", defaults.depthText)
        assertNull(defaults.timeText)
        assertEquals("256", defaults.hashText)
    }

    @Test
    fun `引擎名变招路数教练开关与棋盘透传`() {
        val board = AssistBoard.canonicalStart()
        val pieces = flatten(board)
        val model = buildOverlayModel(
            snapshot(
                currentPieces = pieces,
                engineName = "onnx",
                multiPv = 3,
                coachVisible = true,
                paused = true,
                manualMode = true,
                manualSelected = 3 to 4,
                currentOrientation = Orientation.FLIPPED,
                mySideIsRed = false,
            ),
            null, 0L,
        )
        assertEquals("ONNX", model.engineText)
        assertEquals(3, model.multiPv)
        assertTrue(model.coachActive)
        assertTrue(model.paused)
        assertTrue(model.manualMode)
        assertEquals(3 to 4, model.selectedCell)
        assertTrue(model.flipped)
        assertFalse(model.mySideIsRed)
        assertSame(pieces, model.pieces)

        // 另一组默认：YOLO、1 路、教练关、未暂停、非手动、无选格、标准朝向
        val yolo = buildOverlayModel(snapshot(engineName = "yolo"), null, 0L)
        assertEquals("YOLO", yolo.engineText)
        assertEquals(1, yolo.multiPv)
        assertFalse(yolo.coachActive)
        assertFalse(yolo.paused)
        assertFalse(yolo.manualMode)
        assertNull(yolo.selectedCell)
        assertFalse(yolo.flipped)
        assertTrue(yolo.mySideIsRed)
        assertNull(yolo.pieces)
    }

    @Test
    fun `遮挡文案按责任窗细分且主面板优先`() {
        val panel = buildOverlayModel(snapshot(panelOccluded = true), null, 0L)
        assertEquals("挡住棋盘，建议移开", panel.occludedText)
        val coach = buildOverlayModel(snapshot(coachOccluded = true), null, 0L)
        assertEquals("拆招窗挡住棋盘，建议移开", coach.occludedText)
        val both = buildOverlayModel(
            snapshot(panelOccluded = true, coachOccluded = true),
            null, 0L,
        )
        assertEquals("挡住棋盘，建议移开", both.occludedText)
        val none = buildOverlayModel(snapshot(), null, 0L)
        assertNull(none.occludedText)
    }
}
