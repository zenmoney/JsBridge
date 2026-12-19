package app.zenmoney.jsbridge

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.CoroutineContext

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
                    owner.withPendingPromise { promiseScope.settle(resolve, reject, produce) }
                    // A deferred executor can start after the loop is already waiting for the JS result.
                    eventLoop.requestTick()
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

private inline fun <T> JsContext.withPendingPromise(block: () -> T): T {
    core.pendingPromiseCount++
    try {
        return block()
    } finally {
        core.pendingPromiseCount--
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
            .async(start = CoroutineStart.UNDISPATCHED) { runCatching { owner.withPendingPromise { _awaitInScope(scope) } } }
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

private fun <T> CancellableContinuation<T>.resumeOnce(result: Result<T>) {
    try {
        resumeWith(result)
    } catch (e: IllegalStateException) {
        if (!isCompleted) {
            throw e
        }
    }
}

@Suppress("FunctionName")
private suspend fun JsValue._awaitInScope(scope: JsScope): JsValue {
    val thiz = this
    val owner = context
    return with(scope) {
        var value = thiz
        while (true) {
            val then = (value as? JsObject)?.get("then") as? JsFunction ?: break
            value =
                suspendCancellableCoroutine { cont ->
                    val closeRegistration =
                        owner.invokeOnClose { cause ->
                            cont.resumeOnce(Result.failure(cause ?: JsContextClosedException(owner.id)))
                        }
                    cont.invokeOnCancellation {
                        closeRegistration.dispose()
                    }
                    if (cont.isCompleted) {
                        closeRegistration.dispose()
                        return@suspendCancellableCoroutine
                    }
                    try {
                        then(
                            JsFunction {
                                if (cont.isCompleted) {
                                    return@JsFunction context.UNDEFINED
                                }
                                val result =
                                    runCatching {
                                        it.firstOrNull()?.escape()?.also { value -> scope.autoClose(value) } ?: context.UNDEFINED
                                    }
                                closeRegistration.dispose()
                                cont.resumeOnce(result)
                                context.UNDEFINED
                            },
                            JsFunction {
                                if (cont.isCompleted) {
                                    return@JsFunction context.UNDEFINED
                                }
                                val exception =
                                    try {
                                        it.firstOrNull()?.let { error -> JsException(error) }
                                            ?: JsException(
                                                message = "Promise rejected with no error",
                                                cause = null,
                                                data = emptyMap(),
                                            )
                                    } catch (e: Throwable) {
                                        e
                                    }
                                closeRegistration.dispose()
                                cont.resumeOnce(Result.failure(exception))
                                context.UNDEFINED
                            },
                            thiz = value,
                        )
                    } catch (e: Throwable) {
                        closeRegistration.dispose()
                        cont.resumeOnce(Result.failure(e))
                    }
                }
            // A resolved wrapper may have been released while this continuation was queued.
            owner.core.checkOpen()
        }
        if (value === thiz) JsValueAlias(thiz) else value
    }
}
