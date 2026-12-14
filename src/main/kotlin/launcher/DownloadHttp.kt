// SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.io.IOException
import java.io.InterruptedIOException
import java.net.URI
import javax.net.ssl.HttpsURLConnection

private val githubHosts = setOf("api.github.com", "github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com", "github-releases.githubusercontent.com")

/** A caller must declare the content type. Only manifest-listed VODKA components
 * may follow arbitrary HTTPS redirects after the initial source has been checked. */
internal enum class HttpContent {
    RELEASE_JSON, RELEASE_FILE, VODKA_COMPONENT, WEBVIEW_INSTALLER;

    fun hosts(url: String, proxy: Boolean): Set<String> = when {
        this == VODKA_COMPONENT && !proxy && url.startsWith("https://api.nuget.org/v3-flatcontainer/microsoft.direct3d.d3d12/") ->
            setOf("api.nuget.org")
        this == WEBVIEW_INSTALLER && !proxy && url == WebViewRuntime.BOOTSTRAPPER ->
            setOf("go.microsoft.com", "msedge.sf.dl.delivery.mp.microsoft.com", "msedge.api.cdp.microsoft.com",
                "msedge.dl.delivery.mp.microsoft.com", "download.microsoft.com")
        this == VODKA_COMPONENT && "/raw/" in url && url.startsWith("https://github.com/") ->
            githubHosts + setOf("raw.githubusercontent.com", "media.githubusercontent.com")
        else -> githubHosts
    }
}

internal object DownloadHttp {
    private const val PROXY = "https://gh-proxy.com/"
    private const val CONNECT_TIMEOUT = 5_000
    private const val READ_TIMEOUT = 4_000

    fun checkRequest(control: TransferControl?) {
        control?.checkpoint()
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("GitHub request interrupted")
    }

    internal fun connect(uri: URI) = uri.toURL().openConnection() as HttpsURLConnection

    internal fun <T> exchange(url: String, proxy: Boolean, content: HttpContent, control: TransferControl?,
                              headers: Map<String, String>, open: (URI) -> HttpsURLConnection,
                              body: (HttpsURLConnection, Int) -> T): T {
        val trusted = content.hosts(url, proxy)
        val json = content == HttpContent.RELEASE_JSON
        var uri = URI.create(if (proxy) PROXY + url else url)
        repeat(8) { hop ->
            val host = uri.host?.lowercase()
            if (!uri.scheme.equals("https", ignoreCase = true) || host.isNullOrEmpty() ||
                uri.userInfo != null || uri.port !in setOf(-1, 443)) fail("下载地址无效，需要标准 HTTPS 连接。")
            // Only component requests from the built-in catalog may follow a publisher's CDN across hosts.
            if ((content != HttpContent.VODKA_COMPONENT || hop == 0) && host !in trusted && !(proxy && host == "gh-proxy.com"))
                fail("Untrusted HTTP redirect")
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

    private fun fail(message: String): Nothing = throw IOException(message)
}
