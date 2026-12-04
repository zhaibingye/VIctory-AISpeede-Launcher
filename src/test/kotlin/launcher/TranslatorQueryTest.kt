// SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Inert local process with UTF-8 output; no GPU, game, network, or real translator. */
class TranslatorQueryTest {
    private fun <T> withChild(mode: String, test: (ProcessBuilder) -> T): T {
        val root = Files.createTempDirectory("中文 查询-")
        try {
            val source = root.resolve("模拟转译器.java")
            Files.writeString(source, """
                import java.nio.file.Path;
                import static java.nio.charset.StandardCharsets.UTF_8;

                class Report {
                    public static void main(String[] args) throws Exception {
                        switch (args[0]) {
                            case "large" -> {
                                System.out.write((Path.of("").toAbsolutePath() + "\n").getBytes(UTF_8));
                                System.err.write("模拟显卡能力\n".getBytes(UTF_8));
                                System.out.write("x".repeat(400_000).getBytes(UTF_8));
                            }
                            case "error" -> {
                                System.err.write("缺少测试组件\n".getBytes(UTF_8));
                                System.exit(7);
                            }
                            case "shaders" -> {
                                System.out.write("写入着色器缓存\n".getBytes(UTF_8));
                                System.err.write("模拟预编译报告\n".getBytes(UTF_8));
                            }
                            case "compile-wait" -> {
                                System.out.println(ProcessHandle.current().pid());
                                Thread.sleep(60_000);
                            }
                            case "timeout" -> Thread.sleep(60_000);
                        }
                    }
                }
            """.trimIndent(), Charsets.UTF_8)
            val java = Path.of(System.getProperty("java.home"), "bin", "java.exe")
            val builder = ProcessBuilder(java.toString(), "-Dfile.encoding=UTF-8", source.toString(), mode).directory(root.toFile())
            return test(builder)
        } finally { root.toFile().deleteRecursively() }
    }

    private fun query(mode: String, timeoutMillis: Long = 25_000) =
        withChild(mode) { translatorQueryOutput(it, mode, timeoutMillis) }

    @Test fun shaderProcessStreamsOutputAndReportsANonzeroExit() {
        val lines = mutableListOf<String>()
        withChild("shaders") { runShaderProcess(it, { false }, lines::add) }
        assertEquals(listOf("写入着色器缓存", "模拟预编译报告"), lines)
        val failure = assertFailsWith<IllegalStateException> {
            withChild("error") { runShaderProcess(it, { false }, lines::add) }
        }
        assertTrue(failure.message.orEmpty().contains("代码 7"))
        assertTrue(failure.message.orEmpty().contains("缺少测试组件"))
    }

    @Test fun cancellingShaderProcessWaitsForItsOwnChildToExit() {
        var pid: Long? = null
        assertFailsWith<CancellationException> {
            withChild("compile-wait") { builder -> runShaderProcess(builder, { pid != null }) { pid = it.toLongOrNull() } }
        }
        assertFalse(ProcessHandle.of(checkNotNull(pid)).orElse(null)?.isAlive == true)
    }

    @Test fun unicodeWorkingDirectoryAndOutputLargerThanPipe() {
        val out = query("large")
        assertTrue(out.lineSequence().first().contains("中文 查询-"))
        assertTrue(out.contains("模拟显卡能力"))
        assertEquals(256 * 1024, out.toByteArray(Charsets.UTF_8).size)
    }

    @Test fun aFailedQueryReportsTheChildDiagnostic() {
        val failure = assertFailsWith<IllegalStateException> { query("error") }
        assertTrue(failure.message.orEmpty().contains("查询失败：\n缺少测试组件"))
    }

    @Test fun silentQueryHasABoundedWait() {
        val failure = assertFailsWith<IllegalStateException> { query("timeout", 1_000) }
        assertEquals("转译器 timeout 查询超时。", failure.message)
    }
}
