package app.zenmoney.jsbridge.webview

import app.zenmoney.jsbridge.JsWebViewContextRequestDiagnostics
import co.touchlab.stately.concurrency.Lock
import co.touchlab.stately.concurrency.withLock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

internal enum class JsWebViewEvaluationEvent(
    val label: String,
) {
    DISPATCH_REQUESTED("dispatch-requested"),
    NATIVE_EVALUATION_REQUESTED("native-evaluation-requested"),
    NATIVE_EVALUATION_SUCCEEDED("native-evaluation-succeeded"),
    NATIVE_EVALUATION_FAILED("native-evaluation-failed"),
}

internal class JsWebViewEvaluationDiagnostics {
    private val lock = Lock()
    private var lastEvent: JsWebViewEvaluationEvent? = null

    fun record(event: JsWebViewEvaluationEvent) {
        lock.withLock {
            val previous = lastEvent
            if (previous == null || (previous < JsWebViewEvaluationEvent.NATIVE_EVALUATION_SUCCEEDED && event > previous)) {
                lastEvent = event
            }
        }
    }

    fun describeLastEvent(): String = lock.withLock { lastEvent?.label ?: "none" }
}

internal enum class JsWebViewRequestPhase(
    val label: String,
) {
    CONTEXT_INITIALIZATION("context-initialization"),
    SCRIPT_PREPARATION("script-preparation"),
    SCRIPT_EXECUTION("script-execution"),
    BRIDGE_COMMAND("bridge-command"),
}

/** Retains only fixed event and phase names, identifiers, sizes and monotonic timings, never JavaScript or arguments. */
internal class JsWebViewRequestDiagnostics(
    private val contextId: Int,
    val operation: String,
    private val runtimeInstallation: JsWebViewEvaluationDiagnostics,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    private val baseTimeoutMillis: Long = JS_WEB_VIEW_REQUEST_TIMEOUT_MILLIS,
    private val pauseMonitor: JsWebViewPauseMonitor? = null,
) {
    private inner class Evaluation(
        val phase: JsWebViewRequestPhase,
        val scriptChars: Int,
        val timeoutMillis: Long,
    ) {
        val phaseStartedAt = timeSource.markNow()
        var budgetStartedAt = phaseStartedAt
        val initialPausedMs = pauseMonitor?.totalPausedMillis() ?: 0L
        var pausedMs = 0L
        var finishedElapsedMs: Long? = null
        var extensions = 0
        val diagnostics = JsWebViewEvaluationDiagnostics()

        fun elapsedMillis(): Long = finishedElapsedMs ?: phaseStartedAt.elapsedNow().inWholeMilliseconds

        fun remainingMillis(): Long = (timeoutMillis - budgetStartedAt.elapsedNow().inWholeMilliseconds).coerceAtLeast(0)
    }

    internal class Wait(
        internal val phaseIndex: Int,
        internal val startedAt: TimeMark,
        val timeoutMillis: Long,
    )

    // All mutable request state is accessed under JsWebViewBlockingRequest's lock.
    private val requestStartedAt = timeSource.markNow()
    private var requestElapsedMs: Long? = null
    private var evaluation = Evaluation(JsWebViewRequestPhase.CONTEXT_INITIALIZATION, 0, baseTimeoutMillis)
    private var phaseIndex = 0

    fun beginRequest(scriptChars: Int): (JsWebViewEvaluationEvent) -> Unit =
        beginEvaluation(
            if (operation == "eval") JsWebViewRequestPhase.SCRIPT_PREPARATION else JsWebViewRequestPhase.BRIDGE_COMMAND,
            scriptChars,
            baseTimeoutMillis + if (operation == "eval") scriptChars.toLong() * 10_000 / 1_000_000 else 0,
        )

    fun beginScriptExecution(scriptChars: Int): (JsWebViewEvaluationEvent) -> Unit =
        // A received preparation reply wins over its elapsed budget. Only the waiter can time out the request.
        beginEvaluation(
            JsWebViewRequestPhase.SCRIPT_EXECUTION,
            scriptChars,
            baseTimeoutMillis + scriptChars.toLong() * 2_000 / 1_000_000,
        )

    private fun beginEvaluation(
        phase: JsWebViewRequestPhase,
        scriptChars: Int,
        timeoutMillis: Long,
    ): (JsWebViewEvaluationEvent) -> Unit {
        val next = Evaluation(phase, scriptChars, timeoutMillis)
        next.diagnostics.record(JsWebViewEvaluationEvent.DISPATCH_REQUESTED)
        evaluation = next
        phaseIndex++
        // A late native preparation event must not overwrite the execution phase's last event.
        return next.diagnostics::record
    }

    fun beginWait(): Wait = Wait(phaseIndex, timeSource.markNow(), evaluation.remainingMillis())

    fun shouldWaitAgain(wait: Wait): Boolean {
        // A phase notification interrupts the old native wait. Recalculate using the new phase's budget.
        if (wait.phaseIndex != phaseIndex) return true
        if (pauseMonitor != null) {
            if (evaluation.remainingMillis() > 0) return true
            return resumeAfterPause(pauseMonitor)
        }
        val interval = wait.timeoutMillis.milliseconds
        if (wait.timeoutMillis > 0 && wait.startedAt.elapsedNow() > interval + interval / 5) {
            evaluation.budgetStartedAt = timeSource.markNow()
            evaluation.extensions++
            return true
        }
        return evaluation.remainingMillis() > 0
    }

    private fun resumeAfterPause(monitor: JsWebViewPauseMonitor): Boolean {
        val phase = evaluation
        if (phase.timeoutMillis == 0L || phase.extensions >= MAX_PAUSE_EXTENSIONS) return false
        val missed = monitor.totalPausedMillis() - phase.initialPausedMs - phase.pausedMs
        if (missed <= 0) return false

        // Keep time already spent running. If suspension straddled the deadline, allow
        // a queued reply to reach the waiter even when very little budget was left.
        val activeMs =
            (phase.budgetStartedAt.elapsedNow().inWholeMilliseconds - missed)
                .coerceIn(0L, (phase.timeoutMillis - RESUME_GRACE_MS).coerceAtLeast(0L))
        phase.budgetStartedAt = timeSource.markNow() - activeMs.milliseconds
        phase.pausedMs += missed
        phase.extensions++
        return true
    }

    private companion object {
        const val MAX_PAUSE_EXTENSIONS = 2
        const val RESUME_GRACE_MS = 1_000L
    }

    fun complete() {
        evaluation.finishedElapsedMs = evaluation.elapsedMillis()
        if (requestElapsedMs == null) requestElapsedMs = requestStartedAt.elapsedNow().inWholeMilliseconds
    }

    fun remainingTimeoutMillis(): Long = evaluation.remainingMillis()

    fun snapshot(requestId: Int): JsWebViewContextRequestDiagnostics =
        JsWebViewContextRequestDiagnostics(
            contextId = contextId,
            requestId = requestId,
            phase = evaluation.phase.label,
            lastEvent = evaluation.diagnostics.describeLastEvent(),
            runtimeLastEvent = runtimeInstallation.describeLastEvent(),
            requestElapsedMs = requestElapsedMs ?: requestStartedAt.elapsedNow().inWholeMilliseconds,
            phaseElapsedMs = evaluation.elapsedMillis(),
            scriptChars = evaluation.scriptChars,
            timeoutMs = evaluation.timeoutMillis,
            extensions = evaluation.extensions,
        )
}
