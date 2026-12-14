package app.zenmoney.jsbridge.webview

import co.touchlab.stately.concurrency.Lock
import co.touchlab.stately.concurrency.withLock
import kotlin.time.TimeSource

internal expect val jsWebViewPauseMonitor: JsWebViewPauseMonitor?

/**
 * Estimate time lost to process suspension from gaps in an independent queue.
 * A busy WebView, Main or calling thread alone should leave this queue running.
 * All contexts share one scheduled callback, which stops rescheduling when idle.
 */
internal class JsWebViewPauseMonitor(
    clock: TimeSource,
    private val postToMain: ((() -> Unit) -> Unit)? = null,
    private val schedule: (Long, () -> Unit) -> Unit,
) {
    class MainProbe(
        val lagMs: Long,
        val pending: Boolean,
    )

    private val lock = Lock()
    private var active = 0
    private var scheduled = false
    private val origin = clock.markNow()
    private var activeSinceMs = 0L
    private var lastProgressMs = 0L
    private var pausedMillis = 0L
    private var probeStartedMs: Long? = null
    private var probeLagMs: Long? = null

    fun enter() {
        lock.withLock {
            if (active++ == 0) {
                activeSinceMs = origin.elapsedNow().inWholeMilliseconds
                lastProgressMs = activeSinceMs
            }
            if (scheduled) return
            scheduled = true
        }
        schedule(INTERVAL_MS, ::tick)
    }

    fun leave() {
        lock.withLock { active-- }
    }

    private fun tick() {
        val probe =
            lock.withLock {
                if (active == 0) {
                    scheduled = false
                    return
                }
                recordProgress()
                // Queue at most one probe across all contexts, and only during sustained work.
                val pending = probeStartedMs != null && probeLagMs == null
                if (postToMain == null || pending || lastProgressMs - activeSinceMs < INTERVAL_MS) return@withLock false
                probeStartedMs = lastProgressMs
                probeLagMs = null
                true
            }
        if (probe) postToMain?.invoke(::mainResponded)
        schedule(INTERVAL_MS, ::tick)
    }

    // Main probes are diagnostic only. They never update the process clock or the timeout budget.
    private fun mainResponded() {
        lock.withLock {
            probeLagMs = origin.elapsedNow().inWholeMilliseconds - checkNotNull(probeStartedMs)
        }
    }

    fun mainProbe(phaseElapsedMs: Long): MainProbe? =
        lock.withLock {
            val started = probeStartedMs ?: return null
            val age = origin.elapsedNow().inWholeMilliseconds - started
            // A busy Main can keep a shared probe pending across several overlapping requests.
            // Only report the part of its wait that overlapped the current phase.
            val lag = probeLagMs
            val beforePhase = (age - phaseElapsedMs).coerceAtLeast(0L)
            if (lag != null && beforePhase > 0 && lag <= beforePhase) return null
            MainProbe((lag ?: age) - beforePhase, pending = lag == null)
        }

    // The waiter can resume before the overdue tick. A new phase in another context
    // also proves the process was able to run, even if the timer queue is busy.
    fun totalPausedMillis(): Long =
        lock.withLock {
            if (active > 0) recordProgress()
            pausedMillis
        }

    private fun recordProgress() {
        val now = origin.elapsedNow().inWholeMilliseconds
        val overrun = now - lastProgressMs - INTERVAL_MS
        if (overrun > TOLERANCE_MS) pausedMillis += overrun
        lastProgressMs = now
    }

    private companion object {
        const val INTERVAL_MS = 1_000L
        const val TOLERANCE_MS = 500L
    }
}
