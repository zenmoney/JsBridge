package app.zenmoney.jsbridge.webview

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

internal expect fun createJsWebView(contextId: Int): JsWebView
