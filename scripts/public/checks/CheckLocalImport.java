// SPDX-License-Identifier: GPL-3.0-only
import java.nio.file.*;
import java.util.List;
import kotlin.Unit;
import launcher.FrameGeneration;
import launcher.LauncherUpdates;
import launcher.Library;
import launcher.LibraryKt;
import launcher.QbitRuntime;

/** Headless regression against a private extract. No subprocesses, network, native/system sweep or game. */
class CheckLocalImport {
    public static void main(String[] args) throws Exception {
        Path image = Path.of(args[0]).toAbsolutePath();
        Path local = image.getParent().resolve("test-local");
        if (!Path.of(System.getenv("LOCALAPPDATA")).equals(local) || Files.exists(local)
                || Files.exists(image.resolve("launcher.properties")))
            throw new IllegalStateException("Expected an unused scratch image and isolated LOCALAPPDATA");
        Files.createDirectory(local);
        System.setProperty("jpackage.app-path", image.resolve("VIctoryLauncher.exe").toString());
        if (!LauncherUpdates.INSTANCE.getCurrent().toString().equals(args[1]))
            throw new AssertionError("Packaged version does not match the release");
        Path exe = LibraryKt.getToolsDir().resolve("qbittorrent.exe");
        try (var ignored = QbitRuntime.INSTANCE.open(exe, () -> Unit.INSTANCE)) { /* validate, do not start */ }
        Path plugin = exe.getParent().resolve("plugins/imageformats/qgif.dll");
        Files.delete(plugin); // disposable extract only
        boolean rejected = false;
        try (var ignored = QbitRuntime.INSTANCE.open(exe, () -> Unit.INSTANCE)) { }
        catch (Exception expected) { rejected = true; }
        if (!rejected) throw new AssertionError("Runtime accepted a missing Qt plugin");
        var lib = new Library();
        lib.set("engine", Files.createFile(local.resolve("victory.exe")).toString());
        Path game = Files.createFile(local.resolve("game_scarlett_master.exe"));
        lib.set("game", game.toString());
        if (!lib.getReady() || !LibraryKt.playArguments(game, FrameGeneration.FOLLOW, opt -> opt.selected(lib))
                .equals(List.of("play", game.toString())))
            throw new AssertionError("Local import / default play arguments not ready");
        System.out.println("OK: packaged runtime accepted, missing Qt plugin rejected, local import independent of P2P.");
    }
}
