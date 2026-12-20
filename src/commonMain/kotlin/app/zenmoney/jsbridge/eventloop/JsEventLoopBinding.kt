package app.zenmoney.jsbridge.eventloop

import androidx.collection.MutableIntObjectMap
import androidx.collection.MutableIntSet
import app.zenmoney.jsbridge.JsBoolean
import app.zenmoney.jsbridge.JsContext
import app.zenmoney.jsbridge.JsEventLoopPolicies
import app.zenmoney.jsbridge.JsEventLoopPolicy
import app.zenmoney.jsbridge.JsEventLoopPolicy.ExistingApiAction
import app.zenmoney.jsbridge.JsEventLoopPolicy.MissingApiAction
import app.zenmoney.jsbridge.JsFunction
import app.zenmoney.jsbridge.JsNumber
import app.zenmoney.jsbridge.JsScope
import app.zenmoney.jsbridge.JsString
import app.zenmoney.jsbridge.JsUndefined
import app.zenmoney.jsbridge.JsValue
import app.zenmoney.jsbridge.awaitNativeCallCompletion
import app.zenmoney.jsbridge.call
import app.zenmoney.jsbridge.deferIfInNativeCall
import app.zenmoney.jsbridge.escape
import app.zenmoney.jsbridge.evalBlockScoped
import app.zenmoney.jsbridge.get
import app.zenmoney.jsbridge.hasAsyncNativeCallbacks
import app.zenmoney.jsbridge.int
import app.zenmoney.jsbridge.invoke
import app.zenmoney.jsbridge.isClosed
import app.zenmoney.jsbridge.jsScoped
import app.zenmoney.jsbridge.long
import app.zenmoney.jsbridge.longOrNull
import app.zenmoney.jsbridge.runIfOpen
import app.zenmoney.jsbridge.stringOrNull
import app.zenmoney.jsbridge.withNativeCall
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlin.math.abs

/**
 * Manages one context's JS functions and timers. Tracks callbacks run by the original scheduler.
 * Reports events to [Host], which decides when to run callbacks or recheck for idle.
 */
internal class JsEventLoopBinding(
    val context: JsContext,
    private val host: Host,
) {
    internal interface Host {
        /** A new runnable task interrupts the whole round before individual requests are disposed. */
        val isIdleRoundActive: Boolean

        /** Reject new timers after the loop has started completing. */
        fun requireTimerScope(): CoroutineScope

        /** JS has queued callbacks and may still be on the stack. */
        fun onCallbacksQueued(binding: JsEventLoopBinding)

        /** A timer or cancellation emptied the queue before its scheduled turn. */
        fun onQueueDrained(binding: JsEventLoopBinding)

        /** A timer may have changed another context while the loop was checking for idle. */
        fun onTimerExecuted()

        /** The last observed callback in this context finished or was cancelled. */
        fun onObservedCallbacksFinished()

        /** A barrier without a queue snapshot reports null and leaves the ready queue unchanged. */
        fun onIdleCheckResult(
            binding: JsEventLoopBinding,
            hasQueuedCallbacks: Boolean?,
        )
    }

    private val timerJobs = MutableIntObjectMap<Job>(0)
    private var cancelledTimerIds: StringBuilder? = null
    private val cancelledBeforeRegistration = MutableIntSet(0)
    private val timerLock = Mutex()
    private var queueRevision = 0L
    var idleCheckFailure: Throwable? = null
        private set
    private var tickFunction: JsFunction? = null
    private var readStateFunction: JsFunction? = null
    private var disposeFunction: JsFunction? = null
    private var hasObservers = false
    private var isClosed = false
    private var idleCheckHandle: DisposableHandle? = null
    private var observedCallbacksRevision = -1L

    // The host manages queue membership.
    var isQueued = false

    // A script can cancel a wakeup even before it reaches the dispatcher. A wakeup
    // posted after that script carries its reply ID. Zero means no comparable reply.
    private var recheckAfter = 0
    var recheckBeforeTick = false
        private set

    fun invalidateQueue(replyId: Int) {
        recheckBeforeTick = true
        recheckAfter = replyId
    }

    fun confirmQueue() {
        recheckBeforeTick = false
        recheckAfter = 0
    }

    var hasObservedCallbacks = false
        private set

    // A submission invalidates the outstanding read even before the dispatcher can dispose it.
    private enum class IdleCheck { NONE, PENDING, INVALIDATED }

    private var idleCheck = IdleCheck.NONE
    val needsIdleCheck: Boolean get() = idleCheck == IdleCheck.INVALIDATED
    val isCheckingForIdle: Boolean get() = idleCheck == IdleCheck.PENDING

    context(scope: JsScope)
    private fun captureFunctions(
        api: JsFunction,
        policies: JsEventLoopPolicies,
    ) {
        try {
            // Each property read is a blocking call on WebView.
            val mayObserve = policies.any { it.ifPresent == ExistingApiAction.OBSERVE }
            val mayReplace = policies.any { it.ifPresent == ExistingApiAction.REPLACE || it.ifMissing == MissingApiAction.INSTALL }
            val dispose = if (mayObserve) api["dispose"] as? JsFunction else null
            val tick = if (mayReplace) api["tick"] as? JsFunction else null
            // With asynchronous native callbacks the "queued" event may still be in transit.
            if (dispose != null || (tick != null && context.hasAsyncNativeCallbacks)) {
                readStateFunction = (api["readState"] as JsFunction).escape()
            }
            hasObservers = dispose != null
            // The installation result doubles as a cancellation hook for replacement-only bindings.
            disposeFunction = (dispose ?: api.takeIf { tick != null })?.escape()
            tickFunction = tick?.escape()
        } catch (error: Throwable) {
            runCatching { api(JsBoolean(true)) }.exceptionOrNull()?.let(error::addSuppressed)
            throw error
        }
    }

    inline fun tick(onMoreWork: () -> Unit) {
        // An eager dispatcher can enter run() while JS is still registering or cancelling callbacks.
        val revision = queueRevision
        if (context.deferIfInNativeCall { if (!isClosed && revision == queueRevision) host.onCallbacksQueued(this) }) return
        val function = tickFunction ?: return
        if (function.isClosed) return
        context.runIfOpen {
            // Publish the next turn before deferred callbacks can cancel it or throw.
            context.withNativeCall {
                if (applyState(function.call().use { it.decodeState() })) onMoreWork()
            }
        }
    }

    // Each timer job invokes only its own callback on the loop dispatcher. An interval
    // cannot fire again until this call returns, even when run() is cancelled or absent.
    private suspend fun runTimer(id: Int): Boolean {
        // An eager dispatcher may resume this timer before the current script has returned.
        context.awaitNativeCallCompletion()
        val function = checkNotNull(tickFunction)
        var repeat = false
        context.runIfOpen {
            jsScoped(context) {
                val args = listOf(JsNumber(id))
                while (true) {
                    val state = function.call(args).use { it.decodeState() }
                    if (applyState(state)) {
                        host.onCallbacksQueued(this@JsEventLoopBinding)
                    } else if (isQueued) {
                        host.onQueueDrained(this@JsEventLoopBinding)
                    }
                    if (state and 2L == 0L) {
                        repeat = state and 4L != 0L
                        break
                    }
                    yield()
                }
            }
        }
        host.onTimerExecuted()
        return repeat
    }

    // The low bits report queued callbacks, an immediate timer retry or a repeating interval.
    // The sign of the revision reports pending observers.
    private fun JsValue.decodeState(): Long {
        check(this is JsNumber) { "Invalid JavaScript event loop state" }
        return long
    }

    private fun applyState(
        state: Long,
        idleSnapshot: Boolean = false,
    ): Boolean {
        val signedRevision = state shr 3
        val revision = abs(signedRevision)
        updateObservedCallbacks(revision, signedRevision > 0)
        // A notification can overtake a snapshot in transit or arrive from a microtask
        // before a local call returns. Keep the newer queue membership in either case.
        if (revision < queueRevision) return isQueued
        queueRevision = revision
        // A successful tick already includes the snapshot for its own reply.
        // A reentrant submission can invalidate it before the call returns.
        if (idleSnapshot || recheckAfter != 0) confirmQueue()
        return state and 1L != 0L
    }

    private fun updateObservedCallbacks(
        revision: Long,
        hasObservedCallbacks: Boolean,
    ) {
        if (revision <= observedCallbacksRevision) return
        observedCallbacksRevision = revision
        this.hasObservedCallbacks = hasObservedCallbacks
    }

    /** Wake the waiter once, even if several submissions invalidate the same reply. */
    fun markForIdleCheck(): Boolean {
        if (needsIdleCheck) return false
        idleCheck = IdleCheck.INVALIDATED
        return true
    }

    fun startIdleCheckIfObserving() {
        if (hasObservers && context.hasAsyncNativeCallbacks) startIdleCheck()
    }

    fun isIdleCheckFunction(function: JsFunction): Boolean = function === readStateFunction

    /** Check for queued and observed callbacks after earlier scripts and their microtasks. */
    fun startIdleCheck() {
        cancelIdleCheck()
        if (context.isClosed) return
        idleCheck = IdleCheck.PENDING
        try {
            idleCheckHandle =
                context.invokeAfterPendingTasks(readStateFunction) { result ->
                    if (!host.isIdleRoundActive || !isCheckingForIdle) return@invokeAfterPendingTasks
                    val queued =
                        result.mapCatching {
                            if (readStateFunction == null) null else applyState(checkNotNull(it).decodeState(), idleSnapshot = true)
                        }
                    idleCheckFailure = queued.exceptionOrNull()
                    idleCheck = IdleCheck.NONE
                    if (queued.isSuccess) cancelledBeforeRegistration.clear()
                    host.onIdleCheckResult(this, queued.getOrNull())
                }
        } catch (error: Exception) {
            cancelIdleCheck()
            if (!context.isClosed) idleCheckFailure = error
        }
    }

    /** Stop waiting for the current reply and clear any request for another check. */
    fun cancelIdleCheck() {
        idleCheck = IdleCheck.NONE
        idleCheckFailure = null
        idleCheckHandle?.dispose()
        idleCheckHandle = null
    }

    fun close(drained: Boolean = false) {
        isClosed = true
        cancelIdleCheck()
        // An accessor can enqueue work even while attaching to an already completed loop.
        val needsDisposal = !drained || hasObservers || timerJobs.isNotEmpty() || cancelledTimerIds != null
        timerJobs.forEachValue { it.cancel() }
        timerJobs.clear()
        cancelledTimerIds = null
        cancelledBeforeRegistration.clear()
        tickFunction?.close()
        disposeFunction?.use { dispose ->
            // A successful run has already drained replacement queues. Avoid another page request.
            if (!needsDisposal) return@use
            try {
                if (!dispose.isClosed) context.invokeAfterPendingTasks(dispose)
            } catch (_: Exception) {
                // A detached document may reject disposal. Other contexts must still be released.
            }
        }
        readStateFunction?.close()
    }

    private suspend fun releaseCancelledTimer(id: Int) {
        val ids = cancelledTimerIds
        if (ids != null) {
            ids.append(',').append(id)
            return
        }
        cancelledTimerIds = StringBuilder().append(id)
        // Let other timers cancelled by the same cancelChildren() join this batch.
        // The first timer remains a child until the command has been submitted.
        if (context.hasAsyncNativeCallbacks) withContext(NonCancellable) { yield() }
        // An accessor may cancel a timer before install() receives the disposal function.
        if (disposeFunction != null) flushCancelledTimers()
    }

    private fun flushCancelledTimers() {
        val batch = cancelledTimerIds ?: return
        cancelledTimerIds = null
        context.runIfOpen {
            jsScoped(context) {
                context.invokeAfterPendingTasks(checkNotNull(disposeFunction), listOf(JsBoolean(false), JsString(batch.toString())))
            }
        }
    }

    private fun scheduleTimer(
        id: Int,
        delayMs: Long,
    ) {
        if (cancelledBeforeRegistration.remove(id)) return
        val owner = host.requireTimerScope()
        // Register on the owner thread before the first suspension. Even immediate
        // cancelChildren() will now execute the cleanup in finally.
        owner.launch(start = CoroutineStart.UNDISPATCHED) {
            timerJobs[id] = coroutineContext.job
            try {
                // Enter the dispatch queue before delaying. A new zero-delay timer created
                // in a callback must also yield to the immediates reported by that callback.
                yield()
                if (delayMs <= 0L) yield()
                do {
                    delay(delayMs)
                    // Preserve firing order across suspensions for this context's nextTicks.
                    if (!timerLock.withLock { runTimer(id) }) break
                    if (delayMs <= 0L) yield()
                } while (true)
            } finally {
                // JS clear already removed the entry. Whole-loop disposal clears all timers together.
                if (timerJobs.remove(id) != null && !isActive && owner.isActive && !isClosed) {
                    releaseCancelledTimer(id)
                }
            }
        }
    }

    fun install(policies: JsEventLoopPolicies) {
        if (!policies.any { it.ifPresent != ExistingApiAction.KEEP || it.ifMissing != MissingApiAction.SKIP }) return
        jsScoped(context) {
            var areTimerEventsEnabled = true
            val nativeTimerEvent =
                JsFunction {
                    if (!areTimerEventsEnabled) return@JsFunction JsUndefined()
                    when (val event = it.getOrNull(0)?.stringOrNull) {
                        "queued", "drained" -> {
                            if (this@JsEventLoopBinding.isClosed) return@JsFunction JsBoolean(false)
                            val revision = it[1].long
                            if (revision > queueRevision) {
                                queueRevision = revision
                                if (event == "queued") {
                                    if (recheckAfter != 0 && it.getOrNull(2)?.int == recheckAfter) {
                                        confirmQueue()
                                    }
                                    host.onCallbacksQueued(this@JsEventLoopBinding)
                                } else {
                                    host.onQueueDrained(this@JsEventLoopBinding)
                                }
                            }
                        }

                        "observe" -> {
                            val hadObservedCallbacks = hasObservedCallbacks
                            updateObservedCallbacks(it[1].long, it[2].int > 0)
                            if (hadObservedCallbacks && !hasObservedCallbacks) host.onObservedCallbacksFinished()
                        }

                        "schedule" -> {
                            scheduleTimer(it[1].int, it[2].longOrNull ?: 0L)
                            if (context.hasAsyncNativeCallbacks) return@JsFunction JsBoolean(true)
                        }

                        "cancel" -> {
                            val id = it[1].int
                            val timer = timerJobs.remove(id)
                            if (timer != null) {
                                timer.cancel()
                            } else if (context.hasAsyncNativeCallbacks) {
                                cancelledBeforeRegistration.add(id)
                            }
                        }

                        else -> {
                            throw IllegalArgumentException("unexpected event loop event")
                        }
                    }
                    JsUndefined()
                }
            try {
                evalBlockScoped(
                    eventLoopScript(policies, context.hasAsyncNativeCallbacks),
                    "nativeTimerEvent" to nativeTimerEvent,
                ).let { captureFunctions(it as JsFunction, policies) }
                flushCancelledTimers()
            } catch (error: Throwable) {
                // In-flight events from a failed attachment must not affect a later retry.
                areTimerEventsEnabled = false
                throw error
            }
        }
    }
}

private inline fun JsEventLoopPolicies.any(predicate: (JsEventLoopPolicy) -> Boolean): Boolean =
    predicate(timers) || predicate(immediate) || predicate(nextTick)
