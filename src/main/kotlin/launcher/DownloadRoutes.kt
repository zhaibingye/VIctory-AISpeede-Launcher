// SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.time.ZoneId
import java.util.Locale

internal const val RELEASE_ROUNDS = 2 // initial cycle + one full retry
internal const val RELEASE_RANGE_WORKERS = 8
internal const val MANUAL_DOWNLOAD_URL = "https://pan.quark.cn/s/792d4495a8e0"

internal enum class ReleaseSource(val title: String, val proxy: Boolean = false) {
    GITHUB("GitHub 官方"), MIRROR("gh-proxy.com", true), CLOUD(CLOUD_SOURCE_LABEL)
}

internal enum class DownloadPriority(val key: String, val label: String) {
    AUTO("auto", "自动（按系统时区）"),
    GITHUB("github", "GitHub 官方优先"),
    MIRROR("mirror", "gh-proxy 优先");

    fun resolved(zone: String = ZoneId.systemDefault().id): DownloadPriority =
        if (this != AUTO) this else if (zone.lowercase(Locale.ROOT) in beijing) MIRROR else GITHUB

    fun sources(withCloud: Boolean): List<ReleaseSource> {
        val github = if (resolved() == MIRROR) listOf(ReleaseSource.MIRROR, ReleaseSource.GITHUB)
            else listOf(ReleaseSource.GITHUB, ReleaseSource.MIRROR)
        return if (withCloud) github + ReleaseSource.CLOUD else github
    }

    fun describe() = sources(true).joinToString(" → ") { it.title }

    companion object {
        // Windows "China Standard Time" normally maps to Asia/Shanghai in the JDK.
        // Equal UTC offsets alone (e.g. Asia/Singapore) do not indicate Beijing time.
        private val beijing = setOf("asia/shanghai", "asia/chongqing", "asia/chungking", "asia/harbin", "prc", "china standard time")
        fun from(key: String) = entries.firstOrNull { it.key == key } ?: AUTO
    }
}
