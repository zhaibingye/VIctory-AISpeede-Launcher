// Copyright (C) 烨染霜华. SPDX-License-Identifier: GPL-3.0-only
package launcher

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*

private val SeedMode.label get() = when (this) {
    SeedMode.TIMED -> "按时长"
    SeedMode.RATIO -> "按分享率"
    SeedMode.ALWAYS -> "持续做种"
}

private const val ratioPolicy = "哪一项先达到自己的目标，就立即停止分享该项。关闭启动器会保存进度；下次打开只继续未达标的项。"

@OptIn(ExperimentalFoundationApi::class)
@Composable internal fun SeedingCard(app: LauncherState, gameSlotInUse: Boolean) {
    val seed = app.seeds
    val expanded = app.seedingExpanded
    val anchor = remember { BringIntoViewRequester() }
    // Also reveal the controls when the install-complete dialog opens them from further down the page.
    LaunchedEffect(expanded) { if (expanded) anchor.bringIntoView(Rect(0f, 0f, 1f, 1f)) }
    Box(Modifier.fillMaxWidth().bringIntoViewRequester(anchor)) {
        Panel("做种计划", Mark.HEART, if (seed.activePlan) "已有计划" else "自愿参与") {
            Body("安装完成后默认不做种。你可以选择分享游戏本体和保留的原始运行程序 ZIP，帮助其他人下载。")
            if (seed.status.isNotBlank()) SelectionContainer { Body(seed.status, color = Ink) }
            SeedContribution(seed, app::controlSeedPart)
            Action(if (expanded) "收起设置" else "做种与限速设置", { app.seedingExpanded = !expanded }, symbol = Mark.SLIDERS)
            if (expanded) {
                HorizontalDivider(color = Line)
                SeedSettings(app, gameSlotInUse)
            }
        }
    }
}

private fun String.positiveRatio() = toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 }

@Composable private fun RatioField(part: SeedPart, value: String, edit: (String) -> Unit) {
    OutlinedTextField(value, edit, Modifier.width(230.dp), singleLine = true,
        label = { Text("${part.title}目标分享率（倍）") }, isError = value.positiveRatio() == null)
}

@Composable private fun SeedSettings(app: LauncherState, gameSlotInUse: Boolean) {
    val seed = app.seeds
    var limitText by remember(seed.uploadMiB) { mutableStateOf(seed.uploadMiB.toString()) }
    val limit = limitText.toIntOrNull()?.takeIf { it in 1..2047 }
    Eyebrow("带宽  /  全局 P2P 设置")
    Actions {
        OutlinedTextField(limitText, { limitText = it }, Modifier.width(220.dp), singleLine = true,
            label = { Text("共享上传上限（MiB/s）") }, isError = limit == null)
        Action("保存限速", { limit?.let(app::setUploadLimit) }, enabled = limit != null && limit != seed.uploadMiB)
    }
    Body(if (limit == null) "请输入 1 至 2047 之间的整数（MiB/s）。" else "游戏本体和原始 ZIP 共用这一个上传上限（默认 4 MiB/s）。已有游戏下载任务沿用创建时的上限；保存限速不会开始做种。")

    Surface(Modifier.fillMaxWidth(), color = Mist, shape = RoundedCornerShape(10.dp)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Eyebrow("参与前须知")
            Body("做种只在启动器打开时运行。退出只暂停并保留进度；每项资源可以单独暂停、取消或清除记录。手动暂停的资源不会自行继续。")
            Body("参与 BitTorrent 时，其他节点和 tracker 可见你的 IP 地址。请只分享有权分发的内容。")
        }
    }
    seed.game?.let { SelectionContainer { Body("计划绑定的游戏入口：$it") } }
    if (seed.activePlan || seed.working) {
        Body(if (seed.activePlan) "要重新设置目标，请先分别取消仍在计划中的资源。" else "请等待做种客户端安全退出，再设置新计划。")
        return
    }
    Eyebrow("目标  /  何时停止做种")
    var mode by remember(seed.mode) { mutableStateOf(seed.mode ?: SeedMode.TIMED) }
    var minutesText by remember(seed.minutes) { mutableStateOf(seed.minutes.toString()) }
    val savedGame = seed.targetRatio(SeedPart.GAME)
    val savedArchive = seed.targetRatio(SeedPart.ARCHIVE)
    var gameText by remember(savedGame) { mutableStateOf(savedGame.toString()) }
    var archiveText by remember(savedArchive) { mutableStateOf(savedArchive.toString()) }
    val maxMinutes = (Long.MAX_VALUE / 60_000_000_000L).toInt()
    val minutes = minutesText.toIntOrNull()?.takeIf { it in 1..maxMinutes }
    val gameRatio = gameText.positiveRatio()
    val archiveRatio = archiveText.positiveRatio()
    Actions {
        for (choice in SeedMode.entries) FilterChip(selected = choice == mode, onClick = { mode = choice },
            label = { Text(choice.label) }, leadingIcon = if (choice == mode) ({ Symbol(Mark.CHECK, Modifier.size(16.dp)) }) else null)
    }
    when (mode) {
        SeedMode.TIMED -> {
            OutlinedTextField(minutesText, { minutesText = it }, Modifier.width(200.dp), singleLine = true,
                label = { Text("目标时长（分钟）") }, isError = minutes == null)
            Body(if (minutes == null) "请输入 1 至 $maxMinutes 之间的整数分钟。" else "累计做种满 $minutes 分钟后，两项一起停止。启动器关闭的时间不计入。")
        }
        SeedMode.RATIO -> {
            Actions {
                RatioField(SeedPart.GAME, gameText) { gameText = it }
                RatioField(SeedPart.ARCHIVE, archiveText) { archiveText = it }
            }
            if (gameRatio == null || archiveRatio == null) Body("请为两项分别输入大于 0 的有限分享率。")
            Body("每项分享率 = 该项累计上传量 ÷ 该项大小。1.0 表示上传相当于一份该资源的数据。$ratioPolicy")
        }
        SeedMode.ALWAYS -> Body("不限时长或分享率；只要启动器打开且来源可用，两项都会继续做种，直到你取消对应资源的做种。")
    }
    val game = app.game
    val available = remember(seed, game, gameSlotInUse) { !gameSlotInUse && seed.canSeed(game) }
    val reason = when {
        gameSlotInUse -> "请先完成或取消游戏安装任务，再开始做种。"
        !available -> "请选择由此启动器安装、且保留游戏本体和原始 ZIP 两项做种来源的游戏。"
        limit != seed.uploadMiB -> "如需更改上传上限，请先保存限速。"
        else -> null
    }
    if (reason != null) Body(reason)
    else if (game != null) SelectionContainer { Body("所选游戏入口：$game") }
    val planMinutes = if (mode == SeedMode.TIMED) minutes else seed.minutes
    val gameGoal = if (mode == SeedMode.RATIO) gameRatio else savedGame
    val archiveGoal = if (mode == SeedMode.RATIO) archiveRatio else savedArchive
    Action("同意并开始做种", {
        if (planMinutes != null && gameGoal != null && archiveGoal != null) {
            app.startSeeding(mode, planMinutes, gameGoal, archiveGoal, seed.uploadMiB)
        }
    }, enabled = reason == null && planMinutes != null && gameGoal != null && archiveGoal != null, primary = true, symbol = Mark.HEART)
}
