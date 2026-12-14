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
    private val schedule: (Long, () -> Unit) -> Unit,
) {
    private val lock = Lock()
    private var active = 0
    private var scheduled = false
    private val origin = clock.markNow()
    private var lastProgressMs = 0L
    private var pausedMillis = 0L

    fun enter() {
        lock.withLock {
            if (active++ == 0) lastProgressMs = origin.elapsedNow().inWholeMilliseconds
            if (scheduled) return
            scheduled = true
        }
        schedule(INTERVAL_MS, ::tick)
    }

    fun leave() {
        lock.withLock { active-- }
    }

    private fun tick() {
        lock.withLock {
            if (active == 0) {
                scheduled = false
                return
            }
            recordProgress()
        }
        schedule(INTERVAL_MS, ::tick)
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
