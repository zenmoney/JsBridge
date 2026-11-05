package app.zenmoney.jsbridge

import co.touchlab.stately.concurrency.Lock
import co.touchlab.stately.concurrency.withLock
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
    private val operation: String,
    private val runtimeInstallation: JsWebViewEvaluationDiagnostics,
) {
    private class Evaluation(
        val phase: JsWebViewRequestPhase,
        val scriptChars: Int,
    ) {
        val phaseStartedAt = TimeSource.Monotonic.markNow()
        val diagnostics = JsWebViewEvaluationDiagnostics()
    }

    private val lock = Lock()
    private val requestStartedAt = TimeSource.Monotonic.markNow()
    private var evaluation = Evaluation(JsWebViewRequestPhase.CONTEXT_INITIALIZATION, 0)

    fun beginRequest(scriptChars: Int): (JsWebViewEvaluationEvent) -> Unit =
        beginEvaluation(
            if (operation == "eval") {
                JsWebViewRequestPhase.SCRIPT_PREPARATION
            } else {
                JsWebViewRequestPhase.BRIDGE_COMMAND
            },
            scriptChars,
        )

    fun beginEvaluation(
        phase: JsWebViewRequestPhase,
        scriptChars: Int,
    ): (JsWebViewEvaluationEvent) -> Unit {
        val next = Evaluation(phase, scriptChars)
        next.diagnostics.record(JsWebViewEvaluationEvent.DISPATCH_REQUESTED)
        lock.withLock { evaluation = next }
        // Each native evaluation owns its observer. A late wrapping callback cannot overwrite the execution phase's last event.
        return next.diagnostics::record
    }

    fun snapshot(requestId: Int): JsWebViewContextTimeoutDiagnostics {
        val current = lock.withLock { evaluation }
        return JsWebViewContextTimeoutDiagnostics(
            contextId = contextId,
            requestId = requestId,
            phase = current.phase.label,
            lastEvent = current.diagnostics.describeLastEvent(),
            runtimeLastEvent = runtimeInstallation.describeLastEvent(),
            requestElapsedMs = requestStartedAt.elapsedNow().inWholeMilliseconds,
            phaseElapsedMs = current.phaseStartedAt.elapsedNow().inWholeMilliseconds,
            scriptChars = current.scriptChars,
        )
    }
}
