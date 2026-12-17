// SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.nio.file.Path

internal class Play(val adapter: TranslatorAdapter, val exe: Path, val game: Path, val entry: Choice, val store: ProgressStore) {
    @Volatile var detach = false
    @Volatile var skipCache = false
}

/** Worker-side handoff. The UI owns confirmation and presentation, not the native process. */
internal object EngineHandoff {
    fun run(p: Play, cache: EngineCache, confirm: (String) -> Boolean, log: (String) -> Unit,
            shaderHeap: ShaderHeap, progress: (CacheProgress?) -> Unit, notifySync: (Path) -> Unit, timeout: (String) -> Unit) {
        val plan = GameLock.use(dataDir) {
            val selected = planLaunch(p.adapter, p.exe, p.game, p.entry, confirmChange = confirm)
            if (p.adapter == VodkaAdapter) {
                check(EngineComponent.D3D12.status(selected.engine.folder) == RuntimeStatus.INSTALLED) {
                    "D3D12 运行库缺失或不完整，请重新检查。"
                }
            }
            if (p.detach) return@use selected
            try {
                cache.prepare(selected, progress = progress, skip = { p.detach || p.skipCache }, log = log)
            } finally {
                progress(null)
            }
            if (p.detach) return@use selected
            p.store.bind(selected, confirm)
            shaderHeap.prepare(selected.engine)
            if (p.adapter == VodkaAdapter) {
                VodkaConfig.sync(selected.engine.folder, p.game)?.let(notifySync)
            }
            selected
        }
        if (!p.detach) runEngine(plan, p, log, timeout)
    }

    private fun runEngine(plan: RuntimePlan, play: Play, log: (String) -> Unit, timeout: (String) -> Unit) {
        val builder = ProcessBuilder(toolsDir.resolve("launch-game.exe").toString(), plan.engine.exe.toString(),
            plan.entry, dataDir.resolve("game.lock").toString(), play.store.id, plan.engine.saveOrigin).redirectErrorStream(true)
        val temp = LocalFiles.directories(dataDir.resolve("Temp"))
        builder.environment().putAll(mapOf("TMP" to temp.toString(), "TEMP" to temp.toString()))
        plan.configure(builder.environment())
        val process = builder.start()
        // Closing the pipe detaches the UI. The native guard keeps the exclusive save lease.
        val output = StringBuilder()
        process.inputStream.bufferedReader().use { pipe ->
            while (!play.detach) {
                if (!pipe.ready() && process.isAlive) {
                    Thread.sleep(100)
                    continue
                }
                val line = pipe.readLine() ?: break
                log(line)
                if (line == "READY") return
                if (line == "TIMEOUT") {
                    timeout(if (play.adapter == VodkaAdapter) "尚未确认 VODKA 主窗口。请检查 WebView2，退出官方界面后重试。"
                        else "尚未确认游戏窗口。请查看官方控制台，关闭游戏及脚本窗口后可重试。")
                }
                output.appendLine(line)
            }
        }
        if (!play.detach) error("未确认 ${play.adapter.title} 窗口，请检查运行库和日志：${plan.logs}\n$output")
    }
}
