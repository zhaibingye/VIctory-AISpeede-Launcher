package launcher

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sun.nio.file.ExtendedOpenOption.NOSHARE_DELETE
import com.sun.nio.file.ExtendedOpenOption.NOSHARE_WRITE
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.URI
import java.net.URLEncoder
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

internal interface TorrentSession : AutoCloseable {
    fun call(action: String, params: Map<String, String>? = null): String
    fun addMetainfo(torrent: Path, params: Map<String, String>): String =
        throw UnsupportedOperationException("Local metainfo upload is not supported by this session")
    fun resumeSession() { call("transfer/resumeSession", emptyMap()) }
}

/** Shared wire protocol; it cannot connect to a configurable host, use a proxy, or follow redirects. */
internal class QbitWebApi(private val port: Int, private val metainfoRoot: Path, private val ensureRunning: () -> Unit) {
    private val origin = "http://127.0.0.1:$port"
    @Volatile private var cookie: String? = null
    val hasCookie get() = cookie != null

    fun call(action: String, params: Map<String, String>? = null): String {
        if (action == "torrents/add") {
            val source = params?.get("urls").orEmpty()
            require(source.startsWith("magnet:?xt=urn:btih:") && source.none { it == '\r' || it == '\n' }) {
                "Local .torrent sources must be uploaded as metainfo, not passed in urls"
            }
        }
        if (params == null) return request(action)
        val body = params.entries.joinToString("&") { URLEncoder.encode(it.key, UTF_8) + "=" + URLEncoder.encode(it.value, UTF_8) }.toByteArray(UTF_8)
        return request(action, "application/x-www-form-urlencoded", body.size.toLong()) { it.write(body) }
    }

    fun addMetainfo(torrent: Path, params: Map<String, String>): String {
        require(torrent.isAbsolute && torrent == torrent.normalize() && torrent.parent == metainfoRoot &&
            TorrentFiles.relative(torrent.fileName.toString()).toString().endsWith(".torrent", ignoreCase = true)) {
            "Expected a retained .torrent in the private job directory"
        }
        val boundary = "Victory-${UUID.randomUUID()}"
        require(params.size <= 16)
        val prefix = buildString {
            for ((key, value) in params) {
                require(key.matches(FIELD_NAME) && !key.equals("urls", true) && !key.equals("torrents", true) &&
                    value.length <= 32767 && value.none { it.code < 32 }) { "Invalid multipart add option" }
                append("--$boundary\r\nContent-Disposition: form-data; name=\"$key\"\r\n\r\n$value\r\n")
            }
            // Do not expose the source path (even its basename) to the WebUI.
            append("--$boundary\r\nContent-Disposition: form-data; name=\"torrents\"; filename=\"metainfo.torrent\"\r\n")
            append("Content-Type: application/x-bittorrent\r\n\r\n")
        }.toByteArray(UTF_8)
        val suffix = "\r\n--$boundary--\r\n".toByteArray(UTF_8)
        // Size and bytes from the same locked handle; reject parent reparse points and final links.
        return FileChannel.open(TorrentFiles.file(torrent), READ, NOFOLLOW_LINKS, NOSHARE_WRITE, NOSHARE_DELETE).use { ch ->
            val size = ch.size(); require(size in 1L..MAX_METAINFO) { "Empty or oversized .torrent" }
            request("torrents/add", "multipart/form-data; boundary=$boundary", prefix.size + size + suffix.size) { out ->
                out.write(prefix)
                val input = Channels.newInputStream(ch); val buf = ByteArray(64 * 1024); var left = size
                while (left > 0) {
                    val n = input.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
                    if (n <= 0) throw IOException("Truncated .torrent")
                    out.write(buf, 0, n); left -= n
                }
                require(input.read() == -1) { "Growing .torrent" }
                out.write(suffix)
            }
        }
    }

    private fun request(action: String, contentType: String? = null, length: Long = 0, writeBody: (OutputStream) -> Unit = {}): String {
        ensureRunning()
        if (action != "auth/login") check(hasCookie) { "No dedicated qBittorrent session cookie" }
        val c = URI.create("$origin/api/v2/$action").toURL().openConnection(Proxy.NO_PROXY) as HttpURLConnection
        try {
            c.connectTimeout = 2000; c.readTimeout = 5000; c.instanceFollowRedirects = false
            // EE webapplication.cpp checks Origin, then Referer (also works when the JDK omits Origin).
            c.setRequestProperty("Referer", "$origin/"); c.setRequestProperty("Origin", origin)
            cookie?.let { c.setRequestProperty("Cookie", it) }
            if (contentType != null) {
                c.requestMethod = "POST"; c.doOutput = true
                c.setFixedLengthStreamingMode(length)
                c.setRequestProperty("Content-Type", contentType)
                c.outputStream.use(writeBody)
            }
            val status = c.responseCode
            if (status !in 200..299) throw IOException("qBittorrent ${action.substringBefore('?')}: HTTP $status")
            if (action == "app/shutdown") return "" // only the kernel exit check can acknowledge shutdown
            if (action == "auth/login") {
                cookie = c.headerFields.entries.filter { it.key.equals("Set-Cookie", true) }.flatMap { it.value }
                    .map { it.substringBefore(';').trim() }.singleOrNull {
                        it.startsWith("QBT_SID_$port=") && it.substringAfter('=').isNotEmpty()
                    }
            }
            return c.inputStream.use { stream ->
                val bytes = stream.readNBytes(32 * 1024 * 1024 + 1)
                require(bytes.size <= 32 * 1024 * 1024) { "Oversized qBittorrent API response" }
                String(bytes, UTF_8)
            }
        } finally { c.disconnect() }
    }

    private companion object {
        const val MAX_METAINFO = 32L * 1024 * 1024 // same budget as SeedMetadata
        val FIELD_NAME = Regex("[A-Za-z][A-Za-z0-9_]{0,63}")
    }
}

/** Dedicated qBittorrent Enhanced Edition release-5.3.1.10, Web API 2.16.2. */
internal class TorrentClient private constructor(
    private val port: Int, private val user: String, private val secret: String,
    private val process: ContainedQbit, private val uploadBytes: Int, private val downloadBytes: Int, job: Path
) : TorrentSession {
    // Seed runs have a fresh <install job>/seed-client/<run> profile. The retained descriptors belong
    // to that install job, never a path from the WebUI, savepath, or the user's game directory.
    private val api = QbitWebApi(port, if (job.parent.fileName?.toString() == "seed-client") job.parent.parent else job) {
        require(!process.exited()) { "The dedicated qBittorrent process exited" }
    }
    @Volatile private var authenticated = false
    override fun call(action: String, params: Map<String, String>?) = api.call(action, params)
    override fun addMetainfo(torrent: Path, params: Map<String, String>): String {
        check(authenticated) { "Dedicated qBittorrent has not been authenticated" }
        return api.addMetainfo(torrent, params)
    }

    private fun ready(active: () -> Unit) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
        while (true) {
            active()
            try {
                val ok = call("auth/login", mapOf("username" to user, "password" to secret)).trim()
                require(ok.isEmpty() && api.hasCookie) { "Cannot authenticate dedicated qBittorrent EE instance" }
                break
            } catch (e: java.net.ConnectException) {
                if (System.nanoTime() >= deadline) throw IOException("Dedicated qBittorrent WebUI did not start", e)
                Thread.sleep(250)
            }
        }
        val prefs = JsonParser.parseString(call("app/preferences")).asJsonObject
        fun verify(expected: JsonObject) {
            for ((key, value) in expected.entrySet()) {
                // Compare typed JSON; a missing boolean, string or truncated number is not a match.
                require(prefs[key]?.toString() == value.toString()) { "Dedicated qBittorrent EE: unexpected preference '$key'" }
            }
        }
        verify(JsonObject().apply {
            addProperty("web_ui_username", user); addProperty("web_ui_address", "127.0.0.1"); addProperty("web_ui_port", port)
        })
        authenticated = true // Our spawned process and its random private credentials/loopback endpoint match.
        require(call("app/version").trim() == EE_VERSION) { "Expected qBittorrent Enhanced Edition $EE_VERSION" }
        verify(JsonObject().apply {
            addProperty("web_ui_domain_list", "127.0.0.1"); addProperty("bypass_local_auth", false)
            addProperty("bypass_auth_subnet_whitelist_enabled", false); addProperty("web_ui_upnp", false)
            addProperty("web_ui_csrf_protection_enabled", true); addProperty("web_ui_host_header_validation_enabled", true)
            addProperty("start_paused", true); addProperty("queueing_enabled", false)
            addProperty("resume_data_storage_type", "Legacy")
            // EE installs create_drop_bad_peers_plugin unconditionally. There is no 'anti_leech' preference.
            // Do not broaden its XL/SD/etc. signatures to unknown CN clients, media players or shadow bans.
            addProperty("auto_ban_unknown_peer", false); addProperty("auto_ban_bt_player_peer", false)
            addProperty("shadow_ban_enabled", false)
            addProperty("max_connec", MAX_CONNECTIONS); addProperty("max_connec_per_torrent", PEERS_PER_TORRENT)
            addProperty("dl_limit", downloadBytes); addProperty("up_limit", uploadBytes)
            addProperty("alt_dl_limit", downloadBytes); addProperty("alt_up_limit", uploadBytes)
            addProperty("limit_lan_peers", true); addProperty("limit_utp_rate", true)
        })
        val state = JsonParser.parseString(call("sync/maindata")).asJsonObject.getAsJsonObject("server_state")
        require(state["session_state"]?.toString() == "true") { "Dedicated qBittorrent EE session is not paused" }
        require(state["dl_rate_limit"]?.toString() == downloadBytes.toString() && state["up_rate_limit"]?.toString() == uploadBytes.toString()) {
            "Dedicated qBittorrent EE has unexpected active transfer limits"
        }
        active()
    }

    override fun close() = PrivateQbit.close(this)

    internal fun stopOwned() {
        try {
            if (authenticated && !process.exited()) {
                // Prefer a clean fastresume flush. Never depend on the WebUI for containment.
                try { call("app/shutdown", emptyMap()) } catch (_: Exception) { /* may close the HTTP connection on exit */ }
                process.exited(12000)
            }
        } finally { process.finish() } // also checks descendants and releases both native handles
    }

    companion object {
        private const val EE_VERSION = "v5.3.1.10"
        private const val MAX_CONNECTIONS = 2000
        private const val PEERS_PER_TORRENT = 1000
        private val random = SecureRandom()
        private fun randomBytes(n: Int) = ByteArray(n).also(random::nextBytes)
        private fun b64(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)
        private fun passwordHash(pw: String): String {
            val salt = randomBytes(16)
            val spec = PBEKeySpec(pw.toCharArray(), salt, 100000, 512)
            return try { b64(salt) + ":" + b64(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA512").generateSecret(spec).encoded) }
            finally { spec.clearPassword() }
        }

        fun start(exe: Path, job: Path, id: String, active: () -> Unit): TorrentClient =
            startWithLimit(exe, job, id, 4, active)

        fun startWithLimit(exe: Path, job: Path, id: String, uploadMiB: Int, active: () -> Unit): TorrentClient =
            startWithLimits(exe, job, id, uploadMiB, 0, active)

        fun startWithLimits(exe: Path, job: Path, id: String, uploadMiB: Int, downloadMiB: Int, active: () -> Unit): TorrentClient {
            require(downloadMiB in 0..2047)
            require(uploadMiB in 1..2047) { "上传限速必须在 1–2047 MiB/s 之间。" }
            require(UUID.fromString(id).toString() == id) { "Invalid private qBittorrent configuration ID" }
            val client = PrivateQbit.start(exe, job, active) { register ->
                prepare(exe, job, id, uploadMiB * 1024, downloadMiB * 1024, active, register)
            }
            try { client.ready(active); return client } catch (e: Throwable) {
                try { client.close() } catch (stop: Throwable) { stop.addSuppressed(e); throw stop }
                throw e
            }
        }

        private fun prepare(exe: Path, job: Path, id: String, uploadKiB: Int, downloadKiB: Int, active: () -> Unit,
                            register: (TorrentClient) -> Unit): TorrentClient {
            val profile = TorrentFiles.directories(job.resolve("profile"))
            val name = "Victory" + id.replace("-", "")
            val user = "launcher_" + id.replace("-", "")
            val control = job.resolve("control.json")
            val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
            val secret = Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes(32))
            val cfg = TorrentFiles.directories(profile.resolve("qBittorrent_$name").resolve("config"))
            // These settings apply BEFORE WebUI startup or fastresume. The API uses B/s;
            // qBittorrent's INI stores its speed limits in KiB/s. Never write a user INI.
            val ini = """
                [Meta]
                MigrationVersion=12
                [WebUI]
                Enabled=true
                Address=127.0.0.1
                Port=$port
                Username=$user
                Password_PBKDF2="@ByteArray(${passwordHash(secret)})"
                LocalHostAuth=true
                SessionTimeout=604800
                AuthSubnetWhitelistEnabled=false
                UseUPnP=false
                CSRFProtection=true
                HostHeaderValidation=true
                ServerDomains=127.0.0.1
                [Application]
                FileLogger\Enabled=false
                [Preferences]
                Advanced\updateCheck=false
                Connection\ResolvePeerCountries=false
                [BitTorrent]
                Session\StartPaused=true
                Session\QueueingSystemEnabled=false
                Session\ResumeDataStorageType=Legacy
                Session\AutoBanUnknownPeer=false
                Session\AutoBanBTPlayerPeer=false
                Session\ShadowBan=false
                Session\MaxConnections=$MAX_CONNECTIONS
                Session\MaxConnectionsPerTorrent=$PEERS_PER_TORRENT
                Session\GlobalDLSpeedLimit=$downloadKiB
                Session\GlobalUPSpeedLimit=$uploadKiB
                Session\AlternativeGlobalDLSpeedLimit=$downloadKiB
                Session\AlternativeGlobalUPSpeedLimit=$uploadKiB
                Session\IgnoreLimitsOnLAN=false
                Session\uTPRateLimited=true
                [GUI]
                StartUpWindowState=Hidden
            """.trimIndent() + "\n"
            TorrentFiles.save(cfg.resolve("qBittorrent.ini"), ini)
            // On an unclean exit qBittorrent gives its _new.ini precedence over the normal INI.
            val fallback = cfg.resolve("qBittorrent_new.ini")
            if (Files.exists(fallback, NOFOLLOW_LINKS)) TorrentFiles.save(fallback, ini)
            active()
            val child = ContainedQbit()
            val client = TorrentClient(port, user, secret, child, uploadKiB * 1024, downloadKiB * 1024, job)
            register(client)
            child.launch(exe, profile, name, port)
            TorrentFiles.save(control, JsonObject().apply {
                addProperty("pid", child.pid); addProperty("started", child.startTime)
                addProperty("jobTicks", child.born); addProperty("profile", profile.toString())
                addProperty("id", id); addProperty("port", port)
            }.toString())
            return client
        }
    }
}
