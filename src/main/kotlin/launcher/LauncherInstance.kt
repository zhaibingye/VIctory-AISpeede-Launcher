// Copyright (C) 烨染霜华. SPDX-License-Identifier: GPL-3.0-only
package launcher

import com.sun.nio.file.ExtendedOpenOption.NOSHARE_DELETE
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE

/** PrivateQbit.recover may run only with exclusive ownership of this user's task state.
 * A window can disappear before its asynchronous drain finishes: retain the kernel lease
 * for the process lifetime, not merely the lifetime of a Compose window. */
internal object LauncherInstance {
    private var lease: FileChannel? = null
    @Synchronized fun acquire(state: Path) {
        check(lease == null)
        val file = TorrentFiles.directories(state).resolve("launcher-instance.lock")
        if (!Files.notExists(file, NOFOLLOW_LINKS)) TorrentFiles.file(file)
        val channel = FileChannel.open(file, CREATE, WRITE, NOFOLLOW_LINKS, NOSHARE_DELETE)
        try {
            checkNotNull(channel.tryLock()) { "启动器已在运行，请使用已有窗口；若正在退出，请稍候再试。" }
            lease = channel
        } catch (e: Throwable) { channel.close(); throw e }
    }
}
