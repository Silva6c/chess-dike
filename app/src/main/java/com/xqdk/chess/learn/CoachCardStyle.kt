package com.xqdk.chess.learn

import android.content.Context
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import androidx.core.content.ContextCompat
import com.xqdk.chess.R

/**
 * 教练卡底色构建（2026-11-20 提示重设计"便当盒"容器）：GradientDrawable 代码构建
 * 16dp 圆角 + xq_surface 卡面 + 1dp 状态描边——描边随档位切换：妙手=朱砂（点睛，
 * 色律"朱砂只画线描边点文字不铺面"）、好棋=玉绿、稳健=米灰、略亏=琥珀、坏棋纠正
 * 期=警示红。参照 assist/ui/OverlayTheme.background() 范式：**每个 view 每次渲染
 * 各取一份 Drawable 实例，禁止共享**（同一 Drawable 跨状态复用会被 setState 污染）。
 */
object CoachCardStyle {

    /** 卡片描边档位（渲染状态 → 描边色；SACRIFICE=弃子评审豁免，引擎认可的战术送子） */
    enum class Tone { BRILLIANT, GOOD, STEADY, SLIGHT_LOSS, SACRIFICE, BAD }

    /** 卡底：16dp 圆角 + 卡面 + 1dp 状态描边（每次调用返回新实例） */
    fun background(context: Context, tone: Tone): Drawable {
        val d = GradientDrawable()
        d.shape = GradientDrawable.RECTANGLE
        d.cornerRadius = 16f * context.resources.displayMetrics.density
        d.setColor(ContextCompat.getColor(context, R.color.xq_surface))
        d.setStroke(
            (1f * context.resources.displayMetrics.density).toInt().coerceAtLeast(1),
            ContextCompat.getColor(context, strokeColorOf(tone)),
        )
        return d
    }

    /** 徽章文字色（与描边同源；BAD=警示红、略亏=琥珀、妙手=朱砂、弃子=玉绿） */
    fun badgeColorOf(tone: Tone): Int = when (tone) {
        Tone.BRILLIANT -> R.color.xq_zhu
        Tone.GOOD -> R.color.xq_jade
        Tone.STEADY -> R.color.xq_muted
        Tone.SLIGHT_LOSS -> R.color.xq_amber
        Tone.SACRIFICE -> R.color.xq_jade
        Tone.BAD -> R.color.xq_warn
    }

    private fun strokeColorOf(tone: Tone): Int = when (tone) {
        Tone.BRILLIANT -> R.color.xq_zhu
        Tone.GOOD -> R.color.xq_jade
        Tone.STEADY -> R.color.xq_line
        Tone.SLIGHT_LOSS -> R.color.xq_amber
        Tone.SACRIFICE -> R.color.xq_jade
        Tone.BAD -> R.color.xq_warn
    }
}
