package com.xqdk.chess.learn

import android.content.Context
import com.xqdk.chess.LauncherActivity
import com.xqdk.chess.R
import com.xqdk.chess.assist.UpdateReminder
import com.xqdk.chess.assist.UpdateResult
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.Executor

/**
 * 启动冒烟：开局分流落地页（新 launcher）与学习模式页在 JVM 内完整启动不闪退，
 * 关键控件存在；学习页进页即回填"轮到你走"初始状态。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LearnLaunchRobolectricTest {

    @Before
    fun 不触网() {
        // 落地页冷启动会静默检查更新：JVM 里不得真联网，注入就地返回的假检查
        LauncherActivity.reminderFactory = { ctx ->
            UpdateReminder(
                ctx.getSharedPreferences(UpdateReminder.PREFS_NAME, Context.MODE_PRIVATE),
                com.xqdk.chess.BuildConfig.BUILD_DATE,
                check = { UpdateResult.Failure("单测不联网") },
                executor = Executor { it.run() },
            )
        }
    }

    @After
    fun 还原工厂() {
        LauncherActivity.resetReminderFactoryForTest()
    }

    @Test
    fun `落地页启动不闪退且控件在位`() {
        val launcher = Robolectric.buildActivity(LauncherActivity::class.java).setup().get()
        assertNotNull("应有学习模式卡", launcher.findViewById(R.id.card_learn))
        assertNotNull("应有连线模式卡", launcher.findViewById(R.id.card_assist))
        assertNotNull("应有帮助入口", launcher.findViewById(R.id.button_help))
        assertNotNull("应有关于入口", launcher.findViewById(R.id.button_about))
        assertNotNull("应有检查更新按钮", launcher.findViewById(R.id.btn_check_update))
        assertNotNull("应有新版红点", launcher.findViewById(R.id.dot_update_available))
    }

    @Test
    fun `学习页启动不闪退且回填初始状态`() {
        val learn = Robolectric.buildActivity(LearnActivity::class.java).setup().get()
        assertNotNull("应有对局棋盘", learn.findViewById(R.id.learn_board))
        assertNotNull("应有走势曲线", learn.findViewById(R.id.trend_chart))
        val tvState = learn.findViewById<android.widget.TextView>(R.id.tv_learn_state)
        assertEquals("轮到你走", tvState.text.toString())
        val btnSide = learn.findViewById<android.widget.Button>(R.id.btn_side)
        assertEquals("执红", btnSide.text.toString())
        // 教练卡（2026-11-20 提示重设计）：控件在位，初始无内容整卡隐藏
        val coachCard = learn.findViewById<android.view.View>(R.id.coach_card)
        assertNotNull("应有教练卡容器", coachCard)
        assertNotNull("应有档位徽章", learn.findViewById(R.id.tv_coach_badge))
        assertNotNull("应有主句行", learn.findViewById(R.id.tv_coach_main))
        assertEquals(android.view.View.GONE, coachCard.visibility)
    }

    @Test
    fun `执黑持久化回放`() {
        RuntimeEnvironment.getApplication()
            .getSharedPreferences("assist_settings", Context.MODE_PRIVATE)
            .edit().putString("learn_side", "black").commit()
        try {
            val learn = Robolectric.buildActivity(LearnActivity::class.java).setup().get()
            val btnSide = learn.findViewById<android.widget.Button>(R.id.btn_side)
            assertEquals("执黑", btnSide.text.toString())
        } finally {
            RuntimeEnvironment.getApplication()
                .getSharedPreferences("assist_settings", Context.MODE_PRIVATE)
                .edit().remove("learn_side").commit()
        }
    }
}
