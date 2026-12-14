// SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.nio.file.Path

internal data class HeapGpu(val name: String, val slot: String, val vramMiB: Long) {
    val targetMiB: Int? get() = when {
        vramMiB <= 0 -> null
        vramMiB < 11000 -> 1024
        else -> 2048
    }
    val label get() = "$name · $slot"
    val detail get() = targetMiB?.let { "专用显存 $vramMiB MiB · Shader Heap $it MiB" }
        ?: "无法读取专用显存，选中后跳过本次调整"
}

internal data class HeapInventory(val cards: List<HeapGpu>, val otherDiscrete: Boolean)

internal data class HeapProfile(val bytes: Long?, val stamp: String, val otherPrograms: List<String>) {
    val description get() = when {
        bytes == null -> "驱动默认值"
        bytes % (1L shl 20) == 0L -> "${bytes shr 20} MiB"
        else -> "$bytes 字节"
    }

    fun impact(gpu: HeapGpu) = """
        |${gpu.label}
        |Shader Heap 将从 $description 调整为 ${gpu.targetMiB} MiB。
        |所有共用此 NVIDIA 配置的 larp.exe 版本和下列程序都会受到影响，退出后仍然生效。
        |
        |${otherPrograms.joinToString("\n") { "• $it" }}
        |
        |取消将跳过本次修改，继续启动游戏。
    """.trimMargin()
}

internal interface HeapDriver {
    fun inventory(): HeapInventory
    fun inspect(exe: Path): HeapProfile
    fun apply(exe: Path, targetMiB: Int, stamp: String)
}

/** One pass per launch. Never infer hardware from the download suggestion. */
internal class ShaderHeap(
    private val driver: HeapDriver,
    private val select: (List<HeapGpu>) -> HeapGpu?,
    private val confirm: (String) -> Boolean,
    private val report: (String) -> Unit,
    private val detached: () -> Boolean
) {
    fun prepare(engine: LocalEngine) {
        if (engine.build != EngineBuild(LarpAdapter, "NVIDIA") || detached()) return
        report("正在检查 NVIDIA 专用显存和 Shader Heap…")
        val result = try {
            adjust(engine.exe) ?: return
        } catch (e: Exception) {
            "Shader Heap 未确认生效（${e.message ?: "检查失败"}）"
        }
        if (!detached()) report("$result。继续启动游戏。")
    }

    private fun adjust(exe: Path): String? {
        val inventory = driver.inventory()
        val cards = inventory.cards
        if (cards.isEmpty()) return "未检测到 NVIDIA 显卡，跳过 Shader Heap 调整"
        if (cards.none { it.targetMiB != null }) return "无法读取专用显存，跳过 Shader Heap 调整"
        if (detached()) return null
        val gpu = if (cards.size == 1 && !inventory.otherDiscrete) cards.single()
            else select(cards) ?: return "已跳过本次 Shader Heap 调整"
        val target = gpu.targetMiB ?: return "无法读取专用显存，跳过 Shader Heap 调整"
        if (detached()) return null
        val profile = driver.inspect(exe)
        val bytes = target.toLong() shl 20
        if (profile.bytes == bytes) return "Shader Heap 已为 $target MiB，无需修改"
        if (detached()) return null
        if (profile.otherPrograms.isNotEmpty() && !confirm(profile.impact(gpu))) {
            return "已保留共享配置，跳过本次 Shader Heap 调整"
        }
        if (detached()) return null
        report("${gpu.name} · Shader Heap ${profile.description} → $target MiB。请留意 Windows 管理员授权。")
        driver.apply(exe, target, profile.stamp)
        // Open a new session as the launch user. A successful save alone is insufficient.
        val actual = driver.inspect(exe)
        return if (actual.bytes == bytes) "Shader Heap 已调整并核实为 $target MiB"
            else "Shader Heap 未生效，目标 $target MiB，读回 ${actual.description}"
    }
}
