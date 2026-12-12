// Copyright (C) 烨染霜华. SPDX-License-Identifier: GPL-3.0-only
@file:Suppress("DEPRECATION") // The desktop package uses classpath resources.
package launcher

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.DialogWindow
import androidx.compose.ui.window.rememberDialogState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Image as SkiaImage
import java.awt.Desktop
import java.awt.GraphicsEnvironment
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.net.URI

internal const val QQ_GROUP_NUMBER = "704480363"
internal const val QQ_GROUP_URL = "https://qm.qq.com/q/32a3v9eKHY"
internal const val AUTHOR_URL = "https://space.bilibili.com/76477241"

internal data class AboutLink(val url: String, val description: String)
internal val aboutLinks = listOf(
    AboutLink(AUTHOR_URL, "这是启动器作者的 B 站主页，点击查看视频和动态。"),
    AboutLink(LAUNCHER_REPOSITORY, "VIctory 启动器的源码、使用说明和 Windows 便携版下载。"),
    AboutLink("https://github.com/${DarnerAdapter.repo}", "Darner 转译器的源码和发行版本。主机模式与画面选项可在游戏内调整。"),
    AboutLink("https://github.com/${LarpAdapter.repo}", "LarpCity 转译器的完整安装包和使用指南，提供 XSS 和 XSX 两个启动入口。")
)

private suspend fun browse(url: String) = withContext(Dispatchers.IO) {
    try {
        Desktop.getDesktop().browse(URI(url))
        true
    } catch (_: Exception) { false }
}

@Composable internal fun AboutPage(app: LauncherState) {
    val scope = rememberCoroutineScope()
    fun open(url: String) {
        scope.launch {
            if (!browse(url)) app.dialogs.message("无法打开默认浏览器，请复制下方地址访问。\n$url", "打开链接")
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("关于 VIctory Launcher", style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold, color = Ink)
        Pill("v${LauncherUpdates.current}", true)
    }
    for (link in aboutLinks) {
        if (link.url == AUTHOR_URL) {
            LinkCard("$ORIGINAL_AUTHOR · B 站主页", link.description, { open(link.url) }, Color(0xFFFFEDF3)) {
                Symbol(Mark.TV, Modifier.size(27.dp), Color(0xFFD64176))
            }
        } else {
            LinkCard(link.url.removePrefix("https://github.com/"), link.description, { open(link.url) }) {
                Image(painterResource("icons/mark-github-24.svg"), "GitHub", Modifier.size(28.dp))
            }
        }
    }
}

@Composable private fun LinkCard(title: String, description: String, open: () -> Unit,
                                 background: Color = Mist, icon: @Composable () -> Unit) {
    Surface(onClick = open, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp),
        color = Paper, border = BorderStroke(1.dp, Line)) {
        Row(Modifier.padding(18.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Box(Modifier.size(48.dp).background(background, RoundedCornerShape(14.dp)),
                contentAlignment = Alignment.Center) { icon() }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(title, color = Ink, fontSize = 17.sp, lineHeight = 24.sp, fontWeight = FontWeight.Bold)
                Body(description)
            }
            Symbol(Mark.LINK, Modifier.size(20.dp))
        }
    }
}

private enum class Payment(val title: String, val resource: String) {
    WECHAT("微信支付", "donate/wx.png"), ALIPAY("支付宝", "donate/zfb.jpg")
}

@Composable internal fun DonatePage() {
    var enlarged by remember { mutableStateOf<Payment?>(null) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        IconTile(Mark.HEART)
        Text("打赏作者", color = Ink, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
    }
    Body("感谢你对${ORIGINAL_AUTHOR}的支持。打赏完全自愿，所有功能均可免费使用。")
    Tiles(Payment.entries, threshold = 650.dp) { payment ->
        Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp), color = Paper,
            border = BorderStroke(1.dp, Line)) {
            Column(Modifier.padding(18.dp), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(payment.title, Modifier.weight(1f), color = Ink, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                    TextButton(onClick = { enlarged = payment }) { Text("放大查看") }
                }
                PaymentImage(payment, Modifier.fillMaxWidth().height(418.dp)
                    .clickable(role = Role.Button, onClickLabel = "放大收款码") { enlarged = payment })
            }
        }
    }
    enlarged?.let { payment ->
        val screen = remember { GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds }
        DialogWindow(onCloseRequest = { enlarged = null }, icon = launcherIcon(), title = "${payment.title} · $ORIGINAL_AUTHOR",
            state = rememberDialogState(width = minOf(620, screen.width).dp, height = minOf(860, screen.height).dp)) {
            StudioTheme { PaymentImage(payment, Modifier.fillMaxSize().background(Paper).padding(12.dp)) }
        }
    }
}

@Composable private fun PaymentImage(payment: Payment, modifier: Modifier) {
    Image(painterResource(payment.resource), "$ORIGINAL_AUTHOR 的${payment.title}收款码",
        modifier, contentScale = ContentScale.Fit)
}

@Composable internal fun QQGroupDialog(close: () -> Unit) {
    val screen = remember { GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds }
    DialogWindow(onCloseRequest = close, icon = launcherIcon(), title = "加入 QQ 群",
        state = rememberDialogState(width = minOf(424, screen.width).dp, height = minOf(536, screen.height).dp)) {
        var failed by remember { mutableStateOf(false) }
        // Browser handoff happens once per opening. The invitation stays usable offline.
        LaunchedEffect(Unit) { failed = !browse(QQ_GROUP_URL) }
        StudioTheme { QQGroupContent(failed, close) }
    }
}

@Composable internal fun QQGroupContent(failed: Boolean, close: () -> Unit) {
    var copyLabel by remember { mutableStateOf("复制群号") }
    val original = remember {
        val bytes = checkNotNull(HostDialogs::class.java.getResourceAsStream("/community/qq-group.png")).use { it.readBytes() }
        SkiaImage.makeFromEncoded(bytes).toComposeImageBitmap()
    }
    Column(Modifier.fillMaxSize().background(Paper).verticalScroll(rememberScrollState())
        .padding(18.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("神偷奶爸6？启动！", color = Ink, fontSize = 21.sp, fontWeight = FontWeight.Bold)
        SelectionContainer { Text("QQ群号  $QQ_GROUP_NUMBER", color = Accent, fontSize = 18.sp, fontWeight = FontWeight.Bold) }
        // Show the code and its quiet zone directly from the unmodified 1284 × 2280 invitation.
        Canvas(Modifier.sizeIn(maxWidth = if (failed) 276.dp else 304.dp).fillMaxWidth().aspectRatio(1f)
            .semantics { contentDescription = "QQ群 $QQ_GROUP_NUMBER 的入群二维码" }) {
            val edge = size.minDimension.toInt()
            drawImage(original, srcOffset = IntOffset(156, 698), srcSize = IntSize(972, 972),
                dstSize = IntSize(edge, edge), filterQuality = FilterQuality.Medium)
        }
        Body(if (failed) "浏览器打开失败，请用手机 QQ 扫码或复制链接。" else "用手机 QQ 扫码，或搜索群号加入。")
        if (failed) SelectionContainer { Body(QQ_GROUP_URL, color = Accent) }
        Actions {
            Action(copyLabel, {
                copyLabel = runCatching {
                    Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(QQ_GROUP_NUMBER), null)
                    "已复制群号"
                }.getOrDefault("复制失败，请重试")
            }, primary = true)
            Action("关闭", close)
        }
    }
}
