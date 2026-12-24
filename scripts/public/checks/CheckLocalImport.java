// SPDX-License-Identifier: GPL-3.0-only
import java.nio.file.*;
import java.util.List;
import kotlin.Unit;
import launcher.DownloadPriority;
import launcher.EngineComponent;
import launcher.LarpAdapter;
import launcher.OfflineBundles;
import launcher.ReleaseTransfer;
import launcher.RuntimeStatus;
import launcher.RuntimeTransfer;
import launcher.TransferControl;
import launcher.VodkaAdapter;
import launcher.EngineLibraryKt;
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
        Path source = Files.createDirectories(local.resolve("VODKA"));
        for (String entry : List.of("vodka-launcher.exe", "vodka.exe"))
            Files.writeString(source.resolve(entry), "MZ VODKA-BUILD-ID:0123456789ab-20261212120000;");
        Path shaders = Files.createDirectory(source.resolve("shader-replace"));
        String binding = "2dc364df5d3278b8.compute.cbvs";
        Files.writeString(shaders.resolve("2dc364df5d3278b8.compute.dxil"), "inert");
        Files.writeString(shaders.resolve(binding), "128 1 18");
        String catalog = new String(CheckLocalImport.class.getResourceAsStream("/vodka-runtimes.txt").readAllBytes(),
                java.nio.charset.StandardCharsets.UTF_8);
        Files.writeString(Files.createDirectory(source.resolve("scripts")).resolve("get-runtimes.ps1"), catalog);
        Path vodka = EngineLibraryKt.importEngine(EngineLibraryKt.resolveImport(launcher.VodkaAdapter.INSTANCE, source),
                LibraryKt.getEngineRoot()).getExe();
        if (!vodka.startsWith(image) || Files.exists(source.resolve("data")))
            throw new AssertionError("VODKA copy failed");
        if (!Files.readString(vodka.getParent().resolve("shader-replace").resolve(binding)).equals("128 1 18"))
            throw new AssertionError("VODKA shader binding was not preserved");
        Path game = Files.createFile(local.resolve("game_scarlett_master.exe"));
        lib.set("game", game.toString());
        lib.select(vodka);
        if (!lib.getReady() || !lib.getEngine().equals(vodka) || !LibraryKt.getStateDir().startsWith(image))
            throw new AssertionError("Portable VODKA import failed");
        Path larp = local.resolve("Larp");
        Files.createDirectories(larp.resolve("bin"));
        for (String part : List.of("series-x.cmd", "series-s.cmd", "bin/launch.ps1", "bin/larp.exe"))
            Files.writeString(larp.resolve(part), "inert");
        Files.writeString(larp.resolve("BUILD.txt"), "LarpCity v1.3.1 - Windows AMD (FULL)");
        var copy = EngineLibraryKt.importEngine(EngineLibraryKt.resolveImport(LarpAdapter.INSTANCE, larp),
            LibraryKt.getEngineRoot());
        lib.set("translator", "larp");
        lib.select(copy.getExe());
        if (!lib.getReady() || !lib.getEngine().startsWith(image) || Files.exists(larp.resolve("data")))
            throw new AssertionError("LarpCity copy failed");
        lib.set("translator", "vodka");
        if (!new Library().getEngine().equals(vodka))
            throw new AssertionError("Lost selection");
        checkBundles(local);
        System.out.println("OK: packaged runtime accepted, missing Qt plugin rejected, local import independent of P2P.");
    }

    private static TransferControl control() {
        return new TransferControl(meter -> Unit.INSTANCE, () -> Unit.INSTANCE);
    }

    private static void checkBundles(Path local) throws Exception {
        Path root = local.resolve("engines");
        Path data = local.resolve("LauncherData");
        var bundles = OfflineBundles.INSTANCE;
        if (!Files.isRegularFile(bundles.getWebView())) throw new AssertionError("Missing WebView2 installer");
        for (var adapter : List.of(VodkaAdapter.INSTANCE, LarpAdapter.INSTANCE)) {
            var releases = bundles.available(adapter);
            if (releases.size() != adapter.getVariants().size()) throw new AssertionError("Missing variants for " + adapter);
            for (var release : releases) {
                var job = new ReleaseTransfer(release, root, data.resolve("tmp"), null, DownloadPriority.MIRROR,
                    uri -> { throw new AssertionError("Offline installation tried to connect to " + uri.getHost()); });
                var engine = adapter.inspect(job.run(control(), log -> Unit.INSTANCE));
                if (adapter == LarpAdapter.INSTANCE) {
                    if (!release.getTag().equals(engine.getTag()) || !release.getBuild().equals(engine.getBuild()))
                        throw new AssertionError("Unexpected LarpCity build for " + release.getName());
                    for (var choice : launcher.TranslatorKt.getLarpEntry().getChoices()) {
                        var plan = adapter.prepare(engine, local.resolve("game_scarlett_master.exe"), choice, data);
                        if (!plan.getEntry().equals(choice.getValue()) ||
                                !Files.isRegularFile(engine.getFolder().resolve(plan.getEntry())))
                            throw new AssertionError("Missing LarpCity entry " + choice.getValue());
                    }
                }
                var components = EngineComponent.Companion.forAdapter(adapter);
                var runtime = new RuntimeTransfer(engine, components, root, data, bundles.getComponents());
                Path settings = engine.getFolder().resolve("bin/OptiScaler.ini");
                if (adapter == LarpAdapter.INSTANCE) Files.writeString(settings, "custom");
                runtime.run(control(), log -> Unit.INSTANCE);
                for (var component : components) {
                    if (component.status(engine.getFolder(), adapter) != RuntimeStatus.INSTALLED)
                        throw new AssertionError("Missing component " + component);
                }
                runtime.run(control(), log -> Unit.INSTANCE);
                if (adapter == LarpAdapter.INSTANCE && !Files.readString(settings).equals("custom"))
                    throw new AssertionError("Overwrote settings");
                System.out.println("PASS: " + release.getName() + " and " + components.size() + " components");
            }
        }
    }
}
