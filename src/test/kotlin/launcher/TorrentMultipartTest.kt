package launcher

import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardOpenOption.WRITE
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test

/** A disposable loopback HTTP responder; no qBittorrent process, tracker, data peer or real torrent. */
class TorrentMultipartTest {
    private inline fun <reified T : Throwable> rejects(block: () -> Unit): T {
        try { block() } catch (e: Throwable) { if (e is T) return e else throw e }
        error("Expected ${T::class.simpleName}")
    }

    @Test fun authenticatedFixedLengthBinaryPartAndNoRedirects() {
        val root = Files.createTempDirectory("victory-multipart-")
        val file = root.resolve("private-fixture-name.torrent")
        val pieces = ByteArray(3300 * 20) { (it * 37).toByte() } // binary payload spans two upload buffers
        val payload = "d4:infod6:lengthi3300e4:name1:x12:piece lengthi1e6:pieces${pieces.size}:".toByteArray() + pieces + "ee".toByteArray()
        Files.write(file, payload)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port; val origin = "http://127.0.0.1:$port"
        val cookie = "QBT_SID_$port=fixture"; val reply = """{"success_count":1}"""
        data class Seen(val path: String, val method: String, val type: String?, val length: String?,
                        val referer: String?, val origin: String?, val cookie: String?, val body: ByteArray)
        val seen = CopyOnWriteArrayList<Seen>(); val status = AtomicInteger(200); var running = true
        try {
            server.createContext("/") { ex -> ex.use {
                val h = ex.requestHeaders; val path = ex.requestURI.toString()
                seen += Seen(path, ex.requestMethod, h.getFirst("Content-Type"), h.getFirst("Content-Length"),
                    h.getFirst("Referer"), h.getFirst("Origin"), h.getFirst("Cookie"), ex.requestBody.readNBytes(128 * 1024))
                if (path == "/api/v2/auth/login") {
                    ex.responseHeaders.add("Set-Cookie", "$cookie; HttpOnly; Path=/")
                    ex.sendResponseHeaders(200, -1)
                } else {
                    if (status.get() == 307) ex.responseHeaders.add("Location", "$origin/unexpected")
                    ex.sendResponseHeaders(status.get(), reply.length.toLong()); ex.responseBody.write(reply.toByteArray())
                }
            } }
            server.start()
            val api = QbitWebApi(port, root) { check(running) }
            val params = linkedMapOf("savepath" to root.resolve("保存 & original").toString(), "seedMode" to "true", "stopped" to "true")
            rejects<IllegalStateException> { api.addMetainfo(file, params) }; check(seen.isEmpty())
            api.call("auth/login", mapOf("username" to "fixture", "password" to "a+b"))
            check(seen.single().body.decodeToString() == "username=fixture&password=a%2Bb" && seen.single().cookie == null)
            check(api.addMetainfo(file, params) == reply)
            val upload = seen.last(); check(upload.path == "/api/v2/torrents/add" && upload.method == "POST" && upload.cookie == cookie)
            check(upload.referer == "$origin/" && (upload.origin == null || upload.origin == origin))
            check(upload.length == upload.body.size.toString())
            val boundary = requireNotNull(upload.type).removePrefix("multipart/form-data; boundary=")
            check(boundary.isNotEmpty() && boundary != upload.type)
            val prefix = params.entries.joinToString("") { (name, value) ->
                "--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n"
            } + "--$boundary\r\nContent-Disposition: form-data; name=\"torrents\"; filename=\"metainfo.torrent\"\r\n" +
                "Content-Type: application/x-bittorrent\r\n\r\n"
            check(upload.body.contentEquals(prefix.toByteArray() + payload + "\r\n--$boundary--\r\n".toByteArray()))
            for (code in listOf(307, 403)) {
                status.set(code); check("HTTP $code" in rejects<IOException> { api.addMetainfo(file, params) }.message.orEmpty())
            }
            running = false; rejects<IllegalStateException> { api.addMetainfo(file, params) }
            check(seen.map { it.path } == listOf("/api/v2/auth/login") + List(3) { "/api/v2/torrents/add" })
        } finally { server.stop(0); Files.deleteIfExists(file); Files.delete(root) }
    }

    @Test fun badSourcesAndFieldsAreRejectedBeforeRequest() {
        val root = Files.createTempDirectory("victory-multipart-guard-"); val file = root.resolve("test.torrent")
        val directory = Files.createDirectory(root.resolve("directory.torrent"))
        val api = QbitWebApi(1, root) { error("Unexpected HTTP request") }
        try {
            Files.createFile(file)
            rejects<IllegalArgumentException> { api.addMetainfo(file, emptyMap()) }
            Files.newByteChannel(file, WRITE).use { it.position(32L * 1024 * 1024); it.write(ByteBuffer.wrap(byteArrayOf(0))) }
            rejects<IllegalArgumentException> { api.addMetainfo(file, emptyMap()) }
            Files.write(file, byteArrayOf(42))
            rejects<IllegalArgumentException> { api.addMetainfo(directory, emptyMap()) }
            rejects<IllegalArgumentException> { api.addMetainfo(root.parent.resolve("outside.torrent"), emptyMap()) }
            rejects<IllegalArgumentException> { api.addMetainfo(root.resolve("nested/../test.torrent"), emptyMap()) }
            rejects<IllegalArgumentException> { api.addMetainfo(root.resolve("test.zip"), emptyMap()) }
            rejects<IllegalArgumentException> { api.call("torrents/add", mapOf("urls" to file.toString())) }
            for (bad in listOf("urls" to "one", "torrents" to "two", "x\"" to "injected", "foo" to "line\r\nbreak")) {
                rejects<IllegalArgumentException> { api.addMetainfo(file, mapOf(bad)) }
            }
        } finally { Files.deleteIfExists(file); Files.delete(directory); Files.delete(root) }
    }
}
