// Copyright (C) 烨染霜华. SPDX-License-Identifier: GPL-3.0-only
package launcher

/** One explicit user command and one acknowledgement per payload (never an "all" target). */
internal enum class PartAction { PAUSE, RESUME, CANCEL, PURGE, ADD }
internal data class PartState(val message: String, val actions: Set<PartAction>, val running: Boolean = false,
    val removed: Boolean = false, val pending: Boolean = false, val cleaning: Boolean = false, val omitted: Boolean = false)
internal interface SplitTransfer : ManagedTransfer {
    /** Thread safe, non-blocking snapshots/commands. No filesystem, qBit, or waits on the EDT. */
    fun partStates(): Map<SeedPart, PartState>
    fun requestPart(part: SeedPart, action: PartAction): Boolean
}
/** No runnable payloads: run() has closed qBit. Keep the slot for an explicit resume / add. */
internal class PairDormant : Exception()
/** All payloads removed and their requested cleanup completed. No install or onSuccess callback. */
internal class PairRemoved : Exception()
