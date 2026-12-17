// SPDX-License-Identifier: GPL-3.0-only
package launcher

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets.UTF_8
import javax.net.ssl.HttpsURLConnection

/** Public Cloudreve share. Resolve a fresh temporary link on each retry, never persist it. */
internal class CloudReleaseSource(private val open: (URI) -> HttpsURLConnection) {
    companion object {
        private const val API = "https://yp.shapi.vip/api/v4/file"
        private const val ROOT = "cloudreve://nbHa:035jwmqi@share/"
        private val zip = Regex("""VIctoryLauncher-v([0-9.]+)-windows-x64\.zip""")
    }

    private fun json(query: String, control: TransferControl?, body: JsonObject? = null): JsonObject {
        DownloadHttp.checkRequest(control)
        val c = open(URI.create(API + query))
        try {
            c.instanceFollowRedirects = false
            c.connectTimeout = 5000
            c.readTimeout = 8000
            c.useCaches = false
            if (body != null) {
                c.requestMethod = "POST"
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(body.toString().toByteArray(UTF_8)) }
            }
            releaseCheck(c.responseCode == 200) { "网盘 HTTP ${c.responseCode}" }
            val bytes = c.inputStream.use { it.readReleaseResponse(2 shl 20) { DownloadHttp.checkRequest(control) } }
            val response = JsonParser.parseString(bytes.toString(UTF_8)).asJsonObject
            releaseCheck(response["code"].toString() == "0") { "网盘接口返回错误 ${response["code"]}" }
            return response["data"]?.asJsonObject ?: throw IOException("网盘缺少文件信息。")
        } catch (e: TransferInterrupted) { throw e }
          catch (e: RuntimeException) { throw IOException("网盘返回格式异常。", e) }
        finally { c.disconnect() }
    }

    private fun list(control: TransferControl?): List<LauncherVersion> {
        val versions = mutableListOf<LauncherVersion>()
        val seen = mutableSetOf<String>()
        var token: String? = null
        repeat(50) { page ->
            val cursor = token?.let { "next_page_token=" + URLEncoder.encode(it, UTF_8) } ?: "page=$page"
            val data = json("?uri=${URLEncoder.encode(ROOT, UTF_8)}&page_size=100&$cursor", control)
            val files = data["files"] as? JsonArray ?: throw IOException("网盘缺少文件列表。")
            for (entry in files) {
                val file = entry as? JsonObject ?: continue
                if (file["type"].toString() != "0" || (file["size"].toString().toLongOrNull() ?: 0) <= 0) continue
                val version = zip.matchEntire(file.githubText("name") ?: continue)?.groupValues?.get(1) ?: continue
                LauncherVersion.parse(version)?.let(versions::add)
            }
            val pagination = data["pagination"] as? JsonObject ?: throw IOException("网盘缺少分页信息。")
            token = pagination.githubText("next_token")?.ifEmpty { null }
            if (token != null) {
                releaseCheck(seen.add(checkNotNull(token))) { "网盘返回重复分页。" }
            } else if (pagination["is_cursor"].toString() == "true" ||
                (pagination["total_items"].toString().toLongOrNull() ?: 0) <= (page + 1L) * 100) return versions
        }
        throw IOException("网盘目录超过分页上限。")
    }

    fun latest(): LauncherVersion {
        val versions = list(null)
        val latest = versions.maxOrNull() ?: throw IOException("网盘未找到完整的 Windows x64 启动器包。")
        releaseCheck(versions.count { it == latest } == 1) { "网盘最新版不唯一。" }
        return latest
    }

    fun resolve(candidate: LauncherUpdates.Candidate, control: TransferControl): String {
        val name = candidate.release.name
        releaseCheck(list(control).count { it == candidate.version } == 1) { "网盘未找到唯一的 $name，请手动选择其他下载源。" }
        val body = JsonObject().apply {
            add("uris", JsonArray().apply { add(ROOT + name) })
            addProperty("download", true)
        }
        val urls = json("/url", control, body)["urls"] as? JsonArray
        val link = (urls?.singleOrNull() as? JsonObject)?.githubText("url") ?: throw IOException("未获取到网盘下载地址。")
        val uri = try { URI.create(link) } catch (_: IllegalArgumentException) { throw IOException("网盘地址无效。") }
        releaseCheck(uri.host == "yp.shapi.vip" && uri.path.startsWith("/api/v4/file/content/") &&
            uri.path.substringAfterLast('/') == name) { "网盘地址与所选版本不符。" }
        return link
    }
}
