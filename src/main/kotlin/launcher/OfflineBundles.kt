// SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/** Immutable release inputs. Installed copies, settings and caches live outside app/. */
internal object OfflineBundles {
    val home = installDir.resolve("app/bundles")
    val components = home.resolve("components.zip")
    val webView = home.resolve("MicrosoftEdgeWebView2RuntimeInstallerX64.exe")

    private val archives by lazy {
        checkNotNull(javaClass.getResourceAsStream("/bundles.txt")).bufferedReader().useLines { lines ->
            lines.associate { line ->
                val (id, variant, tag, path, url) = line.split('|')
                val build = EngineBuild(adapters.single { it.id == id }, variant)
                val release = Release(tag, "-rc." in tag, url.substringAfterLast('/'), build)
                Releases.validateIdentity(release)
                require(Releases.assetUrl(release) == url && Releases.safePart(path))
                release to home.resolve(path)
            }
        }
    }

    // Keep the bundled candidate available online too, including when its local ZIP is absent.
    fun listed(release: Release) = release in archives

    fun available(adapter: TranslatorAdapter) = archives.mapNotNull { (release, path) ->
        release.takeIf { it.build?.adapter == adapter && Files.isRegularFile(path, NOFOLLOW_LINKS) }
    }

    fun archive(release: Release): Path? = archives[release]?.takeIf { Files.isRegularFile(it, NOFOLLOW_LINKS) }
}
