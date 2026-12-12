// Copyright (C) 烨染霜华. SPDX-License-Identifier: GPL-3.0-only
package launcher

import java.nio.file.Path
import java.util.concurrent.CancellationException

/** A null measurement is unknown, not zero or complete. Independent streams have distinct names. */
internal data class TransferMeter(val name: String, val phase: String, val done: Long? = null,
    val total: Long? = null, val bytesPerSecond: Long? = null, val etaSeconds: Long? = null, val detail: String = "",
    val uploadBytesPerSecond: Long? = null)
internal enum class TransferStop { PAUSE, KEEP, PURGE }
internal class TransferInterrupted(val reason: TransferStop) : CancellationException(reason.name)

/** Per attempt. The commit barrier and user requests are mutually exclusive. No blocking I/O on the UI thread. */
internal class TransferControl(private val onMeter: (TransferMeter) -> Unit, private val onCommit: () -> Unit = {}) {
    @Volatile var reason: TransferStop? = null
        private set
    @Volatile var committed = false
        private set
    @Volatile var keepsPartialProgress = true
        private set

    /** Reflect the current source; a later retry may switch from a non-resumable source back to HTTP Range. */
    fun retainPartialProgress(keep: Boolean) { keepsPartialProgress = keep }
    fun restartOnResume() { retainPartialProgress(false) }

    @Synchronized fun request(stop: TransferStop): Boolean {
        if (committed || reason != null) return false
        reason = stop
        return true
    }
    fun checkpoint() { reason?.let { throw TransferInterrupted(it) } }
    fun report(meter: TransferMeter) { checkpoint(); onMeter(meter) }
    @Synchronized fun beginCommit() { checkpoint(); committed = true; onCommit() }
}

/** run() unwinds on pause/cancel. cancel() always runs off the EDT, only AFTER run() has relinquished its files. */
internal interface ManagedTransfer {
    /** Whether an incomplete download can resume at a byte offset, not just reuse a complete cache. */
    val keepsPartialProgress: Boolean get() = true
    fun run(control: TransferControl, log: (String) -> Unit): Path
    fun cancel(purge: Boolean, log: (String) -> Unit)
}
