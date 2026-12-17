// SPDX-License-Identifier: GPL-3.0-only
package launcher

internal const val RELEASE_ROUNDS = 4 // initial attempt + three retries
internal const val RELEASE_RANGE_WORKERS = 8

/** This preference only selects the launcher ZIP. Version discovery has a separate order. */
internal enum class DownloadPriority(val key: String, val label: String) {
    MIRROR("edgeone", "gh-proxy · EdgeOne（推荐）"),
    CLOUD("cloud", "自建网盘"),
    GITHUB("github", "GitHub 官方");

    companion object {
        fun from(key: String) = entries.firstOrNull { it.key == key } ?: MIRROR
    }
}
