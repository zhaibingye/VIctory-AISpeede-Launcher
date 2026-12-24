// SPDX-License-Identifier: GPL-3.0-only
package launcher

import org.junit.jupiter.api.extension.AnnotatedElementContext
import org.junit.jupiter.api.extension.ExtensionContext
import org.junit.jupiter.api.io.TempDirDeletionStrategy
import org.junit.jupiter.api.io.TempDirDeletionStrategy.DeletionResult
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.Files
import java.nio.file.Path

/** Windows can briefly report a nonempty directory after its last file was deleted.
 * Retry only the affected directories, never delete new files or suppress persistent failures. */
class WindowsTempDirDeletion : TempDirDeletionStrategy {
    override fun delete(tempDir: Path, element: AnnotatedElementContext, context: ExtensionContext): DeletionResult {
        val result = TempDirDeletionStrategy.Standard.INSTANCE.delete(tempDir, element, context)
        if (result.isSuccessful || result.failures().any { it.cause() !is DirectoryNotEmptyException }) return result
        val pending = result.failures().map { it.path() }.sortedByDescending { it.nameCount }
        for (delay in listOf(25L, 100L, 250L)) {
            Thread.sleep(delay)
            try {
                pending.forEach { Files.deleteIfExists(it) }
                return DeletionResult.builder(tempDir).build()
            } catch (_: DirectoryNotEmptyException) {
                // Keep the original JUnit diagnostic if the directory stays occupied.
            }
        }
        return result
    }
}
