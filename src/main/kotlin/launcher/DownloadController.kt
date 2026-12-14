// SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.nio.file.Files
import java.nio.file.Path

/** A completed task can publish files even after its selection is obsolete. Only
 * a matching selection may change the current program or game in the UI. */
internal class DownloadController(
    private val downloads: DownloadCenter, private val catalogue: EngineController, private val lib: Library
) {
    var engineSelection = 0L
    var gameSelection = 0L
    private var engineTask: Pair<Release, Long>? = null
    private var transferFailures = emptySet<DownloadKind>()

    fun newFailure(): String? {
        val failures = downloads.rows.filter { it.phase == DownloadPhase.FAILED }.associateBy { it.kind }
        val fresh = failures.keys - transferFailures
        transferFailures = failures.keys
        val kind = fresh.firstOrNull() ?: return null
        return "未完成：${failures.getValue(kind).title}。请查看下载中心。"
    }

    fun sameEngineTask(release: Release?) = engineTask == (release to engineSelection)

    fun startEngine(version: Release, priority: DownloadPriority, selection: Long, done: (Path) -> Unit): Boolean {
        require(version.build?.adapter == catalogue.adapter)
        val job = Releases.transfer(version, engineRoot, priority)
        return downloads.start(DownloadKind.ENGINE, "安装 ${version.label}", engineRoot.toString(), job, done)
            .also { if (it) engineTask = version to selection }
    }

    fun startGame(dest: Path, limit: Int, downloadMiB: Int, requested: Set<SeedPart>, dir: Path?,
                  done: (Path, Path?) -> Unit): Boolean {
        dir?.let(::checkProgramDirectory)
        val torrents = Torrents.withLimits(toolsDir, stateDir, limit, downloadMiB)
        val job = torrents.transfer(dest, requested, dir)
        return downloads.start(DownloadKind.GAME, "游戏资源", dest.toString(), job) { result ->
            done(result, torrents.retainedZip)
        }
    }

    /** Only used for revealing the ZIP folder, never for ownership, cleanup or seed authorization. */
    fun archiveFor(exe: Path): Path? {
        SeedInstall.archivePath(stateDir, exe)?.let { return it }
        val saved = lib.get("importedProgramArchive").split('\n')
        if (saved.size != 2 || pathFrom(saved.first()) != exe) return null
        return pathFrom(saved.last())?.takeIf {
            it.isAbsolute && it.fileName.toString().equals(SeedInstall.ZIP, true) && Files.isRegularFile(it)
        }
    }

    fun routeNotice(priority: DownloadPriority) =
        "每轮按「${priority.describe()}」下载同一版本，最多 $RELEASE_ROUNDS 轮。\n不核对发布方的 SHA-256，请确认你信任下载来源。"

    fun releaseDownloadNotice(version: Release, priority: DownloadPriority) =
        if (version.build?.adapter == VodkaAdapter)
            "${version.label}\n${priority.describe()}，核对同版 SHA-256。安装后检查兼容性，首次打开时自动补齐 D3D12 运行库。"
        else listOfNotNull(version.label, catalogue.larpSelection.description, larpIntelHint(version.build, version.tag),
            routeNotice(priority)).joinToString("\n")

    fun gameDownloadNotice(limit: Int) =
        "将启用 BitTorrent：节点和 tracker 可见你的 IP，下载期间会上传，共用 $limit MiB/s 上传上限。安装后默认不做种。\n请仅获取和分享有权使用及分发的内容。"

}
