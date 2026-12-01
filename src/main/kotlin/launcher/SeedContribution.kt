// Copyright (C) 烨染霜华. SPDX-License-Identifier: GPL-3.0-only
package launcher

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode

/** Presentation only. Round down: an almost-complete share must not receive a completion badge. */
internal class ContributionGoal(val caption: String, done: Long, target: BigDecimal?) {
    private val progress = target?.takeIf { it.signum() > 0 }?.let {
        BigDecimal.valueOf(done).min(it).divide(it, 6, RoundingMode.DOWN)
    }
    val fraction = progress?.toFloat()
    val complete = progress?.compareTo(BigDecimal.ONE) == 0
    private val percent = progress?.movePointRight(2)?.toInt()
    val label = when {
        percent == null -> "待校验"
        percent == 0 && done > 0 -> "< 1%"
        else -> "$percent%"
    }
    val milestone = when (percent) {
        100 -> "目标达成"
        in 75..99 -> "已完成四分之三"
        in 50..74 -> "已完成一半"
        in 25..49 -> "已完成四分之一"
        else -> null
    }
}

@Composable internal fun SeedContribution(seed: SeedCenter, onAction: (SeedPart, PartAction) -> Unit) {
    val mode = seed.mode ?: return
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        val title = when (mode) {
            SeedMode.TIMED -> "按时长做种"
            SeedMode.RATIO -> "按分享率做种"
            SeedMode.ALWAYS -> "持续做种"
        }
        Eyebrow("${if (seed.activePlan) "本次贡献" else "上次贡献"}  /  $title")
        if (mode == SeedMode.TIMED) {
            val elapsed = seed.elapsedSeconds
            val goal = ContributionGoal("已做种 ${formatDuration(elapsed)}  /  目标 ${seed.minutes} 分钟",
                elapsed, BigDecimal.valueOf(seed.minutes * 60L))
            Column(Modifier.fillMaxWidth().background(Mist, RoundedCornerShape(12.dp)).padding(14.dp)) {
                GoalTrack("做种时长", goal)
            }
        }
        Tiles(SeedPart.entries, 600.dp) { part ->
            Column(Modifier.fillMaxWidth().background(CanvasBg, RoundedCornerShape(12.dp)).padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                val state = seed.partState(part)
                Actions {
                    Text(part.title, color = Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    Pill(state.message, positive = state.running)
                }
                val uploaded = seed.uploaded(part)
                if (mode == SeedMode.RATIO && seed.hasRecord(part)) {
                    val total = seed.total(part).takeIf { it > 0 }?.let(BigDecimal::valueOf)
                    val target = BigDecimal.valueOf(seed.targetRatio(part)).stripTrailingZeros()
                    val current = total?.let {
                        BigDecimal.valueOf(uploaded).divide(it, MathContext(4, RoundingMode.DOWN)).stripTrailingZeros().toEngineeringString()
                    }
                    val ratio = if (current == null) "等待校验资源大小" else "当前 ${current}×"
                    GoalTrack("${part.title}分享率", ContributionGoal("$ratio  /  目标 ${target.toEngineeringString()}×", uploaded, total?.multiply(target)))
                }
                if (seed.hasRecord(part)) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Metric("上传速度", seed.sampledUploadRate(part)?.let { "${formatBytes(it)}/s" } ?: "—", Modifier.weight(1f))
                    Metric("累计上传", formatBytes(uploaded), Modifier.weight(1f))
                }
                if (state.actions.isNotEmpty()) Actions {
                    for (action in PartAction.entries) if (action in state.actions) {
                        val label = when (action) {
                            PartAction.PAUSE -> "暂停做种"
                            PartAction.RESUME -> "继续做种"
                            PartAction.CANCEL -> "取消做种"
                            PartAction.PURGE -> "清除记录"
                            PartAction.ADD -> "重新做种"
                        }
                        Action(label, { onAction(part, action) })
                    }
                }
            }
        }
    }
}

@Composable private fun GoalTrack(name: String, goal: ContributionGoal) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Body(goal.caption, Modifier.weight(1f))
            Text(goal.label, color = Accent, fontWeight = FontWeight.Bold, fontSize = 15.sp)
        }
        val track = Modifier.fillMaxWidth().height(7.dp).semantics { contentDescription = "$name：${goal.label}" }
        if (goal.fraction != null) LinearProgressIndicator(progress = { goal.fraction }, modifier = track, color = Accent, trackColor = Line)
        else Spacer(track.background(Line, RoundedCornerShape(4.dp))) // unknown denominator is not 0% progress
        goal.milestone?.let { message ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Symbol(if (goal.complete) Mark.CHECK else Mark.HEART, Modifier.size(15.dp))
                Text(message, color = Accent, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
            }
        }
    }
}

@Composable private fun Metric(label: String, value: String, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, color = Muted, fontSize = 12.sp)
        Text(value, color = Ink, fontWeight = FontWeight.SemiBold, fontSize = 18.sp, lineHeight = 23.sp)
    }
}
