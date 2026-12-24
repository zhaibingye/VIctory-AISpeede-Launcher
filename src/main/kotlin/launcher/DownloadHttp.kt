// SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.io.IOException
import java.io.InterruptedIOException
import java.net.URI
import javax.net.ssl.HttpsURLConnection

internal enum class HttpContent { RELEASE_JSON, RELEASE_FILE }

internal object DownloadHttp {
    private const val PROXY = "https://edgeone.gh-proxy.org/"
    private const val CONNECT_TIMEOUT = 5_000
    private const val READ_TIMEOUT = 30_000

    fun checkRequest(control: TransferControl?) {
        control?.checkpoint()
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Download interrupted")
    }

    internal fun connect(uri: URI) = uri.toURL().openConnection() as HttpsURLConnection

    internal fun <T> exchange(url: String, proxy: Boolean, content: HttpContent, control: TransferControl?,
                              headers: Map<String, String>, open: (URI) -> HttpsURLConnection,
                              body: (HttpsURLConnection, Int) -> T): T {
        val json = content == HttpContent.RELEASE_JSON
        var uri = URI.create(if (proxy) PROXY + url else url)
        repeat(8) {
            // Publishers choose their own CDN. Reapply range headers on every hop.
            if (!uri.scheme.equals("https", ignoreCase = true) || uri.host.isNullOrEmpty() || uri.userInfo != null)
                fail("下载地址无效，需要 HTTPS 连接。")
            checkRequest(control)
            val c = open(uri)
            try {
                c.instanceFollowRedirects = false
                c.useCaches = false
                // A startup metadata lookup is also drained on exit. Do not leave it with a
                // longer uninterruptible socket wait just because it has no transfer row.
                c.connectTimeout = CONNECT_TIMEOUT
                c.readTimeout = if (control == null) 4_000 else READ_TIMEOUT
                if (control != null) c.setRequestProperty("Accept-Encoding", "identity")
                for ((key, value) in headers) c.setRequestProperty(key, value)
                c.setRequestProperty("User-Agent", "Victory-AISpeede-Launcher")
                c.setRequestProperty("Accept", if (json) "application/json" else "application/octet-stream")
                if (json && url.startsWith("https://api.github.com/")) c.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                val status = c.responseCode
                checkRequest(control)
                when (status) {
                    301, 302, 303, 307, 308 -> {
                        val next = c.getHeaderField("Location") ?: fail("下载源未提供跳转地址。")
                        uri = try { uri.resolve(next) } catch (e: IllegalArgumentException) { throw IOException("下载源返回的跳转地址无效。", e) }
                    }
                    else -> return body(c, status)
                }
            } finally { c.disconnect() }
        }
        fail("下载源跳转次数过多。")
    }

    private fun fail(message: String): Nothing = throw IOException(message)
}
