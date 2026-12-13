package com.xqdk.chess.learn.concept

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * 文案模板层锚点（E2）：成品短句精确锁定 + 句式铁律白名单。
 * 【句式铁律】因果句式/定量定价/预测应对/绝对化措辞在模板层结构性禁止——
 * 本测试用禁用词扫描锁死回归（红队约束，docs/研究-可解释性指导-设计.md §4.1）。
 */
class PhraseTemplatesTest {

    @Test
    fun `模板成品短句锚点`() {
        assertEquals("兵无根（正被对方瞄准）", PhraseTemplates.hanging("兵"))
        assertEquals("车已无路可走", PhraseTemplates.trapped("车"))
        assertEquals("马被对方车牵制", PhraseTemplates.pinned("马"))
        assertEquals("车被对方炮瞄准", PhraseTemplates.cannonAimed("车"))
        assertEquals("马被蹩了腿", PhraseTemplates.horseLeg("马"))
    }

    @Test
    fun `改善模板成品短句锚点`() {
        assertEquals("兵不再无根", PhraseTemplates.hangingCleared("兵"))
        assertEquals("马不再被困", PhraseTemplates.trappedCleared("马"))
        assertEquals("马不再被牵制", PhraseTemplates.pinnedCleared("马"))
        assertEquals("车不再被炮瞄准", PhraseTemplates.cannonAimedCleared("车"))
        assertEquals("马不再被蹩腿", PhraseTemplates.horseLegCleared("马"))
        assertEquals("车牵制稳固", PhraseTemplates.pinSteady())
    }

    @Test
    fun `战术成立模板成品短句锚点`() {
        // 2026-11-20 提示重设计：妙手档点缀（我方本手新形成的主动战术，只述成立）
        assertEquals("捉双成立", PhraseTemplates.forkEstablished())
        assertEquals("牵制成立", PhraseTemplates.pinEstablished())
    }

    @Test
    fun `句式铁律_禁因果禁定价禁预测应对禁绝对化`() {
        val forbidden = listOf("因为", "所以", "亏", "若", "必丢", "白送", "分")
        val all = listOf(
            PhraseTemplates.hanging("兵"), PhraseTemplates.trapped("马"),
            PhraseTemplates.pinned("马"), PhraseTemplates.cannonAimed("车"),
            PhraseTemplates.horseLeg("马"),
            PhraseTemplates.hangingCleared("兵"), PhraseTemplates.trappedCleared("马"),
            PhraseTemplates.pinnedCleared("马"), PhraseTemplates.cannonAimedCleared("车"),
            PhraseTemplates.horseLegCleared("马"), PhraseTemplates.pinSteady(),
            PhraseTemplates.forkEstablished(), PhraseTemplates.pinEstablished(),
        )
        for (t in all) for (f in forbidden) {
            assertFalse("模板越界：「$t」含禁用词「$f」", t.contains(f))
        }
    }
}
