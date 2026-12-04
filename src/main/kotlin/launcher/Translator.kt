// Copyright (C) 烨染霜华. SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit

// The capability query must see the same inherited path settings as play. The upstream
// play::prepare discards inherited diagnostic/tuning switches before initializing the GPU.
private val playEnvironment = setOf("VICTORY_CONFIG", "VICTORY_GAME_DIR", "VICTORY_CACHE_DIR", "VICTORY_DATA_DIR",
    "VICTORY_STREAMLINE_DIR", "VICTORY_FIDELITYFX_DIR", "VICTORY_LOG")

internal fun keepPlayEnvironment(environment: MutableMap<String, String>) {
    environment.keys.removeIf { key ->
        val canonical = key.uppercase(Locale.ROOT)
        canonical.startsWith("VICTORY_") && canonical !in playEnvironment
    }
}

internal fun configureUpscalerCheck(environment: MutableMap<String, String>, frameGeneration: Boolean) {
    keepPlayEnvironment(environment)
    if (!frameGeneration) environment["VICTORY_STREAMLINE_PRESENT"] = "1" // upstream's SR-only query
}

/** Drain while the child runs without waiting for EOF from a descendant with an inherited handle. */
private fun drainTranslatorPipe(child: Process, waitNanos: () -> Long, receive: (ByteArray, Int) -> Unit) {
    child.outputStream.close()
    val buffer = ByteArray(8192)
    child.inputStream.use { pipe ->
        while (true) {
            val exited = !child.isAlive // observe exit before checking for the last buffered bytes
            val available = minOf(pipe.available(), buffer.size)
            if (exited && available == 0) break
            val wait = waitNanos()
            if (available == 0) child.waitFor(wait, TimeUnit.NANOSECONDS)
            else {
                val n = pipe.read(buffer, 0, available)
                if (n > 0) receive(buffer, n)
            }
        }
    }
}

internal fun translatorQueryOutput(builder: ProcessBuilder, command: String, timeoutMillis: Long = 25_000): String {
    val timeout = TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
    val started = System.nanoTime()
    val child = builder.redirectErrorStream(true).start()
    try {
        val out = ByteArrayOutputStream()
        drainTranslatorPipe(child, {
            val left = timeout - (System.nanoTime() - started)
            check(left > 0) { "转译器 $command 查询超时。" }
            minOf(left, TimeUnit.MILLISECONDS.toNanos(20))
        }) { buffer, n ->
            // Continue draining even after the capture limit so a full pipe cannot stall exit.
            out.write(buffer, 0, minOf(n, 256 * 1024 - out.size()))
        }
        val text = out.toString(Charsets.UTF_8)
        check(child.exitValue() == 0) { "转译器 $command 查询失败：\n${text.takeLast(1000)}" }
        return text
    } finally {
        if (child.isAlive) {
            child.destroyForcibly()
            try { child.waitFor(3, TimeUnit.SECONDS) }
            catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        }
    }
}

/** Unlike capability queries, a shader scan may take minutes. Stream bounded lines and cancel
 * only this process, holding the launcher handoff until it has actually exited. */
internal fun runShaderProcess(builder: ProcessBuilder, cancelled: () -> Boolean, log: (String) -> Unit) {
    fun checkpoint() { if (cancelled()) throw CancellationException("已取消着色器预编译") }
    checkpoint()
    val child = builder.redirectErrorStream(true).start()
    try {
        val line = ByteArrayOutputStream()
        val tail = StringBuilder()
        fun emitLine() {
            val text = line.toString(Charsets.UTF_8).trimEnd('\r')
            line.reset()
            if (text.isBlank()) return
            log(text)
            tail.appendLine(text)
            if (tail.length > 4096) tail.delete(0, tail.length - 4096)
        }
        drainTranslatorPipe(child, {
            checkpoint()
            TimeUnit.MILLISECONDS.toNanos(50)
        }) { bytes, n ->
            for (i in 0 until n) {
                if (bytes[i] == 10.toByte()) emitLine()
                else if (line.size() < 4096) line.write(bytes[i].toInt())
            }
        }
        emitLine()
        checkpoint()
        check(child.exitValue() == 0) {
            "shaders 命令退出（代码 ${child.exitValue()}）。请核对转译器版本与游戏目录，也可用「启动游戏」跳过预编译。\n$tail"
        }
    } finally {
        if (child.isAlive) {
            child.destroyForcibly()
            child.onExit().join()
        }
    }
}

/** Use the selected translator directly, without passing any arguments through a shell. */
internal object Translator {
    private fun query(exe: Path, command: String, configure: (MutableMap<String, String>) -> Unit = {}): String {
        require(executable(exe, ENGINE))
        val builder = ProcessBuilder(exe.toString(), command).directory(exe.parent.toFile())
        configure(builder.environment())
        return translatorQueryOutput(builder, command)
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
    fun precompileShaders(exe: Path, args: List<String>, cancelled: () -> Boolean, log: (String) -> Unit) {
        require(executable(exe, ENGINE)) { "找不到预编译使用的转译器：$exe" }
        require(args.size == 2 && args.first() == "shaders")
        val folder = Path.of(args[1])
        check(folder.isAbsolute && Files.isDirectory(folder)) { "找不到游戏目录：$folder" }
        val realFolder = folder.toRealPath()
        check(realFolder != realFolder.root) { "着色器预编译不会扫描整个磁盘，请选择独立的游戏目录。" }
        // Same working directory and path overrides as play; don't inherit translator diagnostic switches.
        val builder = ProcessBuilder(listOf(exe.toString()) + args).directory(exe.parent.toFile())
        keepPlayEnvironment(builder.environment())
        runShaderProcess(builder, cancelled, log)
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
