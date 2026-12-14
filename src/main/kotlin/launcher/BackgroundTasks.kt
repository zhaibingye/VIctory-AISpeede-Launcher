// SPDX-License-Identifier: GPL-3.0-only
package launcher

/** Callers schedule work from the EDT. Only the delivery callback may mutate UI state. */
internal interface BackgroundTasks {
    fun <T> background(work: () -> T, done: (Result<T>) -> Unit)
}

/** Only the newest result in one stream may be displayed, even after A → B → A. */
internal class LatestRead(private val tasks: BackgroundTasks) {
    private var revision = 0L
    fun invalidate() { revision++ }
    fun <T> submit(work: () -> T, done: (Result<T>) -> Unit) {
        val ticket = ++revision
        tasks.background(work) { if (ticket == revision) done(it) }
    }
}
