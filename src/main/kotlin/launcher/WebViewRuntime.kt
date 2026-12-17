// SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** Evergreen is a Windows shared runtime. Check it separately from the app-local Agility SDK. */
internal object WebViewRuntime {
    const val DOWNLOAD = "https://developer.microsoft.com/microsoft-edge/webview2/"
    private val system get() = Path.of(System.getenv("SystemRoot"), "System32")
    private const val client = "Microsoft\\EdgeUpdate\\Clients\\{F3017226-FE2A-4295-8BDF-00C3A9A7E4C5}"
    private val keys = listOf("HKLM\\SOFTWARE\\WOW6432Node\\$client", "HKCU\\Software\\$client")

    fun present(query: (String) -> String = ::registry): Boolean = keys.any { key ->
        val version = Regex("""(?im)^\s*pv\s+REG_SZ\s+(\d+(?:\.\d+){3})\s*$""").find(query(key))?.groupValues?.get(1)
        version != null && version.any { it in '1'..'9' }
    }

    private fun registry(key: String): String {
        val process = ProcessBuilder(system.resolve("reg.exe").toString(), "query", key, "/v", "pv", "/reg:64")
            .redirectErrorStream(true).start()
        try {
            check(process.waitFor(10, TimeUnit.SECONDS)) { "WebView2 检测超时。" }
            return process.inputStream.bufferedReader().use { it.readText() }
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    fun runVerified(control: TransferControl, signed: Boolean, install: () -> Int, detected: () -> Boolean) {
        require(signed) { "无法验证微软签名，已取消安装。" }
        control.report(TransferMeter("WebView2", "正在安装微软共享运行库"))
        control.beginCommit()
        val code = install()
        check(detected()) { "WebView2 安装后仍未检测到运行库，退出码 $code。" }
    }

    class Install private constructor() : ManagedTransfer {
        companion object {
            fun request(confirm: () -> Boolean) = if (confirm()) Install() else null
        }

        override val keepsPartialProgress = false
        override fun cancel(purge: Boolean, log: (String) -> Unit) = Unit
        override fun run(control: TransferControl, log: (String) -> Unit): Path {
            if (present()) return system
            val temp = Files.createTempDirectory(LocalFiles.directories(dataDir.resolve("Temp")), "webview-")
            val installer = temp.resolve("MicrosoftEdgeWebview2Setup.exe")
            try {
                val offline = LocalFiles.file(OfflineBundles.webView)
                control.report(TransferMeter("WebView2", "准备内置微软离线安装包"))
                Files.newInputStream(offline).use {
                    saveRuntimeFile(it, installer, 512L shl 20, control, expectedSize = Files.size(offline))
                }
                releaseChannel(LocalFiles.file(installer), false).use {
                    val check = """${'$'}s = Get-AuthenticodeSignature -LiteralPath ${'$'}env:VI_WEBVIEW_FILE
                        if (${'$'}s.Status -ne 'Valid' -or ${'$'}s.SignerCertificate.GetNameInfo('SimpleName', ${'$'}false) -ne 'Microsoft Corporation') { exit 1 }"""
                    val builder = ProcessBuilder(system.resolve("WindowsPowerShell/v1.0/powershell.exe").toString(),
                        "-NoProfile", "-NonInteractive", "-Command", check)
                    builder.environment()["VI_WEBVIEW_FILE"] = installer.toString()
                    val verify = builder.redirectErrorStream(true).start()
                    val signed = try {
                        verify.waitFor(60, TimeUnit.SECONDS) && verify.exitValue() == 0
                    } finally {
                        if (verify.isAlive) verify.destroyForcibly()
                    }
                    runVerified(control, signed, {
                        ProcessBuilder(installer.toString(), "/silent", "/install").directory(temp.toFile()).start().waitFor()
                    }, { present() })
                }
                return system
            } catch (e: TransferInterrupted) {
                throw e
            } catch (e: Exception) {
                throw java.io.IOException("${e.message}\n可重试或从微软安装：$DOWNLOAD", e)
            } finally {
                runCatching { removePrivateTree(temp) }.onFailure { log("无法清理 $temp") }
            }
        }
    }
}
