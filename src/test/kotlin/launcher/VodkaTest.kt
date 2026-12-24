// SPDX-License-Identifier: GPL-3.0-only
package launcher

import com.google.gson.JsonParser
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.cert.Certificate
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.net.ssl.HttpsURLConnection
import kotlin.test.*
import org.junit.jupiter.api.io.TempDir

private const val marker = "MZ VODKA-BUILD-ID:0123456789ab-20261212120000;"
private const val shader = "shader-replace/0123456789abcdef.pixel.dxil"
private fun componentBytes(name: String) = if (name.endsWith(".dll")) "MZ${name.padEnd(80)}".toByteArray() else name.toByteArray()

private class ComponentReply(uri: URI, val location: String? = null, val bytes: ByteArray = byteArrayOf()) :
    HttpsURLConnection(uri.toURL()) {
    override fun getResponseCode() = if (location == null) 200 else 302
    override fun getHeaderField(name: String) = if (name == "Location") location else null
    override fun getContentLengthLong() = bytes.size.toLong()
    override fun getInputStream() = bytes.inputStream()
    override fun disconnect() {}
    override fun connect() = error("Offline test")
    override fun usingProxy() = false
    override fun getCipherSuite() = "test"
    override fun getLocalCertificates(): Array<Certificate>? = null
    override fun getServerCertificates(): Array<Certificate>? = null
}
private fun sample() = mapOf(
    VodkaAdapter.binary to marker.toByteArray(), VODKA_CORE to marker.toByteArray(),
    shader to byteArrayOf(1),
    "scripts/get-runtimes.ps1" to checkNotNull(VodkaAdapter::class.java.getResourceAsStream("/vodka-runtimes.txt")).use { it.readBytes() }
)

internal fun fakeManifest(game: Path) = Files.writeString(game.resolveSibling("MicrosoftGame.config"), "<Game><TitleId>7952987A</TitleId></Game>")
internal fun fakeVodka(root: Path): LocalEngine {
    for ((name, bytes) in sample()) {
        val file = root.resolve(name)
        Files.createDirectories(file.parent)
        Files.write(file, bytes)
    }
    return resolveImport(VodkaAdapter, root)
}

internal fun vodkaArchive(files: Map<String, ByteArray> = sample()) = ByteArrayOutputStream().also { bytes ->
    ZipOutputStream(bytes).use { zip ->
        for ((name, content) in files) {
            zip.putNextEntry(ZipEntry(name))
            zip.write(content)
            zip.closeEntry()
        }
    }
}.toByteArray()

class VodkaTest {
    @TempDir lateinit var root: Path

    @Test fun configFollowsWindowsUntilPlayerSelectsLanguageAndOnlyPathsAreResynced() {
        val folder = Files.createDirectory(root.resolve("引擎 1"))
        val game = Files.createFile(Files.createDirectory(root.resolve("游戏 & files")).resolve(GAME))
        val file = folder.resolve("launcher-config.json")
        assertNull(VodkaConfig.sync(folder, game))
        fun config() = JsonParser.parseString(Files.readString(file)).asJsonObject
        assertEquals(setOf("paths"), config().keySet())
        assertTrue(Files.isRegularFile(folder.resolve("vodka-portable.txt")))
        val bindings = Files.writeString(folder.resolve("bindings.ini"), "custom")
        val old = config().apply {
            addProperty("language", "zh-TW")
            add("launch", JsonParser.parseString("""{"fps":90,"future":["保留",42]}"""))
            getAsJsonObject("paths").apply {
                addProperty("dataDir", root.toString())
                addProperty("modsDir", "自定义")
                addProperty("bindings", "custom.ini")
            }
        }
        Files.writeString(file, old.toString())
        val other = root.resolve(GAME)
        assertEquals(root, VodkaConfig.sync(folder, other))
        val expected = old.deepCopy()
        val paths = expected.getAsJsonObject("paths")
        for ((key, p) in mapOf("gameDir" to root, "larpExe" to folder.resolve(VODKA_CORE),
            "dataDir" to folder.resolve("data"), "cacheDir" to folder.resolve("cache"))) paths.addProperty(key, p.toString())
        assertEquals(expected, config())
        assertNull(VodkaConfig.sync(folder, other))
        assertEquals(old.toString(), Files.readString(folder.resolve("launcher-config.json.bak")))
        assertEquals("custom", Files.readString(bindings))
        for (bad in listOf("[]", "{", """{"paths":false}""", """{"paths":{"dataDir":4}}""")) {
            Files.writeString(file, bad)
            assertFails { VodkaConfig.sync(folder, game) }
            assertEquals(bad, Files.readString(file))
        }
    }

    @Test fun manifestMustProvideGameTitleToOfficialParser() {
        val game = Files.createFile(root.resolve(GAME))
        assertFails { VodkaAdapter.checkGame(game) }
        val manifest = fakeManifest(game)
        VodkaAdapter.checkGame(game)
        for (id in listOf("deadbeef", "<![CDATA[7952987A]]>", "<!--7952987A-->", "7952987A</TitleId><TitleId>1234")) {
            Files.writeString(manifest, "<Game><TitleId>$id</TitleId></Game>")
            assertFails { VodkaAdapter.checkGame(game) }
        }
    }

    @Test fun importIsPrivateAndRejectsMismatchedOrAlteredBuilds() {
        val source = root.resolve("external")
        val installs = root.resolve("managed")
        val engine = fakeVodka(source)
        val ignored = listOf("data/old", "cache/temp", "mods/test", "launcher-config.json", "bindings.ini", "unknown.dll")
        for (name in ignored) {
            val p = source.resolve(name)
            Files.createDirectories(p.parent)
            Files.writeString(p, "keep")
        }
        val copy = importEngine(engine, installs)
        VodkaPackage.verify(copy, installs)
        assertEquals(copy.exe, importEngine(engine, installs).exe)
        for (name in ignored) {
            assertTrue(Files.notExists(copy.folder.resolve(name)))
            assertEquals("keep", Files.readString(source.resolve(name)))
        }
        Files.writeString(copy.folder.resolve(shader), "changed")
        assertFails { VodkaPackage.verify(copy, installs) }
        Files.writeString(source.resolve(VODKA_CORE), marker.replace("12120000", "12120001"))
        assertFails { importEngine(engine, installs) }
        fakeVodka(source)
        Files.delete(source.resolve(shader))
        assertFails { importEngine(engine, installs) }
        fakeVodka(source)
        Files.writeString(source.resolve("scripts/get-runtimes.ps1"), "unrecognized")
        assertFails { importEngine(engine, installs) }
    }

    @Test fun shaderTreeIsCopiedAndTrackedIndependentlyOfGeneratedCaches() {
        val original = fakeVodka(root.resolve("external"))
        val installs = root.resolve("managed")
        val paths = listOf("nvidia-od/0123456789abcdef.compute.dxil", "future/probe.mesh.newformat",
            "future/index", "bindings/table.json")
        for (relative in paths) {
            val path = original.folder.resolve("shader-replace/$relative")
            Files.createDirectories(path.parent)
            Files.writeString(path, relative)
        }
        val copy = importEngine(original, installs)
        for (relative in paths) assertEquals(relative, Files.readString(copy.folder.resolve("shader-replace/$relative")))
        assertEquals(copy.exe, importEngine(original, installs).exe)
        Files.writeString(Files.createDirectories(copy.cache.resolve("shaders")).resolve("user"), "generated")
        VodkaPackage.verify(copy, installs)
        Files.delete(copy.folder.resolve("shader-replace/future/index"))
        assertFails { VodkaPackage.verify(copy, installs) }
        assertEquals("future/index", Files.readString(original.folder.resolve("shader-replace/future/index")))
    }

    @Test fun shaderResourcesStillRequireUsableBytecodeAndCannotFollowJunctions() {
        val original = fakeVodka(root.resolve("external"))
        val installs = root.resolve("managed")
        val resources = original.folder.resolve("shader-replace")
        val outside = Files.createDirectory(root.resolve("outside"))
        val link = resources.resolve("extra")
        Files.writeString(outside.resolve("keep"), "untouched")
        createJunction(link, outside)
        try {
            assertFails { importEngine(original, installs) }
            assertEquals("untouched", Files.readString(outside.resolve("keep")))
        } finally { Files.delete(link) }
        Files.writeString(resources.resolve("future.metadata"), "valid data")
        Files.write(original.folder.resolve(shader), byteArrayOf())
        assertFails { importEngine(original, installs) }
        Files.delete(original.folder.resolve(shader))
        assertFails { importEngine(original, installs) }
    }

    private fun installBundle(files: Map<String, ByteArray>): LocalEngine {
        val data = vodkaArchive(sample() + files)
        val digest = "${releaseHash(data)}  $VODKA_ZIP\n".toByteArray()
        val release = Release("v0.7.2", false, VODKA_ZIP, EngineBuild(VodkaAdapter, "windows"))
        val job = ReleaseTransfer(release, root.resolve("managed"), root.resolve("state")) { uri ->
            ComponentReply(uri, bytes = if (uri.path.endsWith("SHA256SUMS.txt")) digest else data)
        }
        return VodkaAdapter.inspect(job.run(TransferControl({})) {})
    }

    @Test fun installPreservesAllBindingFilesAndUnknownResourceFormats() {
        val stem = "shader-replace/2dc364df5d3278b8.compute"
        val files = listOf("dxil", "cbvs", "srvs", "tsrvs", "tuavs").associate { "$stem.$it" to it.toByteArray() } +
            mapOf("shader-replace/next/layout.resource" to byteArrayOf(0, 1, 2))
        val engine = installBundle(files)
        for ((name, bytes) in files) assertContentEquals(bytes, Files.readAllBytes(engine.folder.resolve(name)))
        VodkaPackage.verify(engine, root.resolve("managed"))
        Files.writeString(engine.folder.resolve("$stem.cbvs"), "changed")
        assertFalse(VodkaPackage.matches(engine))
    }

    @Test fun shaderDirectoryDoesNotAdmitSiblingTreesOrEscapingZipPaths() {
        for (name in listOf("shader-replace-old/extra.cbvs", "shader-replace/../extra.cbvs",
            "shader-replace\\..\\extra.cbvs", "cache/shaders/extra.cbvs", "extra.cbvs")) {
            assertFailsWith<IOException>(name) { installBundle(mapOf(name to byteArrayOf(1))) }
        }
        assertTrue(localEngines(VodkaAdapter, root.resolve("managed")).isEmpty())
    }

    @Test fun runtimeCatalogAndWebViewPresenceAreIndependent() {
        assertEquals(12, EngineComponent.vodka.size)
        assertEquals(4, EngineComponent.forAdapter(LarpAdapter).size)
        val entries = EngineComponent.vodka.flatMap { it.members }
        assertEquals(39, entries.size)
        assertEquals(entries.size, entries.map { it.path.lowercase() }.distinct().size)
        for (item in EngineComponent.vodka) {
            assertEquals(RuntimeStatus.MISSING, item.status(root))
            val dll = root.resolve(item.members.first { it.path.endsWith(".dll") }.path)
            Files.createDirectories(dll.parent)
            Files.writeString(dll, "bad")
            assertEquals(RuntimeStatus.REPAIR, item.status(root))
        }
        assertFalse(WebViewRuntime.present { "  pv   REG_SZ  0.0.0.0 " })
        assertFalse(WebViewRuntime.present { "  pv   REG_SZ  missing" })
        for (prefix in listOf("HKCU", "HKLM")) assertTrue(WebViewRuntime.present {
            if (it.startsWith(prefix)) "  pv    REG_SZ    142.0.1.2\r\n" else ""
        })
    }

    @Test fun offlineComponentsInstallInTheSelectedCopyAndAreNotReinstalled() {
        val installs = root.resolve("engines")
        val engine = importEngine(fakeVodka(root.resolve("external")), installs)
        val components = EngineComponent.vodka
        val resources = components.flatMap { it.files(VodkaAdapter) }
        val pack = Files.write(root.resolve("components.zip"), vodkaArchive(resources.associate {
            it.source to componentBytes(it.path)
        }))
        val job = RuntimeTransfer(engine, components, installs, root.resolve("data"), pack)
        job.run(TransferControl({})) {}
        for (component in components) {
            assertEquals(RuntimeStatus.INSTALLED, component.status(engine.folder))
            for (item in component.members)
                assertContentEquals(componentBytes(item.path), Files.readAllBytes(engine.folder.resolve(item.path)))
        }
        Files.delete(pack)
        job.run(TransferControl({})) {}
    }

    @Test fun licenseAdditionsSurviveInstallationAndImport() {
        val licenses = listOf("licenses/Archivo-OFL.txt", "licenses/NIS-LICENSE.txt", "licenses/addon/LICENSE")
        val installed = installBundle(licenses.associateWith { it.toByteArray() })
        val copy = importEngine(installed, root.resolve("other"))
        for (name in licenses) assertEquals(name, Files.readString(copy.folder.resolve(name)))
    }

    @Test fun publisherRedirectsKeepRangeHeadersAndSignedQueryAcrossHosts() {
        for (adapter in adapters) {
            val headers = mapOf("Range" to "bytes=200-", "If-Range" to "\"abc\"")
            val cdn = "https://cdn.example/downloads/file?token=a%2Bb%3D"
            val hops = mutableListOf<String>()
            val body = DownloadHttp.exchange(adapter.site, false, HttpContent.RELEASE_FILE,
                TransferControl({}), headers, { uri ->
                    hops += uri.toString()
                    ComponentReply(uri, when (hops.size) {
                        1 -> "https://lucia.st/redirect"
                        2 -> cdn
                        else -> null
                    }, byteArrayOf(42))
                }) { c, status ->
                assertEquals(200, status)
                headers.forEach { (key, value) -> assertEquals(value, c.getRequestProperty(key)) }
                c.inputStream.read()
            }
            assertEquals(42, body)
            assertEquals(listOf(adapter.site, "https://lucia.st/redirect", cdn), hops)
        }
    }

    @Test fun publisherRequiresAnHttpsDownloadWithoutEmbeddedCredentials() {
        for (redirect in listOf("http://git.gtahub.st/file", "https://other@git.gtahub.st/file")) {
            var hits = 0
            assertFailsWith<IOException> {
                DownloadHttp.exchange("https://git.gtahub.st/skuza/vodka", false, HttpContent.RELEASE_FILE,
                    TransferControl({}), emptyMap(), { hits++; ComponentReply(it, redirect) }) { _, _ -> error("unexpected") }
            }
            assertEquals(1, hits)
        }
    }

    @Test fun shortResponsesAndErrorPagesAreNotInstalled() {
        val file = root.resolve("component.dll")
        val item = RuntimeMember("component.dll", "", "")
        val bytes = componentBytes(item.path)
        assertFailsWith<IOException> {
            saveRuntimeFile(bytes.inputStream(), file, 1024, TransferControl({}), expectedSize = bytes.size + 1L)
        }
        Files.writeString(file, "<html>download failed</html>".repeat(8))
        assertFalse(item.presentAt(root))
        Files.writeString(file, "MZ")
        assertFalse(item.presentAt(root))
    }

    @Test fun extractsOnlySelectedMembersAndPreservesOriginalsOnCancellation() {
        val bytes = componentBytes("component.dll")
        val file = Files.write(root.resolve("package.zip"), vodkaArchive(mapOf("p/a" to bytes, "stray" to bytes)))
        val item = RuntimeMember("dlss/component.dll", "", "p/a")
        val stage = Files.createDirectory(root.resolve("stage"))
        val target = Files.createDirectory(root.resolve("app"))
        val other = Files.writeString(Files.createDirectory(target.resolve("dlss")).resolve("other"), "untouched")
        val old = Files.writeString(target.resolve(item.path), "old")
        fun extract(test: RuntimeMember) = extractRuntimeArchive(file, listOf(test), stage, TransferControl({}))
        assertFails { extract(item.copy(source = "absent")) }
        extract(item)
        assertTrue(Files.notExists(stage.resolve("stray")))
        assertFails { publishRuntime(target, stage, listOf(item), TransferControl({}).apply { request(TransferStop.KEEP) }) }
        assertEquals("old", Files.readString(old))
        val second = Files.createDirectory(root.resolve("retry"))
        extractRuntimeArchive(file, listOf(item), second, TransferControl({}))
        publishRuntime(target, second, listOf(item), TransferControl({}))
        assertContentEquals(bytes, Files.readAllBytes(target.resolve(item.path)))
        assertEquals("untouched", Files.readString(other))
    }

    @Test fun webViewRequiresConsentAndSignatureAndMustBeDetectedAfterInstall() {
        assertNull(WebViewRuntime.Install.request { false })
        assertNotNull(WebViewRuntime.Install.request { true })
        var ran = 0
        fun install(signed: Boolean, detected: Boolean, control: TransferControl = TransferControl({})) =
            WebViewRuntime.runVerified(control, signed, { ++ran; 0 }, { detected })
        assertFails { install(false, true) }
        assertFails { install(true, true, TransferControl({}).apply { request(TransferStop.KEEP) }) }
        assertEquals(0, ran)
        assertFails { install(true, false) }
        install(true, true)
        assertEquals(2, ran)
    }

    @Test fun onlyCompletedComponentsCanResumeTheLaunchChecks() {
        assertEquals(RuntimeStep.STOP, runtimeStep(null))
        for (phase in DownloadPhase.entries) when (phase) {
            DownloadPhase.DONE -> assertEquals(RuntimeStep.RECHECK, runtimeStep(phase))
            DownloadPhase.FINALIZING, DownloadPhase.RUNNING -> assertEquals(RuntimeStep.WAIT, runtimeStep(phase))
            else -> assertEquals(RuntimeStep.STOP, runtimeStep(phase))
        }
    }

    @Test fun eachComponentRollsBackItsOriginalFilesIfCommitFailsHalfway() {
        for (component in EngineComponent.entries) {
            val app = Files.createDirectories(root.resolve(component.name).resolve("app"))
            val stage = Files.createDirectory(app.parent.resolve("stage"))
            val items = component.members
            for (item in items) {
                for (dir in listOf(app, stage)) Files.createDirectories(dir.resolve(item.path).parent)
                Files.writeString(app.resolve(item.path), "original")
                Files.write(stage.resolve(item.path), componentBytes(item.path))
            }
            val control = TransferControl({}) { Files.delete(stage.resolve(items.last().path)) }
            assertFails { publishRuntime(app, stage, items, control) }
            assertTrue(control.committed)
            for (item in items) assertEquals("original", Files.readString(app.resolve(item.path)))
        }
    }
}
