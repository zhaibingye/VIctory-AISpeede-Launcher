// SPDX-License-Identifier: GPL-3.0-only
package launcher

import androidx.compose.ui.ImageComposeScene
import java.awt.Dimension
import java.awt.EventQueue
import java.nio.file.Files
import java.nio.file.Path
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
                state.page = Section.ABOUT; render("ABOUT")
                assertEquals(8, pages.size)
            }
        }
    }
}
