// Copyright (C) 烨染霜华. SPDX-License-Identifier: GPL-3.0-only
package launcher

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.IOException
import java.io.InterruptedIOException
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets.UTF_8
import javax.net.ssl.HttpsURLConnection

private const val CLOUD_HOST = "yp.shapi.vip"
private const val CLOUD_SITE = "https://$CLOUD_HOST"
private const val SHARE_ID = "JmtD"
internal const val MANUAL_DOWNLOAD_URL = "$CLOUD_SITE/s/$SHARE_ID"
internal const val CLOUD_SOURCE_LABEL = "备用网盘"
internal const val MAX_RELEASE_ARCHIVE_BYTES = 8L shl 30

internal enum class CloudPackage(val folder: String) { LAUNCHER("启动器"), TRANSLATOR("转译器") }
internal data class CloudReleaseFile(val product: CloudPackage, val version: LauncherVersion, val release: Release, val size: Long)

/** Public Cloudreve v4 share. No account, arbitrary URLs, credentials, or off-site redirects. */
internal class CloudReleaseSource(private val open: (URI) -> HttpsURLConnection = Releases::connect) {
    companion object {
        val official = CloudReleaseSource()
        private const val SHARE = "cloudreve://$SHARE_ID@share/"
        private const val API = "$CLOUD_SITE/api/v4"
        private val launcherZip = Regex("VIctoryLauncher-v([0-9.]+)-windows-x64\\.zip", RegexOption.IGNORE_CASE)
        private val translatorZip = Regex("Victory-AISpeed-XSS-(beta\\.)?([0-9.]+)-windows-x64\\.zip", RegexOption.IGNORE_CASE)
        private val order = compareBy<CloudReleaseFile>({ it.version }, { !it.release.prerelease })
    }

    fun latest(product: CloudPackage): CloudReleaseFile {
        val files = list(product)
        val newest = files.maxWithOrNull(order) ?: throw IOException("网盘「${product.folder}」中没有命名可识别的 Windows x64 ZIP。")
        releaseCheck(files.count { order.compare(it, newest) == 0 } == 1) { "网盘「${product.folder}」中的最新版 ZIP 不唯一。" }
        return newest
    }

    fun matching(product: CloudPackage, release: Release, control: TransferControl): CloudReleaseFile =
        list(product, control).singleOrNull { it.release == release }
            ?: throw IOException("网盘没有唯一的已确认版本 ${release.tag}（${release.name}）；请重新检查版本，不会自动改用其他版本。")

    private fun list(product: CloudPackage, control: TransferControl? = null): List<CloudReleaseFile> {
        val dir = SHARE + encode(product.folder)
        val candidates = mutableListOf<CloudReleaseFile>()
        var cursor: String? = null
        val seen = mutableSetOf<String>()
        repeat(50) { page ->
            val query = "uri=${encode(dir)}&page_size=100" + (cursor?.let { "&next_page_token=${encode(it)}" } ?: "&page=$page")
            val data = json(URI.create("$API/file?$query"), control)
            val entries = data["files"]?.takeIf { it.isJsonArray }?.asJsonArray ?: throw IOException("网盘目录没有文件列表。")
            releaseCheck(entries.size() <= 100) { "网盘分页大小异常。" }
            for (entry in entries) {
                val item = entry.takeIf { it.isJsonObject }?.asJsonObject ?: throw IOException("无效的网盘目录条目。")
                if (item["type"].toString() != "0") continue // only plain files, never a folder/archive job
                val name = item["name"]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString ?: continue
                val size = item["size"]?.toString()?.toLongOrNull()?.takeIf { it in 1..MAX_RELEASE_ARCHIVE_BYTES } ?: continue
                parse(product, name, size)?.let(candidates::add)
            }
            val pagination = data.get("pagination")?.takeIf { it.isJsonObject }?.asJsonObject
                ?: throw IOException("网盘目录没有分页信息。")
            val next = pagination["next_token"]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString?.ifEmpty { null }
            cursor = next
            if (next != null) {
                releaseCheck(next.length <= 4096 && seen.add(next)) { "网盘分页游标异常。" }
            } else {
                val total = pagination["total_items"]?.toString()?.toLongOrNull()
                val listedPageSize = pagination["page_size"]?.toString()?.toIntOrNull()?.takeIf { it in 1..100 } ?: 100
                if (pagination["is_cursor"].toString() == "true" || total == null || total <= (page + 1L) * listedPageSize)
                    return candidates
            }
        }
        throw IOException("网盘版本列表超出检查范围。")
    }

    private fun parse(product: CloudPackage, name: String, size: Long): CloudReleaseFile? {
        if (name.length > 120) return null
        val (version, beta) = when (product) {
            CloudPackage.LAUNCHER -> (launcherZip.matchEntire(name)?.groupValues?.get(1) ?: return null) to false
            CloudPackage.TRANSLATOR -> {
                val match = translatorZip.matchEntire(name) ?: return null
                match.groupValues[2] to match.groupValues[1].isNotEmpty()
            }
        }
        val number = LauncherVersion.parse(version) ?: return null
        val release = Release("v$number${if (beta) "-beta" else ""}", beta, name)
        return CloudReleaseFile(product, number, release, size)
    }

    fun <T> download(file: CloudReleaseFile, control: TransferControl, receive: (HttpsURLConnection) -> T): T {
        val name = file.release.name
        val fileUri = SHARE + encode(file.product.folder) + "/" + encode(name)
        val body = JsonObject().apply {
            add("uris", JsonArray().apply { add(fileUri) })
            addProperty("download", true)
        }.toString().toByteArray(UTF_8)
        val urls = json(URI.create("$API/file/url"), control, body).get("urls")
        val link = urls?.takeIf { it.isJsonArray }?.asJsonArray?.singleOrNull()?.takeIf { it.isJsonObject }
            ?.asJsonObject?.get("url")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
            ?: throw IOException("网盘未返回唯一下载地址。")
        val uri = try { URI.create(link) } catch (_: IllegalArgumentException) { throw IOException("网盘下载地址格式无效。") }
        releaseCheck(uri.rawPath?.startsWith("/api/v4/file/content/") == true && uri.path.substringAfterLast('/') == name) {
            "网盘下载地址不对应所选 ZIP。"
        }
        return exchange(uri, control) { connection ->
            releaseCheck(connection.getHeaderField("Content-Range") == null &&
                (connection.getHeaderField("Content-Encoding")?.equals("identity", true) != false) &&
                (connection.contentLengthLong < 0 || connection.contentLengthLong == file.size)) { "网盘下载长度或编码与清单不一致。" }
            receive(connection)
        }
    }

    private fun json(uri: URI, control: TransferControl?, post: ByteArray? = null): JsonObject =
        exchange(uri, control, post) { c ->
            val bytes = c.inputStream.use { it.readReleaseResponse(2 shl 20) { checkpoint(control) } }
            try {
                val root = JsonParser.parseString(bytes.toString(UTF_8)).asJsonObject
                releaseCheck(root["code"].toString() == "0") { "网盘公开接口返回错误（${root["code"]}）。" }
                root.getAsJsonObject("data") ?: throw IOException("网盘公开接口缺少数据。")
            } catch (e: RuntimeException) { throw IOException("无法读取网盘公开接口。", e) }
        }

    private fun <T> exchange(uri: URI, control: TransferControl?, post: ByteArray? = null,
                             body: (HttpsURLConnection) -> T): T {
        releaseCheck(uri.scheme == "https" && uri.host.equals(CLOUD_HOST, true) && uri.port in setOf(-1, 443) &&
            uri.userInfo == null && uri.fragment == null) { "拒绝使用备用网盘域名之外的地址。" }
        checkpoint(control)
        val c = open(uri)
        try {
            c.instanceFollowRedirects = false
            c.useCaches = false
            c.connectTimeout = 5_000
            c.readTimeout = 5_000
            c.setRequestProperty("Accept-Encoding", "identity")
            if (post != null) {
                c.requestMethod = "POST"
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                c.setFixedLengthStreamingMode(post.size)
                c.outputStream.use { it.write(post) }
            }
            val status = c.responseCode
            checkpoint(control)
            releaseCheck(status == 200) { "备用网盘 HTTP $status。" }
            return body(c)
        } finally { c.disconnect() }
    }

    private fun encode(value: String) = URLEncoder.encode(value, UTF_8).replace("+", "%20")
    private fun checkpoint(control: TransferControl?) {
        control?.checkpoint()
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("备用网盘请求已中断。")
    }
}

/** Keep previous network diagnostics and expose the manual fallback only after the final source failed. */
internal fun <T> cloudFallback(previous: IOException? = null, action: () -> T): T {
    if (Thread.currentThread().isInterrupted) throw InterruptedIOException("备用网盘请求已中断。")
    try { return action() } catch (e: IOException) {
        if (Thread.currentThread().isInterrupted) throw e
        throw ReleaseSourcesExhausted(listOfNotNull(previous?.message, "$CLOUD_SOURCE_LABEL 下载或检查失败：${e.message}").joinToString("\n"), e)
            .also { if (previous != null) it.addSuppressed(previous) }
    }
}
