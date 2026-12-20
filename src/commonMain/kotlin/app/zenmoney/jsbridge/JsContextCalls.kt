package app.zenmoney.jsbridge

/** Check the context before and after the call. Drain deferred actions on return from the outermost call. */
internal inline fun <T> JsContext.withNativeCall(block: () -> T): T = core.withNativeCall(block)

internal val JsEngineContext.nativeExceptions: JsNativeExceptionState
    get() = checkNotNull(core.nativeExceptions)

/** Restore an unconsumed outer cause before [withNativeCall] drains deferred actions. */
internal inline fun <T> JsEngineContext.callJavaScript(block: () -> T): T =
    withNativeCall {
        val exceptions = nativeExceptions
        val outer = exceptions.enterCall()
        try {
            block()
        } finally {
            exceptions.leaveCall(outer)
        }
    }

/** V8 delivers a native callback failure through a JS exception before returning to Kotlin. */
internal class JsNativeExceptionState(
    private val hasCapturedError: () -> Boolean,
) {
    internal class Pending(
        val cause: Throwable,
        val fromMicrotask: Boolean = false,
    ) {
        var consumed = false
    }

    private var pending: Pending? = null
    private var deferred: Pending? = null
    private var depth = 0

    fun enterCall(): Pending? {
        val outer = if (depth > 0) pending else null
        // V8 matches by message. An exception already caught by the outer script
        // must not match an unrelated error thrown by a Promise job.
        if (outer != null && hasCapturedError()) pending = null
        depth++
        return outer
    }

    fun leaveCall(outer: Pending?) {
        depth--
        if (outer != null && !outer.consumed) pending = outer
        if (depth == 0 && deferred != null) {
            pending = deferred
            deferred = null
        }
    }

    fun recordNativeException(cause: Throwable) {
        // A Promise job can fail after V8 captured the script error but before Kotlin
        // reads it. Keep the latest job failure for a later rejection or rethrow.
        if (depth == 1 && hasCapturedError()) {
            // A previous job's unclaimed cause must not match this script by message.
            if (pending?.fromMicrotask == true) pending = null
            deferred = Pending(cause, fromMicrotask = true)
            return
        }
        pending = Pending(cause)
    }

    inline fun takeMatchingCause(matches: (Throwable) -> Boolean): Throwable? {
        // A rejection handler may receive the error before the script returns to Kotlin.
        val inMicrotask = deferred != null && depth == 1 && hasCapturedError()
        val candidate = (if (inMicrotask) deferred else pending) ?: return null
        if (!matches(candidate.cause)) return null
        candidate.consumed = true
        if (pending === candidate) pending = null
        if (deferred === candidate) deferred = null
        return candidate.cause
    }
}
