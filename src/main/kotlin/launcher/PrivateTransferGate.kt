// SPDX-License-Identifier: GPL-3.0-only
package launcher

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** All callbacks are on the EDT. A successful drain stays sealed through the translator handshake and exit.
 * The injected sweep completes asynchronously, including when neither center appears to be working. */
internal class PrivateTransferGate(
    private val downloads: DownloadCenter,
    private val quiesceSeeds: (() -> Unit) -> Unit,
    private val restoreSeeds: () -> Unit,
    private val sweep: ((Throwable?) -> Unit) -> Unit,
) {
    private var afterStartup: (() -> Unit)? = null
    private var verified by mutableStateOf(false)
    var checking by mutableStateOf(false)
        private set
    var sealed by mutableStateOf(false)
        private set
    val available get() = verified && !sealed

    fun startup(onFailure: (Throwable) -> Unit) {
        if (checking || sealed || verified) return
        checking = true
        sweep { error ->
            checking = false
            if (sealed) {
                // The new barrier needs a fresh, post-drain sweep. Never let this older one run out of order.
                val next = afterStartup; afterStartup = null; next?.invoke()
            } else {
                verified = error == null
                if (error != null) onFailure(error) else restore()
            }
        }
    }

    /** Only a confirmed exit may accept an incomplete disk operation. It still waits for every
     * worker and cannot waive the private process sweep. A game handoff requires both to succeed. */
    fun seal(acceptIncompleteDrain: (String) -> Boolean = { false }, done: (Throwable?) -> Unit) {
        check(!sealed && !downloads.closing)
        sealed = true; verified = false
        var pending = 2
        var drainError: Throwable? = null
        fun verify() {
            verifySealed { stopError ->
                val failure = drainError
                if (stopError != null) {
                    failure?.let(stopError::addSuppressed)
                    done(stopError)
                } else done(failure?.takeUnless { acceptIncompleteDrain(it.message.orEmpty()) })
            }
        }
        fun drained() {
            if (--pending == 0) { if (checking) afterStartup = ::verify else verify() }
        }
        quiesceSeeds(::drained)
        downloads.pauseForExit(onFailure = { drainError = IllegalStateException(it); drained() }, onReady = ::drained)
    }

    fun verifySealed(done: (Throwable?) -> Unit) {
        check(sealed && !checking)
        checking = true
        sweep { error -> checking = false; verified = error == null; done(error) }
    }

    fun reopen() {
        check(sealed && !checking)
        downloads.reopen(); sealed = false
        if (verified) restore()
    }

    private fun restore() { if (!downloads.occupied(DownloadKind.GAME)) restoreSeeds() }
}
