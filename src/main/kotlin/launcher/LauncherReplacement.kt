// SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.nio.file.Files
import java.nio.file.Path

internal const val UPDATE_MANIFEST = ".update-files"

/** Windows locks the running EXE, JVM and JARs. Hand off only after the transfer gate drains;
 * use the OS PowerShell, not the new EXE or a script supplied by the downloaded image. */
internal object LauncherReplacement {
    fun start(ready: LauncherUpdateStatus.Ready) {
        val stage = ready.staged.parent
        check(stage.parent == installDir && stage.fileName.toString().startsWith(".vlu-"))
        check(ready.version > LauncherUpdates.current)
        check(System.getProperty("jpackage.app-path")?.let { Path.of(it) } == installDir.resolve(LAUNCHER_EXE)) {
            "请从便携版 $LAUNCHER_EXE 运行更新。"
        }
        releaseDirs(stage)
        val system = Path.of(checkNotNull(System.getenv("SystemRoot")))
        val shell = system.resolve("System32/WindowsPowerShell/v1.0/powershell.exe")
        val plan = stage.resolve(UPDATE_MANIFEST)
        check(releaseAttrs(plan).isRegularFile && releaseHash(Files.readAllBytes(plan)) == ready.manifestHash)
        val process = command(shell, stage, ready.manifestHash, dataDir.resolve("State"), ProcessHandle.current().pid())
        process.directory(installDir.toFile()).redirectErrorStream(true)
            .redirectOutput(stateDir.resolve("launcher-update.log").toFile()).start()
    }

    /** A declined restart does not leave an untracked copy of the entire portable bundle behind.
     * Clean only this session's manifest and unchanged payloads, never walk an unknown directory. */
    fun discard(ready: LauncherUpdateStatus.Ready, root: Path = installDir) {
        val stage = ready.staged.parent
        check(stage.parent == root && stage.fileName.toString().startsWith(".vlu-"))
        releaseDirs(stage)
        val plan = stage.resolve(UPDATE_MANIFEST)
        check(releaseAttrs(plan).isRegularFile)
        val data = Files.readAllBytes(plan)
        check(releaseHash(data) == ready.manifestHash)
        val dirs = mutableSetOf<Path>()
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val buffer = java.nio.ByteBuffer.allocate(256 * 1024)
        for (line in data.toString(Charsets.UTF_8).lineSequence()) {
            val file = stage.resolve(TorrentFiles.relative(line.substring(65)))
            releaseDirs(file.parent)
            check(releaseAttrs(file).isRegularFile)
            releaseChannel(file, write = false).use { input ->
                while (input.read(buffer) >= 0) {
                    buffer.flip(); digest.update(buffer); buffer.clear()
                }
            }
            check(java.util.HexFormat.of().formatHex(digest.digest()) == line.take(64))
            Files.delete(file)
            var dir = file.parent
            while (dir != stage && dirs.add(dir)) dir = dir.parent
        }
        dirs.sortedByDescending { it.nameCount }.forEach(Files::delete)
        Files.delete(plan)
        Files.delete(stage)
    }

    internal fun command(shell: Path, stage: Path, hash: String, state: Path, parentPid: Long): ProcessBuilder {
        val script = checkNotNull(javaClass.getResourceAsStream("/apply-update.ps1")).bufferedReader().use { it.readText() }
        return ProcessBuilder(shell.toString(), "-NoLogo", "-NoProfile", "-NonInteractive", "-Command", script).apply {
            environment().apply {
                put("VLU_STAGE", stage.toString())
                put("VLU_HASH", hash)
                put("VLU_LOCK", state.resolve("launcher-instance.lock").toString())
                put("VLU_PARENT", parentPid.toString())
            }
        }
    }
}
