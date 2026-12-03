// Copyright (C) 烨染霜华. SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.TimeUnit

// The capability query must see the same inherited path settings as play. The upstream
// play::prepare discards inherited diagnostic/tuning switches before initializing the GPU.
private val playEnvironment = setOf("VICTORY_CONFIG", "VICTORY_GAME_DIR", "VICTORY_CACHE_DIR", "VICTORY_DATA_DIR",
    "VICTORY_STREAMLINE_DIR", "VICTORY_FIDELITYFX_DIR", "VICTORY_LOG")

internal fun configureUpscalerCheck(environment: MutableMap<String, String>, frameGeneration: Boolean) {
    environment.keys.removeIf { key ->
        val canonical = key.uppercase(Locale.ROOT)
        canonical.startsWith("VICTORY_") && canonical !in playEnvironment
    }
    if (!frameGeneration) environment["VICTORY_STREAMLINE_PRESENT"] = "1" // upstream's SR-only query
}

/** Query the selected translator, not another version's idea of its config or SDK support.
 * No shell, synthetic frames or game files. Called only by an explicit user action. */
internal object Translator {
    private fun query(exe: Path, command: String, configure: (MutableMap<String, String>) -> Unit = {}): String {
        require(executable(exe, ENGINE))
        Files.createDirectories(stateDir)
        val report = Files.createTempFile(stateDir, "query-", ".txt")
        try {
            val builder = ProcessBuilder(exe.toString(), command).directory(exe.parent.toFile())
                .redirectErrorStream(true).redirectOutput(report.toFile())
            configure(builder.environment())
            val child = builder.start()
            try {
                child.outputStream.close()
                check(child.waitFor(25, TimeUnit.SECONDS)) { "转译器 $command 查询超时。" }
                val text = Files.newInputStream(report).use { stream -> stream.readNBytes(256 * 1024).toString(Charsets.UTF_8) }
                check(child.exitValue() == 0) { "转译器 $command 查询失败：\n${text.takeLast(1000)}" }
                return text
            } finally { if(child.isAlive) { child.destroyForcibly(); child.waitFor(3, TimeUnit.SECONDS) } }
        } finally { Files.deleteIfExists(report) }
    }
    fun checkDlss(exe: Path, sr: Boolean, fg: Boolean, log: (String) -> Unit) {
        if (!sr && !fg) return
        log("正在通过转译器查询 Streamline 实际支持的功能……")
        val text = query(exe, "upscaler-check") { configureUpscalerCheck(it, fg) }
        log(text.trim().takeLast(1200))
        val caps = Regex("显卡对 DLSS 的支持：(支持|不支持)；对帧生成的支持：(不支持|支持|未请求)").find(text)
        check(caps != null && (!sr || caps.groupValues[1]=="支持") && (!fg || caps.groupValues[2]=="支持")) {
            "当前转译器未确认所选 DLSS 功能。请核对组件和驱动，或改选自动 / FSR。\n${text.trim().takeLast(800)}"
        }
    }
    fun saves(exe: Path?): Path {
        val fallback = configuredFolder("VICTORY_DATA_DIR", local.resolve("victory/data"), exe)
        val root = if (executable(exe, ENGINE) && (System.getenv("VICTORY_CONFIG").orEmpty().isNotEmpty() || Files.isRegularFile(exe!!.parent.resolve("victory.toml")))) {
            val value = Regex("(?m)^data_dir\\s*:\\s*(.+)$").find(query(exe!!, "config"))?.groupValues?.get(1)?.trim()
            exe.parent.resolve(requireNotNull(pathFrom(value)) { "所选转译器没有返回 data_dir。" }).normalize()
        } else fallback
        // Current supported title; open the root instead when importing a fresh setup.
        return root.resolve("7952987A/storage").takeIf { Files.isDirectory(it) } ?: root
    }
}
