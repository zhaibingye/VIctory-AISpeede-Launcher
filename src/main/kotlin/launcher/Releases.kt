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

data class Release(val tag: String, val prerelease: Boolean, val name: String) {
    // Not a constructor/copy parameter: changing a release's identity must discard its proof.
    internal var officialProof: ReleaseProof? = null
    internal var fromCloud: Boolean = false
}

internal data class ReleaseProof(val digest: String?, val sumsName: String?, val sumsDigest: String?)
internal data class GitHubAsset(val name: String, val digest: String?)
internal class ReleaseSourcesExhausted(message: String, cause: IOException?) : IOException(message, cause)

internal fun JsonObject.githubText(key: String): String? =
    get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
internal fun JsonObject.githubFlag(key: String): Boolean? =
    get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean

/** Bounded metadata/checksum reads share the same cancellation rule for every source. */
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

object Releases {
    private const val REPO = "zhaibingye/VIctory-AISpeede"
    private const val API = "https://api.github.com/repos/$REPO/releases"
    private const val DOWNLOAD = "https://github.com/$REPO/releases/download"
    private const val PROXY = "https://gh-proxy.com/"
    private const val CONNECT_TIMEOUT = 5_000
    private const val READ_TIMEOUT = 4_000
    private val windowsZip = Regex("(?:^|[-_.])(?:(?:windows|win)[-_](?:x64|amd64|x86_64)|win64)\\.zip$", RegexOption.IGNORE_CASE)
    private val hexDigest = Regex("[0-9a-fA-F]{64}")
    private val checksumNames = listOf("SHA256SUMS.txt", "SHA256SUMS")
    private val reserved = Regex("CON|PRN|AUX|NUL|CONIN\\$|CONOUT\\$|CLOCK\\$|(?:COM|LPT)[0-9¹²³]", RegexOption.IGNORE_CASE)
    private val githubHosts = setOf("api.github.com", "github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com", "github-releases.githubusercontent.com")

    private data class Published(val time: Instant, val id: Long, val meta: JsonObject)
    private val publicationOrder = compareBy<Published>({ it.time }, { it.id })

    fun latest(log: (String) -> Unit): Release = latest(log, CloudReleaseSource.official, DownloadPriority.AUTO.resolved())

    internal fun latest(log: (String) -> Unit, cloud: CloudReleaseSource?,
                        priority: DownloadPriority = DownloadPriority.GITHUB,
                        open: (URI) -> HttpsURLConnection = ::connect): Release =
        history(log, cloud, priority, open).first()

    internal fun history(log: (String) -> Unit, cloud: CloudReleaseSource?,
                         priority: DownloadPriority = DownloadPriority.GITHUB,
                         open: (URI) -> HttpsURLConnection = ::connect): List<Release> =
        cycleSources("获取转译器版本", priority.sources(cloud != null), log) { source, _, _ ->
            if (source == ReleaseSource.CLOUD) listOf(checkNotNull(cloud).latest(CloudPackage.TRANSLATOR).release.also {
                it.fromCloud = true
                log("备用网盘最新版：${it.tag} · ${it.name}")
            }) else historyFromGitHub(source.proxy, log, open)
        }

    /** Each attempt reads a coherent list from one source: never combine pages from different caches. */
    private fun historyFromGitHub(proxy: Boolean, log: (String) -> Unit, open: (URI) -> HttpsURLConnection): List<Release> {
        val published = mutableListOf<Published>()
        for (page in 1..1000) {
            val count = request("$API?per_page=100&page=$page", proxy, json = true, open = open) { bytes ->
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
                val versions = published.sortedWith(publicationOrder.reversed()).mapNotNull {
                    // Some old tags only shipped source archives. Never invent a ZIP or checksum.
                    try { select(it.meta, !proxy) } catch (_: IOException) { null }
                }.distinctBy { it.tag }
                val best = versions.firstOrNull() ?: fail("未找到带 Windows x64 便携包的转译器版本")
                log("最新可下载版本：${best.tag} · ${best.name}")
                return versions
            }
        }
        fail("Release history is too large to determine the latest release safely")
    }

    private fun select(meta: JsonObject, official: Boolean): Release {
        if (meta.githubFlag("draft") != false || meta.githubText("published_at") == null) fail("Unpublished release")
        val tag = meta.githubText("tag_name") ?: fail("Missing release tag")
        val prerelease = meta.githubFlag("prerelease") ?: fail("Missing prerelease flag")
        val assets = uploadedAssets(meta)
        val candidates = assets.filter { windowsZip.containsMatchIn(it.name) }
        val asset = candidates.singleOrNull() ?: fail("Expected one Windows x64 ZIP for $tag; found ${candidates.size}")
        val release = Release(tag, prerelease, asset.name)
        validateIdentity(release)
        if (official) release.officialProof = releaseProof(assets, asset)
        return release
    }

    internal fun uploadedAssets(meta: JsonObject): List<GitHubAsset> {
        val entries = meta["assets"] as? JsonArray ?: fail("Invalid GitHub assets list")
        return entries.mapNotNull { entry ->
            val asset = entry as? JsonObject ?: fail("Invalid GitHub asset metadata")
            val state = asset.githubText("state") ?: fail("Missing GitHub asset state")
            if (state != "uploaded") return@mapNotNull null
            val name = asset.githubText("name") ?: fail("Missing GitHub asset name")
            GitHubAsset(name, sha256Digest(asset.githubText("digest")))
        }
    }

    internal fun releaseProof(assets: List<GitHubAsset>, asset: GitHubAsset): ReleaseProof {
        val sums = checksumNames.firstNotNullOfOrNull { expected ->
            assets.singleOrNull { it.name.equals(expected, ignoreCase = true) }
        }
        return ReleaseProof(asset.digest, sums?.name, sums?.digest)
    }

    /** The UI can construct this on the EDT. Files, locks and connections are opened only by run/cancel. */
    internal fun transfer(release: Release, destination: Path, priority: DownloadPriority = DownloadPriority.AUTO.resolved()): ManagedTransfer =
        ReleaseTransfer(release, destination, stateDir.resolve("engine-transfers"), cloud = CloudReleaseSource.official, priority = priority)

    fun install(release: Release, destination: Path, log: (String) -> Unit): Path =
        transfer(release, destination).run(TransferControl({}), log)

    internal fun expectedDigest(release: Release, control: TransferControl, log: (String) -> Unit,
                                open: (URI) -> HttpsURLConnection, rounds: Int = RELEASE_ROUNDS): String {
        control.checkpoint()
        var proof = release.officialProof
        proof?.digest?.let { return it }
        // Fixed official asset digests. A mirror alone cannot establish a new pin.
        when (release.tag to release.name) {
            "v0.1.31-beta" to "Victory-AISpeed-XSS-beta.0.1.31-windows-x64.zip" ->
                return "e03ae2dec8c0413cd0cf1b3f20914bfe855f575c5a42b3878bda66db5485ba5d"
            "v0.1.28-beta" to "Victory-AISpeed-XSS-beta.0.1.28-windows-x64.zip" ->
                return "2446c8d0236714d16555bb8df43f0ad7b2906e19ccec694f6bf36dfabeb7a77a"
        }
        return attempts("获取转译器校验值", log, control, rounds) { proxy, source ->
            control.report(TransferMeter(release.name, "获取 SHA-256", detail = source))
            // Prefer official metadata, including for a release discovered through the proxy.
            if (!proxy && proof == null) {
                try {
                    val matched = request("$API/tags/${segment(release.tag)}", false, json = true, control = control, open = open) { bytes ->
                        parseJson(bytes) { select(it.asJsonObject, true) }
                    }
                    if (matched == release) {
                        proof = matched.officialProof
                        release.officialProof = proof // do not forget an official manifest pin in the next cycle
                    }
                } catch (e: IOException) {
                    control.checkpoint()
                    log("Official digest unavailable; checking official SHA256SUMS: ${e.message}")
                }
            }
            val current = proof
            current?.digest?.let { return@attempts it }
            val digest = readChecksum(release.name, current, proxy, open, control) { assetUrl(release, it) }
            if (proxy && current?.sumsDigest == null) {
                log("官方校验值不可用；已使用 gh-proxy.com 提供的校验清单，仅确认包与代理清单一致。")
            }
            digest
        }
    }

    internal fun readChecksum(asset: String, proof: ReleaseProof?, proxy: Boolean,
                              open: (URI) -> HttpsURLConnection, control: TransferControl? = null,
                              manifestUrl: (String) -> String): String {
        // If metadata named the manifest, never switch to a different file on a hash mismatch.
        val names = proof?.sumsName?.let(::listOf) ?: checksumNames
        val pinned = proof?.sumsDigest
        var failure: IOException? = null
        for (name in names) {
            try {
                return request(manifestUrl(name), proxy, control = control, open = open) { bytes ->
                    if (pinned != null && pinned != releaseHash(bytes)) fail("Invalid SHA-256 for $name")
                    checksumEntry(bytes, asset, name)
                }
            } catch (e: IOException) {
                checkRequest(control)
                failure?.let(e::addSuppressed)
                failure = e
            }
        }
        throw checkNotNull(failure)
    }

    private fun checksumEntry(bytes: ByteArray, asset: String, manifest: String): String {
        val gnu = Regex("^([0-9a-fA-F]{64})[ \\t]+\\*?(?:\\./)?${Regex.escape(asset)}$")
        val bsd = Regex("^SHA256 \\(${Regex.escape(asset)}\\) = ([0-9a-fA-F]{64})$")
        val hashes = bytes.toString(UTF_8).removePrefix("\uFEFF").lineSequence().mapNotNull { line ->
            gnu.matchEntire(line)?.groupValues?.get(1) ?: bsd.matchEntire(line)?.groupValues?.get(1)
        }.toList()
        return hashes.singleOrNull()?.lowercase(Locale.ROOT) ?: fail("No unique checksum for $asset in $manifest")
    }

    internal fun safePart(s: String): Boolean = s.isNotBlank() && s.length <= 255 && s != "." && s != ".." &&
        !s.endsWith('.') && !s.endsWith(' ') && s.none { it.code < 32 || it in "<>:\"/\\|?*" } &&
        !reserved.matches(s.substringBefore('.').trimEnd(' '))

    internal fun validateIdentity(release: Release) {
        if (release.tag.length > 255 || !release.tag.split('/').all(::safePart) ||
            !safePart(release.name) || !windowsZip.containsMatchIn(release.name)) fail("Unsafe or unsupported release identity")
    }

    /** One initial cycle plus one retry by default; cloud is in the cycle, not outside it. */
    internal fun <T> cycleSources(label: String, sources: List<ReleaseSource>, log: (String) -> Unit = {},
                                  control: TransferControl? = null, rounds: Int = RELEASE_ROUNDS,
                                  action: (ReleaseSource, String, Int) -> T): T {
        var last: IOException? = null
        val failures = mutableListOf<String>()
        repeat(rounds) { round ->
            for (source in sources) {
                checkRequest(control)
                val detail = "${source.title} (${round + 1}/$rounds)"
                log("$label：$detail")
                try { return action(source, detail, round) }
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
        throw ReleaseSourcesExhausted("$label：$order 已尝试 $rounds 轮，均未成功。\n${failures.joinToString("\n")}", last)
    }

    // The archive source preference never changes the trust order for a SHA-256.
    internal fun <T> attempts(label: String, log: (String) -> Unit, control: TransferControl? = null,
                              rounds: Int = RELEASE_ROUNDS, action: (proxy: Boolean, source: String) -> T): T =
        cycleSources(label, DownloadPriority.GITHUB.sources(false), log, control, rounds) { source, detail, _ ->
            action(source.proxy, detail)
        }

    internal fun <T> releaseJson(url: String, proxy: Boolean, open: (URI) -> HttpsURLConnection, decode: (JsonObject) -> T): T =
        request(url, proxy = proxy, json = true, open = open) { bytes ->
            parseJson(bytes) { decode(it.asJsonObject) }
        }

    private fun <T> request(url: String, proxy: Boolean, json: Boolean = false, control: TransferControl? = null,
                            open: (URI) -> HttpsURLConnection = ::connect, body: (ByteArray) -> T): T =
        exchange(url, proxy, json, control, emptyMap(), open) { c, status ->
            if (status != 200) fail("HTTP $status from ${c.url.host}")
            val limit = if (json) 16 shl 20 else 2 shl 20
            val bytes = c.inputStream.use { it.readReleaseResponse(limit) { checkRequest(control) } }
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

    private fun sha256Digest(value: String?): String? = value?.takeIf { it.startsWith("sha256:", ignoreCase = true) }
        ?.substringAfter(':')?.takeIf(hexDigest::matches)?.lowercase(Locale.ROOT)
    private fun segment(s: String) = URLEncoder.encode(s, UTF_8).replace("+", "%20")
    internal fun assetUrl(release: Release, name: String) = "$DOWNLOAD/${segment(release.tag)}/${segment(name)}"
    private fun fail(message: String): Nothing = throw IOException(message)
}
