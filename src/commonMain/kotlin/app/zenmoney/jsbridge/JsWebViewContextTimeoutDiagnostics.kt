package app.zenmoney.jsbridge

/** Shared request snapshot. The underlying class retains its published name for binary compatibility. */
typealias JsWebViewContextRequestDiagnostics = JsWebViewContextTimeoutDiagnostics

/**
 * An immutable snapshot of a failed [JsWebViewContext] request, captured before context cleanup.
 * Contains only phase and event labels, identifiers, sizes and monotonic timings, never script source or arguments.
 * [toString] formats these fields for logs; use the individual properties for crash-report metadata.
 */
class JsWebViewContextTimeoutDiagnostics internal constructor(
    /** Identifies the context in this process. */
    val contextId: Int,
    /** Identifies the request within its context, starting at 1. */
    val requestId: Int,
    /** Work in progress: `context-initialization`, `script-preparation`, `script-execution` or `bridge-command`. */
    val phase: String,
    /** Last observed native evaluation event for this phase, or `none` if no event was observed. */
    val lastEvent: String,
    /** Last observed native evaluation event for bridge runtime installation, or `none`. */
    val runtimeLastEvent: String,
    /** Time since request tracking began, measured with a monotonic clock. */
    val requestElapsedMs: Long,
    /** Time since the current phase began, measured with a monotonic clock. */
    val phaseElapsedMs: Long,
    /**
     * Length in UTF-16 code units: original source before escaping for preparation,
     * the wrapped script for execution, or the serialized script for a bridge command.
     */
    val scriptChars: Int,
    /** Full budget of the current phase, included only in text diagnostics. */
    private val timeoutMs: Long,
    /** Number of extensions in the current phase, included only in text diagnostics. */
    private val extensions: Int,
) {
    override fun toString(): String =
        "contextId=$contextId requestId=$requestId phase=$phase " +
            "lastEvent=$lastEvent runtimeLastEvent=$runtimeLastEvent " +
            "requestElapsedMs=$requestElapsedMs phaseElapsedMs=$phaseElapsedMs scriptChars=$scriptChars " +
            "timeoutMs=$timeoutMs extensions=$extensions"
}
