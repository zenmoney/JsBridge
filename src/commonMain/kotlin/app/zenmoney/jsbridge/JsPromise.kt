@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package app.zenmoney.jsbridge

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.concurrent.atomics.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resumeWithException

expect sealed interface JsPromise : JsObject

// A page can block access to the constructor, and a proxy can deny prototype access.
internal val jsIsPromise =
    """
    (() => {
        let PromiseConstructor;
        try { PromiseConstructor = globalThis.Promise; } catch (_) {}
        return value => {
            try { if (PromiseConstructor && value instanceof PromiseConstructor) return true; } catch (_) {}
            return typeof value.then === "function";
        };
    })()
    """.trimIndent()

internal fun JsPromise(
    context: JsContext,
    executor: JsScope.(
        resolve: JsFunction,
        reject: JsFunction,
    ) -> Unit,
): JsPromise = context.createPromise(executor)

context(scope: JsScope)
fun JsPromise(
    executor: JsScope.(
        resolve: JsFunction,
        reject: JsFunction,
    ) -> Unit,
): JsPromise = JsPromise(scope.context, executor).autoClose()

class JsPromiseScope internal constructor(
    context: JsContext,
) : JsScope(context),
    CoroutineScope {
    override lateinit var coroutineContext: CoroutineContext
        private set

    internal suspend fun runBlock(block: suspend JsPromiseScope.() -> JsValue): JsValue =
        coroutineScope {
            this@JsPromiseScope.coroutineContext = coroutineContext
            block()
        }
}

/**
 * Creates a promise and passes [block]'s result to its JavaScript resolve function before closing the block's scope.
 * The first executor call launches [block] with [start], once both callbacks are available.
 * The promise waits for coroutines launched in [JsPromiseScope] before settling. Cancelling that scope
 * rejects the promise. Returning a wrapper owned by another scope leaves its lifetime unchanged.
 * Closing the context cancels the producer and its children. The event loop stays available to other
 * contexts. [await] and [JsContext.invokeOnClose] receive the cause of an abnormal closure.
 *
 * @throws IllegalArgumentException if [start] is [CoroutineStart.LAZY]. A JS promise cannot start its producer.
 */
context(scope: JsScope)
fun JsPromise(
    start: CoroutineStart = CoroutineStart.DEFAULT,
    block: suspend JsPromiseScope.() -> JsValue,
): JsPromise {
    require(start != CoroutineStart.LAZY) { "JsPromise does not support CoroutineStart.LAZY" }
    val owner = scope.context
    val eventLoop = owner.core.requireEventLoop()
    var pendingBlock: (suspend JsPromiseScope.() -> JsValue)? = block
    var producer: Job? = null

    fun launchProducer(
        resolve: JsFunction,
        reject: JsFunction,
    ): Job {
        val promiseScope = JsPromiseScope(owner)
        promiseScope.autoClose(resolve.escape())
        promiseScope.autoClose(reject.escape())
        val job =
            eventLoop.launch(start = start) {
                // ATOMIC can enter a cancelled job after a failed constructor has discarded its block.
                val produce = pendingBlock ?: return@launch
                pendingBlock = null
                owner.runIfOpen {
                    promiseScope.settle(resolve, reject, produce)
                    // A deferred executor can start after the loop is already waiting for the JS result.
                    eventLoop.signalWorkAvailable()
                }
            }
        val registration = owner.invokeOnClose { job.cancel() }
        job.invokeOnCompletion {
            registration.dispose()
            promiseScope.close()
        }
        return job
    }

    return try {
        JsPromise executor@{ resolve, reject ->
            if (pendingBlock == null || producer != null || !eventLoop.isActive) return@executor
            producer = launchProducer(resolve, reject)
        }
    } catch (e: Throwable) {
        // A custom constructor can invoke or retain the executor and then throw.
        pendingBlock = null
        producer?.cancel()
        throw e
    }
}

private suspend fun JsPromiseScope.settle(
    resolve: JsFunction,
    reject: JsFunction,
    block: suspend JsPromiseScope.() -> JsValue,
) {
    val owner = context
    val value =
        try {
            runBlock(block)
        } catch (e: Exception) {
            if (owner.isClosed) throw e
            // A local cancellation leaves the producer active and its JS promise waiting for a result.
            if (e is CancellationException) currentCoroutineContext().ensureActive()
            reject(JsObject(e))
            return
        }
    owner.core.checkOpen()
    resolve(value)
}

context(scope: JsScope)
suspend fun JsValue.await(): JsValue {
    scope.requireSameContext(this)
    return awaitInScope(scope)
}

internal suspend fun JsValue.awaitInScope(scope: JsScope): JsValue {
    val owner = context
    val waiter =
        owner.core
            .requireEventLoop()
            .async(start = CoroutineStart.UNDISPATCHED) { runCatching { _awaitInScope(scope) } }
    val result =
        try {
            waiter.await()
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            // Read the original cancellation before stack-trace recovery. A later close can have a different cause.
            val cause = waiter.getCompletionExceptionOrNull()?.cause
            if (cause != null && owner.core.isClosedWithCause(cause)) throw cause
            throw e
        } finally {
            if (!waiter.isCompleted) waiter.cancel()
        }
    // The context can close after the waiter finishes but before its caller resumes.
    return result.getOrThrow().also { owner.core.checkOpen() }
}

private class PromiseAwaiter(
    val scope: JsScope,
    val continuation: CancellableContinuation<JsValue>,
) {
    lateinit var closeRegistration: DisposableHandle
}

// JavaScript can keep both reactions indefinitely. Claim the waiter before reading the result,
// since even a rejected value's message getter can invoke the other reaction.
private inline fun AtomicReference<PromiseAwaiter?>.completeAwait(result: (JsScope) -> JsValue) {
    val waiter = exchange(null) ?: return
    waiter.closeRegistration.dispose()
    if (!waiter.continuation.isCompleted) {
        waiter.continuation.resumeWith(runCatching { result(waiter.scope) })
    }
}

@Suppress("FunctionName")
private suspend fun JsValue._awaitInScope(scope: JsScope): JsValue {
    val thiz = this
    if (this !is JsObject) return scope.run { JsValueAlias(thiz) }
    val owner = context
    var value: JsValue = thiz
    // A chain can end in a thenable that never settles. Only carry its input across steps.
    while (value is JsObject) {
        val current = value
        jsScoped(owner) {
            if (current !== thiz) autoClose(current)
            val then = current["then"] as? JsFunction
            if (then == null) {
                if (current === thiz) return scope.run { JsValueAlias(thiz) }
                return current.escape().also { scope.autoClose(it) }
            }
            val next =
                suspendCancellableCoroutine<JsValue> { cont ->
                    val waiter = PromiseAwaiter(this, cont)
                    val pending = AtomicReference<PromiseAwaiter?>(waiter)
                    waiter.closeRegistration =
                        owner.invokeOnClose { cause ->
                            pending.exchange(null)?.continuation?.resumeWithException(cause ?: JsContextClosedException(owner.id))
                        }
                    cont.invokeOnCancellation { pending.exchange(null)?.closeRegistration?.dispose() }
                    if (cont.isCompleted) return@suspendCancellableCoroutine
                    try {
                        then(
                            JsFunction { args ->
                                val undefined = context.UNDEFINED
                                pending.completeAwait { target ->
                                    args.firstOrNull()?.escape()?.also { target.autoClose(it) } ?: undefined
                                }
                                undefined
                            },
                            JsFunction { args ->
                                val callbackContext = context
                                pending.completeAwait {
                                    val error = args.firstOrNull()?.let { JsException(it) } ?: JsException("Promise rejected with no error")
                                    // Reading an error property may close the renderer and produce a fallback message.
                                    callbackContext.core.checkOpen()
                                    throw error
                                }
                                callbackContext.UNDEFINED
                            },
                            thiz = current,
                        )
                    } catch (e: Throwable) {
                        pending.completeAwait { throw e }
                    }
                }
            // A resolved wrapper may have been released while this continuation was queued.
            owner.core.checkOpen()
            value = next.escape()
        }
    }
    return value.also { scope.autoClose(it) }
}
