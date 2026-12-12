// SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class GuideBookTest {
    @Test fun everyArticleHasContentAndAllRelativeLinksResolve() {
        val paths = Guide.entries.map { it.path }.distinct()
        assertEquals(6, paths.size)
        for (path in paths) {
            val resource = checkNotNull(javaClass.getResourceAsStream("/docs/$path"))
            assertContentEquals(Files.readAllBytes(Path.of("docs", path)), resource.use { it.readBytes() })
        }
        for (guide in Guide.entries) {
            val sections = guide.chapters
            assertTrue(sections.size >= 4, guide.label)
            for (chapter in sections) {
                assertTrue(chapter.blocks.isNotEmpty())
                for (block in chapter.blocks) {
                    if (block.kind == BlockKind.ROW) assertEquals(block.headers.size, block.cells.size)
                    for (url in block.cells.flatten().mapNotNull { it.link }) {
                        if (url.startsWith("https://")) assertEquals("github.com", URI(url).host)
                        else assertTrue(guide.resolve(url).chapter.title.isNotBlank(), url)
                    }
                    assertFalse(block.plain.contains("]("), block.plain)
                    assertFalse(block.plain.contains("**"), block.plain)
                }
            }
        }
        assertEquals("只改一个键", Guide.LARP.resolve("README.md#只改一个键").chapter.title)
        assertEquals("带入旧存档", Guide.START.resolve("#带入旧存档").chapter.title)
    }

    @Test fun browsingDoesNotChangeLaunchSelectionAndTheTwoTabsKeepTheirPlace() {
        val reader = GuideReader(LarpAdapter)
        assertEquals(Guide.LARP, reader.current(LaunchTab.KEYS).book)
        val saves = Guide.START.resolve("#带入旧存档")
        reader.select(saves)
        reader.select(Guide.PS.first)
        assertEquals(Guide.PS.first, reader.current(LaunchTab.KEYS))
        assertEquals(saves, reader.current(LaunchTab.GUIDE))
        reader.follow(DarnerAdapter)
        assertEquals(Guide.DARNER.first, reader.current(LaunchTab.KEYS))
        assertEquals(saves, reader.current(LaunchTab.GUIDE))
        assertNull(Guide.DARNER.first.offset(-1))
        assertEquals("步行和互动", Guide.DARNER.first.offset(1)?.chapter?.title)
    }

    @Test fun searchCoversBothLayoutsAndTutorialsWithoutMatchingSourceUrls() {
        assertTrue(findGuides("  f9 ", Guide.LARP).first().page.book == Guide.LARP)
        assertTrue(findGuides("F9", Guide.LARP).any { it.page.book == Guide.DARNER })
        assertTrue(findGuides("导出存档", Guide.DARNER).any { it.page.book == Guide.START && it.block > 0 })
        assertTrue(findGuides("github.com", Guide.START).isEmpty())
        assertTrue(findGuides(" ", Guide.START).isEmpty())
        assertTrue(findGuides("起落架", Guide.FLIGHT).any { it.page.book == Guide.FLIGHT })
    }

    @Test fun controllerViewsShowTheChosenColumnAndTouchpadSection() {
        for (device in listOf(Guide.PS, Guide.XBOX)) {
            val firstTable = device.chapters[1].blocks.first { it.kind == BlockKind.HEADER }
            assertEquals(listOf("手指放在哪里", if (device == Guide.PS) "PlayStation" else "Xbox"), firstTable.headers)
            assertEquals(device == Guide.PS, device.chapters.any { it.title.contains("触摸板") })
        }
        val compare = Guide.COMPARE.first.chapter
        assertTrue(compare.blocks.any { it.kind == BlockKind.ROW && it.cells.map { c -> c.plain() } ==
            listOf("按下 LS", "L3", "Ctrl", "Shift") })
    }

    @Test fun offlineDocumentHasAllChaptersBeginsAtSelectionAndContainsNoActiveContent() {
        val page = Guide.LARP.resolve("#驾驶和下车")
        val preview = Path.of("build", "page-previews").toAbsolutePath()
        val path = writeGuideCopy(page, preview)
        assertEquals(preview.resolve("Guides/VIctory-Guide.html"), path)
        val html = Files.readString(path)
        val anchors = Regex(""" id="([^"]+)"""").findAll(html).map { it.groupValues[1] }.toList()
        assertEquals(page.anchor, anchors[1])
        assertEquals(Guide.entries.sumOf { it.chapters.size } + 1, anchors.distinct().size)
        for (match in Regex("""href="#([^"]+)"""").findAll(html)) assertContains(anchors, match.groupValues[1])
        assertFalse(html.contains("<script", ignoreCase = true))
        assertFalse(html.contains(" src="))
        assertContains(html, "<kbd>F10</kbd>")
        assertContains(html, "Mouse &amp; keyboard")
        assertContains(html, "└─ storage")
        assertEquals(Regex("<table>").findAll(html).count(), Regex("</table>").findAll(html).count())
        assertEquals(path, writeGuideCopy(Guide.START.first, preview))
        assertContains(Files.readString(path), "<h1>从这里开始</h1>")
    }
}
