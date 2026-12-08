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
) {
    private class Evaluation(
        val phase: JsWebViewRequestPhase,
        val scriptChars: Int,
        val timeoutMillis: Long,
        timeSource: TimeSource,
    ) {
        val phaseStartedAt = timeSource.markNow()
        var budgetStartedAt = phaseStartedAt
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
    private var evaluation = Evaluation(JsWebViewRequestPhase.CONTEXT_INITIALIZATION, 0, baseTimeoutMillis, timeSource)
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
        val next = Evaluation(phase, scriptChars, timeoutMillis, timeSource)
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
        val interval = wait.timeoutMillis.milliseconds
        if (wait.timeoutMillis > 0 && wait.startedAt.elapsedNow() > interval + interval / 5) {
            evaluation.budgetStartedAt = timeSource.markNow()
            evaluation.extensions++
            return true
        }
        return evaluation.remainingMillis() > 0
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
