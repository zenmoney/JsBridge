package app.zenmoney.jsbridge

import androidx.collection.ObjectList
import androidx.collection.mutableObjectListOf
import app.zenmoney.jsbridge.JsEventLoopPolicy.ExistingApiAction
import app.zenmoney.jsbridge.JsEventLoopPolicy.MissingApiAction
import app.zenmoney.jsbridge.eventloop.JsEventLoopBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlin.concurrent.Volatile
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext

private const val MAX_TICKS_PER_BATCH = 32
private const val IDLE_CHECK_TIMEOUT_MS = 10_000L

/** A run could not confirm that all contexts were idle. The loop stays open for a later run. */
class JsEventLoopIdleTimeoutException internal constructor() :
    IllegalStateException("Timed out waiting for JavaScript contexts to become idle")

/**
 * Policies for the JavaScript API groups connected by [JsEventLoop.attachTo].
 * Each group defaults to replacing existing functions and installing missing ones.
 *
 * @property timers Policy for `setTimeout`, `setInterval`, `clearTimeout` and `clearInterval`, which share a timer ID pool.
 * @property immediate Policy for `setImmediate` and `clearImmediate`.
 * @property nextTick Policy for `process.nextTick`. Installing it creates `process` if it is absent.
 */
data class JsEventLoopPolicies(
    val timers: JsEventLoopPolicy = JsEventLoopPolicy(ExistingApiAction.REPLACE, MissingApiAction.INSTALL),
    val immediate: JsEventLoopPolicy = JsEventLoopPolicy(ExistingApiAction.REPLACE, MissingApiAction.INSTALL),
    val nextTick: JsEventLoopPolicy = JsEventLoopPolicy(ExistingApiAction.REPLACE, MissingApiAction.INSTALL),
)

/**
 * How an API group is connected to [JsEventLoop]. A group is present only when all its members are functions.
 * Otherwise [ifMissing] applies to the whole group, including any existing members.
 *
 * [ExistingApiAction.KEEP] with [MissingApiAction.SKIP] leaves properties untouched without reading getters.
 * [ExistingApiAction.REPLACE] with [MissingApiAction.INSTALL] installs functions without reading the originals.
 * Other combinations check availability and may invoke getters. Getter errors and failures to install or observe
 * functions fail attachment; they are not treated as missing APIs. Failed attachment rolls back its changes.
 */
data class JsEventLoopPolicy(
    val ifPresent: ExistingApiAction,
    val ifMissing: MissingApiAction,
) {
    /** Action for a complete group of existing functions. */
    enum class ExistingApiAction {
        /** Leave the functions unchanged. Their work is not awaited by [JsEventLoop.run]. */
        KEEP,

        /**
         * Wrap existing functions and await registrations made through the wrappers. The original scheduler
         * retains ownership of timing, handles, callback execution and errors. Unreplaceable functions cause
         * attachment to fail. Intervals keep [JsEventLoop.run] waiting until cleared.
         * Cancelling the loop stops observation, not the scheduled work, and restores the original functions
         * if the installed wrappers have not been replaced or locked by the page.
         *
         * Work scheduled before attachment, calls through saved original functions, and string timer handlers
         * are not observed. Returned callback promises are not awaited. Original clear functions saved before
         * attachment bypass observation too. Use the wrapped clear functions to cancel observed callbacks.
         */
        OBSERVE,

        /** Replace the group with functions scheduled by this event loop. */
        REPLACE,
    }

    /** Action for a group with missing or non-function members. */
    enum class MissingApiAction {
        /** Leave the entire group untouched. Its work is not awaited by [JsEventLoop.run]. */
        SKIP,

        /** Install the entire group with functions scheduled by this event loop. */
        INSTALL,

        /** Fail attachment with [JsException] identifying the missing group and function. */
        FAIL,
    }
}

// Job.cancel(cause) adds one framework wrapper. Any nested CancellationException is the explicitly supplied cause.
private fun Throwable?.unwrapCancellationException(): Throwable? =
    when (this) {
        is CancellationException -> cause
        else -> this
    }

private fun Job?.isDescendantOf(parent: Job): Boolean {
    var job = this
    while (job != null) {
        if (job === parent) {
            return true
        }
        job = job.parent
    }
    return false
}

private fun <T : Any> ObjectList<T>.findNextIndex(
    current: T,
    next: T?,
): Int {
    for (index in 0 until size) {
        if (this[index] === current) {
            return index + 1
        }
    }
    if (next != null) {
        for (index in 0 until size) {
            if (this[index] === next) {
                return index
            }
        }
    }
    return -1
}

/**
 * Coordinates JavaScript work and runs callbacks owned by this loop on the dispatcher supplied in [context].
 * Timer jobs run their own callbacks on this dispatcher. Ready contexts take turns draining nextTick callbacks
 * or running one immediate and its nextTicks. Observed callbacks run through their original scheduler.
 *
 * The context must contain a dispatcher confined to one thread. All [JsContext] operations associated with this
 * event loop, including [attachTo], must be performed on that dispatcher's thread. [run] and [runAndComplete] may be
 * called concurrently from coroutines outside this event loop; their executions are serialized internally.
 */
class JsEventLoop(
    context: CoroutineContext,
) : CoroutineScope {
    /** Called once on the loop dispatcher after cleanup, before waiting callers resume. */
    @Volatile
    var onCompletion: (isCancelled: Boolean, exception: Throwable?) -> Unit = { _, _ -> }

    internal val dispatcher =
        requireNotNull(context[ContinuationInterceptor] as? CoroutineDispatcher) {
            "JsEventLoop context must contain a single-threaded CoroutineDispatcher"
        }.also {
            require(it !== Dispatchers.Unconfined) {
                "JsEventLoop does not support Dispatchers.Unconfined"
            }
        }
    private val completionException = CompletableDeferred<Throwable?>()

    private val job = Job().apply { invokeOnCompletion { cause -> dispatch { finish(cause) } } }

    override val coroutineContext: CoroutineContext =
        context +
            job +
            CoroutineExceptionHandler { _, _ -> }

    private val bindings = mutableObjectListOf<JsEventLoopBinding>()
    private val readyBindings = ArrayDeque<JsEventLoopBinding>()
    private var callbackFailureDuringCancellation: Throwable? = null
    private var isCheckingForIdle = false
    private var isWaitingForObservedCallbacks = false
    private val lock = Mutex()
    private val wakeups = Channel<Unit>(Channel.CONFLATED)

    @Volatile
    private var isCompleting = false

    private val isAcceptingWork: Boolean get() = !isCompleting && job.isActive

    private fun finish(cause: Throwable?) {
        var failure = cause.unwrapCancellationException()

        fun recordFailure(error: Throwable) {
            val first = failure
            if (first == null) {
                failure = error
            } else if (first !== error) {
                first.addSuppressed(error)
            }
        }

        callbackFailureDuringCancellation?.let(::recordFailure)
        readyBindings.clear()
        // Closing one binding can detach another on this same stack.
        while (bindings.isNotEmpty()) {
            val binding = bindings.removeAt(bindings.size - 1)
            runCatching { binding.close(drained = cause == null) }.onFailure(::recordFailure)
        }
        wakeups.close()
        runCatching { onCompletion(cause != null, failure) }.onFailure(::recordFailure)
        completionException.complete(failure)
    }

    // Bindings report local events. Only the loop owns the ready queue and the idle decision.
    private val bindingHost =
        object : JsEventLoopBinding.Host {
            override val isIdleRoundActive: Boolean get() = isCheckingForIdle

            override fun requireTimerScope(): CoroutineScope {
                check(isAcceptingWork) { "JsEventLoop is closed" }
                return this@JsEventLoop
            }

            override fun onCallbacksQueued(binding: JsEventLoopBinding) {
                // A fresh wakeup supersedes a pending check of an older turn.
                if (binding.isQueued && !binding.recheckBeforeTick) {
                    signalWorkAvailable()
                } else {
                    requestTurn(binding)
                }
            }

            override fun onQueueDrained(binding: JsEventLoopBinding) {
                removeFromReadyQueue(binding)
                // A retracted turn no longer needs its outstanding queue confirmation.
                wakeIdleWaiter()
            }

            override fun onTimerExecuted() {
                if (isCheckingForIdle || isWaitingForObservedCallbacks) signalWorkAvailable()
            }

            override fun onObservedCallbacksFinished() = wakeIdleWaiter()

            override fun onIdleCheckResult(
                binding: JsEventLoopBinding,
                hasQueuedCallbacks: Boolean?,
            ) {
                if (hasQueuedCallbacks == true) {
                    if (binding.isQueued) signalWorkAvailable() else requestTurn(binding)
                } else {
                    if (hasQueuedCallbacks == false) removeFromReadyQueue(binding)
                    wakeIdleWaiter()
                }
            }
        }

    // A native reply can resume user JS and cancel an immediate before its queued
    // notification reaches us. Acknowledging a notification cannot cancel the work.
    internal fun onNativeReply(
        context: JsContext,
        replyId: Int?,
    ) {
        if (replyId == null && !isCheckingForIdle) return
        val binding = bindings.firstOrNull { it.context === context } ?: return
        if (replyId != null) binding.invalidateQueue(replyId)
        if (isCheckingForIdle) requestIdleCheck(binding)
    }

    // Without confirmation a later script may have cleared an in-flight wakeup.
    internal fun onScriptSubmitted(
        context: JsContext,
        function: JsFunction? = null,
        confirmed: Boolean = false,
        replyId: Int = 0,
    ) {
        val binding = bindings.firstOrNull { it.context === context } ?: return
        if (function != null && binding.isIdleCheckFunction(function)) return
        if (confirmed) binding.confirmQueue() else binding.invalidateQueue(replyId)
        if (isCheckingForIdle) requestIdleCheck(binding)
    }

    /**
     * Attaches [context] using the API group [policies].
     * By default existing APIs are replaced and missing APIs are installed.
     * Reattaching the same context keeps its original configuration.
     *
     * Must be called on the thread of the dispatcher passed to [JsEventLoop]. May be called while the event loop is
     * running. Attaching to an already closed event loop is allowed; native timer registration will report that it is
     * closed.
     */
    fun attachTo(
        context: JsContext,
        policies: JsEventLoopPolicies = JsEventLoopPolicies(),
    ) {
        context.withNativeCall {
            require(context.eventLoop == null || context.eventLoop === this) { "JsContext already has an event loop" }
            if (context.eventLoop === this) return@withNativeCall
            val binding = JsEventLoopBinding(context, bindingHost)
            // An accessor can re-enter run() during installation. Publish the binding before invoking JS.
            context.setEventLoop(this)
            if (isAcceptingWork) bindings.add(binding)
            try {
                binding.install(policies)
            } catch (error: Throwable) {
                // Cancel timers before the outermost call releases any waiting jobs.
                bindings.remove(binding)
                if (context.eventLoop === this) context.setEventLoop(null)
                runCatching { closeBinding(binding) }.exceptionOrNull()?.let(error::addSuppressed)
                throw error
            }
            when {
                !isAcceptingWork || context.isClosed -> binding.close()
                isCheckingForIdle -> requestIdleCheck(binding)
                else -> signalWorkAvailable()
            }
        }
    }

    private fun requestIdleCheck(binding: JsEventLoopBinding) {
        if (binding.markForIdleCheck()) wakeIdleWaiter()
    }

    // Recheck the waiting condition without discarding other contexts' replies.
    private fun wakeIdleWaiter() {
        if (isCheckingForIdle || isWaitingForObservedCallbacks) wakeups.trySend(Unit)
    }

    private fun requestTurn(binding: JsEventLoopBinding) {
        if (enqueue(binding)) signalWorkAvailable()
    }

    private fun enqueue(binding: JsEventLoopBinding): Boolean {
        if (binding.isQueued || !isAcceptingWork || binding.context.isClosed) return false
        binding.isQueued = true
        readyBindings.addLast(binding)
        return true
    }

    // Runnable work interrupts the idle check and can also unblock a pending Promise.
    internal fun signalWorkAvailable() {
        if (!isAcceptingWork) return
        isCheckingForIdle = false
        wakeups.trySend(Unit)
    }

    internal fun dispatch(
        force: Boolean = false,
        block: () -> Unit,
    ) {
        if (force || dispatcher.isDispatchNeeded(coroutineContext)) {
            dispatcher.dispatch(coroutineContext) { block() }
        } else {
            block()
        }
    }

    internal fun detachFrom(context: JsContext) {
        val index = bindings.indexOfFirst { it.context === context }
        if (index < 0) return
        closeBinding(bindings.removeAt(index))
    }

    private fun removeFromReadyQueue(binding: JsEventLoopBinding) {
        // A delayed drain can precede another wakeup cancelled by the same script.
        // It removes this turn without confirming any later ones.
        if (!binding.isQueued) return
        binding.isQueued = false
        readyBindings.remove(binding)
    }

    private fun closeBinding(binding: JsEventLoopBinding) {
        removeFromReadyQueue(binding)
        try {
            binding.close()
        } finally {
            wakeIdleWaiter()
        }
    }

    private suspend fun runReadyBatch() {
        var batchFinished = false
        try {
            // Keep the context alive until the current batch returns, even if a callback cancels the loop.
            withContext(job) {
                tickReadyBindings()
                batchFinished = true
            }
        } catch (error: CancellationException) {
            // cancelChildren() can cancel the batch's Job without cancelling the caller or the loop.
            if (!batchFinished) throw error
            currentCoroutineContext().ensureActive()
        }
    }

    private fun tickReadyBindings() {
        repeat(MAX_TICKS_PER_BATCH) {
            if (!job.isActive || readyBindings.isEmpty()) return
            // Only the first turn has had a chance to process posted cancellations.
            val next = readyBindings.first()
            if (next.recheckBeforeTick || (it > 0 && next.context.hasAsyncNativeCallbacks)) return
            val binding = readyBindings.removeFirst()
            binding.isQueued = false
            try {
                binding.tick { enqueue(binding) }
            } catch (error: Throwable) {
                if (!job.isActive && error !is CancellationException) {
                    // finish() waits for this batch. Report both failures to the listener and every caller.
                    callbackFailureDuringCancellation = error
                    return
                }
                // A throwing JS callback reports any remaining work. A failed submission cannot send that wakeup.
                if (error !is JsException) enqueue(binding)
                throw error
            }
            // A deferred notification may retract this turn before the next blocking call.
            if (binding.isQueued && binding.context.hasAsyncNativeCallbacks) return
        }
    }

    /**
     * Run until idle, then complete the loop and release its scheduling resources.
     * Each attached context keeps its reference to the completed loop until close.
     * A failed idle check leaves the loop open, just as in [run].
     */
    suspend fun runAndComplete() {
        run(shouldComplete = true)
    }

    /**
     * Run until the loop has no child jobs, queued callbacks or observed callbacks. Lazy children
     * keep the loop waiting until their owner starts or cancels them. Check each attached
     * context for idle before returning. Work outside the selected policies, such as
     * future browser events, does not keep the loop alive. The loop stays open for more work.
     *
     * @throws JsEventLoopIdleTimeoutException if idle cannot be verified within the shared 10-second budget.
     */
    suspend fun run() {
        run(shouldComplete = false)
    }

    private suspend fun run(shouldComplete: Boolean) {
        val callerContext = currentCoroutineContext()
        check(!callerContext[Job].isDescendantOf(job)) {
            "JsEventLoop.run() cannot be called from a coroutine belonging to this event loop"
        }
        try {
            lock.withLock {
                if (isCompleting || !job.isActive) return@withLock
                // Serialize the idle decision with timer registrations. Keep the caller's Job so it can cancel the wait.
                withContext(coroutineContext.minusKey(Job)) {
                    runUntilIdle()
                    callerContext.ensureActive()
                    if (shouldComplete && job.isActive) {
                        isCompleting = true
                        job.complete()
                    }
                }
            }
        } catch (e: CancellationException) {
            callerContext.ensureActive()
            if (job.isActive) {
                throw e
            }
        }
        if (isCompleting || !job.isActive) {
            completionException.await()?.let { throw it }
        }
    }

    private suspend fun runUntilIdle() {
        while (job.isActive) {
            wakeups.tryReceive()
            // Give an already posted cancellation a chance to retract the turn.
            if (readyBindings.firstOrNull()?.context?.hasAsyncNativeCallbacks == true) yield()
            if (!job.isActive) return
            if (readyBindings.firstOrNull()?.recheckBeforeTick == false) {
                runReadyBatch()
                if (readyBindings.firstOrNull()?.context?.hasAsyncNativeCallbacks == false) yield()
                continue
            }
            val child = job.children.firstOrNull()
            if (child == null && bindings.isEmpty()) return
            if (child != null && readyBindings.isEmpty()) {
                // Joining a lazy child would start it. Observe completion while allowing queued
                // callbacks to wake us too, e.g. to resolve a pending Promise.
                val completion = child.invokeOnCompletion { wakeups.trySend(Unit) }
                try {
                    wakeups.receiveCatching()
                } finally {
                    completion.dispose()
                }
            } else {
                // With a single context the same read can also prove idle if its turn was cancelled.
                // Otherwise leave unrelated contexts alone until the ready queue has drained.
                val queuedOnly = child != null || (readyBindings.isNotEmpty() && bindings.size > 1)
                if (!awaitIdleChecks(queuedOnly) || readyBindings.isNotEmpty() || job.children.any()) continue
                if (!bindings.any { it.hasObservedCallbacks }) return
                // Discard signals from the completed check before waiting for a state change.
                wakeups.tryReceive()
                isWaitingForObservedCallbacks = true
                try {
                    wakeups.receiveCatching()
                } finally {
                    isWaitingForObservedCallbacks = false
                }
            }
        }
    }

    /** A timeout is never proof of idle. Known work can still wake us for a fresh check. */
    private suspend fun awaitIdleChecks(queuedOnly: Boolean): Boolean {
        isCheckingForIdle = true
        try {
            val checked =
                withTimeoutOrNull(IDLE_CHECK_TIMEOUT_MS) {
                    // A child or another context can depend on a queued callback.
                    // Confirm these turns without polling unrelated contexts.
                    var isFirstPass = true
                    do {
                        forEachBinding {
                            if (it.participatesInCheck(queuedOnly) && (isFirstPass || it.needsIdleCheck)) it.startIdleCheck()
                        }
                        isFirstPass = false
                        awaitIdleReplies(queuedOnly)
                        if (!isCheckingForIdle) break
                        // Invalidated queue confirmations share the same deadline as their first request.
                        if (queuedOnly) continue

                        // A context can register callbacks while another is still responding.
                        // Recheck contexts with observers without running any callbacks.
                        if (!bindings.any { it.needsIdleCheck }) {
                            forEachBinding { it.startIdleCheckIfObserving() }
                            if (bindings.any { it.isCheckingForIdle }) awaitIdleReplies()
                        }
                        // An eager dispatcher can resume us inside a different context's script, or
                        // before the last deferred action has run. Its previous reply is now stale.
                        forEachBinding {
                            if (!it.isCheckingForIdle && it.context.hasPendingNativeWork) {
                                it.markForIdleCheck()
                                it.context.awaitNativeCallCompletion()
                            }
                        }
                    } while (isCheckingForIdle && bindings.any { it.needsIdleCheck && it.participatesInCheck(queuedOnly) })
                    true
                }
            if (!isCheckingForIdle || !job.isActive || (!queuedOnly && job.children.any())) return false
            if (checked == null && (queuedOnly || !bindings.any { it.hasObservedCallbacks })) throw JsEventLoopIdleTimeoutException()
            bindings.forEach { it.idleCheckFailure?.let { failure -> throw failure } }
            return !queuedOnly
        } finally {
            isCheckingForIdle = false
            bindings.forEach { it.cancelIdleCheck() }
        }
    }

    private fun JsEventLoopBinding.participatesInCheck(queuedOnly: Boolean): Boolean = !queuedOnly || (isQueued && recheckBeforeTick)

    private suspend fun awaitIdleReplies(queuedOnly: Boolean = false) {
        // Inline replies from local engines have already returned to the caller.
        if (!bindings.any { it.isCheckingForIdle || it.context.hasAsyncNativeCallbacks }) return
        while (true) {
            // Let the callback finish before checking which replies are still pending.
            // A document due for another idle check may have closed in the meantime.
            yield()
            if (!isCheckingForIdle) return
            // A drained or reconfirmed turn no longer needs its outstanding queue check.
            var pending = false
            bindings.forEach {
                if (it.participatesInCheck(queuedOnly)) {
                    if (it.needsIdleCheck) return
                    if (it.isCheckingForIdle) pending = true
                }
            }
            if (!pending) {
                // A notification can already be posted behind this continuation. Give its child
                // one turn to finish before ordering another round of snapshots.
                if (!queuedOnly && job.children.any()) yield()
                return
            }
            // Confirmations can be slow. Other contexts can run while the replies are in flight.
            val ready = readyBindings.indexOfFirst { !it.recheckBeforeTick }
            if (ready < 0) {
                wakeups.receiveCatching()
            } else {
                repeat(ready) { readyBindings.addLast(readyBindings.removeFirst()) }
                runReadyBatch()
            }
        }
    }

    private inline fun forEachBinding(block: (JsEventLoopBinding) -> Unit) {
        var index = 0
        while (job.isActive && index < bindings.size) {
            val current = bindings[index]
            val next = if (index + 1 < bindings.size) bindings[index + 1] else null
            block(current)
            if (index < bindings.size && bindings[index] === current) {
                index++
            } else {
                index = bindings.findNextIndex(current, next)
                if (index < 0) {
                    // Both entries disappeared during the callback. Restart the idle check.
                    signalWorkAvailable()
                    return
                }
            }
        }
    }

    fun cancel(exception: Throwable? = null) {
        cancel(exception?.message ?: "", exception)
    }
}
