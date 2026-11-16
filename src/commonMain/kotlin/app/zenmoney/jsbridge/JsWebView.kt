package app.zenmoney.jsbridge

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.completeWith

internal interface JsWebView : AutoCloseable {
    var onMessage: (String) -> Unit

    fun initializeRuntime() {
        evaluateJavaScript(jsWebViewRuntimeScript)
    }

    fun initializeRuntime(onEvaluationEvent: (JsWebViewEvaluationEvent) -> Unit) {
        initializeRuntime()
    }

    fun disposeRuntime() {
        evaluateJavaScript(jsWebViewDisposeRuntimeScript)
    }

    /** Invalidates queued work immediately. Native adapters defer disposal when called outside Main. */
    fun disposeAndClose(): Deferred<Unit> =
        CompletableDeferred<Unit>().apply {
            completeWith(
                runCatching {
                    try {
                        disposeRuntime()
                    } finally {
                        close()
                    }
                },
            )
        }

    fun evaluateJavaScript(script: String)

    /** Reports submission or native execution failures that cannot arrive through the page's message bridge. */
    fun evaluateJavaScript(
        script: String,
        onFailure: (Throwable) -> Unit,
    ) {
        evaluateJavaScript(script)
    }

    fun evaluateJavaScript(
        script: String,
        onEvaluationEvent: (JsWebViewEvaluationEvent) -> Unit,
        onFailure: (Throwable) -> Unit,
    ) {
        evaluateJavaScript(script, onFailure)
    }
}

/**
 * The expected JavaScript bridge session is unexpectedly unavailable while the WebView adapter is open.
 * This does not imply that the page or its JavaScript execution context was destroyed.
 * The detached [JsWebViewContext] is closed before its blocking request throws this exception.
 */
class JsWebViewContextDetachedException internal constructor() :
    IllegalStateException("JsWebView context is detached from its JavaScript bridge session")

internal expect fun createJsWebView(contextId: Int): JsWebView

internal const val JS_WEB_VIEW_REQUEST_TIMEOUT_MILLIS = 10_000L

internal expect class JsWebViewBlockingRequest<T>() {
    fun complete(result: Result<T>)

    fun awaitResult(timeoutMillis: Long): Result<T>?
}

internal fun <T> JsWebViewBlockingRequest<T>.await(
    operation: String,
    diagnostics: JsWebViewRequestDiagnostics? = null,
    timeoutMillis: Long = JS_WEB_VIEW_REQUEST_TIMEOUT_MILLIS,
): T {
    while (true) {
        val remaining = diagnostics?.remainingTimeoutMillis(timeoutMillis) ?: timeoutMillis
        val result = awaitResult(remaining)
        if (result != null) return result.getOrThrow()
        // Preparing a script and executing it are separate native evaluations. A wrapping
        // reply may start execution while this wait is still using the preparation deadline.
        // Continue waiting for the same request; never submit the JavaScript a second time.
        if (diagnostics == null || diagnostics.remainingTimeoutMillis(timeoutMillis) == 0L) {
            throw JsWebViewContextTimeoutException(operation)
        }
    }
}
