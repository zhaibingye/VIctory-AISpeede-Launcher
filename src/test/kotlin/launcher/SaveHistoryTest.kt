// SPDX-License-Identifier: GPL-3.0-only
package launcher

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class SaveHistoryTest {
    @TempDir lateinit var root: Path
    private val store get() = ProgressStore(root.resolve("存档 库"))
    private fun save(text: String, to: Path = store.current) {
        for (part in saveParts) Files.writeString(Files.createDirectories(to.resolve(part)).resolve("slot"), text)
    }
    private fun contents(path: Path) = Files.readString(path.resolve("saves/slot"))
    private fun batch(i: Int): Path {
        val dir = store.backups.resolve("20250101-10000$i-000-1a2b3c4d")
        save("old$i", dir)
        Files.writeString(dir.resolve("sha256"), manifest(dir)!!.hash)
        return dir
    }
    @Test fun unchangedPreAndPostLaunchRotateOnlyThreeAndDoNotTouchManualOrOtherProfiles() {
        val s = store
        val other = ProgressStore(root.resolve("存档 库"), "p2")
        save("other", other.current)
        other.automaticBackup(false)
        save("first")
        val manual = s.backupNow("剧情 / 特别：记录")
        save("playing")
        assertNotNull(s.automaticBackup(false))
        assertNull(s.automaticBackup(true, "LarpCity v1.3.1"))
        save("after")
        assertNotNull(s.automaticBackup(true, "VODKA v0.7.7"))
        assertEquals("VODKA v0.7.7", s.history.list().first().origin)
        assertNull(s.automaticBackup(false))
        for (n in 1..4) {
            save("v$n")
            assertNotNull(s.automaticBackup(false))
        }
        val all = s.history.list()
        assertEquals(listOf("v4", "v3", "v2"), all.filter { it.kind == BackupKind.AUTO }.map { contents(it.path) })
        assertEquals(manual, all.single { it.kind == BackupKind.MANUAL }.path)
        assertEquals("other", contents(other.history.list().single().path))
    }
    @Test fun legacyRotationSkipsDamagedMalformedAndNonBackupData() {
        val old = (1..5).map(::batch)
        val modified = batch(6)
        save("tampered", modified)
        val extra = batch(7)
        Files.writeString(extra.resolve("keep"), "personal")
        val partial = Files.createDirectories(store.backups.resolve("incomplete-saved/saves"))
        val hidden = Files.createDirectories(store.backups.resolve(".backup-test"))
        save("fresh")
        val manual = store.backupNow()
        Files.delete(manual.resolve("backup.json"))
        assertTrue(old.all { Files.exists(it) })
        store.automaticBackup(false)
        assertTrue(old.take(3).none { Files.exists(it) })
        assertTrue(old.takeLast(2).all { Files.exists(it) })
        for (dir in listOf(modified, extra, partial, hidden, manual)) assertTrue(Files.exists(dir))
        assertEquals(3, store.history.list().size)
    }
    @Test fun manualConversionRenameAndExportPreserveContentsAndCheckIdentity() {
        save("new")
        val h = store.history
        store.automaticBackup(false)
        val item = h.list().single()
        h.rename(item, "转成手动", keep = true)
        assertFails { h.delete(item) }
        val keep = h.list().single()
        assertEquals(BackupKind.MANUAL, keep.kind)
        assertEquals(item.path, keep.path)
        assertNull(store.automaticBackup(false))
        repeat(5) { save("v$it"); store.automaticBackup(false) }
        h.rename(keep, "新名字")
        val renamed = h.list().single { it.name == "新名字" }
        val export = store.export(root, renamed)
        assertEquals("new", contents(export))
        assertTrue(Files.exists(export.resolve("sha256")))
        assertFails { h.rename(renamed, "x".repeat(SAVE_NAME_LIMIT + 1)) }
        h.delete(renamed)
        assertEquals(3, h.list().size)
        assertEquals("v4", contents(store.current))
        assertEquals("new", contents(export))
    }
    @Test fun emptyPartialAndUnstableProgressDoNotEvictAnything() {
        val old = (1..4).map(::batch)
        for (part in saveParts) Files.createDirectories(store.current.resolve(part))
        assertNull(store.automaticBackup(false))
        save("")
        assertNull(store.automaticBackup(false))
        save("game")
        val target = store.current.resolve("saves/slot")
        val writer = kotlin.concurrent.thread { Thread.sleep(180); Files.writeString(target, "changed") }
        try { assertFails { store.automaticBackup(true) } } finally { writer.join() }
        Files.move(store.current.resolve("saves"), root.resolve("moved"))
        assertFails { store.automaticBackup(false) }
        assertTrue(old.all { Files.exists(it) })
    }
    @Test fun restoringOldestProtectionSurvivesRotationAndCreatesAnUndoPoint() {
        val source = root.resolve("separate")
        save("start")
        repeat(3) {
            save("next$it", source)
            store.importPair(source, false) { true }
        }
        val before = store.history.list()
        assertEquals(3, before.size)
        assertTrue(before.all { it.kind == BackupKind.BEFORE })
        val selected = before.last()
        val expected = contents(selected.path)
        save("live")
        store.importPair(selected.path, true) { true }
        assertEquals(expected, contents(store.current))
        assertEquals(3, store.history.list().size)
        assertEquals("live", contents(store.lastBackup()!!))
    }
    @Test fun invalidMetadataExtraFilesAndForeignPathsCannotAuthorizeDeletion() {
        save("original")
        val s = store
        s.backupNow()
        val item = s.history.list().single()
        assertFails { s.history.delete(item.copy(path = root)) }
        Files.writeString(item.path.resolve("backup.json"), "{")
        assertFails { s.history.delete(item) }
        repeat(4) { save("new$it"); s.automaticBackup(false) }
        assertEquals("original", contents(item.path))
        val oldest = s.history.list().last()
        Files.writeString(oldest.path.resolve("storage/personal.txt"), "kept")
        save("next")
        s.automaticBackup(false)
        assertEquals("kept", Files.readString(oldest.path.resolve("storage/personal.txt")))
    }

    @Test fun orphanExitCommandCannotOperateOnAnyProfile() {
        assertEquals(2, exitBackup(arrayOf("--backup-after-exit", "-1", "main", "VODKA")))
    }
}
