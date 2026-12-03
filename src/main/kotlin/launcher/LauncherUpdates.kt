// Copyright (C) 烨染霜华. SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.io.IOException
import java.net.URI
import java.nio.channels.Channels
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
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
    data class NoUpdate(val latest: LauncherVersion, val running: LauncherVersion, val fromCloud: Boolean = false) : LauncherUpdateStatus
    data class Available(val candidate: LauncherUpdates.Candidate, val target: Path) : LauncherUpdateStatus
    data class DestinationOccupied(val target: Path) : LauncherUpdateStatus
    data class Installed(val version: LauncherVersion, val exe: Path) : LauncherUpdateStatus
    data class Failed(val detail: String) : LauncherUpdateStatus

    val message: String get() = when (this) {
        Idle -> "可手动检查 GitHub 上的启动器正式版。"
        Checking -> "正在检查启动器的 GitHub Releases……"
        is NoUpdate -> when {
            fromCloud -> "备用网盘未发现比当前版本更新的启动器（网盘最新版 v$latest）。"
            latest == running -> "当前已是最新正式版 v$latest。"
            else -> "GitHub 最新正式版为 v$latest；当前版本更高，不会降级。"
        }
        is Available -> "发现新版 v${candidate.version}。校验值来源：${candidate.checksumSource}。是否下载安装，由你决定。"
        is DestinationOccupied -> "更新目标已存在或无法访问，不会覆盖。请检查：\n$target"
        is Installed -> "启动器 v$version 已安装。退出旧版后可打开新版。"
        is Failed -> "检查启动器更新失败：$detail。请稍后重试。"
    }
}

internal object LauncherUpdates {
    private const val API = "https://api.github.com/repos/zhaibingye/VIctory-AISpeede-Launcher/releases/latest"
    val current: LauncherVersion by lazy {
        val version = checkNotNull(javaClass.getResourceAsStream("/$LAUNCHER_VERSION_RESOURCE"))
            .bufferedReader(Charsets.UTF_8).use { it.readText().trim() }
        checkNotNull(LauncherVersion.parse(version)) { "Invalid packaged launcher version" }
    }

    class Candidate(val version: LauncherVersion, val digest: String?, val proxyChecksum: Boolean) {
        val fromCloud get() = digest == null
        val checksumSource get() = when {
            fromCloud -> "$CLOUD_SOURCE_LABEL（不查 SHA-256）"
            proxyChecksum -> "gh-proxy.com"
            else -> "GitHub 官方"
        }
        val folder get() = "VIctoryLauncher-v$version"
        val release get() = Release("v$version", false, assetName(version))
        val url get() = assetUrl(version, release.name)
        fun target(parent: Path): Path = parent.toAbsolutePath().normalize().resolve(folder)
    }

    private data class Latest(val version: LauncherVersion, val proof: ReleaseProof?, val proxy: Boolean)
    private fun assetName(version: LauncherVersion) = "VIctoryLauncher-v$version-windows-x64.zip"
    private fun assetUrl(version: LauncherVersion, file: String) = "$LAUNCHER_REPOSITORY/releases/download/v$version/$file"

    fun check(parent: Path, currentVersion: LauncherVersion = current, cloud: CloudReleaseSource? = null,
              open: (URI) -> HttpsURLConnection = Releases::connect): LauncherUpdateStatus = try {
        checkGitHub(parent, currentVersion, open)
    } catch (e: IOException) {
        if (cloud == null) throw e
        cloudFallback(e) {
            val version = cloud.latest(CloudPackage.LAUNCHER).version
            if (version <= currentVersion) LauncherUpdateStatus.NoUpdate(version, currentVersion, fromCloud = true)
            else offer(parent, Candidate(version, null, false))
        }
    }

    private fun checkGitHub(parent: Path, currentVersion: LauncherVersion,
                            open: (URI) -> HttpsURLConnection): LauncherUpdateStatus {
        val latest = Releases.attempts("获取启动器版本", {}, rounds = 1) { proxy, _ ->
            Releases.releaseJson(API, proxy, open) { meta ->
                releaseCheck(meta.githubFlag("draft") == false && meta.githubFlag("prerelease") == false) {
                    "没有返回有效的启动器正式版。"
                }
                val version = meta.githubText("tag_name")?.takeIf { it.startsWith("v") }?.let { LauncherVersion.parse(it.drop(1)) }
                    ?: throw IOException("无效的启动器版本标签。")
                if (version <= currentVersion) Latest(version, null, proxy)
                else {
                    val assets = Releases.uploadedAssets(meta)
                    val asset = assets.singleOrNull { it.name == assetName(version) }
                        ?: throw IOException("新版缺少完整 Windows x64 便携包。")
                    Latest(version, Releases.releaseProof(assets, asset), proxy)
                }
            }
        }
        val version = latest.version
        val proof = latest.proof ?: return LauncherUpdateStatus.NoUpdate(version, currentVersion)
        val name = assetName(version)
        val candidate = if (!latest.proxy && proof.digest != null) Candidate(version, proof.digest, false)
        else Releases.attempts("获取启动器校验值", {}, rounds = 1) { proxy, _ ->
            // Proxy metadata never constrains a direct official checksum. Conversely, a known
            // official manifest hash stays binding when the manifest is fetched via the proxy.
            val manifest = if (proxy || !latest.proxy) proof else null
            val listedDigest = proof.digest.takeIf { proxy && latest.proxy }
            val digest = listedDigest ?: Releases.readChecksum(name, manifest, proxy, open) { assetUrl(version, it) }
            Candidate(version, digest, proxy && (latest.proxy || proof.sumsDigest == null))
        }
        return offer(parent, candidate)
    }

    private fun offer(parent: Path, candidate: Candidate): LauncherUpdateStatus {
        val target = candidate.target(parent)
        // A directory is not proof of an installed package. Never offer to adopt or replace it.
        return if (Files.notExists(target, NOFOLLOW_LINKS)) LauncherUpdateStatus.Available(candidate, target)
        else LauncherUpdateStatus.DestinationOccupied(target)
    }
}

/** File preparation happens within the verified package's staging generation, not inside the running app. */
internal class LauncherUpdateImage(val update: LauncherUpdates.Candidate, private val settings: ByteArray) {
    fun prepare(w: ReleaseWorkspace, stage: Path, dirs: Set<Path>, files: MutableSet<Path>): Path {
        val image = stage.resolve("VIctoryLauncher")
        releaseCheck(dirs.none { it.parent == stage && it != image } && files.all { it.startsWith(image) }) {
            "启动器便携包必须只包含 VIctoryLauncher 目录。"
        }
        val jar = image.resolve("app/launcher.jar")
        for (required in listOf(LAUNCHER_EXE, "app/VIctoryLauncher.cfg", "app/launcher.jar", "runtime/lib/modules",
            "runtime/bin/server/jvm.dll", "tools/gpu-probe.exe", "tools/launch-game.exe", "tools/private-qbit.dll", "tools/qbittorrent.exe")) {
            val path = image.resolve(required)
            releaseCheck(path in files && releaseAttrs(path).size() > 0) { "启动器便携包缺少 $required。" }
        }
        JarFile(jar.toFile()).use { app ->
            val version = app.getJarEntry(LAUNCHER_VERSION_RESOURCE)?.let { entry ->
                app.getInputStream(entry).use { it.readNBytes(64).toString(Charsets.UTF_8).trim() }
            }
            releaseCheck(version == update.version.toString()) { "便携包内的启动器版本与 GitHub 标签不一致。" }
        }
        val preferences = image.resolve("launcher.properties")
        releaseCheck(preferences !in files && preferences !in dirs) { "启动器便携包不可包含预置用户配置。" }
        Channels.newOutputStream(w.writer(preferences, create = true)).use { it.write(settings) }
        files.add(preferences)
        return image
    }

    fun transfer(parent: Path, home: Path = stateDir.resolve("launcher-updates"), cloud: CloudReleaseSource? = null,
                 open: (URI) -> HttpsURLConnection = Releases::connect): ManagedTransfer =
        ReleaseTransfer(update.release, parent, home, this, cloud, open)
}
