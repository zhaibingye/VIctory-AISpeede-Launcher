// Copyright (C) 烨染霜华. SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.io.IOException
import java.net.URI
import java.nio.file.Path
import java.util.jar.JarFile
import javax.net.ssl.HttpsURLConnection

internal const val LAUNCHER_REPOSITORY = "https://github.com/zhaibingye/VIctory-AISpeede-Launcher"
internal const val LAUNCHER_EXE = "VIctoryLauncher.exe"
internal const val LAUNCHER_VERSION_RESOURCE = "launcher-version.txt"

internal data class LauncherVersion(val major: Int, val minor: Int, val patch: Int) : Comparable<LauncherVersion> {
    override fun toString() = "$major.$minor.$patch"
    override fun compareTo(other: LauncherVersion) = compareValuesBy(this, other, { it.major }, { it.minor }, { it.patch })

    companion object {
        private val stable = Regex("(0|[1-9][0-9]{0,8})\\.(0|[1-9][0-9]{0,8})\\.(0|[1-9][0-9]{0,8})")
        fun parse(value: String): LauncherVersion? = stable.matchEntire(value)?.destructured?.let { (a, b, c) ->
            LauncherVersion(a.toInt(), b.toInt(), c.toInt())
        }
    }
}

internal sealed interface LauncherUpdateStatus {
    data object Idle : LauncherUpdateStatus
    data object Checking : LauncherUpdateStatus
    data class NoUpdate(val latest: LauncherVersion, val running: LauncherVersion) : LauncherUpdateStatus
    data class Available(val candidate: LauncherUpdates.Candidate, val target: Path) : LauncherUpdateStatus
    data class Ready(val version: LauncherVersion, val staged: Path, val manifestHash: String) : LauncherUpdateStatus
    data class Failed(val detail: String) : LauncherUpdateStatus

    val message: String get() = when (this) {
        Idle -> "可检查启动器正式版。"
        Checking -> "正在按来源顺序检查启动器正式版……"
        is NoUpdate -> when {
            latest == running -> "当前已是最新正式版 v$latest。"
            else -> "最新正式版为 v$latest；当前版本更高，不会降级。"
        }
        is Available -> "发现新版 v${candidate.version}，可下载 Windows x64 便携包。"
        is Ready -> "新版 v$version 已就绪。确认后将退出并在当前目录更新。"
        is Failed -> "检查启动器更新失败：$detail。请稍后重试。"
    }
}

internal object LauncherUpdates {
    private const val API = "https://api.github.com/repos/zhaibingye/VIctory-AISpeede-Launcher/releases"
    val current: LauncherVersion by lazy {
        val version = checkNotNull(javaClass.getResourceAsStream("/$LAUNCHER_VERSION_RESOURCE"))
            .bufferedReader(Charsets.UTF_8).use { it.readText().trim() }
        checkNotNull(LauncherVersion.parse(version)) { "Invalid packaged launcher version" }
    }

    class Candidate(val version: LauncherVersion) {
        val release = Release("v$version", false, assetName(version))
        val url get() = "$LAUNCHER_REPOSITORY/releases/download/v$version/${release.name}"
    }

    private fun assetName(version: LauncherVersion) = "VIctoryLauncher-v$version-windows-x64.zip"

    fun check(parent: Path, currentVersion: LauncherVersion = current,
              open: (URI) -> HttpsURLConnection = DownloadHttp::connect): LauncherUpdateStatus {
        val failures = mutableListOf<String>()
        // Only metadata may fall back. Never change the selected source of the ZIP.
        for (source in listOf(DownloadPriority.GITHUB, DownloadPriority.MIRROR, DownloadPriority.CLOUD)) {
            try {
                if (source == DownloadPriority.CLOUD) {
                    val version = CloudReleaseSource(open).latest()
                    return if (version <= currentVersion) LauncherUpdateStatus.NoUpdate(version, currentVersion)
                    else LauncherUpdateStatus.Available(Candidate(version), parent.toAbsolutePath().normalize())
                }
                return Releases.releaseJson("$API/latest", source == DownloadPriority.MIRROR, open) { meta ->
                    releaseCheck(meta.githubFlag("draft") == false && meta.githubFlag("prerelease") == false) {
                        "没有返回有效的启动器正式版。"
                    }
                    val version = meta.githubText("tag_name")?.takeIf { it.startsWith("v") }?.let { LauncherVersion.parse(it.drop(1)) }
                        ?: throw IOException("无效的启动器版本标签。")
                    if (version <= currentVersion) LauncherUpdateStatus.NoUpdate(version, currentVersion)
                    else {
                        releaseCheck(Releases.uploadedAssets(meta).count { it == assetName(version) } == 1) {
                            "未找到唯一的 Windows x64 便携包。"
                        }
                        LauncherUpdateStatus.Available(Candidate(version), parent.toAbsolutePath().normalize())
                    }
                }
            } catch (e: IOException) {
                DownloadHttp.checkRequest(null)
                failures.add("${source.label} · ${e.message}")
            }
        }
        throw ReleaseSourcesExhausted(failures.joinToString("\n"), null)
    }
}

/** The staged image is temporary. Only the post-exit helper can change live program files. */
internal class LauncherUpdateImage(val update: LauncherUpdates.Candidate) {
    private val stageName = ".vlu-${java.util.UUID.randomUUID()}"
    fun staging(root: Path): Path = root.resolve(stageName)
    lateinit var manifestHash: String
        private set

    fun prepare(w: ReleaseWorkspace, stage: Path, dirs: Set<Path>, files: MutableSet<Path>, hashes: Map<Path, String>): Path {
        val image = stage.resolve("VIctoryLauncher")
        releaseCheck(dirs.none { it.parent == stage && it != image } && files.all { it.startsWith(image) }) {
            "启动器便携包必须只包含 VIctoryLauncher 目录。"
        }
        val jar = image.resolve("app/launcher.jar")
        for (required in listOf(LAUNCHER_EXE, "app/VIctoryLauncher.cfg", "app/launcher.jar", "runtime/lib/modules",
            "runtime/bin/server/jvm.dll", "tools/gpu-probe.exe", "tools/larp-profile.exe", "tools/launch-game.exe", "tools/private-qbit.dll", "tools/qbittorrent.exe")) {
            val path = image.resolve(required)
            releaseCheck(path in files && releaseAttrs(path).size() > 0) { "启动器便携包缺少 $required。" }
        }
        JarFile(jar.toFile()).use { app ->
            val version = app.getJarEntry(LAUNCHER_VERSION_RESOURCE)?.let { entry ->
                app.getInputStream(entry).use { it.readNBytes(64).toString(Charsets.UTF_8).trim() }
            }
            releaseCheck(version == update.version.toString()) { "便携包内的启动器版本与 目标版本不一致。" }
        }
        val manifest = files.sorted().joinToString("\n") { file ->
            val rel = image.relativize(file)
            releaseCheck(if (rel.nameCount == 1) rel.toString() in setOf(LAUNCHER_EXE, "LICENSE", "NOTICE.txt", "PUBLIC-PACKAGE.txt")
                else rel.getName(0).toString() in setOf("app", "runtime", "tools", "third-party-notices")) {
                "启动器包包含非程序文件：$rel"
            }
            "${hashes.getValue(file)} $rel"
        }.toByteArray()
        val plan = image.resolve(UPDATE_MANIFEST)
        java.nio.channels.Channels.newOutputStream(w.writer(plan, create = true)).use { it.write(manifest) }
        files.add(plan)
        manifestHash = releaseHash(manifest)
        return image
    }

    fun transfer(parent: Path, home: Path = stateDir.resolve("launcher-updates"),
                 priority: DownloadPriority = DownloadPriority.MIRROR,
                 open: (URI) -> HttpsURLConnection = DownloadHttp::connect): ManagedTransfer =
        ReleaseTransfer(update.release, parent, home, this, priority, open)
}
