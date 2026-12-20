@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package app.zenmoney.jsbridge

import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.coroutines.resume

/** Check the context before and after the call. Drain deferred actions on return from the outermost call. */
internal inline fun <T> JsContext.withNativeCall(block: () -> T): T = core.withNativeCall(block)

/**
 * Reentrant execution may start a new script or append actions after an idle check.
 * The check itself can resume the loop inline, so only actions still in the queue count.
 */
internal val JsContext.hasPendingNativeWork: Boolean get() = core.isInNativeCall || core.hasDeferredActions

/** Return true if the current call prevented immediate execution and [action] was queued. */
internal inline fun JsContext.deferIfInNativeCall(crossinline action: () -> Unit): Boolean {
    if (!core.isInNativeCall) return false
    core.afterNativeCalls { action() }
    return true
}

internal suspend fun JsContext.awaitNativeCallCompletion() {
    if (!core.isInNativeCall) return
    suspendCancellableCoroutine { continuation ->
        core.afterNativeCalls { continuation.resume(Unit) }
    }
}

/** A script reply can arrive before an earlier call from JavaScript reaches the dispatcher. */
internal val JsContext.hasAsyncNativeCallbacks: Boolean get() = core.hasAsyncNativeCallbacks

// Local engines drain Promise jobs when returning from the outermost JavaScript call.
internal fun JsEngineContext.invokeAfterNativeCalls(
    function: JsFunction?,
    args: List<JsValue>,
    onResult: ((Result<JsValue?>) -> Unit)?,
): DisposableHandle? {
    core.checkOpen()
    require(function != null || (onResult != null && args.isEmpty()))
    require(function == null || function.context === this) { "Function belongs to another JsContext" }
    require(args.all { it.context === this }) { "Argument belongs to another JsContext" }
    if (!core.shouldDeferNativeAction) {
        invokeAndReportResult(function, args, onResult)
        return null
    }

    // The caller's scope may close before the outermost script returns.
    val retained = JsScope(this)
    val isDisposed = AtomicBoolean(false)
    try {
        val target = retained.run { function?.let { JsValueAlias(it) } }
        val arguments = retained.run { args.map { JsValueAlias(it) } }
        core.afterNativeCalls {
            retained.use {
                if (isDisposed.load() || isClosed) return@afterNativeCalls
                invokeAndReportResult(target, arguments) { result ->
                    // The function itself can dispose the registration.
                    if (!isDisposed.load()) onResult?.invoke(result)
                }
            }
        }
    } catch (error: Throwable) {
        retained.close()
        throw error
    }
    return DisposableHandle { isDisposed.store(true) }
}

private fun JsEngineContext.invokeAndReportResult(
    function: JsFunction?,
    args: List<JsValue>,
    onResult: ((Result<JsValue?>) -> Unit)?,
) {
    if (function == null) {
        onResult?.invoke(Result.success(null))
        return
    }
    jsScoped(this) {
        val result =
            try {
                Result.success(function(args))
            } catch (error: JsException) {
                Result.failure(error)
            }
        onResult?.invoke(result)
    }
}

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
