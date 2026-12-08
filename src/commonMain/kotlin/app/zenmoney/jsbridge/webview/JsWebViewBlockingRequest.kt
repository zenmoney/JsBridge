package app.zenmoney.jsbridge.webview

import app.zenmoney.jsbridge.JsWebViewContextTimeoutException
import co.touchlab.stately.concurrency.Lock
import co.touchlab.stately.concurrency.withLock

internal const val JS_WEB_VIEW_REQUEST_TIMEOUT_MILLIS = 10_000L

/** A retained notification, awaited on its creating thread; it carries neither results nor timeout policy. */
internal expect class JsWebViewRequestSignal() {
    fun signal()

    fun await(timeoutMillis: Long)
}

/** Owns result publication, phase changes and the final timeout decision on every platform. */
internal class JsWebViewBlockingRequest<T>(
    private val diagnostics: JsWebViewRequestDiagnostics,
    // Tests can advance a monotonic clock and deliver callbacks without sleeping.
    private val waitForSignal: ((Long) -> Unit)? = null,
) {
    private val lock = Lock()
    private val signal = JsWebViewRequestSignal()
    private var result: Result<T>? = null
    private var waiting = false

    fun complete(result: Result<T>) {
        val wake =
            lock.withLock {
                if (this.result != null) return
                // Successful requests do not publish diagnostics; freeze timings only for failures.
                if (result.isFailure) diagnostics.complete()
                this.result = result
                waiting
            }
        if (wake) signal.signal()
    }

    fun beginRequest(scriptChars: Int): ((JsWebViewEvaluationEvent) -> Unit)? = beginPhase { beginRequest(scriptChars) }

    fun beginScriptExecution(scriptChars: Int): ((JsWebViewEvaluationEvent) -> Unit)? = beginPhase { beginScriptExecution(scriptChars) }

    private inline fun beginPhase(
        begin: JsWebViewRequestDiagnostics.() -> (JsWebViewEvaluationEvent) -> Unit,
    ): (
        (JsWebViewEvaluationEvent) -> Unit
    )? {
        var wake = false
        val observer =
            lock.withLock {
                if (result != null) return null
                wake = waiting
                diagnostics.begin()
            }
        if (wake) signal.signal()
        return observer
    }

    fun await(): T {
        while (true) {
            val wait =
                lock.withLock {
                    result?.let { return it.getOrThrow() }
                    diagnostics.beginWait().also { waiting = true }
                }
            try {
                if (wait.timeoutMillis > 0) {
                    if (waitForSignal == null) signal.await(wait.timeoutMillis) else waitForSignal.invoke(wait.timeoutMillis)
                }
            } catch (failure: Throwable) {
                lock.withLock {
                    waiting = false
                    // Even interruption of the native wait must not mask an already published reply.
                    result?.let { return it.getOrThrow() }
                    diagnostics.complete()
                    result = Result.failure(failure)
                }
                throw failure
            }
            lock.withLock {
                waiting = false
                // Result, phase transition and timeout are serialized by this same lock.
                result?.let { return it.getOrThrow() }
                if (!diagnostics.shouldWaitAgain(wait)) {
                    val failure = JsWebViewContextTimeoutException(diagnostics.operation)
                    diagnostics.complete()
                    result = Result.failure(failure)
                    throw failure
                }
            }
        }
    }
}
