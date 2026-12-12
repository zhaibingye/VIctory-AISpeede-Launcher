package launcher

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Path
import java.time.Instant
import java.util.Locale
import javax.net.ssl.HttpsURLConnection

internal data class Release(val tag: String, val prerelease: Boolean, val name: String, val build: EngineBuild? = null) {
    val label get() = "${build?.title} · $tag"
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
    private const val PROXY = "https://gh-proxy.com/"
    private const val CONNECT_TIMEOUT = 5_000
    private const val READ_TIMEOUT = 4_000
    private val reserved = Regex("CON|PRN|AUX|NUL|CONIN\\$|CONOUT\\$|CLOCK\\$|(?:COM|LPT)[0-9¹²³]", RegexOption.IGNORE_CASE)
    private val githubHosts = setOf("api.github.com", "github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com", "github-releases.githubusercontent.com")

    private data class Published(val time: Instant, val id: Long, val meta: JsonObject)
    private val publicationOrder = compareBy<Published>({ it.time }, { it.id })

    fun history(adapter: TranslatorAdapter, log: (String) -> Unit,
                priority: DownloadPriority = DownloadPriority.GITHUB,
                open: (URI) -> HttpsURLConnection = ::connect): List<Release> =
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
                checkRequest(control)
                val detail = "${source.title} (${round + 1}/$RELEASE_ROUNDS)"
                log("$label：$detail")
                try { return action(source, detail) }
                catch (e: IOException) {
                    checkRequest(control)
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

    private fun <T> request(url: String, proxy: Boolean, open: (URI) -> HttpsURLConnection = ::connect, body: (ByteArray) -> T): T =
        exchange(url, proxy, true, null, emptyMap(), open) { c, status ->
            if (status != 200) fail("HTTP $status from ${c.url.host}")
            val limit = 16 shl 20
            val bytes = c.inputStream.use { it.readReleaseResponse(limit) { checkRequest(null) } }
            body(bytes)
        }

    private fun checkRequest(control: TransferControl?) {
        control?.checkpoint()
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("GitHub request interrupted")
    }

    internal fun connect(uri: URI) = uri.toURL().openConnection() as HttpsURLConnection

    internal fun <T> exchange(url: String, proxy: Boolean, json: Boolean, control: TransferControl?,
                              headers: Map<String, String>, open: (URI) -> HttpsURLConnection,
                              body: (HttpsURLConnection, Int) -> T): T {
        var uri = URI.create(if (proxy) PROXY + url else url)
        repeat(8) {
            val host = uri.host?.lowercase(Locale.ROOT)
            if (uri.scheme != "https" || uri.userInfo != null || uri.port !in setOf(-1, 443) ||
                (host !in githubHosts && !(proxy && host == "gh-proxy.com"))) fail("Untrusted HTTP redirect")
            checkRequest(control)
            val c = open(uri)
            try {
                c.instanceFollowRedirects = false
                c.useCaches = false
                // A startup metadata lookup is also drained on exit. Do not leave it with a
                // longer uninterruptible socket wait just because it has no transfer row.
                c.connectTimeout = CONNECT_TIMEOUT
                c.readTimeout = READ_TIMEOUT
                if (control != null) c.setRequestProperty("Accept-Encoding", "identity")
                for ((key, value) in headers) c.setRequestProperty(key, value)
                c.setRequestProperty("User-Agent", "Victory-AISpeede-Launcher")
                c.setRequestProperty("Accept", if (json) "application/vnd.github+json" else "application/octet-stream")
                if (json) c.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                val status = c.responseCode
                checkRequest(control)
                when (status) {
                    301, 302, 303, 307, 308 -> {
                        val next = c.getHeaderField("Location") ?: fail("Missing redirect location")
                        uri = try { uri.resolve(next) } catch (e: IllegalArgumentException) { throw IOException("Invalid redirect", e) }
                    }
                    else -> return body(c, status)
                }
            } finally { c.disconnect() }
        }
        fail("Too many redirects")
    }

    private fun <T> parseJson(bytes: ByteArray, decode: (JsonElement) -> T): T = try {
        decode(JsonParser.parseString(bytes.toString(UTF_8)))
    } catch (e: TransferInterrupted) { throw e }
      catch (e: RuntimeException) { throw IOException("Invalid GitHub release metadata", e) }

    private fun segment(s: String) = URLEncoder.encode(s, UTF_8).replace("+", "%20")
    internal fun assetUrl(release: Release) = "https://github.com/${requireNotNull(release.build).adapter.repo}/releases/download/${segment(release.tag)}/${segment(release.name)}"
    private fun fail(message: String): Nothing = throw IOException(message)
}
