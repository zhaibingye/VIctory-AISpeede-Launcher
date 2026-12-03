package launcher

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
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
}

internal data class ReleaseProof(val digest: String?, val sumsName: String, val sumsDigest: String?)

object Releases {
    private const val REPO = "zhaibingye/VIctory-AISpeede"
    private const val API = "https://api.github.com/repos/$REPO/releases"
    private const val DOWNLOAD = "https://github.com/$REPO/releases/download"
    private const val PROXY = "https://gh-proxy.com/"
    private const val CONNECT_TIMEOUT = 5_000
    private const val READ_TIMEOUT = 4_000
    private val windowsZip = Regex("(?:^|[-_.])(?:(?:windows|win)[-_](?:x64|amd64|x86_64)|win64)\\.zip$", RegexOption.IGNORE_CASE)
    private val hexDigest = Regex("[0-9a-fA-F]{64}")
    private val reserved = Regex("CON|PRN|AUX|NUL|CONIN\\$|CONOUT\\$|CLOCK\\$|(?:COM|LPT)[0-9¹²³]", RegexOption.IGNORE_CASE)
    private val githubHosts = setOf("api.github.com", "github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com", "github-releases.githubusercontent.com")

    private data class Published(val time: Instant, val id: Long, val meta: JsonObject, val official: Boolean)
    private val publicationOrder = compareBy<Published>({ it.time }, { it.id })

    /** Metadata only. Published time, not tag ordering, determines the winner. */
    fun latest(log: (String) -> Unit): Release {
        var newest: Published? = null
        var page = 1
        while (true) {
            val url = "$API?per_page=100&page=$page"
            val (count, candidate) = attempts("获取版本列表（第 $page 页）", log) { proxy, _ ->
                request(url, proxy, json = true) { input ->
                    parseJson(input) { json ->
                        val entries = json.asJsonArray
                        val best = entries.asSequence().mapNotNull { entry ->
                            val meta = entry.asJsonObject
                            if (meta["draft"].asBoolean) return@mapNotNull null
                            val published = meta.string("published_at") ?: return@mapNotNull null
                            Published(Instant.parse(published), meta["id"].asLong, meta, !proxy)
                        }.maxWithOrNull(publicationOrder)
                        entries.size() to best
                    }
                }
            }
            if (candidate != null && (newest == null || publicationOrder.compare(candidate, newest) > 0)) newest = candidate
            if (count < 100) break
            if (++page > 1000) fail("Release history is too large to determine the latest release safely")
        }
        val best = newest ?: fail("No published releases found")
        return select(best.meta, best.official).also { log("最新发布：${it.tag} · ${it.name}") }
    }

    private fun select(meta: JsonObject, official: Boolean): Release {
        if (meta["draft"]?.asBoolean != false || meta.string("published_at") == null) fail("Unpublished release")
        val tag = meta.string("tag_name") ?: fail("Missing release tag")
        val assets = (meta["assets"]?.asJsonArray ?: JsonArray()).map { it.asJsonObject }
            .filter { it.string("state") == "uploaded" }
        val candidates = assets.filter { windowsZip.containsMatchIn(it.string("name") ?: "") }
        val asset = candidates.singleOrNull() ?: fail("Expected one Windows x64 ZIP for $tag; found ${candidates.size}")
        val release = Release(tag, meta["prerelease"].asBoolean, asset["name"].asString)
        validateIdentity(release)
        if (official) {
            val sums = listOf("SHA256SUMS", "SHA256SUMS.txt").firstNotNullOfOrNull { expected ->
                assets.singleOrNull { it.string("name").equals(expected, ignoreCase = true) }
            }
            release.officialProof = ReleaseProof(asset.sha256(), sums?.string("name") ?: "SHA256SUMS", sums?.sha256())
        }
        return release
    }

    /** The UI can construct this on the EDT. Files, locks and connections are opened only by run/cancel. */
    internal fun transfer(release: Release, destination: Path): ManagedTransfer =
        ReleaseTransfer(release, destination, stateDir.resolve("engine-transfers"))

    fun install(release: Release, destination: Path, log: (String) -> Unit): Path =
        transfer(release, destination).run(TransferControl({}), log)

    internal fun expectedDigest(release: Release, control: TransferControl, log: (String) -> Unit,
                                open: (URI) -> HttpsURLConnection): String {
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
        return attempts("确认官方校验值", log, control) { proxy, source ->
            control.report(TransferMeter(release.name, "确认官方 SHA-256", detail = source))
            // A proxy can replace BOTH a ZIP and its checksum. Only official TLS responses
            // establish a root of trust. Recover metadata by tag for copied/proxy-only releases.
            if (!proxy && proof == null) {
                try {
                    val matched = request("$API/tags/${segment(release.tag)}", false, json = true, control = control, open = open) { input ->
                        parseJson(input) { select(it.asJsonObject, true) }
                    }
                    if (matched == release) proof = matched.officialProof
                } catch (e: IOException) {
                    control.checkpoint()
                    log("Official digest unavailable; checking official SHA256SUMS: ${e.message}")
                }
            }
            val current = proof
            current?.digest?.let { return@attempts it }
            val sums = current?.sumsName ?: "SHA256SUMS"
            val pinned = current?.sumsDigest
            if (proxy && pinned == null) fail("No official digest to authenticate a proxied $sums")
            request(assetUrl(release, sums), proxy, control = control, open = open) { input ->
                val bytes = readBounded(input, 2 shl 20)
                if (pinned != null && pinned != releaseHash(bytes)) fail("Invalid SHA-256 for $sums")
                val gnu = Regex("^([0-9a-fA-F]{64})[ \\t]+\\*?(?:\\./)?${Regex.escape(release.name)}$")
                val bsd = Regex("^SHA256 \\(${Regex.escape(release.name)}\\) = ([0-9a-fA-F]{64})$")
                val hashes = bytes.toString(UTF_8).removePrefix("\uFEFF").lineSequence().mapNotNull { line ->
                    gnu.matchEntire(line)?.groupValues?.get(1) ?: bsd.matchEntire(line)?.groupValues?.get(1)
                }.toList()
                hashes.singleOrNull()?.lowercase(Locale.ROOT) ?: fail("No unique checksum for ${release.name} in $sums")
            }
        }
    }

    internal fun safePart(s: String): Boolean = s.isNotBlank() && s.length <= 255 && s != "." && s != ".." &&
        !s.endsWith('.') && !s.endsWith(' ') && s.none { it.code < 32 || it in "<>:\"/\\|?*" } &&
        !reserved.matches(s.substringBefore('.').trimEnd(' '))

    internal fun validateIdentity(release: Release) {
        if (release.tag.length > 255 || !release.tag.split('/').all(::safePart) ||
            !safePart(release.name) || !windowsZip.containsMatchIn(release.name)) fail("Unsafe or unsupported release identity")
    }

    internal fun <T> attempts(label: String, log: (String) -> Unit, control: TransferControl? = null,
                              rounds: Int = 3, action: (proxy: Boolean, source: String) -> T): T {
        var last: IOException? = null
        val failures = mutableListOf<String>()
        repeat(rounds) { round ->
            for (proxy in listOf(false, true)) {
                checkRequest(control)
                val source = "${if (proxy) "gh-proxy.com" else "GitHub"} (${round + 1}/$rounds)"
                log("$label: $source")
                try { return action(proxy, source) } catch (e: IOException) {
                    control?.checkpoint()
                    last = e
                    failures += "$source：${e.message}"
                    log("$label: ${e.message}")
                }
            }
        }
        val summary = if (rounds == 1) "GitHub 官方源与 gh 代理各尝试一次，均未成功。"
                      else "官方源与镜像均已重试三轮，请手动重试。"
        throw IOException("$label：$summary\n${if (rounds == 1) failures.joinToString("\n") else last?.message}", last)
    }

    internal fun <T> officialJson(url: String, open: (URI) -> HttpsURLConnection, decode: (JsonObject) -> T): T =
        request(url, proxy = false, json = true, open = open) { input ->
            parseJson(input) { decode(it.asJsonObject) }
        }

    private fun <T> request(url: String, proxy: Boolean, json: Boolean = false, control: TransferControl? = null,
                            open: (URI) -> HttpsURLConnection = ::connect, body: (InputStream) -> T): T =
        exchange(url, proxy, json, control, emptyMap(), open) { c, status ->
            if (status != 200) fail("HTTP $status from ${c.url.host}")
            object : FilterInputStream(c.inputStream) {
                override fun read(): Int {
                    checkRequest(control)
                    return super.read()
                }
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    checkRequest(control)
                    return super.read(b, off, len)
                }
            }.use(body)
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

    private fun <T> parseJson(input: InputStream, decode: (JsonElement) -> T): T = try {
        decode(JsonParser.parseString(readBounded(input, 16 shl 20).toString(UTF_8)))
    } catch (e: TransferInterrupted) { throw e }
      catch (e: RuntimeException) { throw IOException("Invalid GitHub release metadata", e) }

    private fun readBounded(input: InputStream, limit: Int): ByteArray = input.readNBytes(limit + 1).also {
        if (it.size > limit) fail("Response too large")
    }
    private fun JsonObject.string(key: String): String? = get(key)?.takeUnless { it is JsonNull }?.asString
    internal fun sha256Digest(value: String?): String? = value?.takeIf { it.startsWith("sha256:", ignoreCase = true) }
        ?.substringAfter(':')?.takeIf(hexDigest::matches)?.lowercase(Locale.ROOT)
    private fun JsonObject.sha256(): String? = sha256Digest(string("digest"))
    private fun segment(s: String) = URLEncoder.encode(s, UTF_8).replace("+", "%20")
    internal fun assetUrl(release: Release, name: String) = "$DOWNLOAD/${segment(release.tag)}/${segment(name)}"
    private fun fail(message: String): Nothing = throw IOException(message)
}
