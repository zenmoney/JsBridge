package app.zenmoney.jsbridge

/**
 * A synchronous [JsWebViewContext] operation did not receive its bridge reply before the timeout.
 * The affected context is closed before the operation throws this exception. The submitted
 * JavaScript may already have executed, so operations with side effects must not be retried automatically.
 * This exception can be suppressed when reporting another native failure to JavaScript also times out.
 * Native cleanup does not wait for the main thread; its failures may be suppressed after this exception is thrown.
 *
 * The message is constant. Log [operation] explicitly for the operation name.
 */
class JsWebViewContextTimeoutException internal constructor(
    /** The bridge operation that timed out, such as `eval` or `call`. */
    val operation: String,
) : IllegalStateException("Timed out executing JsWebViewContext")
