package com.xqdk.chess.assist

import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Modifier

/**
 * 跨线程状态字段可见性回归（2026-12-27，#7 拆分后并发审查）：
 * worker 遮挡重算读主线程写的窗口字段、引擎回调线程读写 worker 写的教练基准、
 * worker 帧循环读主线程创建的 YOLO 检测器——这些字段必须带 @Volatile（JVM volatile 修饰）。
 */
class AssistStateVisibilityTest {

    private fun assertVolatile(cls: Class<*>, vararg names: String) {
        for (name in names) {
            val field = cls.getDeclaredField(name)
            assertTrue(
                "${cls.simpleName}.$name 必须标 @Volatile（跨线程读写）",
                Modifier.isVolatile(field.modifiers),
            )
        }
    }

    @Test
    fun `识别检测器引用跨线程可见`() {
        assertVolatile(AnalysisState::class.java, "yoloDetector")
    }

    @Test
    fun `悬浮窗窗口字段与缩放档跨线程可见`() {
        assertVolatile(
            OverlayState::class.java,
            "windowManager", "overlayPanel", "overlayParams", "overlayScale",
        )
    }

    @Test
    fun `教练窗窗口字段与教练基准跨线程可见`() {
        assertVolatile(
            CoachState::class.java,
            "coachView", "coachParams",
            "coachBaselineCp", "coachBaselineMate", "coachBaselineDepth",
            "coachEffectBaselineCp", "coachLastPlain",
        )
    }
}
