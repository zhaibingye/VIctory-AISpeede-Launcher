// SPDX-License-Identifier: GPL-3.0-only
package launcher

import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import java.awt.event.KeyEvent as AwtKey
import androidx.compose.ui.unit.Density
import java.awt.Dimension
import java.awt.EventQueue
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

/** Render without app.start(): no real preferences, windows, network, downloader or device probes. */
class PageLayoutTest {
    @TempDir lateinit var dir: Path

    @Test fun initialWindowFitsLogicalWorkAreaWithOneScaleForBothAxes() {
        assertEquals(Dimension(1280, 720), initialWindowSize(1536, 816))
        assertEquals(Dimension(1600, 900), initialWindowSize(1920, 1040))
        assertEquals(Dimension(1600, 900), initialWindowSize(3840, 2100))
        for ((w, h) in listOf(1366 to 728, 1280 to 680, 1707 to 912, 900 to 1440, 2560 to 720, 800 to 600)) {
            val size = initialWindowSize(w, h)
            assertEquals(size.width * 9, size.height * 16)
            assertTrue(size.width <= w * 0.9 && size.height <= h * 0.9)
            assertTrue(size.width + 32 > w * 0.9 || size.height + 18 > h * 0.9)
        }
    }

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    @Test fun allSubpagesHaveDistinctCompactAndDesktopLayouts() {
        val config = Files.createFile(dir.resolve("launcher.properties"))
        EventQueue.invokeAndWait {
            val state = LauncherState(Library(config), HostDialogs()) { error("unexpected exit") }
            for (size in listOf(Dimension(560, 420), initialWindowSize(1536, 816), initialWindowSize(1920, 1040))) {
                val pages = mutableSetOf<String>()
                fun render(name: String) {
                    // Start each snapshot on its requested tab, not mid-indicator animation.
                    val scene = ImageComposeScene(size.width, size.height) { StudioTheme { LauncherView(state) } }
                    try {
                        scene.render().use { image ->
                            checkNotNull(image.encodeToData()).use { png ->
                                pages += releaseHash(png.bytes)
                                val output = Path.of("build", "page-previews")
                                Files.createDirectories(output)
                                Files.write(output.resolve("${size.width}-$name.png"), png.bytes)
                            }
                        }
                    } finally { scene.close() }
                }
                state.page = Section.HOME
                LaunchTab.entries.forEach { state.launchTab = it; render(it.name) }
                state.page = Section.DOWNLOADS
                DownloadTab.entries.forEach { state.downloadTab = it; render(it.name) }
                state.page = Section.DATA; render("DATA")
                state.page = Section.TOOLS; render("TOOLS")
                state.page = Section.ABOUT; render("ABOUT")
                state.page = Section.DONATE; render("DONATE")
                assertEquals(LaunchTab.entries.size + DownloadTab.entries.size + 4, pages.size)
            }
        }
    }

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    @Test fun communityAndTextAtWindowsDisplayScales() {
        val config = Files.createFile(dir.resolve("launcher.properties"))
        val output = Files.createDirectories(Path.of("build", "page-previews"))
        EventQueue.invokeAndWait {
            val state = LauncherState(Library(config), HostDialogs()) { error("unexpected exit") }
            for (percent in listOf(100, 125, 150)) {
                val density = Density(percent / 100f)
                val hashes = mutableSetOf<String>()
                fun shot(name: String, width: Int, height: Int, content: @androidx.compose.runtime.Composable () -> Unit) {
                    val scene = ImageComposeScene(width * percent / 100, height * percent / 100, density) {
                        StudioTheme(content)
                    }
                    try {
                        scene.render().use { image ->
                            checkNotNull(image.encodeToData()).use { png ->
                                assertTrue(hashes.add(releaseHash(png.bytes)))
                                Files.write(output.resolve("dpi-$percent-$name.png"), png.bytes)
                            }
                        }
                    } finally { scene.close() }
                }
                for (section in listOf(Section.HOME, Section.DONATE, Section.ABOUT)) {
                    state.page = section
                    shot(section.name, 1280, 720) { LauncherView(state) }
                }
                shot("QQ", 408, 496) { QQGroupContent(false) {} }
                shot("QQ-OFFLINE", 408, 496) { QQGroupContent(true) {} }
            }
        }
    }

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    @Test fun combinedConfirmationKeepsThreeDistinctActionsAtDesktopAndCompactWidths() {
        val pages = Files.createDirectories(Path.of("build", "page-previews"))
        EventQueue.invokeAndWait {
            for (width in listOf(540, 335)) {
                val scene = ImageComposeScene(width, 298) { StudioTheme {
                    Prompt("检测到原有存档。你可以只导入转译器，也可以先对比存档再决定是否替换。", "导入 LarpCity",
                        "只导入程序", "导入并对比存档", true) { error("unexpected click") }
                } }
                try {
                    scene.render().use { image ->
                        checkNotNull(image.encodeToData()).use { data ->
                            Files.write(pages.resolve("$width-confirm.png"), data.bytes)
                        }
                    }
                } finally { scene.close() }
            }
        }
    }

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    @Test fun heapSelectionRequiresExplicitChoiceAndShowsSharedImpact() {
        val pages = Files.createDirectories(Path.of("build", "page-previews"))
        val cards = listOf(HeapGpu("NVIDIA GeForce RTX 3060", "PCI 01:00.0", 8192),
            HeapGpu("NVIDIA GeForce RTX 3060", "PCI 02:00.0", 12288))
        EventQueue.invokeAndWait {
            val replies = mutableListOf<HeapGpu?>()
            val scene = ImageComposeScene(540, 378) { StudioTheme {
                HeapGpuPrompt("选择用于计算 Shader Heap 的显卡", cards, replies::add)
            } }
            fun click(x: Int, y: Int) {
                val point = Offset(x.toFloat(), y.toFloat())
                scene.sendPointerEvent(PointerEventType.Press, point, button = PointerButton.Primary)
                scene.sendPointerEvent(PointerEventType.Release, point, button = PointerButton.Primary)
                scene.render().close()
            }
            try {
                scene.render().close()
                click(458, 330)
                assertTrue(replies.isEmpty())
                click(150, 225)
                val now = System.nanoTime()
                scene.render(now).close()
                scene.render(now + 500_000_000L).use { image -> checkNotNull(image.encodeToData()).use {
                    Files.write(pages.resolve("heap-gpu.png"), it.bytes)
                } }
                click(458, 330)
                assertEquals(cards.last(), replies.single())
                click(320, 330)
                assertEquals(listOf(cards.last(), null), replies)
            } finally { scene.close() }

            val profile = HeapProfile(1L shl 30, "test", listOf("another.exe", "工具.exe"))
            val choices = mutableListOf<DialogChoice>()
            val shared = ImageComposeScene(540, 378) { StudioTheme {
                Prompt(profile.impact(cards.last()), "共享 NVIDIA 驱动配置", "确认修改共享配置", null, true, choices::add)
            } }
            try {
                shared.render().use { image -> checkNotNull(image.encodeToData()).use {
                    Files.write(pages.resolve("heap-shared.png"), it.bytes)
                } }
                for (x in listOf(330f, 445f)) {
                    val point = Offset(x, 330f)
                    shared.sendPointerEvent(PointerEventType.Press, point, button = PointerButton.Primary)
                    shared.sendPointerEvent(PointerEventType.Release, point, button = PointerButton.Primary)
                    shared.render().close()
                }
                assertEquals(listOf(DialogChoice.CANCEL, DialogChoice.ACCEPT), choices)
            } finally { shared.close() }
        }
    }

    @Test fun windowRasterizationPreservesNativeScaleAndExplicitBackend() {
        val defaults = Properties()
        configureLauncherRendering(defaults)
        assertEquals("SOFTWARE_FAST", defaults.getProperty("skiko.renderApi"))
        assertEquals(1, defaults.size)
        val explicit = Properties().apply { setProperty("skiko.renderApi", "OPENGL") }
        configureLauncherRendering(explicit)
        assertEquals("OPENGL", explicit.getProperty("skiko.renderApi"))
    }

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class)
    @Test fun readingAndSearchingAcrossTabsDoesNotChangeTheSelectedEngine() {
        val config = Files.createFile(dir.resolve("launcher.properties"))
        val output = Files.createDirectories(Path.of("build", "page-previews"))
        EventQueue.invokeAndWait {
            val app = LauncherState(Library(config), HostDialogs()) { error("unexpected exit") }
            app.launchTab = LaunchTab.KEYS
            val scene = ImageComposeScene(1280, 720) { StudioTheme { LauncherView(app) } }
            fun frame(label: String? = null) = scene.render().use { image ->
                if (label != null) checkNotNull(image.encodeToData()).use {
                    Files.write(output.resolve("read-$label.png"), it.bytes)
                }
            }
            fun click(x: Int, y: Int) {
                val position = Offset(x.toFloat(), y.toFloat())
                scene.sendPointerEvent(PointerEventType.Press, position, button = PointerButton.Primary)
                scene.sendPointerEvent(PointerEventType.Release, position, button = PointerButton.Primary)
                frame()
            }
            try {
                frame()
                click(372, 90) // LarpCity in the 1280 dp device row
                assertEquals(Guide.LARP.first, app.guides.current(app.launchTab))
                click(304, 256) // second chapter
                assertEquals(GuidePageId(Guide.LARP, 1), app.guides.current(app.launchTab))
                click(820, 92)
                val canvas = java.awt.Canvas()
                for (char in "f9") {
                    val event = AwtKey(canvas, AwtKey.KEY_TYPED, System.currentTimeMillis(), 0, AwtKey.VK_UNDEFINED, char)
                    scene.sendKeyEvent(KeyEvent(Key.Unknown, KeyEventType.Unknown, char.code, nativeEvent = event))
                    frame()
                }
                frame("search")
                click(436, 199)
                frame("result")
                assertEquals("快捷键和排查", app.guides.current(app.launchTab).chapter.title)
                click(718, 22) // launcher guide
                assertEquals(LaunchTab.GUIDE, app.launchTab)
                click(746, 468) // in-place extraction link inside the table
                assertEquals("原地解压", app.guides.current(app.launchTab).chapter.title)
                click(286, 210)
                click(746, 556) // program-only installation, one row lower now
                assertEquals("只补主程序", app.guides.current(app.launchTab).chapter.title)
                click(286, 210)
                click(945, 218) // link across the two tabs
                assertEquals(LaunchTab.KEYS, app.launchTab)
                assertEquals(Guide.COMPARE.first, app.guides.current(app.launchTab))
                assertEquals(VodkaAdapter, app.adapter)
                assertEquals("", Files.readString(config))
            } finally { scene.close() }
        }
    }

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    @Test fun guidesRenderForAllDevicesAndScaledCompactTables() {
        val config = Files.createFile(dir.resolve("launcher.properties"))
        val output = Files.createDirectories(Path.of("build", "page-previews"))
        EventQueue.invokeAndWait {
            val app = LauncherState(Library(config), HostDialogs()) { error("unexpected exit") }
            val choices = Guide.entries.map { it.first } + listOf(GuidePageId(Guide.LARP, 1),
                GuidePageId(Guide.PS, 2), Guide.START.resolve("#带入旧存档"), GuidePageId(Guide.VODKA, 3))
            for ((width, height, scale) in listOf(Triple(1280, 720, 1.25f), Triple(560, 420, 1.5f))) {
                val seen = mutableSetOf<String>()
                for (id in choices) {
                    app.guides.select(id)
                    app.launchTab = id.tab
                    val scene = ImageComposeScene((width * scale).toInt(), (height * scale).toInt(), Density(scale)) {
                        StudioTheme { LauncherView(app) }
                    }
                    try {
                        scene.render().use { image ->
                            checkNotNull(image.encodeToData()).use { png ->
                                assertTrue(seen.add(releaseHash(png.bytes)), id.anchor)
                                Files.write(output.resolve("guide-$width-${id.anchor}.png"), png.bytes)
                            }
                        }
                    } finally { scene.close() }
                }
            }
            assertEquals(VodkaAdapter, app.adapter)
            assertEquals("", Files.readString(config))
        }
    }

    @Test fun authorHomepageComesBeforeAllThreeRepositories() {
        assertEquals(AUTHOR_URL, aboutLinks.first().url)
        assertTrue(aboutLinks.first().description.contains("启动器作者的 B 站主页"))
        assertEquals(listOf("https://github.com/zhaibingye/VIctory-AISpeede-Launcher",
            "https://git.gtahub.st/skuza/vodka/releases", "https://git.larpcity.xyz/larpcity/larp/releases"), aboutLinks.drop(1).map { it.url })
        assertTrue(aboutLinks.all { it.description.isNotBlank() })
        assertEquals("https://space.bilibili.com/76477241", AUTHOR_URL)
        assertEquals("https://qm.qq.com/q/32a3v9eKHY", QQ_GROUP_URL)
        assertEquals("704480363", QQ_GROUP_NUMBER)
    }
}
