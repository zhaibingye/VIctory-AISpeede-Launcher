// SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.util.concurrent.TimeUnit

/** A download suggestion only. This does not change the GPU used by the game. */
internal data class LarpGpu(val variant: String, val name: String?) {
    companion object {
        val fallback = LarpGpu("NVIDIA", null)

        // The helper returns hardware adapters in Windows high-performance order.
        fun parse(output: String): LarpGpu {
            val lines = output.lineSequence().iterator()
            if (lines.next() != "adapters=1") return fallback
            for (line in lines) {
                val name = line.substringAfter('\t', "").trim()
                if (name.isBlank() || name.any(Char::isISOControl)) continue
                val variant = when (line.substringBefore('\t')) {
                    "10DE" -> "NVIDIA"
                    "1002" -> "AMD"
                    "8086" -> "Intel Arc"
                    else -> continue
                }
                return LarpGpu(variant, name)
            }
            return fallback
        }

        fun detect(start: () -> Process = {
            ProcessBuilder(toolsDir.resolve("gpu-probe.exe").toString(), "--adapters")
                .redirectError(ProcessBuilder.Redirect.DISCARD).start()
        }): LarpGpu = try {
            val process = start()
            try {
                if (!process.waitFor(3, TimeUnit.SECONDS) || process.exitValue() != 0) fallback
                else process.inputStream.use { parse(it.readNBytes(4096).toString(Charsets.UTF_8)) }
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            fallback
        } catch (_: Exception) {
            fallback
        }
    }
}

/** One launcher session. null GPU means detection is still pending, not a default choice. */
internal data class LarpSelection(val gpu: LarpGpu? = null, val manual: Release? = null) {
    val pending get() = gpu == null && manual == null
    private val build get() = manual?.build ?: gpu?.let { EngineBuild(LarpAdapter, it.variant) }

    // Releases.history and localEngines already return newest first. A withdrawn
    // manual choice should prompt for a new selection, never substitute another ZIP.
    fun download(versions: List<Release>): Release? {
        val target = build ?: return null
        return versions.firstOrNull { it.build == target && !it.prerelease && (manual == null || it.key == manual.key) }
    }

    fun local(versions: List<LocalEngine>): LocalEngine? {
        val target = build ?: return null
        return versions.firstOrNull { !it.changed && it.build == target && (manual == null || it.tag == manual.tag) }
    }

    val description get() = when {
        gpu == null -> "正在识别显卡…"
        gpu.name == null -> "默认 NVIDIA · 可手动选择其他显卡包"
        else -> "显卡识别：${gpu.name}"
    }
    val badge get() = when {
        manual != null -> "手动选择"
        gpu?.name != null -> "推荐"
        else -> "默认"
    }
    val missingMessage get() = if (manual != null) "未找到手选版本，请重新选择。"
        else "暂无 ${gpu?.variant} 完整包，请手动选择版本。"
}

internal fun larpIntelHint(build: EngineBuild?, tag: String?): String? {
    if (build != EngineBuild(LarpAdapter, "Intel Arc")) return null
    return if (tag == "v1.3.1") "v1.3.1 的 Intel 版面向 Arc B 系列，Arc A 系列无法启动。"
        else "Intel 版的适用型号请以该版本的官方说明为准。"
}
