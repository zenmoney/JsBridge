package app.zenmoney.jsbridge.webview

import app.zenmoney.jsbridge.JsWebViewContextNativeEvaluationException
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
    private val awaitSignal: ((timeoutMillis: Long) -> Unit)? = null,
) {
    private val lock = Lock()

    // A nested main run loop can have several callers waiting for runtime installation.
    private var waiters = emptyList<JsWebViewRequestSignal>()
    private var result: Result<T>? = null
    private var pendingScriptSubmission: (() -> Unit)? = null
    private var conversionFailure: JsWebViewContextNativeEvaluationException? = null

    val operation: String get() = diagnostics.operation

    fun awaitBridgeReplyAfter(failure: JsWebViewContextNativeEvaluationException) {
        lock.withLock {
            if (result == null) conversionFailure = failure
        }
    }

    fun complete(result: Result<T>) {
        val wake =
            lock.withLock {
                if (this.result != null) return
                publishResult(result)
            }
        wake.forEach { it.signal() }
    }

    // Called under lock. The immutable snapshot can be notified after releasing the lock.
    private fun publishResult(result: Result<T>): List<JsWebViewRequestSignal> {
        if (result.isFailure) diagnostics.complete()
        pendingScriptSubmission = null
        this.result = result
        return waiters
    }

    // A native wrapping reply can arrive before or during await(). The synchronous caller
    // decodes and submits the script on its own thread, even when its event loop is blocked.
    fun submitScriptOnWaitingThread(submit: () -> Unit) {
        val wake =
            lock.withLock {
                if (result != null) return
                pendingScriptSubmission = submit
                waiters
            }
        wake.forEach { it.signal() }
    }

    fun beginRequest(scriptChars: Int): ((JsWebViewEvaluationEvent) -> Unit)? = beginPhase { beginRequest(scriptChars) }

    fun beginScriptExecution(scriptChars: Int): ((JsWebViewEvaluationEvent) -> Unit)? = beginPhase { beginScriptExecution(scriptChars) }

    private inline fun beginPhase(
        begin: JsWebViewRequestDiagnostics.() -> (JsWebViewEvaluationEvent) -> Unit,
    ): (
        (JsWebViewEvaluationEvent) -> Unit
    )? {
        var wake = emptyList<JsWebViewRequestSignal>()
        val observer =
            lock.withLock {
                if (result != null) return null
                wake = waiters
                conversionFailure = null
                diagnostics.begin()
            }
        wake.forEach { it.signal() }
        return observer
    }

    fun await(): T {
        val signal =
            lock.withLock {
                result?.let { return it.getOrThrow() }
                JsWebViewRequestSignal().also { waiters = waiters + it }
            }
        try {
            return awaitResult(signal)
        } finally {
            lock.withLock { waiters = waiters - signal }
        }
    }

    private fun awaitResult(signal: JsWebViewRequestSignal): T {
        while (true) {
            var submit: (() -> Unit)? = null
            val wait =
                lock.withLock {
                    result?.let { return it.getOrThrow() }
                    submit = pendingScriptSubmission
                    if (submit != null) {
                        pendingScriptSubmission = null
                        return@withLock null
                    }
                    diagnostics.beginWait()
                }
            if (wait == null) {
                checkNotNull(submit).invoke()
                continue
            }
            try {
                if (wait.timeoutMillis > 0) {
                    if (awaitSignal == null) signal.await(wait.timeoutMillis) else awaitSignal.invoke(wait.timeoutMillis)
                }
            } catch (failure: Throwable) {
                // Even interruption of the native wait must not mask an already published reply.
                complete(Result.failure(failure))
                return lock.withLock { checkNotNull(result).getOrThrow() }
            }
            val wake =
                lock.withLock {
                    result?.let { return it.getOrThrow() }
                    if (pendingScriptSubmission != null || diagnostics.shouldWaitAgain(wait)) return@withLock emptyList()
                    val failure = conversionFailure ?: JsWebViewContextTimeoutException(diagnostics.operation)
                    publishResult(Result.failure(failure))
                }
            wake.forEach { it.signal() }
        }
    }
}
