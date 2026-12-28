package com.xqdk.chess.openbook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.util.Locale

/**
 * 回归（2026-12-20 默认 Locale 残留修复）：开局库查询 SQL 里的 vkey 必须是 ASCII
 * 数字——阿拉伯语/波斯语默认 Locale 下 %d 产出本地数字，SQLite 语法错误被吞掉后
 * 开局库静默失效。直测 BHOpenBook.buildSql（包内可见）。
 */
class BHOpenBookSqlLocaleTest {

    private lateinit var savedLocale: Locale

    @Before
    fun saveLocale() {
        savedLocale = Locale.getDefault()
    }

    @After
    fun restoreLocale() {
        Locale.setDefault(savedLocale)
    }

    @Test
    fun `阿拉伯语默认 Locale 下 vkey 恒为 ASCII`() {
        Locale.setDefault(Locale.forLanguageTag("ar-EG"))
        val sql = BHOpenBook.buildSql(-1234567890L)
        assertTrue("实际: $sql", sql.contains("vkey = -1234567890"))
        assertFalse("不得含阿拉伯-印度数字: $sql", sql.any { it in '\u0660'..'\u0669' || it in '\u06F0'..'\u06F9' })
    }

    @Test
    fun `中文 Locale 下 SQL 与历史形态一致`() {
        Locale.setDefault(Locale.forLanguageTag("zh-CN"))
        assertEquals(
            "select * from bhobk where vvalid = 1 and vkey = 42 order by vscore desc, vwin desc limit 5",
            BHOpenBook.buildSql(42L),
        )
    }
}
