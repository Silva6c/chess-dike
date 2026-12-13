package com.xqdk.chess.learn

import com.xqdk.chess.assist.AnalysisEngine
import com.xqdk.chess.assist.AnalysisLine
import com.xqdk.chess.assist.AnalysisResult
import com.xqdk.chess.gamelogic.Board
import com.xqdk.chess.gamelogic.Piece
import com.xqdk.chess.gamelogic.Position
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 学习模式状态机纯 JVM 单测（fake 引擎 + 可手动逐任务 flush 的调度器）。
 * 坐标 canonical：红恒 y=9；UCCI 'h2e2'=(1,7)→(4,7)（红炮二平五）。
 *
 * 【雷区】controller 的引擎回调统一经 Scheduler 投递（生产=主线程 FIFO）——测试里
 * RecorderScheduler 记录任务，[RecorderScheduler.flush] 每次**只跑一个任务**，
 * 与生产的主线程串行语义一致：先 flush 跑掉"评估收束"，再 flush 跑掉"红警示转纠正"。
 */
class LearnGameControllerTest {

    /** fake 引擎：记录请求，由测试直接回调 controller */
    private class FakeLearnEngine : LearnEngine {
        val requests = mutableListOf<Pair<String, Int?>>() // fen to oneShotPv
        var started = false
        var shutDown = false
        /** 对手强度档（LearnEngine.setSkillLevel 转发记录；属性名避让接口 setter JVM 签名） */
        var engineSkillLevel: Int? = null

        override fun start() { started = true }
        override fun request(fen: String) { requests.add(fen to null) }
        override fun requestOneShotPv(fen: String, pv: Int) { requests.add(fen to pv) }
        override fun setSkillLevel(level: Int?) { engineSkillLevel = level }
        override fun shutdown() { shutDown = true }
    }

    /** 记录式调度器：flush 每次只执行队首一个任务（镜像主线程 FIFO 逐任务语义） */
    private class RecorderScheduler : LearnGameController.Scheduler {
        val tasks = ArrayDeque<Runnable>()
        override fun postDelayed(r: Runnable, delayMs: Long) { tasks.addLast(r) }
        fun flush() {
            if (tasks.isNotEmpty()) tasks.removeFirst().run()
        }
    }

    private class RecorderListener : LearnGameController.Listener {
        var renders = 0
        val errors = mutableListOf<String>()
        var readyCount = 0
        override fun onRender() { renders++ }
        override fun onEngineReady() { readyCount++ }
        override fun onEngineError(message: String) { errors.add(message) }
    }

    /** 构造一次评估结果（P' 盘面：红方视角分数按约定写在 redScoreCp，走子方由 redGo 表达） */
    private fun evalResult(fen: String, redGo: Boolean, redScoreCp: Int, bestMove: String?) =
        AnalysisResult(fen, redGo, bestMove,
            listOf(AnalysisLine(1, 12, redScoreCp, null, bestMove?.let { listOf(it) } ?: emptyList())))

    private fun line(multiPv: Int, redScoreCp: Int, firstMove: String) =
        AnalysisLine(multiPv, 12, redScoreCp, null, listOf(firstMove, "h9g7"))

    private fun newController(): Quad {
        val engine = FakeLearnEngine()
        val scheduler = RecorderScheduler()
        val controller = LearnGameController(engine, scheduler, RecorderListener())
        return Quad(controller, engine, scheduler)
    }

    private class Quad(
        val c: LearnGameController,
        val engine: FakeLearnEngine,
        val scheduler: RecorderScheduler,
    )

    /** 标准开局：红炮二平五（(1,7)→(4,7)）并返回引擎评估请求的 fenAfter */
    private fun playCannonToCenter(q: Quad): String {
        q.c.onCellTap(1, 7)
        assertTrue(q.c.legalTargets.any { it.x == 4 && it.y == 7 })
        q.c.onCellTap(4, 7)
        assertEquals(LearnGameController.State.EVALUATING, q.c.state)
        return q.engine.requests.last().first
    }

    @Test
    fun `新局初始状态`() {
        val q = newController()
        q.c.startNewGame(true)
        assertEquals(LearnGameController.State.HUMAN_TURN, q.c.state)
        assertTrue(q.c.myRed)
        assertEquals(32, q.c.piecesArray().count { it != 0 })
        assertTrue(q.c.trend.isEmpty())
        assertNull(q.c.scoreText)
    }

    @Test
    fun `优解放行且回着复用同一评估搜索`() {
        val q = newController()
        q.c.startNewGame(true)
        val fenAfter = playCannonToCenter(q)
        assertEquals(Position(1, 7) to Position(4, 7),
            q.c.previewMove!!.fromPosition to q.c.previewMove!!.toPosition)

        // 评估结果：红方视角 +40（优解），bestmove=黑方应着 h9g7（马(7,0)→(6,2)）
        q.c.onSearchDone(evalResult(fenAfter, redGo = false, redScoreCp = 40, bestMove = "h9g7"))
        q.scheduler.flush()

        assertEquals(LearnGameController.State.HUMAN_TURN, q.c.state)
        assertNull(q.c.previewMove)
        // 落盘：炮在 (4,7)、起点空；黑马已应着 (6,2)
        assertEquals(Piece.WPAO, q.c.board.getPieceByPosition(4, 7))
        assertEquals(Piece.EMPTY, q.c.board.getPieceByPosition(1, 7))
        assertEquals(Piece.BMA, q.c.board.getPieceByPosition(6, 2))
        // 一次搜索两用：回着没有另发请求
        assertEquals(1, q.engine.requests.size)
        assertEquals(listOf(40), q.c.trend)
        assertEquals("+0.40", q.c.scoreText)
        assertNotNull(q.c.lastMove)
    }

    @Test
    fun `坏棋触发纠正全流_幽灵与三解`() {
        val q = newController()
        q.c.startNewGame(true)
        val fenBefore = q.c.board.toFENString()
        val fenAfter = playCannonToCenter(q)

        // 坏棋：红方视角 -120（< -30 阈值）→ 第一笔 flush 跑评估收束 → RED_WARNING
        q.c.onSearchDone(evalResult(fenAfter, redGo = false, redScoreCp = -120, bestMove = "h9g7"))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.RED_WARNING, q.c.state)
        assertEquals("-1.20", q.c.scoreText) // 红警示期即显示被撤着的负分
        assertNotNull(q.c.previewMove)
        assertNotNull(q.c.redArrow)
        assertNull(q.c.ghostMove)
        // 盘面未落：炮仍在 (1,7)
        assertEquals(Piece.WPAO, q.c.board.getPieceByPosition(1, 7))

        // 第二笔 flush 跑"红警示转纠正"：撤预览挂幽灵，发起三解搜索（requestOneShotPv 3）
        q.scheduler.flush()
        assertEquals(LearnGameController.State.CORRECTION, q.c.state)
        assertNull(q.c.previewMove)
        assertEquals(Position(1, 7) to Position(4, 7),
            q.c.ghostMove!!.fromPosition to q.c.ghostMove!!.toPosition)
        val guidanceReq = q.engine.requests.last()
        assertEquals(fenBefore to 3, guidanceReq.first to guidanceReq.second)

        // 三解返回
        q.c.onSearchDone(AnalysisResult(fenBefore, true, null, listOf(
            line(1, 45, "h2e2"), line(2, 30, "b0c2"), line(3, 12, "e3e4"))))
        q.scheduler.flush()
        assertEquals(3, q.c.greenSolutions.size)
        assertEquals("炮二平五", q.c.greenSolutions[0].chsText)
        assertEquals("-1.20", q.c.scoreText) // 纠正期显示被撤着的负分
        // 逻辑盘面始终是走子前局面
        assertEquals(Piece.WPAO, q.c.board.getPieceByPosition(1, 7))
        assertTrue(q.c.trend.isEmpty()) // 被拒的着不计走势
    }

    @Test
    fun `执迷不悟_重复同一坏棋放行并复用缓存应着`() {
        val q = newController()
        q.c.startNewGame(true)
        val fenAfter = playCannonToCenter(q)
        q.c.onSearchDone(evalResult(fenAfter, redGo = false, redScoreCp = -120, bestMove = "h9g7"))
        q.scheduler.flush(); q.scheduler.flush() // → CORRECTION
        val before = q.engine.requests.size

        // CORRECTION 中原样重走 (1,7)→(4,7) → 放行，不重新评估、不另搜回着
        //（执迷路径不经 EVALUATING，onCellTap 内同步完成落盘与回着）
        q.c.onCellTap(1, 7)
        assertTrue(q.c.legalTargets.any { it.x == 4 && it.y == 7 })
        q.c.onCellTap(4, 7)
        assertEquals(LearnGameController.State.HUMAN_TURN, q.c.state)
        assertNull(q.c.ghostMove)
        assertEquals(before, q.engine.requests.size) // 复用缓存 R，零新请求
        assertEquals(Piece.WPAO, q.c.board.getPieceByPosition(4, 7))
        assertEquals(Piece.BMA, q.c.board.getPieceByPosition(6, 2)) // 缓存应着 h9g7 已落
        assertEquals(listOf(-120), q.c.trend) // 被拒的着从不计走势，放行时记一次
    }

    @Test
    fun `更正后重新应对`() {
        val q = newController()
        q.c.startNewGame(true)
        val fenBad = playCannonToCenter(q)
        q.c.onSearchDone(evalResult(fenBad, redGo = false, redScoreCp = -120, bestMove = "h9g7"))
        q.scheduler.flush(); q.scheduler.flush() // → CORRECTION

        // 走另一着：马(1,9)→(2,7)（b0c2）
        // 【回归锁】换着评估时旧纠正周期的叠加层（幽灵/红箭头/三解）一并清除
        q.c.onCellTap(1, 9)
        assertTrue(q.c.legalTargets.any { it.x == 2 && it.y == 7 })
        q.c.onCellTap(2, 7)
        assertEquals(LearnGameController.State.EVALUATING, q.c.state)
        assertNull(q.c.ghostMove)
        assertNull(q.c.redArrow)
        assertTrue(q.c.greenSolutions.isEmpty())
        val fenFix = q.engine.requests.last().first
        assertTrue(fenFix != fenBad)
        q.c.onSearchDone(evalResult(fenFix, redGo = false, redScoreCp = 60, bestMove = "h9g7"))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.HUMAN_TURN, q.c.state)
        assertNull(q.c.ghostMove)
        assertEquals(listOf(60), q.c.trend) // 被撤的坏棋从未计入
        assertEquals(Piece.WMA, q.c.board.getPieceByPosition(2, 7))
    }

    @Test
    fun `interrupted 结果重发同局面请求`() {
        val q = newController()
        q.c.startNewGame(true)
        val fenAfter = playCannonToCenter(q)
        q.c.onSearchDone(AnalysisResult(fenAfter, false, null, emptyList(), interrupted = true))
        q.scheduler.flush()
        assertEquals(2, q.engine.requests.size) // 重发
        assertEquals(LearnGameController.State.EVALUATING, q.c.state)
    }

    @Test
    fun `评估持续失败退回走子前状态并报错`() {
        val q = newController()
        q.c.startNewGame(true)
        val fenAfter = playCannonToCenter(q)
        repeat(3) {
            q.c.onSearchDone(AnalysisResult(fenAfter, false, null, emptyList(), interrupted = true))
            q.scheduler.flush()
        }
        assertEquals(LearnGameController.State.HUMAN_TURN, q.c.state)
        assertNull(q.c.previewMove)
        // 炮未动（走子从未落盘）
        assertEquals(Piece.WPAO, q.c.board.getPieceByPosition(1, 7))
        assertEquals(Piece.EMPTY, q.c.board.getPieceByPosition(4, 7))
        assertEquals(3, q.engine.requests.size) // 首发 + 两次重发
        // 炮未落盘已断言；错误上报断言见下一用例
    }

    @Test
    fun `评估失败报错给监听者`() {
        val engine = FakeLearnEngine()
        val scheduler = RecorderScheduler()
        val listener = RecorderListener()
        val c = LearnGameController(engine, scheduler, listener)
        c.startNewGame(true)
        c.onCellTap(1, 7); c.onCellTap(4, 7)
        val fenAfter = engine.requests[0].first
        repeat(3) {
            c.onSearchDone(AnalysisResult(fenAfter, false, null, emptyList(), interrupted = true))
            scheduler.flush()
        }
        assertEquals(1, listener.errors.size)
        assertTrue(listener.errors[0].contains("评估失败"))
        assertEquals(LearnGameController.State.HUMAN_TURN, c.state)
    }

    @Test
    fun `新局后过期评估回调被丢弃`() {
        val q = newController()
        q.c.startNewGame(true)
        val stale = playCannonToCenter(q)
        q.c.startNewGame(true) // 新局（此前请求已发）
        q.c.onSearchDone(evalResult(stale, redGo = false, redScoreCp = 40, bestMove = "h9g7"))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.HUMAN_TURN, q.c.state)
        assertEquals(32, q.c.piecesArray().count { it != 0 }) // 盘面未被过期结果污染
        assertTrue(q.c.trend.isEmpty())
    }

    @Test
    fun `悔棋撤两回完整流`() {
        val q = newController()
        q.c.startNewGame(true)
        val startFen = q.c.board.toFENString()
        val fenAfter = playCannonToCenter(q)
        q.c.onSearchDone(evalResult(fenAfter, redGo = false, redScoreCp = 40, bestMove = "h9g7"))
        q.scheduler.flush()
        assertEquals(listOf(40), q.c.trend)
        assertTrue(q.c.canUndo)

        q.c.undo()
        assertEquals(LearnGameController.State.HUMAN_TURN, q.c.state)
        assertEquals(startFen, q.c.board.toFENString())
        assertTrue(q.c.trend.isEmpty())
        assertNull(q.c.scoreText)
        assertEquals(Piece.WPAO, q.c.board.getPieceByPosition(1, 7))
    }

    @Test
    fun `纠正期悔棋退出纠正`() {
        val q = newController()
        q.c.startNewGame(true)
        val fenAfter = playCannonToCenter(q)
        q.c.onSearchDone(evalResult(fenAfter, redGo = false, redScoreCp = -120, bestMove = "h9g7"))
        q.scheduler.flush(); q.scheduler.flush()
        assertEquals(LearnGameController.State.CORRECTION, q.c.state)

        q.c.undo()
        assertEquals(LearnGameController.State.HUMAN_TURN, q.c.state)
        assertNull(q.c.ghostMove)
        assertNull(q.c.redArrow)
        assertTrue(q.c.greenSolutions.isEmpty())
        // 退出纠正后同一着重新评估（不再是执迷放行）
        q.c.onCellTap(1, 7); q.c.onCellTap(4, 7)
        assertEquals(LearnGameController.State.EVALUATING, q.c.state)
    }

    @Test
    fun `执黑正常好棋不触发纠正_相对损失判定`() {
        val q = newController()
        q.c.startNewGame(false) // 我方黑 → 红先 = 皮卡鱼先走
        // 消化引擎首着（红炮二平五 h2e2 = (7,7)→(4,7)，UCCI 文件从红方右手起数）；
        // 其搜索分数（红方视角 +30 → 我方 -30）成为下一手判定的基线
        q.c.onSearchDone(evalResult(q.engine.requests[0].first, redGo = true, redScoreCp = 30, bestMove = "h2e2"))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.HUMAN_TURN, q.c.state)
        assertEquals(-30, q.c.lastEvalCp)
        assertEquals("-0.30", q.c.scoreText)

        // 【回归锁（2026-11-09 用户报告）】执黑时红方先手分恒正，绝对阈值会把
        // 正常好棋误判成坏棋（每手自动出提示）——改为相对基线的损失判定：
        // 我方 -40，损失仅 10cp（≥ 基线-30）→ 优解放行，不得触发纠正
        q.c.onCellTap(1, 2); q.c.onCellTap(4, 2) // 黑炮(1,2)→(4,2) 平中
        assertEquals(LearnGameController.State.EVALUATING, q.c.state)
        val fenAfter = q.engine.requests.last().first
        q.c.onSearchDone(evalResult(fenAfter, redGo = true, redScoreCp = 40, bestMove = "h2e2"))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.HUMAN_TURN, q.c.state)
        assertEquals(listOf(-40), q.c.trend)

        // 大幅损失（红方视角 +250 → 我方 -250，损失 210cp）→ 纠正。
        // 注：(4,2) 炮身前 (4,3) 有己卒屏住纵向，横平 (3,2) 才是合法着
        q.c.onCellTap(4, 2); q.c.onCellTap(3, 2) // 黑炮(4,2)→(3,2)
        val fenBlunder = q.engine.requests.last().first
        q.c.onSearchDone(evalResult(fenBlunder, redGo = true, redScoreCp = 250, bestMove = "h2e2"))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.RED_WARNING, q.c.state)
    }

    @Test
    fun `相对损失判定_红方损失15cp放行_损失175cp纠正`() {
        val q = newController()
        q.c.startNewGame(true)
        val fenAfter = playCannonToCenter(q)
        q.c.onSearchDone(evalResult(fenAfter, redGo = false, redScoreCp = 40, bestMove = "h9g7"))
        q.scheduler.flush()
        // 基线 40：下一手评估 25（损失 15cp ≤ 80）→ 放行——锁定基线参与损失计算
        q.c.onCellTap(1, 9); q.c.onCellTap(2, 7) // 马 b0c2
        val fen2 = q.engine.requests.last().first
        q.c.onSearchDone(evalResult(fen2, redGo = false, redScoreCp = 25, bestMove = "h9g7"))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.HUMAN_TURN, q.c.state)

        // 基线 25：下一手评估 -150（损失 175cp > 80）→ 纠正。
        // 注：走马不走炮——(4,7) 炮身前 (4,6) 有己方兵，纵向被屏，(4,4) 并非合法落点；
        // 损失 35cp（-10）在新容差 80 内属"准确着子"，不再触发纠正（2026-11-09 用户报告）
        q.c.onCellTap(2, 7)
        assertTrue(q.c.legalTargets.any { it.x == 4 && it.y == 8 })
        q.c.onCellTap(4, 8) // 马(2,7)→(4,8)
        val fen3 = q.engine.requests.last().first
        q.c.onSearchDone(evalResult(fen3, redGo = false, redScoreCp = -150, bestMove = "h9g7"))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.RED_WARNING, q.c.state)
    }

    @Test
    fun `三解分数文案与我方视角`() {
        val q = newController()
        q.c.startNewGame(true)
        val fenBad = playCannonToCenter(q)
        q.c.onSearchDone(evalResult(fenBad, redGo = false, redScoreCp = -120, bestMove = "h9g7"))
        q.scheduler.flush(); q.scheduler.flush()
        q.c.onSearchDone(AnalysisResult(q.c.board.toFENString(), true, null, listOf(
            line(1, 45, "h2e2"), line(2, -30, "b0c2"))))
        q.scheduler.flush()
        assertEquals(2, q.c.greenSolutions.size)
        assertEquals("+0.45", q.c.greenSolutions[0].scoreText)
        assertEquals("-0.30", q.c.greenSolutions[1].scoreText)
    }

    // ==== E1 可解释性指导：纠正态变着链（只翻译不发明）====

    @Test
    fun `坏棋纠正显示皮卡鱼变着链中文翻译`() {
        val q = newController()
        q.c.startNewGame(true)
        val fenAfter = playCannonToCenter(q)
        // 评估线 PV 两手：黑马 h9g7=马8进7（(7,0)→(6,2)）→ 红马 b0c2=马八进七（(1,9)→(2,7)）
        q.c.onSearchDone(AnalysisResult(fenAfter, false, "h9g7", listOf(
            AnalysisLine(1, 12, -120, null, listOf("h9g7", "b0c2")))))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.RED_WARNING, q.c.state)
        q.scheduler.flush()
        assertEquals(LearnGameController.State.CORRECTION, q.c.state)
        assertEquals("皮卡鱼接下来：马8进7 → 马八进七", q.c.correctionPvText)

        // 悔棋退出纠正 → 变着链随叠加层一并清空
        q.c.undo()
        assertEquals(LearnGameController.State.HUMAN_TURN, q.c.state)
        assertNull(q.c.correctionPvText)
    }

    @Test
    fun `变着链超四手截断加省略号`() {
        val q = newController()
        q.c.startNewGame(true)
        val fenAfter = playCannonToCenter(q)
        // PV 六手只取前四：马8进7 / 马八进七 / 马2进3（黑马 (1,0)→(2,2)）/ 兵五进一（红兵 (4,6)→(4,5)）
        q.c.onSearchDone(AnalysisResult(fenAfter, false, "h9g7", listOf(
            AnalysisLine(1, 12, -120, null,
                listOf("h9g7", "b0c2", "b9c7", "e3e4", "h9g7", "b0c2")))))
        q.scheduler.flush(); q.scheduler.flush()
        assertEquals(LearnGameController.State.CORRECTION, q.c.state)
        assertEquals("皮卡鱼接下来：马8进7 → 马八进七 → 马2进3 → 兵五进一 …", q.c.correctionPvText)
    }

    @Test
    fun `变着链空或解析失败不显示`() {
        val q = newController()
        q.c.startNewGame(true)
        val fenAfter = playCannonToCenter(q)
        // 空 PV → 不显示
        q.c.onSearchDone(AnalysisResult(fenAfter, false, "h9g7", listOf(
            AnalysisLine(1, 12, -120, null, emptyList()))))
        q.scheduler.flush(); q.scheduler.flush()
        assertEquals(LearnGameController.State.CORRECTION, q.c.state)
        assertNull(q.c.correctionPvText)

        // 退出纠正后换一着评估（坏棋触发新纠正周期）：PV 混入越界 UCCI（z 列越界）→ 同样不显示
        q.c.undo()
        q.c.onCellTap(1, 9)
        assertTrue(q.c.legalTargets.any { it.x == 2 && it.y == 7 })
        q.c.onCellTap(2, 7)
        val fenFix = q.engine.requests.last().first
        q.c.onSearchDone(AnalysisResult(fenFix, false, "h9g7", listOf(
            AnalysisLine(1, 12, -120, null, listOf("zz99")))))
        q.scheduler.flush(); q.scheduler.flush()
        assertEquals(LearnGameController.State.CORRECTION, q.c.state)
        assertNull(q.c.correctionPvText)
    }

    // ==== E2 可解释性指导：纠正态概念状态并列（句式铁律=状态+实测分差并列）====

    @Test
    fun `E2 开局坏棋无新增概念状态则指导文案为空`() {
        val q = newController()
        q.c.startNewGame(true)
        val fenAfter = playCannonToCenter(q)
        // 差量口径语义锁：P 中黑炮(1,2) 借红炮(1,7)作架瞄红马(1,9)；炮移走后马
        // 变成架、瞄准解除（改善非新增）→ 不报。其余悬挂/蹩腿/牵制/困子均无新增
        //（黑炮(7,2) 借兵(7,6)架瞄红炮(7,7) 两态相同）→ 指导文案空、不显示
        q.c.onSearchDone(evalResult(fenAfter, redGo = false, redScoreCp = -120, bestMove = "h9g7"))
        q.scheduler.flush(); q.scheduler.flush()
        assertEquals(LearnGameController.State.CORRECTION, q.c.state)
        assertNull(q.c.correctionNotesText)

        // 执迷放行 → 纠正周期字段一并清空（分值行已有实测负分）
        q.c.onCellTap(1, 7)
        assertTrue(q.c.legalTargets.any { it.x == 4 && it.y == 7 })
        q.c.onCellTap(4, 7)
        assertEquals(LearnGameController.State.HUMAN_TURN, q.c.state)
        assertNull(q.c.correctionNotesText)
    }

    @Test
    fun `E2 残局悬挂场景并列文案`() {
        val q = newController()
        q.c.startNewGame(true)
        // 残局盘：帅(4,9) 将(3,0) 兵(4,4) 红车(4,8) 黑车(4,0)——兵有车防守不悬挂
        val fen0 = conceptBoardFen()
        assertTrue(q.c.restoreSave(LearnGameController.SavedGame(
            fen = fen0, myRed = true, decisionPoints = listOf(fen0),
            trend = emptyList(), lastEvalCp = null, lastEvalMate = null,
            lastMoveUcci = null, awaitingReply = false, resultText = null,
        )))
        assertEquals(LearnGameController.State.HUMAN_TURN, q.c.state)
        // 坏棋：车(4,8)→(3,8) 撤走防守（crafted 分 −120 触发纠正）→ 兵新增悬挂
        q.c.onCellTap(4, 8)
        assertTrue(q.c.legalTargets.any { it.x == 3 && it.y == 8 })
        q.c.onCellTap(3, 8)
        val fenAfter = q.engine.requests.last().first
        q.c.onSearchDone(evalResult(fenAfter, false, -120, "h9g7"))
        q.scheduler.flush(); q.scheduler.flush()
        assertEquals(LearnGameController.State.CORRECTION, q.c.state)
        assertEquals("走后：兵无根（正被对方瞄准） · 实测 -1.20", q.c.correctionNotesText)
    }

    /** 概念差量测试盘：帅(4,9) 将(3,0) 红兵(4,4) 红车(4,8) 黑车(4,0) → FEN */
    private fun conceptBoardFen(): String {
        val b = Board().apply { clear() }
        b.setPieceByPosition(Position(4, 9), Piece.WSHUAI)
        b.setPieceByPosition(Position(3, 0), Piece.BJIANG)
        b.setPieceByPosition(Position(4, 4), Piece.WBING)
        b.setPieceByPosition(Position(4, 8), Piece.WJU)
        b.setPieceByPosition(Position(4, 0), Piece.BJU)
        return b.toFENString()
    }

    // ==== E3 可解释性指导：放行态评语三档（每决策点只评一次）====

    @Test
    fun `E3 首着与mate分支不出评语`() {
        val q = newController()
        q.c.startNewGame(true)
        // 首着无基线 + mate 分支：损失语义均不成立 → 不评（双条件一个用例锁死）
        val fenAfter = playCannonToCenter(q)
        q.c.onSearchDone(AnalysisResult(fenAfter, false, "h9g7", listOf(
            AnalysisLine(1, 12, 0, 2, listOf("h9g7")))))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.HUMAN_TURN, q.c.state)
        assertNull(q.c.coachComment)
    }

    /** 边界场景基建：开局盘 + 基线 0（restoreSave）→ 已走炮二平五，返回 (q, fenAfter)。
     *  胜率口径（2026-11-22）的边界用例统一锚基线 0——阈值=cp 档位常量在基线 0 处的
     *  胜率换算，边界处与判定同表达式恒等；非零基线由曲线自然缩放（升档用例另见
     *  "胜率口径"段） */
    private fun baselineZeroWithCannon(): Pair<Quad, String> {
        val q = newController()
        q.c.startNewGame(true)
        val fen0 = Board().toFENString()
        assertTrue(q.c.restoreSave(LearnGameController.SavedGame(
            fen = fen0, myRed = true, decisionPoints = listOf(fen0),
            trend = emptyList(), lastEvalCp = 0, lastEvalMate = null,
            lastMoveUcci = null, awaitingReply = false, resultText = null,
        )))
        return q to playCannonToCenter(q)
    }

    @Test
    fun `E3 评语三档边界`() {
        // 场景一：损失 15 = 好棋上界（GOOD 边界；点缀=炮离初始列解除对黑马瞄准
        // 的改善面，主句取第一点缀、次句无第二点缀 → null）
        run {
            val (q, fen) = baselineZeroWithCannon()
            q.c.onSearchDone(evalResult(fen, redGo = false, redScoreCp = -15, bestMove = "h9g7"))
            q.scheduler.flush()
            assertEquals(LearnGameController.State.HUMAN_TURN, q.c.state)
            assertComment(q, LearnGameController.CommentTier.GOOD, 15, "马不再被炮瞄准", null)
        }
        // 场景二：损失 45 = 稳健上界（STEADY 边界；同盘同着 → 同改善面点缀）
        run {
            val (q, fen) = baselineZeroWithCannon()
            q.c.onSearchDone(evalResult(fen, redGo = false, redScoreCp = -45, bestMove = "h9g7"))
            q.scheduler.flush()
            assertComment(q, LearnGameController.CommentTier.STEADY, 45, "马不再被炮瞄准", null)
        }
        // 场景三：损失 75 → 略亏（裸徽章；带点缀场景见专用残局用例）。
        // 普通路径无决策点搜索 → 无"更看好"数据（诚实降级断言）；
        // 【铁律回归锁】放行态不出威胁句（不预告对手着法）
        run {
            val (q, fen) = baselineZeroWithCannon()
            q.c.onSearchDone(evalResult(fen, redGo = false, redScoreCp = -75, bestMove = "a9a8"))
            q.scheduler.flush()
            assertComment(q, LearnGameController.CommentTier.SLIGHT_LOSS, 75, null, null)
            assertNull(q.c.correctionThreat)
        }
        // 场景四：损失 80 = 拦截边界（胜率下降恰等于 GOOD_WIN_DROP → 同表达式恒等放行）
        run {
            val (q, fen) = baselineZeroWithCannon()
            q.c.onSearchDone(evalResult(fen, redGo = false, redScoreCp = -80, bestMove = "a9a8"))
            q.scheduler.flush()
            assertEquals(LearnGameController.State.HUMAN_TURN, q.c.state)
            assertComment(q, LearnGameController.CommentTier.SLIGHT_LOSS, 80, null, null)
        }
        // 对照：损失 85 → 胜率下降超线 → 纠正（均势行为与裸 cp 口径一致，不放松）
        run {
            val (q, fen) = baselineZeroWithCannon()
            q.c.onSearchDone(evalResult(fen, redGo = false, redScoreCp = -85, bestMove = "a9a8"))
            q.scheduler.flush()
            assertEquals(LearnGameController.State.RED_WARNING, q.c.state)
        }
    }

    @Test
    fun `E3 悔棋重走不重评`() {
        val q = newController()
        q.c.startNewGame(true)
        val fen1 = playCannonToCenter(q)
        q.c.onSearchDone(evalResult(fen1, redGo = false, redScoreCp = 40, bestMove = "h9g7"))
        q.scheduler.flush()
        // m2 评"好棋"（红队试探循环缓解=每决策点只评一次）
        q.c.onCellTap(1, 9); q.c.onCellTap(2, 7)
        val fen2 = q.engine.requests.last().first
        q.c.onSearchDone(evalResult(fen2, redGo = false, redScoreCp = 25, bestMove = "b9c7"))
        q.scheduler.flush()
        assertComment(q, LearnGameController.CommentTier.GOOD, 15, null, null)
        // 悔棋：评语随撤清空；重走同一着 → 不重评（maxDecisionSeen 不回退）
        q.c.undo()
        assertEquals(LearnGameController.State.HUMAN_TURN, q.c.state)
        assertNull(q.c.coachComment)
        q.c.onCellTap(1, 9); q.c.onCellTap(2, 7)
        val fen2b = q.engine.requests.last().first
        q.c.onSearchDone(evalResult(fen2b, redGo = false, redScoreCp = 25, bestMove = "b9c7"))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.HUMAN_TURN, q.c.state)
        assertNull(q.c.coachComment)
    }

    @Test
    fun `E3 评语随存档持久_恢复后重走不重评`() {
        val q = newController()
        q.c.startNewGame(true)
        val fen1 = playCannonToCenter(q)
        q.c.onSearchDone(evalResult(fen1, redGo = false, redScoreCp = 40, bestMove = "h9g7"))
        q.scheduler.flush()
        q.c.onCellTap(1, 9); q.c.onCellTap(2, 7)
        val fen2 = q.engine.requests.last().first
        q.c.onSearchDone(evalResult(fen2, redGo = false, redScoreCp = 25, bestMove = "b9c7"))
        q.scheduler.flush()
        assertComment(q, LearnGameController.CommentTier.GOOD, 15, null, null)
        val save = q.c.captureSave()
        assertEquals(3, save.decisionSeenMax)

        val q2 = newController()
        assertTrue(q2.c.restoreSave(save))
        assertEquals(LearnGameController.State.HUMAN_TURN, q2.c.state)
        // 恢复后回退一手重走：深度 ≤ 已评深度 → 不重评（跨重启语义一致）
        q2.c.undo()
        q2.c.onCellTap(1, 9); q2.c.onCellTap(2, 7)
        val fen2b = q2.engine.requests.last().first
        q2.c.onSearchDone(evalResult(fen2b, redGo = false, redScoreCp = 25, bestMove = "b9c7"))
        q2.scheduler.flush()
        assertEquals(LearnGameController.State.HUMAN_TURN, q2.c.state)
        assertNull(q2.c.coachComment)
    }

    @Test
    fun `E3 好棋带牵制稳固点缀`() {
        val q = newController()
        q.c.startNewGame(true)
        val fen0 = commentPinBoardFen()
        assertTrue(q.c.restoreSave(LearnGameController.SavedGame(
            fen = fen0, myRed = true, decisionPoints = listOf(fen0),
            trend = emptyList(), lastEvalCp = 0, lastEvalMate = null,
            lastMoveUcci = null, awaitingReply = false, resultText = null,
        )))
        // 闲着：右车 (8,9)→(8,8)（牵制结构不动）→ 损失 0 → 好棋，点缀=牵制保持升主句
        q.c.onCellTap(8, 9)
        assertTrue(q.c.legalTargets.any { it.x == 8 && it.y == 8 })
        q.c.onCellTap(8, 8)
        val fen1 = q.engine.requests.last().first
        q.c.onSearchDone(evalResult(fen1, redGo = false, redScoreCp = 0, bestMove = "e9e8"))
        q.scheduler.flush()
        assertComment(q, LearnGameController.CommentTier.GOOD, 0, "车牵制稳固", null)
    }

    @Test
    fun `E3 略亏带新增概念点缀`() {
        val q = newController()
        q.c.startNewGame(true)
        val fen0 = commentLegBoardFen()
        assertTrue(q.c.restoreSave(LearnGameController.SavedGame(
            fen = fen0, myRed = true, decisionPoints = listOf(fen0),
            trend = emptyList(), lastEvalCp = 0, lastEvalMate = null,
            lastMoveUcci = null, awaitingReply = false, resultText = null,
        )))
        // 车(4,8)→(4,4)：补位红马(4,3)腿位（蹩 Δ(1,2)/(−1,2) 两跳）→ 损失 60 →
        // 略亏，点缀=新增马腿升主句（拍板示例文案）
        q.c.onCellTap(4, 8)
        assertTrue(q.c.legalTargets.any { it.x == 4 && it.y == 4 })
        q.c.onCellTap(4, 4)
        val fen1 = q.engine.requests.last().first
        q.c.onSearchDone(evalResult(fen1, redGo = false, redScoreCp = -60, bestMove = "h9g7"))
        q.scheduler.flush()
        assertComment(q, LearnGameController.CommentTier.SLIGHT_LOSS, 60, "马被蹩了腿", null)
    }

    /** 评语点缀测试盘（牵制保持）：帅(4,9) 将(4,0) 红车(4,5) 黑马(4,3) 红车(8,9) */
    private fun commentPinBoardFen(): String {
        val b = Board().apply { clear() }
        b.setPieceByPosition(Position(4, 9), Piece.WSHUAI)
        b.setPieceByPosition(Position(4, 0), Piece.BJIANG)
        b.setPieceByPosition(Position(4, 5), Piece.WJU)
        b.setPieceByPosition(Position(4, 3), Piece.BMA)
        b.setPieceByPosition(Position(8, 9), Piece.WJU)
        return b.toFENString()
    }

    /** 评语点缀测试盘（马腿恶化）：帅(4,9) 将(3,0) 红马(4,3) 红车(4,8) */
    private fun commentLegBoardFen(): String {
        val b = Board().apply { clear() }
        b.setPieceByPosition(Position(4, 9), Piece.WSHUAI)
        b.setPieceByPosition(Position(3, 0), Piece.BJIANG)
        b.setPieceByPosition(Position(4, 3), Piece.WMA)
        b.setPieceByPosition(Position(4, 8), Piece.WJU)
        return b.toFENString()
    }

    /** 结构化评语断言（tier/损失/主句/次句，2026-11-20 提示重设计） */
    private fun assertComment(
        q: Quad,
        tier: LearnGameController.CommentTier,
        lossCp: Int,
        heading: String?,
        detail: String?,
    ) {
        val c = q.c.coachComment
        assertNotNull(c)
        assertEquals(tier, c!!.tier)
        assertEquals(lossCp, c.lossCp)
        assertEquals(heading, c.heading)
        assertEquals(detail, c.detail)
    }

    // ==== 2026-11-20 提示重设计：妙手档 / "当时更看好" / 纠正态威胁句 ====

    /** 妙手测试盘：帅(4,9) 将(3,0) 红马(2,3) 黑车(3,2) 黑马(5,2) 红兵(4,7)——
     *  马跳 (4,4) 即同时攻击黑车+黑马（腿 (4,3) 空）成捉双 */
    private fun commentBrilliantBoardFen(): String {
        val b = Board().apply { clear() }
        b.setPieceByPosition(Position(4, 9), Piece.WSHUAI)
        b.setPieceByPosition(Position(3, 0), Piece.BJIANG)
        b.setPieceByPosition(Position(2, 3), Piece.WMA)
        b.setPieceByPosition(Position(3, 2), Piece.BJU)
        b.setPieceByPosition(Position(5, 2), Piece.BMA)
        b.setPieceByPosition(Position(4, 7), Piece.WBING)
        return b.toFENString()
    }

    @Test
    fun `E3 妙手档_损失小且本手新捉双`() {
        val q = newController()
        q.c.startNewGame(true)
        val fen0 = commentBrilliantBoardFen()
        assertTrue(q.c.restoreSave(LearnGameController.SavedGame(
            fen = fen0, myRed = true, decisionPoints = listOf(fen0),
            trend = emptyList(), lastEvalCp = 0, lastEvalMate = null,
            lastMoveUcci = null, awaitingReply = false, resultText = null,
        )))
        // 先手闲着：兵 (4,7)→(4,6) eval 0 → 损失 0 但无战术成立 → 好棋非妙手
        //（"损失 ≤5 且战术成立"双条件的战术侧回归锁）
        q.c.onCellTap(4, 7)
        assertTrue(q.c.legalTargets.any { it.x == 4 && it.y == 6 })
        q.c.onCellTap(4, 6)
        val fenIdle = q.engine.requests.last().first
        // 黑回着=将 (3,0)→(4,0)（UCCI d9e9，y=9−digit；兵 (4,6) 挡线不照面）
        q.c.onSearchDone(evalResult(fenIdle, redGo = false, redScoreCp = 0, bestMove = "d9e9"))
        q.scheduler.flush()
        assertComment(q, LearnGameController.CommentTier.GOOD, 0, null, null)
        // 马跳 (4,4)：落点同时攻击黑车(3,2)+黑马(5,2)（腿 (4,3) 空）→ 新捉双成立
        //（起点 (2,3) 无高价值目标=非原有姿态）→ 损失 0 + 战术成立 → 妙手
        q.c.onCellTap(2, 3)
        assertTrue(q.c.legalTargets.any { it.x == 4 && it.y == 4 })
        q.c.onCellTap(4, 4)
        val fen1 = q.engine.requests.last().first
        // 黑回着=将 (4,0)→(3,0) 走回（UCCI e9d9）
        q.c.onSearchDone(evalResult(fen1, redGo = false, redScoreCp = 0, bestMove = "e9d9"))
        q.scheduler.flush()
        assertComment(q, LearnGameController.CommentTier.BRILLIANT, 0, "捉双成立", null)
    }

    @Test
    fun `E3 略亏纠正路径披露当时更看好`() {
        val q = newController()
        q.c.startNewGame(true)
        val fen0 = commentLegBoardFen()
        assertTrue(q.c.restoreSave(LearnGameController.SavedGame(
            fen = fen0, myRed = true, decisionPoints = listOf(fen0),
            trend = emptyList(), lastEvalCp = 0, lastEvalMate = null,
            lastMoveUcci = null, awaitingReply = false, resultText = null,
        )))
        // 坏棋：车 (4,8)→(7,8) eval −120 → 纠正
        q.c.onCellTap(4, 8)
        assertTrue(q.c.legalTargets.any { it.x == 7 && it.y == 8 })
        q.c.onCellTap(7, 8)
        val fenBad = q.engine.requests.last().first
        q.c.onSearchDone(evalResult(fenBad, redGo = false, redScoreCp = -120, bestMove = "h9g7"))
        q.scheduler.flush(); q.scheduler.flush()
        assertEquals(LearnGameController.State.CORRECTION, q.c.state)
        // 三解：首选车 (4,8)→(4,7)（UCCI e1e2，y=9−digit 口径）——记录其中文供
        // "更看好"断言（评语生成时 greenSolutions 已被 attemptMove 清，须先记）
        q.c.onSearchDone(AnalysisResult(q.c.board.toFENString(), true, null, listOf(
            line(1, 30, "e1e2"), line(2, -10, "e1g1"), line(3, -30, "e1d1"))))
        q.scheduler.flush()
        assertEquals(3, q.c.greenSolutions.size)
        val preferredChs = q.c.greenSolutions[0].chsText
        // 更正走非首选着：车 (4,8)→(0,8) eval −30 → 基线=三解最优 30 → 损失 60
        // 略亏 + 披露首选（2026-11-21 基线换三解承诺口径，loss 算术随之更新）
        q.c.onCellTap(4, 8)
        assertTrue(q.c.legalTargets.any { it.x == 0 && it.y == 8 })
        q.c.onCellTap(0, 8)
        val fenFix = q.engine.requests.last().first
        q.c.onSearchDone(evalResult(fenFix, redGo = false, redScoreCp = -30, bestMove = "h9g7"))
        q.scheduler.flush()
        assertComment(
            q, LearnGameController.CommentTier.SLIGHT_LOSS, 60,
            "皮卡鱼当时更看好 $preferredChs", null,
        )
    }

    @Test
    fun `纠正态威胁句_吃子`() {
        val q = newController()
        q.c.startNewGame(true)
        val fen0 = conceptBoardFen()
        assertTrue(q.c.restoreSave(LearnGameController.SavedGame(
            fen = fen0, myRed = true, decisionPoints = listOf(fen0),
            trend = emptyList(), lastEvalCp = null, lastEvalMate = null,
            lastMoveUcci = null, awaitingReply = false, resultText = null,
        )))
        // 坏棋：车 (4,8)→(3,8) 撤防（兵 (4,4) 仍挡 x=4 线，不送将）→ PV 首手
        // 黑车 (4,0)→(4,4) 吃兵（UCCI e9e5，y=9−digit 口径；红车已离线）
        q.c.onCellTap(4, 8)
        assertTrue(q.c.legalTargets.any { it.x == 3 && it.y == 8 })
        q.c.onCellTap(3, 8)
        val fenBad = q.engine.requests.last().first
        q.c.onSearchDone(evalResult(fenBad, redGo = false, redScoreCp = -120, bestMove = "e9e5"))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.RED_WARNING, q.c.state)
        assertEquals("皮卡鱼接下来吃你的兵", q.c.correctionThreat)
    }

    @Test
    fun `纠正态威胁句_将军与平淡`() {
        val q = newController()
        q.c.startNewGame(true)
        // 盘：帅(4,9) 将(3,0) 红车(7,8) 黑车(0,8)——红车 (7,8)→(7,5) 不送将
        //（黑车在 y=8 行攻不到帅），黑车随后 (0,8)→(4,8) 即照将红帅
        val fen0 = threatCheckBoardFen()
        assertTrue(q.c.restoreSave(LearnGameController.SavedGame(
            fen = fen0, myRed = true, decisionPoints = listOf(fen0),
            trend = emptyList(), lastEvalCp = null, lastEvalMate = null,
            lastMoveUcci = null, awaitingReply = false, resultText = null,
        )))
        q.c.onCellTap(7, 8)
        assertTrue(q.c.legalTargets.any { it.x == 7 && it.y == 5 })
        q.c.onCellTap(7, 5)
        val fenBad = q.engine.requests.last().first
        // PV 首手黑车 (0,8)→(4,8)（UCCI a1e1，y=9−digit 口径）：落点空（非吃）
        // → 演进后照将红帅 → 将军句
        q.c.onSearchDone(evalResult(fenBad, redGo = false, redScoreCp = -120, bestMove = "a1e1"))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.RED_WARNING, q.c.state)
        assertEquals("皮卡鱼接下来将军", q.c.correctionThreat)

        // 开新局换一着（开局盘 PV 首手黑马跳=平淡着法）→ 威胁句 null。
        // 【调度雷区】上一坏棋分支排队的"转 CORRECTION"任务过期滞留队列
        //（startNewGame 不清调度器），第一次 flush 跑它（state 守卫拦截、无害），
        // 第二次才跑评估收束
        q.c.startNewGame(true)
        val fenAfter = playCannonToCenter(q)
        q.c.onSearchDone(AnalysisResult(fenAfter, false, "h9g7", listOf(
            AnalysisLine(1, 12, -120, null, listOf("h9g7", "b0c2")))))
        q.scheduler.flush(); q.scheduler.flush()
        assertEquals(LearnGameController.State.RED_WARNING, q.c.state)
        assertNull(q.c.correctionThreat)
    }

    /** 威胁句将军测试盘：帅(4,9) 将(3,0) 红车(7,8) 黑车(0,8)——黑车横线可进照将位 */
    private fun threatCheckBoardFen(): String {
        val b = Board().apply { clear() }
        b.setPieceByPosition(Position(4, 9), Piece.WSHUAI)
        b.setPieceByPosition(Position(3, 0), Piece.BJIANG)
        b.setPieceByPosition(Position(7, 8), Piece.WJU)
        b.setPieceByPosition(Position(0, 8), Piece.BJU)
        return b.toFENString()
    }

    // ==== 2026-11-28 研究仓 J-Q/J-A 系列授权消费：空头炮威胁句 + top-1 评语句 ====

    @Test
    fun `纠正态威胁句_空头炮`() {
        val q = newController()
        q.c.startNewGame(true)
        // 盘：帅(4,9) 红车(2,8) 黑炮(2,7) 黑将(3,0)——坏棋红车 (2,8)→(1,8) 平淡
        // 大亏；PV 首手黑炮 (2,7)→(4,7)（UCCI c2e2，digit=9−y 口径）与帅零屏同线
        //（(4,8) 空）：零屏打不到将≠将军、炮无架捉双无目标、炮非马形 → 空头炮句
        //（J-Q7 资产向威胁，将门暴露几何非"瞄准"语义）
        val b = Board().apply { clear() }
        b.setPieceByPosition(Position(4, 9), Piece.WSHUAI)
        b.setPieceByPosition(Position(3, 0), Piece.BJIANG)
        b.setPieceByPosition(Position(2, 8), Piece.WJU)
        b.setPieceByPosition(Position(2, 7), Piece.BPAO)
        val fen0 = b.toFENString()
        assertTrue(q.c.restoreSave(LearnGameController.SavedGame(
            fen = fen0, myRed = true, decisionPoints = listOf(fen0),
            trend = emptyList(), lastEvalCp = 0, lastEvalMate = null,
            lastMoveUcci = null, awaitingReply = false, resultText = null,
        )))
        q.c.onCellTap(2, 8)
        assertTrue(q.c.legalTargets.any { it.x == 1 && it.y == 8 })
        q.c.onCellTap(1, 8)
        val fenBad = q.engine.requests.last().first
        q.c.onSearchDone(evalResult(fenBad, redGo = false, redScoreCp = -500, bestMove = "c2e2"))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.RED_WARNING, q.c.state)
        assertEquals("皮卡鱼接下来摆空头炮", q.c.correctionThreat)
    }

    @Test
    fun `评语top1_略亏档披露损失载体`() {
        val q = newController()
        q.c.startNewGame(true)
        // 盘：帅(4,9) 红车(2,8) 红马(4,3) 红兵(4,4) 黑炮(4,2) 黑将(3,0)——马做架
        // 黑炮瞄兵；红车 (2,8)→(1,8) 略亏（60cp 不超拦截线）放行进评语；PV 首手
        // 黑炮 (4,2)→(4,4) 吃兵（UCCI e7e5）→ 吃子型载体=兵 → top-1 句占 detail，
        // diff 点缀空 heading=null（J-A1 排序语义，无量级无百分比）
        val b = Board().apply { clear() }
        b.setPieceByPosition(Position(4, 9), Piece.WSHUAI)
        b.setPieceByPosition(Position(3, 0), Piece.BJIANG)
        b.setPieceByPosition(Position(2, 8), Piece.WJU)
        b.setPieceByPosition(Position(4, 3), Piece.WMA)
        b.setPieceByPosition(Position(4, 4), Piece.WBING)
        b.setPieceByPosition(Position(4, 2), Piece.BPAO)
        val fen0 = b.toFENString()
        assertTrue(q.c.restoreSave(LearnGameController.SavedGame(
            fen = fen0, myRed = true, decisionPoints = listOf(fen0),
            trend = emptyList(), lastEvalCp = 0, lastEvalMate = null,
            lastMoveUcci = null, awaitingReply = false, resultText = null,
        )))
        q.c.onCellTap(2, 8)
        assertTrue(q.c.legalTargets.any { it.x == 1 && it.y == 8 })
        q.c.onCellTap(1, 8)
        val fenBad = q.engine.requests.last().first
        q.c.onSearchDone(evalResult(fenBad, redGo = false, redScoreCp = -60, bestMove = "e7e5"))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.HUMAN_TURN, q.c.state)
        assertComment(
            q, LearnGameController.CommentTier.SLIGHT_LOSS, 60,
            null, "该着损失主要来自兵",
        )
    }

    @Test
    fun `纠正态威胁句_马后炮专名`() {
        val q = newController()
        q.c.startNewGame(true)
        // 盘：帅(4,9) 红车(2,8) 黑马(4,8) 黑炮(1,6) 黑将(3,0)——坏棋红车
        // (2,8)→(1,8) 大亏；PV 首手黑炮 (1,6)→(4,6)（UCCI b3e3，digit=9−y 口径）
        // 上帅线：黑方己马 (4,8) 作架（帅—马—炮序，马后炮=架为攻方己马——
        // 红马作架只是普通无名炮将军）→ 炮形将军 → 马后炮专名替代通用将军句
        //（杀法棋形第二批，零量级主张）
        val b = Board().apply { clear() }
        b.setPieceByPosition(Position(4, 9), Piece.WSHUAI)
        b.setPieceByPosition(Position(3, 0), Piece.BJIANG)
        b.setPieceByPosition(Position(2, 8), Piece.WJU)
        b.setPieceByPosition(Position(4, 8), Piece.BMA)
        b.setPieceByPosition(Position(1, 6), Piece.BPAO)
        val fen0 = b.toFENString()
        assertTrue(q.c.restoreSave(LearnGameController.SavedGame(
            fen = fen0, myRed = true, decisionPoints = listOf(fen0),
            trend = emptyList(), lastEvalCp = 0, lastEvalMate = null,
            lastMoveUcci = null, awaitingReply = false, resultText = null,
        )))
        q.c.onCellTap(2, 8)
        assertTrue(q.c.legalTargets.any { it.x == 1 && it.y == 8 })
        q.c.onCellTap(1, 8)
        val fenBad = q.engine.requests.last().first
        q.c.onSearchDone(evalResult(fenBad, redGo = false, redScoreCp = -500, bestMove = "b3e3"))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.RED_WARNING, q.c.state)
        assertEquals("皮卡鱼接下来摆马后炮", q.c.correctionThreat)
    }

    // ==== 2026-11-21 误纠正修复（三解承诺基线）+ 2026-11-22 胜率口径
    //      （拦截/档位换胜率损失，删 −600 一刀切，mate 分支结构化保留）====

    @Test
    fun `误纠修复_纠正态走浅绿三解放行`() {
        val q = newController()
        q.c.startNewGame(true)
        val fen0 = commentLegBoardFen()
        assertTrue(q.c.restoreSave(LearnGameController.SavedGame(
            fen = fen0, myRed = true, decisionPoints = listOf(fen0),
            trend = emptyList(), lastEvalCp = 0, lastEvalMate = null,
            lastMoveUcci = null, awaitingReply = false, resultText = null,
        )))
        // 坏棋 → 纠正 → 三解（最优 +0.45 / 二 −0.30 / 三浅绿 −0.90）
        q.c.onCellTap(4, 8)
        assertTrue(q.c.legalTargets.any { it.x == 7 && it.y == 8 })
        q.c.onCellTap(7, 8)
        val fenBad = q.engine.requests.last().first
        q.c.onSearchDone(evalResult(fenBad, redGo = false, redScoreCp = -120, bestMove = "h9g7"))
        q.scheduler.flush(); q.scheduler.flush()
        assertEquals(LearnGameController.State.CORRECTION, q.c.state)
        q.c.onSearchDone(AnalysisResult(q.c.board.toFENString(), true, null, listOf(
            line(1, 45, "e1e2"), line(2, -30, "e1g1"), line(3, -90, "e1d1"))))
        q.scheduler.flush()
        assertEquals(3, q.c.greenSolutions.size)
        val preferredChs = q.c.greenSolutions[0].chsText
        // 走浅绿第三解 (4,8)→(3,8)：绿箭头=引擎认可的候选，纠正自己推荐的着法=
        // 自相矛盾 → 无条件放行（旧基线口径下 loss=135 会误纠，2026-11-21 用户报告）
        q.c.onCellTap(4, 8)
        assertTrue(q.c.legalTargets.any { it.x == 3 && it.y == 8 })
        q.c.onCellTap(3, 8)
        val fenFix = q.engine.requests.last().first
        q.c.onSearchDone(evalResult(fenFix, redGo = false, redScoreCp = -90, bestMove = "h9g7"))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.HUMAN_TURN, q.c.state)
        assertComment(
            q, LearnGameController.CommentTier.SLIGHT_LOSS, 135,
            "皮卡鱼当时更看好 $preferredChs", null,
        )
    }

    @Test
    fun `误纠修复_纠正态非三解着按三解最优判定`() {
        val q = newController()
        q.c.startNewGame(true)
        val fen0 = commentLegBoardFen()
        assertTrue(q.c.restoreSave(LearnGameController.SavedGame(
            fen = fen0, myRed = true, decisionPoints = listOf(fen0),
            trend = emptyList(), lastEvalCp = 0, lastEvalMate = null,
            lastMoveUcci = null, awaitingReply = false, resultText = null,
        )))
        q.c.onCellTap(4, 8)
        assertTrue(q.c.legalTargets.any { it.x == 7 && it.y == 8 })
        q.c.onCellTap(7, 8)
        val fenBad = q.engine.requests.last().first
        q.c.onSearchDone(evalResult(fenBad, redGo = false, redScoreCp = -120, bestMove = "h9g7"))
        q.scheduler.flush(); q.scheduler.flush()
        assertEquals(LearnGameController.State.CORRECTION, q.c.state)
        q.c.onSearchDone(AnalysisResult(q.c.board.toFENString(), true, null, listOf(
            line(1, 45, "e1e2"), line(2, -30, "e1g1"), line(3, -90, "e1d1"))))
        q.scheduler.flush()
        // 非三解着：马 (4,3)→(5,5) 评估 −5 → 基线=三解最优 45 → 损失 50 → 略亏
        // 放行并披露首选（旧基线口径 loss=0−(−5)=5 会评"好棋"——基线换三解承诺
        // 后语义公平：与引擎最优比差 0.5 兵=略亏而非"好棋"）
        q.c.onCellTap(4, 3)
        assertTrue(q.c.legalTargets.any { it.x == 5 && it.y == 5 })
        q.c.onCellTap(5, 5)
        val fenFix = q.engine.requests.last().first
        q.c.onSearchDone(evalResult(fenFix, redGo = false, redScoreCp = -5, bestMove = "h9g7"))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.HUMAN_TURN, q.c.state)
        val preferredChs = "车五进一" // 首选 e1e2=(4,8)→(4,7) 的中文（红方 y 减小=进）
        assertComment(
            q, LearnGameController.CommentTier.SLIGHT_LOSS, 50,
            "皮卡鱼当时更看好 $preferredChs", null,
        )
    }

    @Test
    fun `误纠修复_纠正态非三解坏着仍纠正`() {
        val q = newController()
        q.c.startNewGame(true)
        val fen0 = commentLegBoardFen()
        assertTrue(q.c.restoreSave(LearnGameController.SavedGame(
            fen = fen0, myRed = true, decisionPoints = listOf(fen0),
            trend = emptyList(), lastEvalCp = 0, lastEvalMate = null,
            lastMoveUcci = null, awaitingReply = false, resultText = null,
        )))
        q.c.onCellTap(4, 8)
        assertTrue(q.c.legalTargets.any { it.x == 7 && it.y == 8 })
        q.c.onCellTap(7, 8)
        val fenBad = q.engine.requests.last().first
        q.c.onSearchDone(evalResult(fenBad, redGo = false, redScoreCp = -120, bestMove = "h9g7"))
        q.scheduler.flush(); q.scheduler.flush()
        assertEquals(LearnGameController.State.CORRECTION, q.c.state)
        q.c.onSearchDone(AnalysisResult(q.c.board.toFENString(), true, null, listOf(
            line(1, 45, "e1e2"), line(2, -30, "e1g1"), line(3, -90, "e1d1"))))
        q.scheduler.flush()
        // 非三解坏着：帅 (4,9)→(5,9) 评估 −75 → 与三解最优差 120 > 80 → 仍纠正
        q.c.onCellTap(4, 9)
        assertTrue(q.c.legalTargets.any { it.x == 5 && it.y == 9 })
        q.c.onCellTap(5, 9)
        val fenFix = q.engine.requests.last().first
        q.c.onSearchDone(evalResult(fenFix, redGo = false, redScoreCp = -75, bestMove = "h9g7"))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.RED_WARNING, q.c.state)
    }

    @Test
    fun `误纠修复_基线被杀局放行`() {
        val q = newController()
        q.c.startNewGame(true)
        // 基线=被杀局（mate −5，哨兵 cp）：唯一防着也常仍是被杀（mate −4）——
        // 死局无"损失"可言，放行（调序修复：原代码 ourMate<0 分支先命中误纠）
        val fen0 = Board().toFENString()
        assertTrue(q.c.restoreSave(LearnGameController.SavedGame(
            fen = fen0, myRed = true, decisionPoints = listOf(fen0),
            trend = emptyList(), lastEvalCp = -10000, lastEvalMate = -5,
            lastMoveUcci = null, awaitingReply = false, resultText = null,
        )))
        val fenAfter = playCannonToCenter(q)
        q.c.onSearchDone(AnalysisResult(fenAfter, false, "h9g7", listOf(
            AnalysisLine(1, 12, 0, -4, listOf("h9g7")))))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.HUMAN_TURN, q.c.state)
        assertNull(q.c.coachComment) // mate 分支不评语照旧
    }

    @Test
    fun `胜率口径_濒死见底放行_活局送杀仍纠`() {
        val q = newController()
        q.c.startNewGame(true)
        // 基线 −1050（无 mate 读数，深度不足的濒死局）：胜率已 ≤ 拦截线（≈5.69%，
        // 约 ≤−9.8 兵）→ 走子显杀线（mate −6，胜率归零）也无下降空间 → 放行只陪伴
        //（2026-11-21 版此场景走 −600 一刀切；2026-11-22 改由曲线自然豁免）
        val fen0 = Board().toFENString()
        assertTrue(q.c.restoreSave(LearnGameController.SavedGame(
            fen = fen0, myRed = true, decisionPoints = listOf(fen0),
            trend = emptyList(), lastEvalCp = -1050, lastEvalMate = null,
            lastMoveUcci = null, awaitingReply = false, resultText = null,
        )))
        val fenAfter = playCannonToCenter(q)
        q.c.onSearchDone(AnalysisResult(fenAfter, false, "h9g7", listOf(
            AnalysisLine(1, 12, 0, -6, listOf("h9g7")))))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.HUMAN_TURN, q.c.state)

        // 对照：基线 −700（胜率 ≈11.9%，局面还活着）→ 送杀（mate −6）照纠——
        // 送杀是真错误，豁免只属于"胜率已见底"的濒死局（2026-11-22 拍板：
        // 曲线统一裁决，ourMate<0 无需特判）
        q.c.startNewGame(true)
        val fen0b = Board().toFENString()
        assertTrue(q.c.restoreSave(LearnGameController.SavedGame(
            fen = fen0b, myRed = true, decisionPoints = listOf(fen0b),
            trend = emptyList(), lastEvalCp = -700, lastEvalMate = null,
            lastMoveUcci = null, awaitingReply = false, resultText = null,
        )))
        val fenAfter2 = playCannonToCenter(q)
        q.c.onSearchDone(AnalysisResult(fenAfter2, false, "h9g7", listOf(
            AnalysisLine(1, 12, 0, -6, listOf("h9g7")))))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.RED_WARNING, q.c.state)
    }

    @Test
    fun `胜率口径_劣势带收紧_大亏照纠_小亏放行`() {
        val q = newController()
        q.c.startNewGame(true)
        // 基线 −600（无 mate 读数，白丢一个大子后的常态）：旧 −600 一刀切放行一切
        //（2026-11-22 用户报告"几乎不拦截"）→ 新口径损失 150（胜率下降 ≈4.8%）
        // 放行、损失 250（≈7.2%）照纠——丢大子后教练重新上岗
        val fen0 = Board().toFENString()
        assertTrue(q.c.restoreSave(LearnGameController.SavedGame(
            fen = fen0, myRed = true, decisionPoints = listOf(fen0),
            trend = emptyList(), lastEvalCp = -600, lastEvalMate = null,
            lastMoveUcci = null, awaitingReply = false, resultText = null,
        )))
        val fenAfter = playCannonToCenter(q)
        q.c.onSearchDone(evalResult(fenAfter, redGo = false, redScoreCp = -750, bestMove = "h9g7"))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.HUMAN_TURN, q.c.state)
        // 放行不等于无话可说：损失 150 ∈ 略亏带（胜率口径下超稳健线）
        assertComment(q, LearnGameController.CommentTier.SLIGHT_LOSS, 150, null, null)

        // 对照：损失 250 → 胜率下降超线 → 纠正
        q.c.startNewGame(true)
        val fen0b = Board().toFENString()
        assertTrue(q.c.restoreSave(LearnGameController.SavedGame(
            fen = fen0b, myRed = true, decisionPoints = listOf(fen0b),
            trend = emptyList(), lastEvalCp = -600, lastEvalMate = null,
            lastMoveUcci = null, awaitingReply = false, resultText = null,
        )))
        val fenAfter2 = playCannonToCenter(q)
        q.c.onSearchDone(evalResult(fenAfter2, redGo = false, redScoreCp = -850, bestMove = "h9g7"))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.RED_WARNING, q.c.state)
    }

    @Test
    fun `胜率口径_评语档位_劣势局防守升档`() {
        // 档位=胜率损失（2026-11-22 拍板）：同样损失，均势=稳健/略亏，基线 −600 的
        // 防守相对代价小 → 升档——好防守标"好棋/稳健"而非"略亏"（不惩罚防守）
        // 场景一：基线 −600，损失 20 → GOOD（裸 cp 口径下是 STEADY）
        val q = newController()
        q.c.startNewGame(true)
        val fen0 = Board().toFENString()
        assertTrue(q.c.restoreSave(LearnGameController.SavedGame(
            fen = fen0, myRed = true, decisionPoints = listOf(fen0),
            trend = emptyList(), lastEvalCp = -600, lastEvalMate = null,
            lastMoveUcci = null, awaitingReply = false, resultText = null,
        )))
        val fenAfter = playCannonToCenter(q)
        q.c.onSearchDone(evalResult(fenAfter, redGo = false, redScoreCp = -620, bestMove = "h9g7"))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.HUMAN_TURN, q.c.state)
        // 点缀同开局盘口径：炮离初始列解除对黑马瞄准 → 改善面主句
        assertComment(q, LearnGameController.CommentTier.GOOD, 20, "马不再被炮瞄准", null)

        // 场景二：基线 −600，损失 50 → STEADY（裸 cp 口径下是 SLIGHT_LOSS）
        q.c.startNewGame(true)
        val fen0b = Board().toFENString()
        assertTrue(q.c.restoreSave(LearnGameController.SavedGame(
            fen = fen0b, myRed = true, decisionPoints = listOf(fen0b),
            trend = emptyList(), lastEvalCp = -600, lastEvalMate = null,
            lastMoveUcci = null, awaitingReply = false, resultText = null,
        )))
        val fenAfter2 = playCannonToCenter(q)
        q.c.onSearchDone(evalResult(fenAfter2, redGo = false, redScoreCp = -650, bestMove = "h9g7"))
        q.scheduler.flush()
        assertComment(q, LearnGameController.CommentTier.STEADY, 50, "马不再被炮瞄准", null)
    }

    // ==== 2026-11-21 威胁句打磨（M7/M8 执行力条件化分层）====

    /** 有根吃子测试盘：帅(4,9) 将(3,0) 红兵(4,4) 红马(5,6)（防兵）红炮(4,7)
     *  （挡将线）红车(0,8) 黑车(4,0)——撤防后黑车吃兵，但兵仍有马防守=兑换非真威胁 */
    private fun threatRootBoardFen(): String {
        val b = Board().apply { clear() }
        b.setPieceByPosition(Position(4, 9), Piece.WSHUAI)
        b.setPieceByPosition(Position(3, 0), Piece.BJIANG)
        b.setPieceByPosition(Position(4, 4), Piece.WBING)
        b.setPieceByPosition(Position(5, 6), Piece.WMA)
        b.setPieceByPosition(Position(4, 7), Piece.WPAO)
        b.setPieceByPosition(Position(0, 8), Piece.WJU)
        b.setPieceByPosition(Position(4, 0), Piece.BJU)
        return b.toFENString()
    }

    @Test
    fun `威胁句_吃子目标有根则不说吃子句`() {
        val q = newController()
        q.c.startNewGame(true)
        val fen0 = threatRootBoardFen()
        assertTrue(q.c.restoreSave(LearnGameController.SavedGame(
            fen = fen0, myRed = true, decisionPoints = listOf(fen0),
            trend = emptyList(), lastEvalCp = null, lastEvalMate = null,
            lastMoveUcci = null, awaitingReply = false, resultText = null,
        )))
        // 闲着撤离（与兵防线无关）：红车 (0,8)→(0,5) eval −120 → 纠正
        q.c.onCellTap(0, 8)
        assertTrue(q.c.legalTargets.any { it.x == 0 && it.y == 5 })
        q.c.onCellTap(0, 5)
        val fenBad = q.engine.requests.last().first
        // PV 首手黑车吃兵（e9e5）——兵仍有红马(5,6)防守=有根 → 兑换非真威胁，
        // 不占主句；落点后捉双/将军均不成立（将线被红炮(4,7)挡）→ 威胁句 null
        q.c.onSearchDone(evalResult(fenBad, redGo = false, redScoreCp = -120, bestMove = "e9e5"))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.RED_WARNING, q.c.state)
        assertNull(q.c.correctionThreat)
    }

    /** 捉双威胁测试盘：帅(4,9) 将(3,0) 红车(7,5) 红炮(4,5) 黑车(6,0)——黑车
     *  (6,0)→(6,5) 后同时攻击红车+红炮（捉双=攻击冗余的着法形态，C6 PASS） */
    private fun threatForkBoardFen(): String {
        val b = Board().apply { clear() }
        b.setPieceByPosition(Position(4, 9), Piece.WSHUAI)
        b.setPieceByPosition(Position(3, 0), Piece.BJIANG)
        b.setPieceByPosition(Position(7, 5), Piece.WJU)
        b.setPieceByPosition(Position(4, 5), Piece.WPAO)
        b.setPieceByPosition(Position(6, 0), Piece.BJU)
        return b.toFENString()
    }

    @Test
    fun `威胁句_黑车进捉双`() {
        val q = newController()
        q.c.startNewGame(true)
        val fen0 = threatForkBoardFen()
        assertTrue(q.c.restoreSave(LearnGameController.SavedGame(
            fen = fen0, myRed = true, decisionPoints = listOf(fen0),
            trend = emptyList(), lastEvalCp = null, lastEvalMate = null,
            lastMoveUcci = null, awaitingReply = false, resultText = null,
        )))
        // 坏棋：帅 (4,9)→(5,9) eval −120 → 纠正
        q.c.onCellTap(4, 9)
        assertTrue(q.c.legalTargets.any { it.x == 5 && it.y == 9 })
        q.c.onCellTap(5, 9)
        val fenBad = q.engine.requests.last().first
        // PV 首手黑车 (6,0)→(6,5)（g9g4，y=9−digit）：落点空非吃、不将军，
        // 演进后落点子同时攻击红车(7,5)+红炮(4,5) → 捉双句
        q.c.onSearchDone(evalResult(fenBad, redGo = false, redScoreCp = -120, bestMove = "g9g4"))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.RED_WARNING, q.c.state)
        assertEquals("皮卡鱼接下来捉双", q.c.correctionThreat)
    }

    // ==== E4 可解释性指导：走势概念事件（仅事实级：丢子/被将军）====

    @Test
    fun `E4 丢子事件挂走势点_回滚与恢复`() {
        val q = newController()
        q.c.startNewGame(true)
        // 残局盘：帅(4,9) 将(3,0) 兵(4,4) 红车(3,8) 黑车(4,0)
        val fen0 = eventBoardFen()
        assertTrue(q.c.restoreSave(LearnGameController.SavedGame(
            fen = fen0, myRed = true, decisionPoints = listOf(fen0),
            trend = emptyList(), lastEvalCp = 0, lastEvalMate = null,
            lastMoveUcci = null, awaitingReply = false, resultText = null,
        )))
        // 我方：车 (3,8)→(2,8)（eval 0 放行）；黑回着：车 (4,0)→(4,4) 吃兵 → 丢子事件挂走势点 0
        q.c.onCellTap(3, 8)
        assertTrue(q.c.legalTargets.any { it.x == 2 && it.y == 8 })
        q.c.onCellTap(2, 8)
        val fen1 = q.engine.requests.last().first
        q.c.onSearchDone(evalResult(fen1, redGo = false, redScoreCp = 0, bestMove = "e9e5"))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.HUMAN_TURN, q.c.state)
        assertEquals(listOf(0 to LearnGameController.EVENT_PIECE_LOST), q.c.conceptEvents)

        // 存档→回滚→恢复 三态：事件随走势平行持久/回滚
        val save = q.c.captureSave()
        assertEquals(listOf(0 to LearnGameController.EVENT_PIECE_LOST), save.conceptEvents)
        q.c.undo()
        assertTrue(q.c.conceptEvents.isEmpty())
        val q2 = newController()
        assertTrue(q2.c.restoreSave(save))
        assertEquals(listOf(0 to LearnGameController.EVENT_PIECE_LOST), q2.c.conceptEvents)
    }

    @Test
    fun `E4 被将军事件_无丢子时挂琥珀标`() {
        val q = newController()
        q.c.startNewGame(true)
        // 残局盘：帅(4,9) 将(3,0) 红兵(4,6) 红车(2,8) 黑车(8,0)
        val fen0 = checkBoardFen()
        assertTrue(q.c.restoreSave(LearnGameController.SavedGame(
            fen = fen0, myRed = true, decisionPoints = listOf(fen0),
            trend = emptyList(), lastEvalCp = 0, lastEvalMate = null,
            lastMoveUcci = null, awaitingReply = false, resultText = null,
        )))
        // 我方：车 (2,8)→(2,7)；黑回着：车 (8,0)→(8,9) 沿横线照将（不丢子 → 将军事件）
        q.c.onCellTap(2, 8)
        assertTrue(q.c.legalTargets.any { it.x == 2 && it.y == 7 })
        q.c.onCellTap(2, 7)
        val fen1 = q.engine.requests.last().first
        q.c.onSearchDone(evalResult(fen1, redGo = false, redScoreCp = 0, bestMove = "i9i0"))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.HUMAN_TURN, q.c.state)
        assertEquals(listOf(0 to LearnGameController.EVENT_IN_CHECK), q.c.conceptEvents)
    }

    /** 概念事件测试盘（丢子）：帅(4,9) 将(3,0) 红兵(4,4) 红车(3,8) 黑车(4,0) */
    private fun eventBoardFen(): String {
        val b = Board().apply { clear() }
        b.setPieceByPosition(Position(4, 9), Piece.WSHUAI)
        b.setPieceByPosition(Position(3, 0), Piece.BJIANG)
        b.setPieceByPosition(Position(4, 4), Piece.WBING)
        b.setPieceByPosition(Position(3, 8), Piece.WJU)
        b.setPieceByPosition(Position(4, 0), Piece.BJU)
        return b.toFENString()
    }

    /** 概念事件测试盘（被将军）：帅(4,9) 将(3,0) 红兵(4,6) 红车(2,8) 黑车(8,0) */
    private fun checkBoardFen(): String {
        val b = Board().apply { clear() }
        b.setPieceByPosition(Position(4, 9), Piece.WSHUAI)
        b.setPieceByPosition(Position(3, 0), Piece.BJIANG)
        b.setPieceByPosition(Position(4, 6), Piece.WBING)
        b.setPieceByPosition(Position(2, 8), Piece.WJU)
        b.setPieceByPosition(Position(8, 0), Piece.BJU)
        return b.toFENString()
    }

    @Test
    fun `执黑开局皮卡鱼先行`() {
        val q = newController()
        q.c.startNewGame(false) // 我方黑 → 红先 = 皮卡鱼先走
        assertEquals(LearnGameController.State.WAITING_REPLY, q.c.state)
        assertEquals(1, q.engine.requests.size)
        assertEquals(q.c.board.toFENString() to null, q.engine.requests[0])
        // 引擎回着（红炮二平五 h2e2 = (7,7)→(4,7)）落盘后切到我方回合
        q.c.onSearchDone(evalResult(q.engine.requests[0].first, redGo = true, redScoreCp = 30, bestMove = "h2e2"))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.HUMAN_TURN, q.c.state)
        assertEquals(Piece.WPAO, q.c.board.getPieceByPosition(4, 7))
        assertEquals(Piece.EMPTY, q.c.board.getPieceByPosition(7, 7))
        // 我方（黑）炮(1,2) 可正常点选走子
        q.c.onCellTap(1, 2)
        assertTrue(q.c.legalTargets.isNotEmpty())
    }

    @Test
    fun `mate 哨兵不毒化基线_防守后正常棋放行`() {
        val q = newController()
        q.c.startNewGame(true)
        val fenAfter = playCannonToCenter(q)
        // 第一手评估为"我方两步杀"：lastEvalCp=±10000 哨兵、lastEvalMate=2
        q.c.onSearchDone(AnalysisResult(fenAfter, false, "h9g7", listOf(
            AnalysisLine(1, 12, 0, 2, listOf("h9g7")))))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.HUMAN_TURN, q.c.state)

        // 对方防守后我方杀局消失、评估回落 +6.00——若哨兵参与损失算术
        //（600 ≥ 10000-80 不成立）会误判纠正；mate 分支应放行
        q.c.onCellTap(1, 9); q.c.onCellTap(2, 7) // 马 b0c2
        val fen2 = q.engine.requests.last().first
        q.c.onSearchDone(evalResult(fen2, redGo = false, redScoreCp = 600, bestMove = "h9g7"))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.HUMAN_TURN, q.c.state)

        // 被将杀（我方视角 mate -2）→ 必纠正。走马(2,7)→(4,8)（(4,7) 炮被 (4,6)
        // 己兵屏住纵向，(4,4) 非法——手摆着法必须过合法表的又一例）
        q.c.onCellTap(2, 7)
        assertTrue(q.c.legalTargets.any { it.x == 4 && it.y == 8 })
        q.c.onCellTap(4, 8)
        val fen3 = q.engine.requests.last().first
        q.c.onSearchDone(AnalysisResult(fen3, false, "h9g7", listOf(
            AnalysisLine(1, 12, 0, -2, listOf("h9g7")))))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.RED_WARNING, q.c.state)
    }

    @Test
    fun `引擎回着 none 按无着可走判我方胜`() {
        val q = newController()
        q.c.startNewGame(true)
        val fenAfter = playCannonToCenter(q)
        // 优解 + bestmove (none)（正常路径已被 hasLegalMove 预检拦截，此处为防御兜底）
        q.c.onSearchDone(evalResult(fenAfter, redGo = false, redScoreCp = 40, bestMove = "(none)"))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.GAME_OVER, q.c.state)
        assertTrue(q.c.resultText!!.contains("我方获胜"))
    }

    // ==== 进度快照恢复（2026-11-10"退出自动清理局面"bug 的回归锁）====

    /** 走一手优解炮二平五并完成回着（第一整周期：走势 [40]、决策点 2 层） */
    private fun playOneGoodCycle(q: Quad) {
        val fenAfter = playCannonToCenter(q)
        q.c.onSearchDone(evalResult(fenAfter, redGo = false, redScoreCp = 40, bestMove = "h9g7"))
        q.scheduler.flush()
    }

    @Test
    fun `进度快照恢复_轮我走态_盘面走势悔棋链还原`() {
        val q = newController()
        q.c.startNewGame(true)
        playOneGoodCycle(q)
        val save = q.c.captureSave()
        val fenSaved = q.c.board.toFENString()

        val q2 = newController()
        assertTrue(q2.c.restoreSave(save))
        assertEquals(LearnGameController.State.HUMAN_TURN, q2.c.state)
        assertEquals(fenSaved, q2.c.board.toFENString())
        assertEquals(listOf(40), q2.c.trend)
        assertEquals("+0.40", q2.c.scoreText)
        assertTrue(q2.c.canUndo)
        assertNotNull(q2.c.lastMove)
        // 恢复后悔棋链可用：撤回到开局
        q2.c.undo()
        assertEquals(LearnGameController.State.HUMAN_TURN, q2.c.state)
        assertEquals(32, q2.c.piecesArray().count { it != 0 })
        assertTrue(q2.c.trend.isEmpty())
    }

    @Test
    fun `进度快照恢复_等回着态_重发回着请求`() {
        val q = newController()
        q.c.startNewGame(false) // 执黑：皮卡鱼先走 → WAITING_REPLY
        assertEquals(LearnGameController.State.WAITING_REPLY, q.c.state)
        val save = q.c.captureSave()
        assertTrue(save.awaitingReply)

        val q2 = newController()
        assertTrue(q2.c.restoreSave(save))
        assertEquals(LearnGameController.State.WAITING_REPLY, q2.c.state)
        // 恢复后重发回着请求（新引擎实例无从继承旧请求）
        assertEquals(listOf(save.fen), q2.engine.requests.map { it.first })
        // 回着落盘 → 回到我方回合
        q2.c.onSearchDone(evalResult(save.fen, redGo = true, redScoreCp = 20, bestMove = "h2e2"))
        q2.scheduler.flush()
        assertEquals(LearnGameController.State.HUMAN_TURN, q2.c.state)
    }

    /** 回归锁（2026-11-10 折线/基线审计）：回着搜索的 mate 必须成对进基线——
     *  只写 cp 不写 mate 时哨兵 ±10000 被钳到 ±1500 假基线，我方杀局基线下
     *  几乎任何普通棋都误判纠正 */
    @Test
    fun `回着搜索的mate基线保留_不毒化下一手判定`() {
        val q = newController()
        q.c.startNewGame(false)
        val fen0 = q.engine.requests.last().first
        // 皮卡鱼回着搜索：红方视角"红被杀"mate -2（=我方黑有杀局）+ 回着 h2e2
        q.c.onSearchDone(AnalysisResult(fen0, true, "h2e2", listOf(
            AnalysisLine(1, 12, 0, -2, listOf("h2e2")))))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.HUMAN_TURN, q.c.state)
        assertEquals(2, q.c.lastEvalMate) // 我方（黑）视角杀局基线已保留

        // 我方黑走炮二平五；普通小优（+30）在"我方有杀局基线"分支下应放行
        //（哨兵毒化时基线被钳成 +1500，任何普通棋都会误纠）
        q.c.onCellTap(1, 2)
        assertTrue(q.c.legalTargets.any { it.x == 4 && it.y == 2 })
        q.c.onCellTap(4, 2)
        val fen1 = q.engine.requests.last().first
        q.c.onSearchDone(evalResult(fen1, redGo = true, redScoreCp = -30, bestMove = "h9g7"))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.HUMAN_TURN, q.c.state)
        assertEquals(listOf(30), q.c.trend)
    }

    @Test
    fun `进度快照恢复_纠正态退出_回到轮我走且叠加层清空`() {
        val q = newController()
        q.c.startNewGame(true)
        val fenBefore = q.c.board.toFENString()
        val fenAfter = playCannonToCenter(q)
        q.c.onSearchDone(evalResult(fenAfter, redGo = false, redScoreCp = -120, bestMove = "h9g7"))
        q.scheduler.flush() // 评估收束 → RED_WARNING
        q.scheduler.flush() // 红警示计时 → CORRECTION
        assertEquals(LearnGameController.State.CORRECTION, q.c.state)
        assertNotNull(q.c.ghostMove)

        // 纠正期退出：在途着从未落盘，恢复=回到走子前的干净决策点
        val save = q.c.captureSave()
        val q2 = newController()
        assertTrue(q2.c.restoreSave(save))
        assertEquals(LearnGameController.State.HUMAN_TURN, q2.c.state)
        assertEquals(fenBefore, q2.c.board.toFENString())
        assertNull(q2.c.previewMove)
        assertNull(q2.c.ghostMove)
        assertNull(q2.c.redArrow)
        assertTrue(q2.c.greenSolutions.isEmpty())
    }

    @Test
    fun `进度快照恢复_终局态_保留终局文案`() {
        val q = newController()
        q.c.startNewGame(true)
        playOneGoodCycle(q)
        // 第二手：马(1,9)→(2,7)（沿用 mate 测试验证过的合法手），(none) 兜底判胜
        q.c.onCellTap(1, 9)
        assertTrue(q.c.legalTargets.any { it.x == 2 && it.y == 7 })
        q.c.onCellTap(2, 7)
        val fen2 = q.engine.requests.last().first
        q.c.onSearchDone(evalResult(fen2, redGo = false, redScoreCp = 40, bestMove = "(none)"))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.GAME_OVER, q.c.state)

        val save = q.c.captureSave()
        assertNotNull(save.resultText)
        assertFalse(save.awaitingReply) // 终局态不得标记在途回着

        val q2 = newController()
        assertTrue(q2.c.restoreSave(save))
        assertEquals(LearnGameController.State.GAME_OVER, q2.c.state)
        assertEquals(q.c.resultText, q2.c.resultText)
        assertEquals(listOf(40, 40), q2.c.trend) // 两手放行各记一点
        // 终局态不再响应悔棋，只能开新局
        q2.c.undo()
        assertEquals(LearnGameController.State.GAME_OVER, q2.c.state)
    }

    // ==== 弃子评审链（2026-11-23，皮卡鱼弃子链 St 表在线浅算版）====

    /** 弃子场景盘：帅(4,9) 马(2,6) 兵(4,3) 黑卒(4,7) | 将(4,0) 炮(4,2)——红马
     *  (2,6)→(4,5) 送入黑炮(4,2) 口（隔(4,3)红兵架，走前隔兵打卒不打帅=非将军态），
     *  马无根（红方无子伪守 (4,5)） */
    private fun sacrificeBoardFen(): String {
        val b = Board().apply { clear() }
        b.setPieceByPosition(Position(4, 9), Piece.WSHUAI)
        b.setPieceByPosition(Position(2, 6), Piece.WMA)
        b.setPieceByPosition(Position(4, 3), Piece.WBING)
        b.setPieceByPosition(Position(4, 7), Piece.BZU)
        b.setPieceByPosition(Position(4, 0), Piece.BJIANG)
        b.setPieceByPosition(Position(4, 2), Piece.BPAO)
        return b.toFENString()
    }

    private fun restoreBoard(q: Quad, fen: String, lastEvalCp: Int = 0, lastEvalMate: Int? = null) {
        assertTrue(q.c.restoreSave(LearnGameController.SavedGame(
            fen = fen, myRed = true, decisionPoints = listOf(fen),
            trend = emptyList(), lastEvalCp = lastEvalCp, lastEvalMate = lastEvalMate,
            lastMoveUcci = null, awaitingReply = false, resultText = null,
        )))
    }

    /** 走弃子马 (2,6)→(4,5)（'c3e4'），返回走后评估请求的 fenAfter（P′ 黑行棋） */
    private fun playSacrificeHorse(q: Quad): String {
        q.c.onCellTap(2, 6)
        assertTrue(q.c.legalTargets.any { it.x == 4 && it.y == 5 })
        q.c.onCellTap(4, 5)
        assertEquals(LearnGameController.State.EVALUATING, q.c.state)
        return q.engine.requests.last().first
    }

    /** 复核请求断言：最后一笔请求 = P 盘面的 MultiPV 3 */
    private fun assertSacrificeReviewRequested(q: Quad, fen: String) {
        val req = q.engine.requests.last()
        assertEquals(fen to 3, req.first to req.second)
    }

    @Test
    fun `弃子评审_引擎认可放行标弃子`() {
        val q = newController()
        q.c.startNewGame(true)
        val fen0 = sacrificeBoardFen()
        restoreBoard(q, fen0)
        val fenAfter = playSacrificeHorse(q)

        // 评估 -400（黑炮吃马）=拦截候选 + 送子形态 → 不进纠正，先发复核
        q.c.onSearchDone(evalResult(fenAfter, redGo = false, redScoreCp = -400, bestMove = "e7e4"))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.EVALUATING, q.c.state) // 复核在途，预览保持
        assertSacrificeReviewRequested(q, fen0)

        // 复核三解含马着（'c3e4'=引擎认可弃子）→ 豁免放行；回着走 null 兜底另搜
        q.c.onSearchDone(AnalysisResult(fen0, true, null, listOf(
            line(1, -360, "c3e4"), line(2, -370, "c3d5"), line(3, -380, "e6e7"))))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.WAITING_REPLY, q.c.state)
        assertEquals(Piece.WMA, q.c.board.getPieceByPosition(4, 5)) // 弃子已落盘

        // 回着收束：黑炮吃马（引擎同意弃子被吃）
        q.c.onSearchDone(evalResult(fenAfter, redGo = false, redScoreCp = -400, bestMove = "e7e4"))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.HUMAN_TURN, q.c.state)
        assertEquals(Piece.BPAO, q.c.board.getPieceByPosition(4, 5)) // 马被吃
        // 弃子徽章（loss=基线0−(−400)=400）；无新战术 → heading=null（徽章独立成立）
        assertNotNull(q.c.coachComment)
        assertEquals(LearnGameController.CommentTier.SACRIFICE, q.c.coachComment!!.tier)
        assertEquals(400, q.c.coachComment!!.lossCp)
        assertNull(q.c.coachComment!!.heading)
        assertEquals(listOf(-400), q.c.trend)
    }

    @Test
    fun `弃子评审_差值豁免_接近最优即放行_含边界40`() {
        // 场景一：三解外但最优 −380 vs 本手 −400 差 20 ≤ 40 → 豁免
        run {
            val q = newController()
            q.c.startNewGame(true)
            val fen0 = sacrificeBoardFen()
            restoreBoard(q, fen0)
            val fenAfter = playSacrificeHorse(q)
            q.c.onSearchDone(evalResult(fenAfter, false, -400, "e7e4"))
            q.scheduler.flush()
            assertSacrificeReviewRequested(q, fen0)
            q.c.onSearchDone(AnalysisResult(fen0, true, null, listOf(
                line(1, -380, "c3d5"), line(2, -385, "e6e7"), line(3, -390, "e0d0"))))
            q.scheduler.flush()
            assertEquals(LearnGameController.State.WAITING_REPLY, q.c.state)
            assertEquals(LearnGameController.CommentTier.SACRIFICE, q.c.coachComment!!.tier)
        }
        // 场景二（边界）：差恰 40 ≤ 40 → 豁免（边界含）
        run {
            val q = newController()
            q.c.startNewGame(true)
            val fen0 = sacrificeBoardFen()
            restoreBoard(q, fen0)
            val fenAfter = playSacrificeHorse(q)
            q.c.onSearchDone(evalResult(fenAfter, false, -400, "e7e4"))
            q.scheduler.flush()
            q.c.onSearchDone(AnalysisResult(fen0, true, null, listOf(
                line(1, -360, "c3d5"), line(2, -370, "e6e7"), line(3, -380, "e0d0"))))
            q.scheduler.flush()
            assertEquals(LearnGameController.CommentTier.SACRIFICE, q.c.coachComment!!.tier)
        }
    }

    @Test
    fun `弃子评审_不认可照常纠正_复核结果充当三解`() {
        val q = newController()
        q.c.startNewGame(true)
        val fen0 = sacrificeBoardFen()
        restoreBoard(q, fen0)
        val fenAfter = playSacrificeHorse(q)
        q.c.onSearchDone(evalResult(fenAfter, false, -400, "e7e4"))
        q.scheduler.flush()
        assertSacrificeReviewRequested(q, fen0)

        // 三解最优 −350 vs 本手 −400 差 50 > 40 且马着不在三解 → 不认可
        q.c.onSearchDone(AnalysisResult(fen0, true, null, listOf(
            line(1, -350, "c3d5"), line(2, -360, "e6e7"), line(3, -370, "e0d0"))))
        q.scheduler.flush()
        // 直接进 CORRECTION（复核结果即三解，跳过 RED_WARNING 转场与二次搜索）
        assertEquals(LearnGameController.State.CORRECTION, q.c.state)
        assertEquals(Position(2, 6) to Position(4, 5), q.c.ghostMove!!.fromPosition to q.c.ghostMove!!.toPosition)
        assertEquals(3, q.c.greenSolutions.size)
        // 红箭头=评估时的惩罚着（黑炮吃马 'e7e4'=(4,2)→(4,5)）
        assertEquals(Position(4, 2) to Position(4, 5),
            q.c.redArrow!!.fromPosition to q.c.redArrow!!.toPosition)
        // 承诺缓存已就位（复核结果）：更正着 ∈ 三解 → 评估放行（行为验证）
        q.c.onCellTap(2, 6)
        assertTrue(q.c.legalTargets.any { it.x == 3 && it.y == 4 })
        q.c.onCellTap(3, 4)
        assertEquals(LearnGameController.State.EVALUATING, q.c.state)
        val fenFix = q.engine.requests.last().first
        q.c.onSearchDone(evalResult(fenFix, false, -350, "e7e8"))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.HUMAN_TURN, q.c.state) // 三解内更正放行
        assertEquals(Piece.WMA, q.c.board.getPieceByPosition(3, 4))
    }

    @Test
    fun `弃子评审_非送子超线零复核照常纠正`() {
        val (q, fen) = baselineZeroWithCannon()
        // 开局炮二平五 −400 超线，但炮 (4,7) 无被攻击（黑方无子够到）→ 非送子形态
        q.c.onSearchDone(evalResult(fen, redGo = false, redScoreCp = -400, bestMove = "h9g7"))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.RED_WARNING, q.c.state)
        assertTrue(q.engine.requests.none { it.second != null }) // 零 MultiPV 复核
    }

    @Test
    fun `弃子评审_兵卒送吃不触发复核`() {
        val q = newController()
        q.c.startNewGame(true)
        // 盘：帅(4,9) 马(2,6) 兵(4,3) | 将(3,0) 卒(3,2)——红兵(4,3)→(3,3) 送入黑卒(3,2) 口
        val b = Board().apply { clear() }
        b.setPieceByPosition(Position(4, 9), Piece.WSHUAI)
        b.setPieceByPosition(Position(2, 6), Piece.WMA)
        b.setPieceByPosition(Position(4, 3), Piece.WBING)
        b.setPieceByPosition(Position(3, 0), Piece.BJIANG)
        b.setPieceByPosition(Position(3, 2), Piece.BZU)
        restoreBoard(q, b.toFENString())
        q.c.onCellTap(4, 3)
        assertTrue(q.c.legalTargets.any { it.x == 3 && it.y == 3 })
        q.c.onCellTap(3, 3)
        val fenAfter = q.engine.requests.last().first
        q.c.onSearchDone(evalResult(fenAfter, false, -150, "d7d6"))
        q.scheduler.flush()
        // 兵 = pieceValue 100 < 马线 400 → 不评审，直接纠正
        assertEquals(LearnGameController.State.RED_WARNING, q.c.state)
        assertTrue(q.engine.requests.none { it.second != null })
    }

    @Test
    fun `弃子评审_成杀先于复核_零复核请求`() {
        val (q, fen) = baselineZeroWithCannon()
        // 本手成杀（mateIn=2 红将杀对方）→ isGood 首分支放行，先于复核
        q.c.onSearchDone(AnalysisResult(fen, false, "h9g7", listOf(
            AnalysisLine(1, 12, 0, 2, listOf("h9g7")))))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.HUMAN_TURN, q.c.state)
        assertTrue(q.engine.requests.none { it.second != null })
    }

    @Test
    fun `弃子评审_濒死基线先于复核_零复核请求`() {
        val q = newController()
        q.c.startNewGame(true)
        val fen0 = Board().toFENString()
        restoreBoard(q, fen0, lastEvalCp = -1000, lastEvalMate = -2) // 被杀基线
        val fenAfter = playCannonToCenter(q)
        q.c.onSearchDone(evalResult(fenAfter, false, -400, "h9g7"))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.HUMAN_TURN, q.c.state) // 濒死放行
        assertTrue(q.engine.requests.none { it.second != null })
    }

    @Test
    fun `弃子评审_送杀不豁免_活局送杀仍纠`() {
        val q = newController()
        q.c.startNewGame(true)
        val fen0 = sacrificeBoardFen()
        restoreBoard(q, fen0)
        val fenAfter = playSacrificeHorse(q)
        // 送杀（mateIn=-3 我方被杀）+送子形态 → 不复核直接纠正（"活局送杀仍纠"保留）
        q.c.onSearchDone(AnalysisResult(fenAfter, false, "e7e4", listOf(
            AnalysisLine(1, 12, 0, -3, listOf("e7e4")))))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.RED_WARNING, q.c.state)
        assertTrue(q.engine.requests.none { it.second != null })
    }

    @Test
    fun `弃子评审_复核持续失败_放弃降级照常纠正`() {
        val q = newController()
        q.c.startNewGame(true)
        val fen0 = sacrificeBoardFen()
        restoreBoard(q, fen0)
        val fenAfter = playSacrificeHorse(q)
        q.c.onSearchDone(evalResult(fenAfter, false, -400, "e7e4"))
        q.scheduler.flush()
        assertSacrificeReviewRequested(q, fen0)
        // 复核连三次 interrupted（初发 1 + 重发 2）→ 放弃复核，降级纠正（不吞用户的棋）
        repeat(3) {
            q.c.onSearchDone(AnalysisResult(fen0, true, null, emptyList(), interrupted = true))
            q.scheduler.flush()
        }
        assertEquals(LearnGameController.State.RED_WARNING, q.c.state)
        assertEquals(Position(4, 2) to Position(4, 5),
            q.c.redArrow!!.fromPosition to q.c.redArrow!!.toPosition)
    }

    // ==== 对手强度档（2026-11-23，UCI Skill Level 原创三档：热身 0 / 对练 4 / 实战 null；
    //      真机反馈"皮卡鱼仍然很强"后自首版 2/8 二次调低）====

    @Test
    fun `难度档_切换转发引擎并持有`() {
        val q = newController()
        q.c.startNewGame(true)
        assertNull(q.c.opponentSkill) // 默认实战全力
        assertNull(q.engine.engineSkillLevel)
        q.c.setOpponentSkill(0)
        assertEquals(0, q.c.opponentSkill)
        assertEquals(0, q.engine.engineSkillLevel)
        q.c.setOpponentSkill(null) // 切回实战
        assertNull(q.c.opponentSkill)
        assertNull(q.engine.engineSkillLevel)
    }

    @Test
    fun `难度档_开新局不重置档位`() {
        val q = newController()
        q.c.startNewGame(true)
        q.c.setOpponentSkill(4)
        q.c.startNewGame(false) // 切执黑开新局
        // 档位是会话配置非对局属性（activity 切档才变）
        assertEquals(4, q.c.opponentSkill)
        assertEquals(4, q.engine.engineSkillLevel)
    }

    @Test
    fun `难度档_降档不影响拦截口径`() {
        val (q, fen) = baselineZeroWithCannon()
        q.c.setOpponentSkill(0)
        // skill 只降 bestmove 选择质量（info 分值不受影响）→ 拦截判定照常工作
        q.c.onSearchDone(evalResult(fen, redGo = false, redScoreCp = -120, bestMove = "h9g7"))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.RED_WARNING, q.c.state)
    }

    // ==== 招式命名层（2026-11-23 马类四形）====

    @Test
    fun `招式命名_卧槽马成妙手档主句`() {
        val q = newController()
        q.c.startNewGame(true)
        // 盘：帅(4,9) 马(3,4) 将(3,0)（异列防照面）——马 (3,4)→(2,2) 成卧槽位
        val b = Board().apply { clear() }
        b.setPieceByPosition(Position(4, 9), Piece.WSHUAI)
        b.setPieceByPosition(Position(3, 4), Piece.WMA)
        b.setPieceByPosition(Position(3, 0), Piece.BJIANG)
        restoreBoard(q, b.toFENString())
        q.c.onCellTap(3, 4)
        assertTrue(q.c.legalTargets.any { it.x == 2 && it.y == 2 })
        q.c.onCellTap(2, 2)
        val fenAfter = q.engine.requests.last().first
        // 零损失 + 新棋形 → BRILLIANT，主句=几何命名句
        q.c.onSearchDone(evalResult(fenAfter, redGo = false, redScoreCp = 0, bestMove = "e0d0"))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.HUMAN_TURN, q.c.state)
        assertComment(q, LearnGameController.CommentTier.BRILLIANT, 0, "卧槽马成立", null)
    }

    @Test
    fun `招式命名_威胁句_对方马摆卧槽马`() {
        val q = newController()
        q.c.startNewGame(true)
        // 盘：帅(4,9) 马(3,4) 黑马(1,5) 将(3,0)（异列防照面）——红走坏棋被拦，
        // 评估线首手 = 黑马 (1,5)→(2,7)（'b4c2'，红宫卧槽位）→ 威胁句棋形分支
        val b = Board().apply { clear() }
        b.setPieceByPosition(Position(4, 9), Piece.WSHUAI)
        b.setPieceByPosition(Position(3, 4), Piece.WMA)
        b.setPieceByPosition(Position(3, 0), Piece.BJIANG)
        b.setPieceByPosition(Position(1, 5), Piece.BMA)
        restoreBoard(q, b.toFENString())
        q.c.onCellTap(3, 4)
        q.c.onCellTap(2, 2)
        val fenAfter = q.engine.requests.last().first
        q.c.onSearchDone(evalResult(fenAfter, redGo = false, redScoreCp = -120, bestMove = "b4c2"))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.RED_WARNING, q.c.state)
        assertEquals("皮卡鱼接下来摆卧槽马", q.c.correctionThreat)
    }

    // ==== E4 四色事件 + 炮瞄等效句（2026-11-23 研究仓授权消费）====

    @Test
    fun `E4事件_悬挂出现_平淡回着保留青点`() {
        val q = newController()
        q.c.startNewGame(true)
        val fen0 = sacrificeBoardFen()
        restoreBoard(q, fen0)
        val fenAfter = playSacrificeHorse(q)
        // 成杀放行（mateIn=2，本手弃子杀）→ 落点马无根 = 悬挂出现（青点）；
        // mate 首分支放行带 bestMove 回着（黑炮挪开不吃马）
        q.c.onSearchDone(AnalysisResult(fenAfter, false, "e7e8", listOf(
            AnalysisLine(1, 12, 0, 2, listOf("e7e4")))))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.HUMAN_TURN, q.c.state)
        // 回着平淡（黑炮挪开不吃马）→ 我方悬挂事件保留
        assertEquals(listOf(0 to LearnGameController.EVENT_HANGING), q.c.conceptEvents)
    }

    @Test
    fun `E4事件_得子绿点与丢子覆盖`() {
        // 场景一：炮隔红车架吃黑马（炮吃需架——摆红车 (2,7) 做架）→ 得子绿点
        run {
            val q = newController()
            q.c.startNewGame(true)
            val b = Board().apply { clear() }
            b.setPieceByPosition(Position(4, 9), Piece.WSHUAI)
            b.setPieceByPosition(Position(1, 7), Piece.WPAO)
            b.setPieceByPosition(Position(2, 7), Piece.WJU)
            b.setPieceByPosition(Position(4, 7), Piece.BMA)
            b.setPieceByPosition(Position(3, 0), Piece.BJIANG)
            restoreBoard(q, b.toFENString())
            q.c.onCellTap(1, 7)
            assertTrue(q.c.legalTargets.any { it.x == 4 && it.y == 7 }) // 炮吃马
            q.c.onCellTap(4, 7)
            val fenAfter = q.engine.requests.last().first
            q.c.onSearchDone(evalResult(fenAfter, redGo = false, redScoreCp = 40, bestMove = "e0e9"))
            q.scheduler.flush()
            assertEquals(LearnGameController.State.HUMAN_TURN, q.c.state)
            assertEquals(Piece.WPAO, q.c.board.getPieceByPosition(4, 7)) // 马被吃
            assertEquals(listOf(0 to LearnGameController.EVENT_GAIN), q.c.conceptEvents)
        }
        // 场景二：弃子豁免+回着吃马 → 回着丢子事件（更重）覆盖我方悬挂事件
        run {
            val q = newController()
            q.c.startNewGame(true)
            val fen0 = sacrificeBoardFen()
            restoreBoard(q, fen0)
            val fenAfter = playSacrificeHorse(q)
            q.c.onSearchDone(evalResult(fenAfter, redGo = false, redScoreCp = -400, bestMove = "e7e4"))
            q.scheduler.flush() // 复核发出
            q.c.onSearchDone(AnalysisResult(fen0, true, null, listOf(
                line(1, -360, "c3e4"), line(2, -370, "c3d5"), line(3, -380, "e6e7"))))
            q.scheduler.flush() // 豁免放行（此时挂悬挂事件）
            q.c.onSearchDone(evalResult(fenAfter, redGo = false, redScoreCp = -400, bestMove = "e7e4"))
            q.scheduler.flush() // 回着吃马 → 丢子覆盖
            assertEquals(listOf(0 to LearnGameController.EVENT_PIECE_LOST), q.c.conceptEvents)
        }
    }

    @Test
    fun `等效句_炮瞄宽慰_平淡着法补位`() {
        val q = newController()
        q.c.startNewGame(true)
        // 盘：帅(4,9) 车(4,8) 兵(4,7) | 将(4,0) 炮(1,2) 卒(4,4)（将帅异格有隔防
        // 照面）——红车撤防（坏棋），评估线首手 = 黑炮 (1,2)→(4,2)（'b7e7'，隔黑
        // 卒架瞄红兵）→ 炮瞄等效句
        val b = Board().apply { clear() }
        b.setPieceByPosition(Position(4, 9), Piece.WSHUAI)
        b.setPieceByPosition(Position(4, 8), Piece.WJU)
        b.setPieceByPosition(Position(4, 7), Piece.WBING)
        b.setPieceByPosition(Position(4, 0), Piece.BJIANG)
        b.setPieceByPosition(Position(1, 2), Piece.BPAO)
        b.setPieceByPosition(Position(4, 4), Piece.BZU)
        restoreBoard(q, b.toFENString())
        q.c.onCellTap(4, 8)
        assertTrue(q.c.legalTargets.any { it.x == 3 && it.y == 8 })
        q.c.onCellTap(3, 8)
        val fenAfter = q.engine.requests.last().first
        q.c.onSearchDone(evalResult(fenAfter, redGo = false, redScoreCp = -120, bestMove = "b7e7"))
        q.scheduler.flush()
        assertEquals(LearnGameController.State.RED_WARNING, q.c.state)
        assertEquals("皮卡鱼接下来只是瞄准兵", q.c.correctionThreat)
    }
}
