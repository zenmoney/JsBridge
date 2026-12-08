package app.zenmoney.jsbridge

/**
 * A synchronous [JsWebViewContext] operation did not receive its bridge reply before the timeout.
 * The affected context is closed before the operation throws this exception. The submitted
 * JavaScript may already have executed, so operations with side effects must not be retried automatically.
 * This exception can be suppressed when reporting another native failure to JavaScript also times out.
 * Native cleanup does not wait for the main thread; its failures may be suppressed after this exception is thrown.
 *
 * The message is constant. Log [operation] and [diagnostics] explicitly for request details;
 * they are not included in the message or stack trace.
 */
class JsWebViewContextTimeoutException internal constructor(
    /** The bridge operation that timed out, such as `eval` or `call`. */
    val operation: String,
) : IllegalStateException("Timed out executing JsWebViewContext") {
    private var requestDiagnostics: JsWebViewContextTimeoutDiagnostics? = null

    /** A snapshot captured before context cleanup, or null if no request diagnostics were attached. */
    val diagnostics: JsWebViewContextTimeoutDiagnostics?
        get() = requestDiagnostics

    internal fun attachDiagnostics(value: JsWebViewContextTimeoutDiagnostics) {
        requestDiagnostics = value
    }
}

/**
 * The expected JavaScript bridge session is unexpectedly unavailable while the WebView adapter is open.
 * This does not imply that the page or its JavaScript execution context was destroyed.
 * The detached [JsWebViewContext] is closed before its blocking request throws this exception.
 */
class JsWebViewContextDetachedException internal constructor() :
    IllegalStateException("JsWebView context is detached from its JavaScript bridge session")
