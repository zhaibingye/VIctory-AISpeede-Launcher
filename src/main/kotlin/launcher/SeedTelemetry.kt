// Copyright (C) 烨染霜华. SPDX-License-Identifier: GPL-3.0-only
package launcher

/** Stable identities; never infer ratios from the order of qBittorrent's JSON rows. */
internal enum class SeedPart(val title: String) { GAME("游戏本体"), ARCHIVE("运行程序 ZIP") }
internal data class SeedTraffic(val uploaded: Long, val total: Long, val bytesPerSecond: Long, val peers: Int, val seeding: Boolean) {
    init { require(uploaded >= 0 && total >= 0 && bytesPerSecond >= 0 && peers >= 0) }
}
internal data class SeedSample(val phase: String, val streams: Map<SeedPart, SeedTraffic>)
