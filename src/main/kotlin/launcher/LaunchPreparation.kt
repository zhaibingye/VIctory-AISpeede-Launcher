// Copyright (C) 烨染霜华. SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.nio.file.Files
import java.nio.file.Path

/** File-presence gate only: never load the DLL or infer a GPU's Shader Model from it. */
internal class SystemD3D12 private constructor(val dll: Path?, val present: Boolean) {
    val issue: String? get() = if (present) null else
        "系统需要升级：未找到系统运行库 ${dll ?: "%windir%\\System32\\D3D12Core.dll"}。\n请升级到高于 Windows 10 1909 的版本，再重新检查。"

    companion object {
        fun check(windows: Path? = pathFrom(System.getenv("windir"))): SystemD3D12 {
            val dll = windows?.takeIf(Path::isAbsolute)?.resolve("System32")?.resolve("D3D12Core.dll")
            return SystemD3D12(dll, dll != null && Files.isRegularFile(dll))
        }
    }
}

internal data class LaunchFiles(val engine: Path?, val game: Path?) {
    val missing: Set<DownloadKind> get() = buildSet {
        if (engine == null) add(DownloadKind.ENGINE)
        if (game == null) add(DownloadKind.GAME)
    }
    fun replacedIn(current: LaunchFiles) =
        (engine != null && engine != current.engine) || (game != null && game != current.game)
}

internal fun launchFileNames(kinds: Set<DownloadKind>, programOnly: Boolean = false): String = kinds.joinToString("与") {
    when (it) {
        DownloadKind.ENGINE -> "转译器"
        DownloadKind.GAME -> if (programOnly) "游戏主程序" else "游戏文件与主程序"
        else -> error("Not a launch file: $it")
    }
}

internal sealed interface LaunchFileStep {
    data object Ready : LaunchFileStep
    data class Pending(val start: Set<DownloadKind>) : LaunchFileStep
    data class Blocked(val message: String) : LaunchFileStep
}

/** Scoped to one click on Start. Observed/started jobs are never silently replaced or resumed. */
internal class LaunchFilePlan(val original: LaunchFiles) {
    private val watched = mutableSetOf<DownloadKind>()

    fun watch(kind: DownloadKind) { watched.add(kind) }

    fun next(files: LaunchFiles, rows: List<DownloadRow>): LaunchFileStep {
        if (original.replacedIn(files)) return LaunchFileStep.Blocked("原先选用的文件已更换或不可访问，请核对文件后再启动。")
        val missing = files.missing
        if (missing.isEmpty()) return LaunchFileStep.Ready
        val start = linkedSetOf<DownloadKind>()
        for (kind in missing) {
            val row = rows.firstOrNull { it.kind == kind }
            when (row?.phase) {
                DownloadPhase.RUNNING, DownloadPhase.FINALIZING -> watch(kind)
                DownloadPhase.FAILED, DownloadPhase.PAUSED, DownloadPhase.PAUSING, DownloadPhase.CANCELLING -> {
                    val message = "${launchFileNames(setOf(kind))}的传输未完成。请在下载中心继续对应任务，或导入已有文件。"
                    return LaunchFileStep.Blocked(if (row.message.isBlank()) message else "$message\n${row.message}")
                }
                else -> {
                    val partial = kind == DownloadKind.GAME && row?.phase == DownloadPhase.DONE &&
                        row.parts.values.any { it.omitted } && row.installedPath?.fileName?.toString()?.equals(GAME, true) == false
                    if (kind in watched && !partial) return LaunchFileStep.Blocked(
                        "${launchFileNames(setOf(kind))}的任务已结束，但没有可用的入口文件。请核对下载记录或手动选择文件。")
                    start.add(kind)
                }
            }
        }
        return LaunchFileStep.Pending(start)
    }
}

internal enum class RuntimeStep { WAIT, RECHECK, STOP }

internal fun runtimeStep(phase: DownloadPhase?) = when (phase) {
    DownloadPhase.RUNNING, DownloadPhase.FINALIZING -> RuntimeStep.WAIT
    DownloadPhase.DONE -> RuntimeStep.RECHECK
    else -> RuntimeStep.STOP
}

/** The summary, consent and submitted jobs use the same set of missing downloads.
 * Accepting only the local program must never imply consent to a P2P transfer. */
internal data class LaunchRequest(
    val target: Path, val requested: Set<DownloadKind>, val missing: Set<DownloadKind>,
    val adapter: TranslatorAdapter, val local: LocalEngine?, val version: Release?,
    val dir: Path?, val limit: Int
) {
    val localOnly get() = local != null && requested.isEmpty()
    val offerSelectionOnly get() = local != null && DownloadKind.GAME in requested

    fun message(transfers: DownloadController) = buildString {
        local?.let {
            appendLine("选用本地转译器 ${it.label}")
            appendLine(it.exe)
            larpIntelHint(it.build, it.tag)?.let { hint -> appendLine(hint) }
        }
        if (localOnly) {
            append("是否选用此版本并继续启动？")
            return@buildString
        }
        val action = if (version == null) "下载" else "准备"
        appendLine("需要$action${launchFileNames(requested, programOnly = dir != null)}。")
        if (DownloadKind.GAME in requested) appendLine("游戏目录：${dir ?: target}")
        if (version != null) appendLine("转译器目录：$engineRoot")
        if (dir != null) appendLine("主程序 ZIP 会保留并解压到 $dir，已有同名入口会先备份。")
        val waiting = if (local == null) missing else missing - DownloadKind.ENGINE
        appendLine("请保持启动器打开，${launchFileNames(waiting, programOnly = dir != null)}安装完成后将打开 $adapter。")
        if (version != null) appendLine("\n${version.name}\n${transfers.releaseDownloadNotice(version)}")
        if (DownloadKind.GAME in requested) appendLine("\n${transfers.gameDownloadNotice(limit)}")
    }

    fun confirm(dialogs: HostDialogs, transfers: DownloadController): DialogChoice {
        val title = if (localOnly) "选用本地转译器" else "确认下载并自动启动"
        if (offerSelectionOnly) return dialogs.choose(message(transfers), title, "选用并下载", "只选用，不下载")
        return if (dialogs.confirm(message(transfers), title)) DialogChoice.ACCEPT else DialogChoice.CANCEL
    }
}
