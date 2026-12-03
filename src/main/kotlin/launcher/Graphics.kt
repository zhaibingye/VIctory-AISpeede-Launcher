package launcher

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.Locale
import java.util.concurrent.TimeUnit

/** Snapshot. A repair is never inferred from a missing probe, unknown SM or a vendor name. */
class GpuReport internal constructor(
    internal val tools: Path,
    internal val gpu: RenderGpu?,
    internal val issue: String?,
    internal val files: GraphicsFiles,
) {
    val needsRepair: Boolean get() = gpu?.let { it.physical && it.sm != null && it.sm < 0x66 } == true
    internal val frameGenerationGpu get() = gpu?.takeIf { issue == null && it.physical && it.sm == 0x66 }

    val summary: String get() = buildString {
        val g = gpu
        if (g == null) { append(issue); return@buildString }
        appendLine("默认 D3D12 设备：${g.name}（LUID ${g.luid}）")
        appendLine("功能级别 ≥12_0；Shader Model ${g.smText}；硬件加速 GPU 调度：${g.hagsText}。")
        if (issue != null) appendLine(issue)
        if (needsRepair) appendLine(if(g.driverCandidate()) "当前驱动报告低于 SM 6.6；可尝试安装匹配的官方显示驱动。" else "当前低于 SM 6.6，且型号不在已知的驱动修复候选范围内；不会自动安装驱动。")
        appendLine("DLSS 超分：${g.nvidiaHint(false)}，${files.nvSr.label}；帧生成：${g.nvidiaHint(true)}，${files.nvFg.label}。")
        appendLine("PC FSR 初筛不限显卡厂商。超分：${files.amdSr.label}；帧生成（2 倍）：${files.amdFg.label}。")
        if (files.amdSr.dir == null) appendLine("请核对所选 victory.exe 旁的 fidelityfx 目录，或设置 VICTORY_FIDELITYFX_DIR 绝对路径。")
        append("与翻译器使用相同的默认选卡规则；Windows 应用专属图形设置可能使两个进程选卡不同。" +
            "这是初筛，文件存在不代表可用；最终由翻译器在实际设备上验证签名并调用 Streamline / FidelityFX。")
    }.trimEnd()
}

internal data class RenderGpu(
    val name: String, val luid: String, val pci: String, val flags: Int, val sm: Int?, val hags: String,
) {
    val physical get() = flags and 3 == 0 // DXGI_ADAPTER_FLAG_REMOTE | SOFTWARE
    val smText get() = when (sm) {
        null -> "未知"
        0x66 -> "≥6.6"
        else -> "${sm shr 4}.${sm and 15}"
    }
    val hagsText get() = when (hags) { "on" -> "已开启"; "off" -> "未开启"; else -> "未知" }

    // The upstream play/adapter.rs pre-download heuristic, NOT an SDK feature query.
    // Quadro RTX 5000, for example, is not a GeForce RTX 50-series.
    private enum class Rtx(val frameGenerationMax: Int) { NONE(0), SUPER_RESOLUTION(0), ADA(2), BLACKWELL(6) }

    private val rtx: Rtx = run {
        if (!physical || !pci.startsWith("PCI\\VEN_10DE&")) return@run Rtx.NONE
        val words = name.uppercase(Locale.ROOT).replace(Regex("[^A-Z0-9]+"), " ")
            .trim().split(' ').filter { it != "TM" && it != "R" }
        val i = words.indexOfFirst { it == "RTX" || it.matches(Regex("RTX[0-9].*")) }
        if (i < 0) return@run Rtx.NONE
        if ("BLACKWELL" in words.drop(i + 1)) return@run Rtx.BLACKWELL
        if ("ADA" in words.drop(i + 1)) return@run Rtx.ADA
        if ("QUADRO" in words || "TITAN" in words) return@run Rtx.SUPER_RESOLUTION
        val model = words[i].removePrefix("RTX").ifEmpty { words.getOrNull(i + 1).orEmpty() }
        if (model.matches(Regex("A[0-9]+"))) return@run Rtx.SUPER_RESOLUTION
        if ("GEFORCE" !in words || !model.matches(Regex("[0-9]{4}"))) return@run Rtx.NONE
        when (model.take(2)) {
            "50" -> Rtx.BLACKWELL
            "40" -> Rtx.ADA
            "20", "30" -> Rtx.SUPER_RESOLUTION
            else -> Rtx.NONE
        }
    }

    // A request range for this hardware generation, not a reported driver maximum. Streamline
    // clamps the actual DLSS multiplier; a known-disabled HAGS blocks the launcher choice.
    val maxDlssFrameGeneration get() = if (hags == "off") 0 else rtx.frameGenerationMax
    // Conservative candidates for a driver-based SM 6.6 recovery. A match is not
    // a promise that this driver / Windows build can expose the feature.
    fun driverCandidate(): Boolean {
        val model = name.uppercase(Locale.ROOT)
        return physical && when {
            pci.startsWith("PCI\\VEN_10DE&") -> rtx != Rtx.NONE
            pci.startsWith("PCI\\VEN_1002&") -> Regex("""\bRX\s+[679]\d{3}\b""").containsMatchIn(model)
            pci.startsWith("PCI\\VEN_8086&") -> Regex("""\bARC\b.*\b[AB]\d{3}\b""").containsMatchIn(model)
            else -> false
        }
    }
    fun nvCandidate(fg: Boolean) = if (fg) rtx.frameGenerationMax > 0 else rtx != Rtx.NONE
    fun nvidiaHint(fg: Boolean) = when {
        !nvCandidate(fg) -> "不在上游候选机型中"
        fg && hags == "off" -> "机型候选，GPU 调度未开启"
        else -> "机型候选"
    }
}

internal data class ComponentFiles(val dir: Path?, val missing: List<String>) {
    val label get() = when { dir == null -> "未确认组件目录"; missing.isEmpty() -> "已见组件文件"; else -> "缺少组件文件" }
}
internal data class GraphicsFiles(val nvSr: ComponentFiles, val nvFg: ComponentFiles, val amdSr: ComponentFiles, val amdFg: ComponentFiles)

/** Exit contract shared with repair-display.ps1; stdout is diagnostic text only. */
internal enum class DriverRepairResult(val message: String) {
    INSTALLED("Windows Update 报告驱动安装成功。"),
    REBOOT_REQUIRED("更新已安装，请保存工作并自行重启，然后复检。");

    companion object {
        fun fromExit(code: Int, diagnostic: String?) = when (code) {
            0 -> INSTALLED
            10 -> REBOOT_REQUIRED
            else -> throw IOException("Windows Update 未确认驱动安装成功（退出码 $code）。" +
                (diagnostic?.let { "\n$it" } ?: "\n请在 Windows Update 中查看状态。"))
        }
    }
}

/** Blocking operations: call off the UI thread. detect/review never run an installer or download anything. */
object Graphics {
    private val pci = Regex("""PCI\\VEN_[0-9A-F]{4}&DEV_[0-9A-F]{4}&SUBSYS_[0-9A-F]{8}&REV_[0-9A-F]{2}""")

    private fun runtimeFiles(engine: Path?): GraphicsFiles {
        fun absoluteEnv(key: String): Path? = System.getenv(key)?.takeIf { it.isNotBlank() }?.let {
            runCatching { Path.of(it).takeIf(Path::isAbsolute) }.getOrNull()
        }
        fun dir(key: String, default: () -> Path?): Path? =
            if (System.getenv(key).isNullOrEmpty()) default() else absoluteEnv(key) // don't resolve relative to the UI's CWD
        val nv = dir("VICTORY_STREAMLINE_DIR") { absoluteEnv("LOCALAPPDATA")?.resolve("victory/nvidia-sdk/Streamline/bin/x64") }
        val amd = dir("VICTORY_FIDELITYFX_DIR") { engine?.takeIf { it.isAbsolute }?.parent?.resolve("fidelityfx") }
        fun check(base: Path?, vararg names: String) = ComponentFiles(base, if (base == null) emptyList() else
            names.filterNot { Files.isRegularFile(base.resolve(it)) })
        return GraphicsFiles(
            check(nv, "sl.interposer.dll", "sl.common.dll", "sl.dlss.dll", "nvngx_dlss.dll"),
            check(nv, "sl.interposer.dll", "sl.common.dll", "sl.dlss_g.dll", "sl.reflex.dll", "sl.pcl.dll", "nvngx_dlssg.dll"),
            check(amd, "amd_fidelityfx_loader_dx12.dll", "amd_fidelityfx_upscaler_dx12.dll"),
            check(amd, "amd_fidelityfx_loader_dx12.dll", "amd_fidelityfx_framegeneration_dx12.dll"),
        )
    }

    fun detect(tools: Path, engine: Path? = null): GpuReport {
        val root = tools.toAbsolutePath().normalize()
        val files = runtimeFiles(engine)
        fun failed(message: String) = GpuReport(root, null, message, files)
        if (!System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) return failed("图形预检仅适用于 Windows x64。")
        val probe = root.resolve("gpu-probe.exe")
        if (!Files.isRegularFile(probe)) return failed("未找到 $probe；请修复启动器安装后重新检测。Shader Model 未知。")
        return try {
            val child = ProcessBuilder(probe.toString()).directory(root.toFile()).redirectErrorStream(true).start()
            try {
                child.outputStream.close()
                if (!child.waitFor(15, TimeUnit.SECONDS)) return failed("默认 D3D12 设备检测超时，请检查显示驱动并重新检测。")
                // Protocol is <2 KiB, no unbounded read from a broken helper.
                val output = child.inputStream.use { it.readNBytes(4097) }
                require(output.size <= 4096)
                val fields = output.toString(Charsets.UTF_8).lineSequence().mapNotNull { line ->
                    line.indexOf('=').takeIf { it > 0 }?.let { line.substring(0, it) to line.substring(it + 1) }
                }.toMap()
                require(fields["probe"] == "1")
                if (child.exitValue() != 0 || fields["stage"] != "done") {
                    val stage = fields["stage"].orEmpty()
                    val hr = fields["hr"].orEmpty()
                    if (stage == "device" && hr == "887A0004") return failed("默认适配器无法创建 D3D12 功能级别 12_0 设备；请在 Windows 图形设置选择兼容显卡，或检查官方驱动。无法测得 Shader Model。")
                    return failed("无法确认默认适配器（$stage / 0x$hr），Shader Model 未知；请检查 Windows、显示驱动和图形首选项。")
                }
                val luid = fields.getValue("luid").also { require(it.matches(Regex("[0-9A-F]{16}"))) }
                val flags = fields.getValue("flags").toInt().also { require(it >= 0) }
                val id = fields.getValue("pci") // a non-PCI adapter may have no usable PnP match
                val sm = fields.getValue("sm").let { if (it == "unknown") null else it.toInt(16).also { n -> require(n == 0x51 || n in 0x60..0x66) } }
                val g = RenderGpu(fields.getValue("name").ifBlank { "未命名适配器" }, luid, id, flags, sm, fields.getValue("hags"))
                val issue = when {
                    !g.physical -> "默认设备是软件或远程适配器，请切换到本机硬件 GPU 后重新检测。"
                    sm == null -> "驱动未返回有效 Shader Model（0x${fields["smhr"]}），这不等于低于 6.6；请检查 Windows 和官方驱动后重试。"
                    else -> null
                }
                GpuReport(root, g, issue, files)
            } finally { if (child.isAlive) child.destroyForcibly(); child.inputStream.close() }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt(); failed("图形检测被中断，请重新检测。")
        } catch (e: Exception) { failed("无法读取 GPU 探针结果（${e.message.orEmpty()}）；请修复启动器安装并重新检测。") }
    }

    fun review(report: GpuReport, sr: String, fg: String): String? {
        report.issue?.let { return it }
        val g = report.gpu ?: return "GPU 未知；请重新检测。"
        if (report.needsRepair) return "${g.name} 当前报告 Shader Model ${g.smText}；翻译器需要 6.6，即使关闭超分和帧生成也不例外。可检查匹配的 Windows Update 显示驱动，或切换到支持 SM 6.6 的显卡。"
        val issues = mutableListOf<String>()
        fun feature(mode: String, isFg: Boolean) {
            val kind = if (isFg) "帧生成" else "超分"
            val f = report.files
            when (mode) {
                "default", "auto", "off" -> return // inherited/fallback choices are the translator's decision
                "dlss" -> {
                    val runtime = if (isFg) f.nvFg else f.nvSr
                    when {
                        !g.nvCandidate(isFg) -> issues += "${g.name} 不在翻译器的 DLSS $kind 候选机型中；请选择自动、FSR 或关闭。"
                        isFg && g.hags == "off" -> issues += "DLSS 帧生成需要硬件加速 GPU 调度。请到 Windows 的图形设置中检查该选项，或选择 FSR / 关闭帧生成。"
                        runtime.missing.isNotEmpty() -> issues += "DLSS $kind 在 ${runtime.dir} 缺少 ${runtime.missing.joinToString()}；请点击「安装 DLSS 组件」，或选择自动回退。"
                    }
                }
                "fsr" -> {
                    val runtime = if (isFg) f.amdFg else f.amdSr
                    if (runtime.dir == null) issues += "未确认 FidelityFX 组件位置，请先选择转译器并核对 VICTORY_FIDELITYFX_DIR。"
                    else if (runtime.missing.isNotEmpty()) issues += "PC FSR $kind 在 ${runtime.dir} 缺少 ${runtime.missing.joinToString()}；请恢复与翻译器配套的已签名 FidelityFX 组件，或关闭此功能。"
                }
                else -> issues += "未知的${kind}选项，请重新选择。"
            }
        }
        feature(sr, false); feature(fg, true)
        return issues.takeIf { it.isNotEmpty() }?.joinToString("\n")
    }

    /** Runs in the single driver task, only after the UI obtains consent. */
    internal fun repair(report: GpuReport, stage: (String) -> Unit, log: (String) -> Unit): DriverRepairResult {
        val old = report.gpu
        check(report.needsRepair && old != null && old.driverCandidate()) { "没有已确认的驱动修复候选设备；未启动驱动更新。" }
        stage("重新核对显卡设备")
        val fresh = detect(report.tools)
        val g = fresh.gpu
        check(fresh.needsRepair && g != null && g.luid == old.luid && g.pci == old.pci && pci.matches(g.pci)) {
            "未能再次确认同一块低 SM 的 PCI 显卡；未启动驱动更新。\n${fresh.summary}"
        }
        val script = checkNotNull(javaClass.getResourceAsStream("/graphics/repair-display.ps1")) { "缺少修复资源" }
            .bufferedReader(Charsets.UTF_8).use { it.readText() }
        val ps = Path.of(checkNotNull(System.getenv("SystemRoot")), "System32", "WindowsPowerShell", "v1.0", "powershell.exe")
        require(ps.isAbsolute && Files.isRegularFile(ps)) { "找不到系统 Windows PowerShell" }
        // Unicode in PS 5.1, no temp .ps1, no interpolation of device names, no change to execution policy.
        val encoded = Base64.getEncoder().encodeToString(script.toByteArray(Charsets.UTF_16LE))
        val pb = ProcessBuilder(ps.toString(), "-NoLogo", "-NoProfile", "-NonInteractive", "-EncodedCommand", encoded)
            .directory(ps.parent.toFile()).redirectErrorStream(true)
        pb.environment()["VICTORY_REPAIR_PCI"] = g.pci
        stage("等待 Windows Update；如有提示，请完成授权")
        log("正在检查 Windows Update：${g.name}（${g.pci}）。只处理唯一匹配的较新显示驱动，不自动重启。")
        val child = pb.start()
        var diagnostic: String? = null
        try {
            child.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                child.outputStream.close()
                lines.filter { it.isNotBlank() }.forEach { line -> diagnostic = line.take(1000); log(line) }
            }
        } finally {
            // WUA owns the servicing transaction. Don't release the task on a stream failure
            // until the script has exited; never terminate an ongoing update.
            child.onExit().join()
        }
        return DriverRepairResult.fromExit(child.exitValue(), diagnostic)
    }
}
