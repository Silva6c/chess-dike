/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess.guide

import com.xqdk.chess.R

/**
 * 新手引导的步骤表与按钮说明的条目表（文案集中此处，沿用学习页"文案写在
 * Kotlin"的习惯）。步骤顺序即推进顺序；目标用 view id，悬浮窗面板里的目标
 * 指预览舞台内 inflate 出来的那份真实面板。
 *
 * 结构参照皮卡鱼象棋的"新手引导 + 按钮说明"两层：引导是固定流程（13 步，
 * 跨落地页 → 学习模式 → 落地页 → 连线页 → 落地页收尾），按钮说明是自选
 * 节奏的逐按钮列表。
 */
object GuideScript {

    val steps: List<GuideStep> = listOf(
        GuideStep(
            key = "learn_card", page = GuidePage.LAUNCHER,
            title = "学习模式",
            body = "人机对弈 + 走子纠正教学：你走一步，皮卡鱼评一步、应一手；走坏了会亮红箭头、" +
                "给三条更正。点这张卡进去看看。",
            targets = listOf(R.id.card_learn), finger = true, interactive = true,
            button = "进入学习模式", action = GuideAction.ENTER_LEARN,
        ),
        GuideStep(
            key = "learn_board", page = GuidePage.LEARN,
            title = "棋盘",
            body = "点自己的棋子，再点高亮的落点就能走棋。平时不给建议，走完才点评；" +
                "顶部左边是轮到谁走，右边是我方分值。",
            targets = listOf(R.id.learn_board),
        ),
        GuideStep(
            key = "learn_coach", page = GuidePage.LEARN,
            title = "教练卡",
            body = "每走完一步，棋盘下方会出现教练卡：徽章是实测数字（好棋 0.08 / 略亏 0.60）。" +
                "走坏了棋子会退回原位，红箭头是皮卡鱼的应着，三条绿箭头按推荐度分深浅，等你更正。",
            targets = listOf(R.id.coach_card),
        ),
        GuideStep(
            key = "learn_controls", page = GuidePage.LEARN,
            title = "走势与对局控制",
            body = "走势曲线是我方视角的评估分，均势为中线；点上的彩色点是事实标注。" +
                "底部：新局 / 悔棋 / 执方 / 强度（热身 → 对练 → 实战）。" +
                "进度退出时自动保存，下次进入自动恢复。",
            targets = listOf(R.id.learn_trend_card, R.id.learn_button_row),
            button = "返回分流页", action = GuideAction.BACK_TO_LAUNCHER,
        ),
        GuideStep(
            key = "assist_card", page = GuidePage.LAUNCHER,
            title = "连线模式",
            body = "屏幕识别 + 悬浮窗指导：授权后切到任意象棋 App，悬浮窗实时给出我方建议。" +
                "只读屏幕、只画提示，不代替你走子。",
            targets = listOf(R.id.card_assist), finger = true, interactive = true,
            button = "进入连线模式", action = GuideAction.ENTER_ASSIST,
        ),
        GuideStep(
            key = "perm_overlay", page = GuidePage.ASSIST,
            title = "① 悬浮窗权限",
            body = "悬浮窗要显示在其他应用上方，需要这个权限。点这一行去系统设置，" +
                "允许「显示在其他应用的上层」，回来会自动继续。",
            targets = listOf(R.id.btn_overlay_permission), finger = true, interactive = true,
            applies = { !it.overlayGranted },
        ),
        GuideStep(
            key = "perm_notify", page = GuidePage.ASSIST,
            title = "② 通知权限",
            body = "Android 13 及以上，前台服务需要通知权限才能正常运行。" +
                "点这一行，在弹出的系统对话框里允许。",
            targets = listOf(R.id.btn_notification_permission), finger = true, interactive = true,
            applies = { !it.notificationGranted },
        ),
        GuideStep(
            key = "assist_start", page = GuidePage.ASSIST,
            title = "③ 开始屏幕识别",
            body = "点「开始屏幕识别」会弹出系统录屏授权——画面全程在本机处理，不上传。" +
                "启动后切到任意象棋 App 的对局界面即可。先看看悬浮窗长什么样。",
            // 不可点：演示途中真启动录屏，真面板会盖在引导之上
            targets = listOf(R.id.step_capture_row, R.id.btn_start_capture),
            button = "看看悬浮窗",
        ),
        GuideStep(
            key = "panel_intro", page = GuidePage.ASSIST,
            title = "悬浮窗面板",
            body = "这是悬浮窗面板（预览，按钮可以点）。启动后它浮在任何象棋 App 之上：" +
                "按住可拖动，挡住棋盘会提示移开；大小在连线页「悬浮窗大小」里调。",
            preview = GuidePreviewKind.PANEL,
            targets = listOf(R.id.overlay_root),
        ),
        GuideStep(
            key = "panel_board", page = GuidePage.ASSIST,
            title = "迷你棋盘",
            body = "显示识别到的局面。绿色箭头是成熟建议，蓝色是暂定；点一下棋盘切换候选，" +
                "0.7 秒内连点三下临时按 3 路重算。",
            preview = GuidePreviewKind.PANEL,
            targets = listOf(R.id.overlay_chess),
        ),
        GuideStep(
            key = "panel_left", page = GuidePage.ASSIST,
            title = "左侧按钮",
            body = "变招：切换候选。N变：引擎路数 1–3。悔棋：回退一步。" +
                "手动：识别失效时在小棋盘上手工维护局面。" +
                "见招拆招：打开第二悬浮窗，对方每走一步给一句解读。",
            preview = GuidePreviewKind.PANEL,
            targets = listOf(R.id.overlay_col_left),
        ),
        GuideStep(
            key = "panel_right", page = GuidePage.ASSIST,
            title = "右侧按钮",
            body = "深度 / 时间：思考制式档位。哈希：置换表大小。引擎：ONNX / YOLO 识别引擎。" +
                "更新：纠正行棋方。停止：暂停或继续指导。关闭：需两下确认。" +
                "闪电：立即采纳当前最优。",
            preview = GuidePreviewKind.PANEL,
            targets = listOf(R.id.overlay_col_right),
            button = "返回分流页", action = GuideAction.BACK_TO_LAUNCHER,
        ),
        GuideStep(
            key = "done", page = GuidePage.LAUNCHER,
            title = "演示完毕",
            body = "随时可以在「帮助」页重温这段引导；想逐个了解悬浮窗按钮，点下面的「按钮说明」。" +
                "有新版本时，「检查更新」按钮会亮红点。",
            button = "完成", action = GuideAction.FINISH,
        ),
    )

    /** 收尾步说明卡上的「按钮说明」链接所在步 */
    const val STEP_WITH_TOUR_LINK = "done"

    val tourItems: List<TourItem> = listOf(
        TourItem("board", "棋盘", "迷你棋盘",
            "显示识别到的局面；点一下切换候选，连点三下临时按 3 路重算。",
            listOf(R.id.overlay_chess)),
        TourItem("change", "变招", "变招", "切换候选着法。", listOf(R.id.overlay_btn_change)),
        TourItem("multipv", "N变", "N变", "引擎路数 1–3 循环；多路带备选但同深度变慢。",
            listOf(R.id.overlay_btn_multipv)),
        TourItem("undo", "悔棋", "悔棋", "回退到上一个已确认的局面。", listOf(R.id.overlay_btn_undo)),
        TourItem("manual", "手动", "手动", "识别失效时在小棋盘上手工维护局面。",
            listOf(R.id.overlay_btn_manual)),
        TourItem("coach", "见招拆招", "见招拆招",
            "开/关第二悬浮窗：对方每走一步一句解读，可拖动。", listOf(R.id.overlay_btn_coach)),
        TourItem("strength", "深度", "深度 / 时间",
            "深度制 12 / 20 / 24 三档循环；时间制此处是时长档。",
            listOf(R.id.overlay_btn_strength, R.id.overlay_btn_time)),
        TourItem("hash", "哈希", "哈希", "引擎置换表大小，256MB 起。", listOf(R.id.overlay_btn_hash)),
        TourItem("engine", "引擎", "引擎", "ONNX / YOLO 识别引擎热切换。", listOf(R.id.overlay_btn_engine)),
        TourItem("turn", "更新", "更新", "纠正行棋方（我方 / 对方）。", listOf(R.id.overlay_btn_turn)),
        TourItem("pause", "停止", "停止", "停止 / 继续指导。", listOf(R.id.overlay_btn_pause)),
        TourItem("close", "关闭", "关闭", "关闭连线；为防误触需 3 秒内点两下确认。",
            listOf(R.id.overlay_btn_close)),
        TourItem("flash", "闪电", "闪电", "打断当前搜索，立即采纳当前最优。", listOf(R.id.overlay_btn_flash)),
    )
}
