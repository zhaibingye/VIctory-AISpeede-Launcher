// SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.awt.Desktop
import java.nio.file.Path

// The launcher exits after the game window appears. A single local, script-free
// document keeps the current chapter and the rest of the handbook available.
internal fun openGuideCopy(page: GuidePageId) {
    Desktop.getDesktop().browse(writeGuideCopy(page, dataDir).toUri())
}

internal fun writeGuideCopy(page: GuidePageId, root: Path): Path {
    val file = root.resolve("Guides/VIctory-Guide.html")
    TorrentFiles.save(file, guideHtml(page))
    return file
}

private fun String.escapeHtml() = replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    .replace("\"", "&quot;")

internal fun guideHtml(current: GuidePageId): String = buildString {
    append("""<!doctype html><html lang="zh-CN"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'">
<title>VIctory · 启动器与按键教程</title><style>
*{box-sizing:border-box}body{margin:0;background:#f3f6f4;color:#16332f;font:16px/1.8 "Microsoft YaHei UI",sans-serif}
main{max-width:960px;margin:auto;padding:18px}nav,article{background:white;border:1px solid #d9e4de;border-radius:16px;margin:16px 0;padding:clamp(14px,3vw,32px)}
a,small{color:#006c58}a{ text-underline-offset:4px}h1{font-size:1.45em;margin:6px 0 16px}h2{font-size:1em}
kbd,b.step{font:inherit;font-weight:600;font-size:.95em;color:#006c58;background:#eef5f1;border:1px solid #c6ddd3;border-bottom-width:2px;border-radius:6px;padding:1px 5px;overflow-wrap:anywhere}
b.step{margin-right:8px}p{overflow-wrap:anywhere}table{border-collapse:collapse;width:100%}td,th{padding:10px;border-bottom:1px solid #d9e4de;text-align:left;overflow-wrap:anywhere}th{background:#eef5f1}
div.table{overflow:auto}table{min-width:510px}summary{cursor:pointer;color:#006c58;font-weight:bold}small{display:block}
nav a{display:inline-block;margin-right:16px}pre{background:#eef5f1;padding:10px}footer{display:flex;gap:20px;flex-wrap:wrap;margin-top:20px}
</style></head><body><main><nav id="contents"><details><summary>VIctory · 全部教程目录</summary>""")
    // Keep anchor targets visible even when the directory is collapsed.
    val pages = Guide.entries.flatMap { book ->
        append("<h2>${book.label}</h2>")
        book.chapters.indices.map { i ->
            val id = GuidePageId(book, i)
            append("<a href=\"#${id.anchor}\">${id.chapter.title.escapeHtml()}</a>")
            id
        }
    }
    append("</details></nav>")
    val start = pages.indexOf(current)
    for (id in pages.drop(start) + pages.take(start)) {
        append("<article id=\"${id.anchor}\"><small>${id.book.label} · ${id.number + 1} / ${id.book.chapters.size}</small>")
        append("<h1>${id.chapter.title.escapeHtml()}</h1>")
        val blocks = id.chapter.blocks
        fun write(spans: GuideText) {
            for (part in spans) {
                val text = part.text.escapeHtml()
                val link = part.link
                if (part.bold) append("<strong>")
                when {
                    part.key -> append("<kbd>$text</kbd>")
                    link != null -> {
                        val target = if (link.startsWith("https://")) link.escapeHtml() else "#${id.book.resolve(link).anchor}"
                        append("<a href=\"$target\">$text</a>")
                    }
                    else -> append(text)
                }
                if (part.bold) append("</strong>")
            }
        }
        for ((i, block) in blocks.withIndex()) {
            val next = blocks.getOrNull(i + 1)?.kind
            when (block.kind) {
                BlockKind.HEADER, BlockKind.ROW -> {
                    val head = block.kind == BlockKind.HEADER
                    if (head) append("<div class=\"table\"><table>")
                    val cell = if (head) "th" else "td"
                    append("<tr>")
                    for (value in block.cells) { append("<$cell>"); write(value); append("</$cell>") }
                    append("</tr>")
                    if (next != BlockKind.ROW) append("</table></div>")
                }
                BlockKind.TREE -> {
                    if (blocks.getOrNull(i - 1)?.kind != BlockKind.TREE) append("<pre>")
                    appendLine(block.plain.escapeHtml())
                    if (next != BlockKind.TREE) append("</pre>")
                }
                else -> {
                    append("<p>")
                    if (block.kind == BlockKind.STEP) append("<b class=\"step\">${block.step}</b>")
                    if (block.kind == BlockKind.BULLET) append("• ")
                    write(block.cells.single())
                    append("</p>")
                }
            }
        }
        append("<footer><a href=\"#contents\">返回目录</a>")
        id.offset(1)?.let { append("<a href=\"#${it.anchor}\">下一节 · ${it.chapter.title.escapeHtml()}</a>") }
        append("</footer></article>")
    }
    append("</main></body></html>")
}
