package launcher

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Path
import java.time.Instant
import javax.net.ssl.HttpsURLConnection

internal data class Release(val tag: String, val prerelease: Boolean, val name: String, val build: EngineBuild? = null) {
    val label get() = "${build?.title} · $tag" + if (build?.adapter != VodkaAdapter) ""
        else if (tag in VodkaAdapter.verifiedTags) " · 已验证" else " · 待验证"
    val key get() = "$tag/$name"
}

internal class ReleaseSourcesExhausted(message: String, cause: IOException?) : IOException(message, cause)

internal fun JsonObject.githubText(key: String): String? =
    get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
internal fun JsonObject.githubFlag(key: String): Boolean? =
    get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean

/** Bounded metadata reads share the same cancellation rule for every source. */
internal fun InputStream.readReleaseResponse(limit: Int, checkpoint: () -> Unit): ByteArray {
    val checked = object : FilterInputStream(this) {
        override fun read(): Int {
            checkpoint()
            return super.read().also { checkpoint() }
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            checkpoint()
            return super.read(b, off, len).also { checkpoint() }
        }
    }
    return checked.readNBytes(limit + 1).also {
        releaseCheck(it.size <= limit) { "下载源响应超过允许大小。" }
    }
}

internal object Releases {
    private fun api(adapter: TranslatorAdapter) = "https://api.github.com/repos/${adapter.repo}/releases"
    private val reserved = Regex("CON|PRN|AUX|NUL|CONIN\\$|CONOUT\\$|CLOCK\\$|(?:COM|LPT)[0-9¹²³]", RegexOption.IGNORE_CASE)

    private data class Published(val time: Instant, val id: Long, val meta: JsonObject)
    private val publicationOrder = compareBy<Published>({ it.time }, { it.id })

    fun history(adapter: TranslatorAdapter, log: (String) -> Unit,
                priority: DownloadPriority = DownloadPriority.GITHUB,
                open: (URI) -> HttpsURLConnection = DownloadHttp::connect): List<Release> =
        cycleSources("获取${adapter.title}版本", priority, log) { source, _ ->
            historyFromGitHub(adapter, source.proxy, log, open)
        }

    /** Each attempt reads a coherent list from one source: never combine pages from different caches. */
    private fun historyFromGitHub(adapter: TranslatorAdapter, proxy: Boolean, log: (String) -> Unit, open: (URI) -> HttpsURLConnection): List<Release> {
        val published = mutableListOf<Published>()
        for (page in 1..1000) {
            val count = request("${api(adapter)}?per_page=100&page=$page", proxy, open) { bytes ->
                parseJson(bytes) { json ->
                    val entries = json.asJsonArray
                    for (entry in entries) {
                        val meta = entry.asJsonObject
                        if (meta.githubFlag("draft") != false) continue
                        val time = meta.githubText("published_at") ?: continue
                        published.add(Published(Instant.parse(time), meta["id"].asLong, meta))
                    }
                    entries.size()
                }
            }
            if (count < 100) {
                val versions = published.sortedWith(publicationOrder.reversed()).flatMap {
                    try { select(adapter, it.meta) } catch (_: IOException) { emptyList() }
                }.distinctBy { it.key }
                val best = versions.firstOrNull() ?: fail("未找到带 Windows x64 便携包的转译器版本")
                log("最新可下载版本：${best.tag} · ${best.name}")
                return versions
            }
        }
        fail("Release history is too large to determine the latest release safely")
    }

    private fun select(adapter: TranslatorAdapter, meta: JsonObject): List<Release> {
        if (meta.githubFlag("draft") != false || meta.githubFlag("prerelease") != false ||
            meta.githubText("published_at") == null) return emptyList()
        val tag = meta.githubText("tag_name") ?: fail("Missing release tag")
        val assets = uploadedAssets(meta)
        if (adapter == VodkaAdapter && assets.count { it == "SHA256SUMS.txt" } != 1) return emptyList()
        return adapter.variants.mapNotNull { variant ->
            val asset = assets.singleOrNull { it == adapter.asset(tag, variant) } ?: return@mapNotNull null
            Release(tag, false, asset, EngineBuild(adapter, variant)).also(::validateIdentity)
        }
    }

    internal fun uploadedAssets(meta: JsonObject): List<String> {
        val entries = meta["assets"] as? JsonArray ?: fail("Invalid GitHub assets list")
        return entries.mapNotNull { entry ->
            val asset = entry as? JsonObject ?: fail("Invalid GitHub asset metadata")
            val state = asset.githubText("state") ?: fail("Missing GitHub asset state")
            if (state != "uploaded") return@mapNotNull null
            asset.githubText("name") ?: fail("Missing GitHub asset name")
        }
    }

    /** The UI can construct this on the EDT. Files, locks and connections are opened only by run/cancel. */
    internal fun transfer(release: Release, destination: Path, priority: DownloadPriority = DownloadPriority.AUTO.resolved()): ManagedTransfer =
        ReleaseTransfer(release, destination, stateDir.resolve("engine-transfers"), priority = priority)

    fun install(release: Release, destination: Path, log: (String) -> Unit): Path =
        transfer(release, destination).run(TransferControl({}), log)

    internal fun safePart(s: String): Boolean = s.isNotBlank() && s.length <= 255 && s != "." && s != ".." &&
        !s.endsWith('.') && !s.endsWith(' ') && s.none { it.code < 32 || it in "<>:\"/\\|?*" } &&
        !reserved.matches(s.substringBefore('.').trimEnd(' '))

    internal fun validateIdentity(release: Release) {
        val build = release.build ?: fail("缺少转译器信息")
        if (!safePart(release.tag) || release.prerelease || !safePart(release.name) ||
            build.variant !in build.adapter.variants || release.name != build.adapter.asset(release.tag, build.variant))
            fail("Unsafe or unsupported release identity")
    }

    /** One complete retry in the same order, always starting with the selected source. */
    internal fun <T> cycleSources(label: String, priority: DownloadPriority, log: (String) -> Unit = {},
                                  control: TransferControl? = null, action: (ReleaseSource, String) -> T): T {
        val sources = priority.sources()
        var last: IOException? = null
        val failures = mutableListOf<String>()
        repeat(RELEASE_ROUNDS) { round ->
            for (source in sources) {
                DownloadHttp.checkRequest(control)
                val detail = "${source.title} (${round + 1}/$RELEASE_ROUNDS)"
                log("$label：$detail")
                try { return action(source, detail) }
                catch (e: IOException) {
                    DownloadHttp.checkRequest(control)
                    last = e
                    val note = "$detail：${(e.localizedMessage ?: e.toString()).take(700)}"
                    failures += note
                    log("$label：$note")
                }
            }
        }
        val order = sources.joinToString(" → ") { it.title }
        throw ReleaseSourcesExhausted("$label：$order 已尝试 $RELEASE_ROUNDS 轮，均未成功。\n${failures.joinToString("\n")}", last)
    }

    internal fun <T> releaseJson(url: String, proxy: Boolean, open: (URI) -> HttpsURLConnection, decode: (JsonObject) -> T): T =
        request(url, proxy, open) { bytes ->
            parseJson(bytes) { decode(it.asJsonObject) }
        }

    private fun <T> request(url: String, proxy: Boolean, open: (URI) -> HttpsURLConnection = DownloadHttp::connect, body: (ByteArray) -> T): T =
        DownloadHttp.exchange(url, proxy, HttpContent.RELEASE_JSON, null, emptyMap(), open) { c, status ->
            if (status != 200) fail("HTTP $status from ${c.url.host}")
            val limit = 16 shl 20
            val bytes = c.inputStream.use { it.readReleaseResponse(limit) { DownloadHttp.checkRequest(null) } }
            body(bytes)
        }

    private fun <T> parseJson(bytes: ByteArray, decode: (JsonElement) -> T): T = try {
        decode(JsonParser.parseString(bytes.toString(UTF_8)))
    } catch (e: TransferInterrupted) { throw e }
      catch (e: RuntimeException) { throw IOException("Invalid GitHub release metadata", e) }

    internal fun vodkaDigest(release: Release, proxy: Boolean, control: TransferControl,
                             open: (URI) -> HttpsURLConnection): String {
        val url = assetUrl(release).substringBeforeLast('/') + "/SHA256SUMS.txt"
        return DownloadHttp.exchange(url, proxy, HttpContent.RELEASE_FILE, control, emptyMap(), open) { c, status ->
            if (status != 200) fail("VODKA 校验表下载失败 HTTP $status")
            val text = c.inputStream.use { it.readReleaseResponse(64 * 1024, control::checkpoint) }
                .toString(UTF_8).removePrefix("\uFEFF")
            val line = Regex("""([a-fA-F0-9]{64})\s+\*?vodka-win64\.zip""")
            text.lineSequence().mapNotNull { line.matchEntire(it.trim())?.groupValues?.get(1) }
                .singleOrNull()?.lowercase() ?: fail("VODKA 校验表缺少唯一的 $VODKA_ZIP 摘要")
        }
    }

    private fun segment(s: String) = URLEncoder.encode(s, UTF_8).replace("+", "%20")
    internal fun assetUrl(release: Release) = "https://github.com/${requireNotNull(release.build).adapter.repo}/releases/download/${segment(release.tag)}/${segment(release.name)}"
    private fun fail(message: String): Nothing = throw IOException(message)
}
