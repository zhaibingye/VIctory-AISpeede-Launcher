// SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

class EngineLibraryTest {
    @TempDir lateinit var root: Path

    @Test fun detectsManagedAndManualCopiesWithoutUsingUnpublishedStaging() {
        fun exe(folder: Path) = Files.writeString(Files.createDirectories(folder).resolve(ENGINE), "inert")
        val released = exe(engineDirectory(root, "v0.1.32-beta").resolve("app/portable"))
        val manual = exe(root.resolve("自选版本"))
        val external = exe(root.resolve(".outside"))
        exe(root.resolve(".victory-download-private/game"))
        exe(root.resolve(".vlu-123/tools"))
        val list = localEngines(listOf(root, root), external)
        assertEquals(setOf(manual, external, released), list.map { it.exe }.toSet())
        assertTrue(list.single { it.exe == released }.matches("v0.1.32-beta"))
        assertEquals("自选版本", list.single { it.exe == manual }.label)
    }
}
