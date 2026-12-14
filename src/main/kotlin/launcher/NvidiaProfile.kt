// SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** Strict, versioned replies. A failed read must never look like an unset driver setting. */
internal object NvidiaProfile : HeapDriver {
    private const val maxReply = 512 * 1024

    override fun inventory() = parseInventory(run("gpu-probe.exe", "--larp-gpus"))
    override fun inspect(exe: Path) = parseProfile(run("larp-profile.exe", "--inspect", exe.toString()))
    override fun apply(exe: Path, targetMiB: Int, stamp: String) {
        run("larp-profile.exe", "--apply", exe.toString(), targetMiB.toString(), stamp)
    }

    internal fun parseInventory(output: String): HeapInventory {
        val rows = output.trimEnd('\r', '\n').lines()
        check(rows.first() == "larp-gpus=1") { "显卡检测工具不匹配" }
        val cards = mutableListOf<HeapGpu>()
        var ambiguous = false
        for (row in rows.drop(1)) {
            val parts = row.split('\t')
            check(parts.size == 6 && parts[0].matches(Regex("[0-9A-F]{4}")) &&
                parts[1].matches(Regex("[0-9A-F]{16}"))) { "显卡信息不完整" }
            if (parts[0] == "10DE") {
                val slot = if (parts[2] == "-") "LUID ${parts[1]}" else "PCI ${parts[2]}"
                cards += HeapGpu(parts[5].ifBlank { "NVIDIA" }, slot, parts[3].toLongOrNull() ?: 0)
            } else if (parts[4] != "uma") ambiguous = true
        }
        return HeapInventory(cards, ambiguous)
    }

    internal fun parseProfile(output: String): HeapProfile {
        val rows = output.trimEnd('\r', '\n').lines()
        check(rows.size >= 4 && rows.first() == "profile=1" && rows.last() == "end" &&
            rows[1].startsWith("bytes=") && rows[2].matches(Regex("stamp=[0-9a-f]{64}"))) { "驱动配置响应不完整" }
        val value = rows[1].removePrefix("bytes=")
        val bytes = if (value == "default") null else value.toUIntOrNull()?.toLong() ?: error("无法读取 Shader Heap")
        val shared = rows.subList(3, rows.lastIndex).map { row ->
            check(row.startsWith("other=") && row.drop(6).isNotBlank()) { "无法确认共享程序" }
            row.drop(6)
        }
        return HeapProfile(bytes, rows[2].removePrefix("stamp="), shared)
    }

    internal fun checkResult(code: Int, output: String) {
        when (code) {
            0 -> return
            2 -> error("未获得管理员授权")
            3 -> error("等待授权期间驱动配置已改变，已跳过写入")
            4 -> error("无法确认 larp.exe 独立的应用配置或完整关联列表")
            else -> {
                val status = Regex("status=(-?[0-9]+)").find(output)?.groupValues?.get(1)
                error("驱动操作失败，代码 ${status ?: code}")
            }
        }
    }

    private fun run(tool: String, mode: String, vararg args: String): String {
        val process = ProcessBuilder(toolsDir.resolve(tool).toString(), mode, *args)
            .redirectError(ProcessBuilder.Redirect.DISCARD).start()
        try {
            // Drain while running: lists of associated programs can exceed the Windows pipe buffer.
            val reply = CompletableFuture.supplyAsync {
                process.inputStream.use { it.readNBytes(maxReply + 1) }
            }
            // Do not abandon the broker while its elevated child could still save settings.
            if (mode == "--apply") process.waitFor()
            else check(process.waitFor(12, TimeUnit.SECONDS)) { "读取显卡或驱动配置超时" }
            val bytes = reply.get(2, TimeUnit.SECONDS)
            check(bytes.size <= maxReply) { "驱动配置响应过长" }
            val output = bytes.decodeToString(throwOnInvalidSequence = true)
            checkResult(process.exitValue(), output)
            return output
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }
}
