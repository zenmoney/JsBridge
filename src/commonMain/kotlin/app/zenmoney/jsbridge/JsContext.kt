@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package app.zenmoney.jsbridge

import co.touchlab.stately.concurrency.Lock
import co.touchlab.stately.concurrency.withLock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import kotlinx.coroutines.completeWith
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch

expect sealed class JsContext(
    unit: Unit,
) : AutoCloseable {
    internal abstract val core: JsContextCore

    abstract var getPlainValueOf: JsScope.(value: JsValue, state: JsPlainValueState) -> Any?

    abstract val globalThis: JsObject

    internal abstract val NULL: JsNull
    internal abstract val UNDEFINED: JsUndefined

    @Throws(JsException::class)
    internal abstract fun evaluateScript(script: String): JsValue

    @Throws(JsException::class)
    internal abstract fun callFunction(
        f: JsFunction,
        args: List<JsValue>,
        thiz: JsValue,
    ): JsValue

    /**
     * Run [function] after previously submitted scripts and their microtasks. Without a function,
     * only signal completion. Supply [function], [onResult], or both. The caller may
     * release [function] and its [args] as soon as this method returns.
     * A nested call waits for the outermost script and its microtasks to finish.
     * The context must process its jobs independently of this check.
     *
     * Queued implementations deliver earlier JS-to-native calls before completing the check.
     * Notifications covered by the snapshot may arrive later. Implementations report scripts and
     * native replies submitted during a check via [JsEventLoop.onScriptSubmitted].
     * [onResult] runs on the owning dispatcher, possibly inline. A successful result borrows
     * the value for the callback, or contains null if no function was supplied. JS exceptions
     * are failures. Without a callback, both the value and JS exceptions are discarded.
     * Disposing the returned handle suppresses late callbacks, including queued ones.
     */
    internal abstract fun invokeAfterPendingTasks(
        function: JsFunction? = null,
        args: List<JsValue> = emptyList(),
        onResult: ((Result<JsValue?>) -> Unit)? = null,
    ): DisposableHandle?

    @Throws(JsException::class)
    internal abstract fun callFunctionAsConstructor(
        f: JsFunction,
        args: List<JsValue>,
    ): JsValue

    internal abstract fun createArray(value: Iterable<JsValue>): JsArray

    internal abstract fun createBoolean(value: Boolean): JsBoolean

    internal abstract fun createBooleanObject(value: Boolean): JsBooleanObject

    internal abstract fun createDate(millis: Long): JsDate

    internal abstract fun createError(exception: Throwable): JsObject

    internal abstract fun createException(error: JsValue): JsException

    internal abstract fun createFunction(value: JsFunctionScope.(args: List<JsValue>) -> JsValue): JsFunction

    internal abstract fun createNumber(value: Number): JsNumber

    internal abstract fun createNumberObject(value: Number): JsNumberObject

    internal abstract fun createObject(): JsObject

    internal abstract fun createPromise(executor: JsScope.(resolve: JsFunction, reject: JsFunction) -> Unit): JsPromise

    internal abstract fun createString(value: String): JsString

    internal abstract fun createStringObject(value: String): JsStringObject

    internal abstract fun createUint8Array(value: ByteArray): JsUint8Array

    internal abstract fun <T : JsValue> createValueAlias(value: T): T

    internal abstract fun closeValue(value: JsValue)

    /**
     * Registers a callback invoked once when this context starts closing, before scope and runtime cleanup.
     * [handler] receives null for ordinary closing, or the original failure that forced this context to close.
     * An explicit close preserves a WebView renderer failure reported before closing starts. Once closing starts,
     * its cause is final. WebView timeout diagnostics are populated before notification. The job returned by
     * [closeAsync] reports handler and cleanup failures.
     *
     * Registration and disposal are thread-safe. If closing has already started, [handler] is invoked immediately
     * on the registering thread with the saved cause. Otherwise, it runs on the thread starting closure. Handlers
     * must be brief and must not access JavaScript values or block waiting for another thread. Handler failures
     * do not prevent other handlers or cleanup; exceptions from an immediately invoked late handler propagate
     * to its registering caller. Disposing a registration cannot cancel a notification already selected for delivery.
     */
    fun invokeOnClose(handler: (cause: Throwable?) -> Unit): DisposableHandle

    /**
     * Marks this context closed, schedules cleanup on its event-loop dispatcher, and returns a job completed after
     * cleanup. Cancelling the returned job does not cancel closing the context. A cleanup failure completes the job
     * exceptionally; use invokeOnCompletion to inspect it (Job.join only waits for completion).
     */
    fun closeAsync(): Job

    /**
     * Closes this context on the thread that owns the JavaScript runtime. Implementations may defer cleanup that
     * cannot safely finish synchronously. Use [closeAsync] to await completion of all cleanup.
     */
    abstract override fun close()

    internal abstract fun getObjectValue(
        obj: JsArray,
        index: Int,
    ): JsValue

    internal abstract fun getObjectValue(
        obj: JsObject,
        key: String,
    ): JsValue
}

expect class JsEngineContext : JsContext {
    constructor()

    override val core: JsContextCore
    override var getPlainValueOf: JsScope.(value: JsValue, state: JsPlainValueState) -> Any?
    override val globalThis: JsObject
    override val NULL: JsNull
    override val UNDEFINED: JsUndefined

    override fun evaluateScript(script: String): JsValue

    override fun callFunction(
        f: JsFunction,
        args: List<JsValue>,
        thiz: JsValue,
    ): JsValue

    override fun invokeAfterPendingTasks(
        function: JsFunction?,
        args: List<JsValue>,
        onResult: ((Result<JsValue?>) -> Unit)?,
    ): DisposableHandle?

    override fun callFunctionAsConstructor(
        f: JsFunction,
        args: List<JsValue>,
    ): JsValue

    override fun createArray(value: Iterable<JsValue>): JsArray

    override fun createBoolean(value: Boolean): JsBoolean

    override fun createBooleanObject(value: Boolean): JsBooleanObject

    override fun createDate(millis: Long): JsDate

    override fun createError(exception: Throwable): JsObject

    override fun createException(error: JsValue): JsException

    override fun createFunction(value: JsFunctionScope.(args: List<JsValue>) -> JsValue): JsFunction

    override fun createNumber(value: Number): JsNumber

    override fun createNumberObject(value: Number): JsNumberObject

    override fun createObject(): JsObject

    override fun createPromise(executor: JsScope.(resolve: JsFunction, reject: JsFunction) -> Unit): JsPromise

    override fun createString(value: String): JsString

    override fun createStringObject(value: String): JsStringObject

    override fun createUint8Array(value: ByteArray): JsUint8Array

    override fun <T : JsValue> createValueAlias(value: T): T

    override fun closeValue(value: JsValue)

    override fun close()

    override fun getObjectValue(
        obj: JsArray,
        index: Int,
    ): JsValue

    override fun getObjectValue(
        obj: JsObject,
        key: String,
    ): JsValue
}

internal inline fun JsEngineContext.createPromise(
    noinline executor: JsScope.(resolve: JsFunction, reject: JsFunction) -> Unit,
    construct: (JsFunction) -> JsPromise,
): JsPromise =
    createFunction {
        executor(this, it[0] as JsFunction, it[1] as JsFunction)
        UNDEFINED
    }.use(construct)

@Suppress("FunctionName")
fun JsContext(): JsEngineContext = JsEngineContext()

internal const val JS_RUNTIME_BRIDGE = "globalThis[globalThis.Symbol.for('app.zenmoney.jsbridge')]"

internal const val JS_NATIVE_PROMISE_GLOBAL_PROPERTY = "__appZenmoneyNativePromise"

internal val jsPromiseRejectionTrackingScript: String =
    """
    (function () {
        if (globalThis.__appZenmoneyPromiseRejectionTrackingInstalled) return;

        const nativePromise = globalThis.Promise;
        if (typeof nativePromise !== "function") return;

        globalThis.__appZenmoneyPromiseRejectionTrackingInstalled = true;

        try {
            Object.defineProperty(globalThis, "$JS_NATIVE_PROMISE_GLOBAL_PROPERTY", {
                configurable: false,
                enumerable: false,
                value: nativePromise,
                writable: false,
            });
        } catch (_) {
            globalThis.$JS_NATIVE_PROMISE_GLOBAL_PROPERTY = nativePromise;
        }

        const nativeThen = nativePromise.prototype.then;
        const nativeCatch = nativePromise.prototype.catch;
        const nativeFinally = nativePromise.prototype.finally;
        const promiseStates = new WeakMap();

        function deferToHostTurn(callback) {
            if (typeof globalThis.setTimeout === "function") {
                try {
                    globalThis.setTimeout(callback, 0);
                    return;
                } catch (_) {
                    // A disposed WebView's timer throws; the rejection observer must still complete.
                }
            }
            nativeThen.call(nativePromise.resolve(), callback);
        }

        function createPromiseRejectionEvent(type, promise, reason) {
            if (typeof globalThis.PromiseRejectionEvent === "function") {
                try {
                    return new globalThis.PromiseRejectionEvent(type, {
                        promise: promise,
                        reason: reason,
                        cancelable: true,
                    });
                } catch (_) {
                }
            }
            if (typeof globalThis.Event === "function") {
                const event = new globalThis.Event(type, { cancelable: true });
                event.promise = promise;
                event.reason = reason;
                return event;
            }
            return {
                type: type,
                promise: promise,
                reason: reason,
                defaultPrevented: false,
                preventDefault() {
                    this.defaultPrevented = true;
                },
            };
        }

        function dispatchPromiseRejectionEvent(type, promise, reason) {
            const event = createPromiseRejectionEvent(type, promise, reason);
            if (typeof globalThis.dispatchEvent === "function" && typeof globalThis.Event === "function") {
                globalThis.dispatchEvent(event);
            } else {
                const handler = globalThis["on" + type];
                if (typeof handler === "function") {
                    handler.call(globalThis, event);
                }
            }
        }

        function track(promise, derived = false) {
            if (
                !promise ||
                typeof promise !== "object" && typeof promise !== "function" ||
                promiseStates.has(promise)
            ) {
                return promise;
            }
            const state = {
                handled: false,
                notified: false,
                reason: undefined,
            };
            promiseStates.set(promise, state);
            // The observer's own subscription must create a native Promise. Otherwise
            // Symbol.species constructs the subclass again and recursively installs observers.
            if (derived) Object.defineProperty(promise, "constructor", { configurable: true, value: nativePromise });
            nativeThen.call(
                promise,
                undefined,
                reason => {
                    if (state.handled) return;
                    deferToHostTurn(() => {
                        if (state.handled) return;
                        deferToHostTurn(() => {
                            if (state.handled) return;
                            state.reason = reason;
                            state.notified = true;
                            dispatchPromiseRejectionEvent("unhandledrejection", promise, reason);
                        });
                    });
                },
            );
            if (derived) {
                delete promise.constructor;
                return promise;
            }
            try {
                Object.defineProperty(promise, "constructor", {
                    configurable: true,
                    enumerable: false,
                    value: trackedPromise,
                    writable: true,
                });
            } catch (_) {
            }
            return promise;
        }

        function markHandled(promise) {
            const state = promiseStates.get(promise);
            if (!state || state.handled) return;
            state.handled = true;
            if (state.notified) {
                deferToHostTurn(() => dispatchPromiseRejectionEvent("rejectionhandled", promise, state.reason));
            }
        }

        nativePromise.prototype.then = function then(onFulfilled, onRejected) {
            track(this);
            markHandled(this);
            return track(nativeThen.call(this, onFulfilled, onRejected));
        };
        nativePromise.prototype.catch = function catchPromise(onRejected) {
            track(this);
            markHandled(this);
            return track(nativeCatch.call(this, onRejected));
        };
        if (typeof nativeFinally === "function") {
            nativePromise.prototype.finally = function finallyPromise(onFinally) {
                track(this);
                markHandled(this);
                return track(nativeFinally.call(this, onFinally));
            };
        }

        const trackedPromise = function Promise(executor) {
            if (typeof new.target === "undefined") {
                throw new TypeError("Promise constructor cannot be invoked without 'new'");
            }
            const promise = typeof Reflect === "object" && typeof Reflect.construct === "function"
                ? Reflect.construct(nativePromise, [executor], new.target)
                : new nativePromise(executor);
            return track(promise, new.target !== trackedPromise);
        };
        trackedPromise.prototype = nativePromise.prototype;
        if (typeof Object.setPrototypeOf === "function") {
            Object.setPrototypeOf(trackedPromise, nativePromise);
        }
        globalThis.Promise = trackedPromise;
    })();
    """.trimIndent()

class JsPlainValueState internal constructor() {
    private val values = mutableMapOf<JsValue, Any?>()

    operator fun contains(value: JsValue): Boolean = values.containsKey(value)

    operator fun get(value: JsValue): Any? = values[value]

    operator fun set(
        value: JsValue,
        plainValue: Any?,
    ) {
        values[value] = plainValue
    }

    fun remove(value: JsValue) {
        values.remove(value)
    }
}

@OptIn(ExperimentalAtomicApi::class)
private val index = AtomicInt(0)

internal class JsContextClosedException(
    val contextId: Int,
) : IllegalStateException(MESSAGE) {
    companion object {
        const val MESSAGE = "JsContext is closed"
    }
}

// Only the affected context stops processing callbacks when it closes during a shared event-loop turn.
internal inline fun <T> JsContext.runIfOpen(block: () -> T): T? {
    if (isClosed) return null
    return try {
        block()
    } catch (e: Throwable) {
        if (!core.isCloseOrDetachException(e)) throw e
        null
    }
}

internal class JsContextCore(
    private val context: JsContext,
    val hasAsyncNativeCallbacks: Boolean = false,
    val nativeExceptions: JsNativeExceptionState? = null,
) {
    private companion object {
        const val STATE_ACTIVE = 0
        const val STATE_NOTIFYING_CLOSE = 1
        const val STATE_CLOSING = 2
        const val STATE_CLOSED = 3
    }

    private class CloseHandler(
        val handler: (Throwable?) -> Unit,
    )

    @Suppress("PropertyName")
    internal var _scope: JsScope? = JsScope().also { it._context = context }
    var scopeValuesPool: MutableList<ArrayList<AutoCloseable>>? = arrayListOf()

    @Volatile
    var eventLoop: JsEventLoop? = null

    private val state = AtomicInt(STATE_ACTIVE)
    private val isCloseCleanupStarted = AtomicInt(0)
    private var nativeCallDepth = 0
    private var deferredActions: ArrayDeque<() -> Unit>? = null
    private var isDrainingActions = false
    private val closeHandlersLock = Lock()
    private val closeHandlers = linkedSetOf<CloseHandler>()

    // Guarded by closeHandlersLock until closing starts, then immutable for late subscribers.
    private var closeCause: Throwable? = null
    private val closeHandlerFailure = AtomicReference<Throwable?>(null)
    private val closeJob = Job()

    @OptIn(ExperimentalAtomicApi::class)
    val id = index.incrementAndFetch()

    private var tag: Any? = null
    private var tagReader: JsFunction? = null
    private var tagSetter: JsFunction? = null
    private var plainValueFrame: PlainValueFrame? = null
    private var _valueReferences: JsValueReferenceStore? = null

    val valueReferences: JsValueReferenceStore
        get() {
            checkOpen()
            return _valueReferences ?: JsValueReferenceStore(context).also { _valueReferences = it }
        }

    val isClosed: Boolean
        get() = state.load() != STATE_ACTIVE

    fun checkOpen() {
        if (isClosed) throw closeCause ?: JsContextClosedException(id)
    }

    fun requireEventLoop(): JsEventLoop {
        checkOpen()
        return checkNotNull(eventLoop) { "JsContext has no event loop attached" }
    }

    val isInNativeCall: Boolean get() = nativeCallDepth > 0
    val shouldDeferNativeAction: Boolean get() = isInNativeCall || isDrainingActions
    val hasDeferredActions: Boolean get() = !deferredActions.isNullOrEmpty()

    // A native call can re-enter JS or close the context. JsValue results must be new
    // wrappers or context singletons so they can be released if delivery fails.
    inline fun <T> withNativeCall(block: () -> T): T {
        checkOpen()
        nativeCallDepth++
        var failure: Throwable? = null
        var deferredFailure: Throwable? = null
        val result =
            try {
                block()
            } catch (error: Throwable) {
                failure = error
                throw error
            } finally {
                if (--nativeCallDepth == 0) deferredFailure = drainDeferredActions(failure)
            }
        deferredFailure?.let { throwDeferredFailure(it, result) }
        checkOpen()
        return result
    }

    private fun throwDeferredFailure(
        error: Throwable,
        result: Any?,
    ): Nothing {
        if (result is JsValue && !result.isClosed && !result.isSingleton()) {
            runCatching { result.close() }.exceptionOrNull()?.let(error::addSuppressed)
        }
        throw error
    }

    /** Reentrant calls append to the same queue, after previously registered actions. */
    fun afterNativeCalls(action: () -> Unit) {
        if (!shouldDeferNativeAction) {
            action()
            return
        }
        val actions = deferredActions ?: ArrayDeque<() -> Unit>().also { deferredActions = it }
        actions.addLast(action)
    }

    private fun drainDeferredActions(callFailure: Throwable?): Throwable? {
        val actions = deferredActions ?: return null
        if (isDrainingActions) return null
        isDrainingActions = true
        var failure = callFailure
        try {
            // One failed callback must not prevent the remaining callbacks or runtime cleanup.
            while (actions.isNotEmpty()) {
                try {
                    actions.removeFirst().invoke()
                } catch (error: Throwable) {
                    if (failure == null) {
                        failure = error
                    } else if (error !== failure) {
                        failure.addSuppressed(error)
                    }
                }
            }
        } finally {
            isDrainingActions = false
            deferredActions = null
        }
        return failure
    }

    /** Only runtime cleanup needs a separate result for closeAsync() after close() returns. */
    fun closeRuntimeAfterNativeCalls(close: () -> Unit): Deferred<Unit>? {
        if (!shouldDeferNativeAction) {
            close()
            return null
        }
        val completion = CompletableDeferred<Unit>()
        afterNativeCalls { completion.completeWith(runCatching(close)) }
        return completion
    }

    fun isClosedWithCause(cause: Throwable): Boolean = isClosed && closeCause === cause

    fun isCloseOrDetachException(error: Throwable): Boolean {
        if (error is JsContextClosedException) return error.contextId == id
        if (!isClosed) return false
        val cause = closeCause
        if (error is JsWebViewContextDetachedException) {
            // An explicit close may win after the detach reply but before the waiting thread handles it.
            return error.contextId == id && (cause == null || cause is JsWebViewContextDetachedException)
        }
        if (cause == null) return false
        // JVM coroutine stack-trace recovery can copy the exception with the original as its cause.
        return error === cause || (error.cause === cause && error::class == cause::class && error.message == cause.message)
    }

    val scope: JsScope
        get() {
            checkOpen()
            return _scope ?: throw JsContextClosedException(id)
        }

    fun invokeOnClose(handler: (Throwable?) -> Unit): DisposableHandle {
        val closeHandler = CloseHandler(handler)
        var invokeImmediately = false
        var cause: Throwable? = null
        withCloseHandlers { handlers ->
            if (state.load() == STATE_ACTIVE) {
                handlers += closeHandler
            } else {
                invokeImmediately = true
                cause = closeCause
            }
        }
        if (invokeImmediately) {
            handler(cause)
        }
        return object : DisposableHandle {
            override fun dispose() {
                withCloseHandlers { handlers -> handlers -= closeHandler }
            }
        }
    }

    fun closeWithCause(cause: Throwable) {
        beginClose(cause)
        context.close()
    }

    fun recordCloseCause(cause: Throwable) {
        closeHandlersLock.withLock {
            if (state.load() == STATE_ACTIVE && closeCause == null) closeCause = cause
        }
    }

    fun closeAsync(): Job {
        if (beginClose()) {
            val closeContext = {
                // The failure, if any, is retained by [closeJob] and reflected by the returned waiter job.
                runCatching { context.close() }
                Unit
            }
            val attachedEventLoop = eventLoop
            if (attachedEventLoop == null) {
                closeContext()
            } else {
                try {
                    attachedEventLoop.dispatch(block = closeContext)
                } catch (_: Throwable) {
                    closeContext()
                }
            }
        }
        return createClosedWaiter()
    }

    fun addValue(value: JsValue) {
        scope.tryAutoClose(value)
    }

    fun removeValue(value: JsValue) {
        _scope?.tryEscape(value)
    }

    fun toPlainValue(value: JsValue): Any? =
        withPlainValueState { state ->
            toPlainValue(value, state)
        }

    fun toPlainMap(value: JsObject): Map<String, Any?> =
        withPlainValueState { state ->
            toPlainMap(value, state)
        }

    fun toPlainList(value: JsArray): List<Any?> =
        withPlainValueState { state ->
            toPlainList(value, state)
        }

    fun getTag(
        jsObject: JsObject,
        key: String,
    ): Any? {
        (_scope?.context as? JsWebViewContext)?.let {
            return it.getTag(jsObject, key)
        }
        return jsScoped(jsObject.context) {
            initTagReaderAndSetter(context)
            tagReader!!(jsObject, JsString(key))
            tag?.also { tag = null }
        }
    }

    fun setTag(
        jsObject: JsObject,
        key: String,
        value: Any,
    ) {
        (_scope?.context as? JsWebViewContext)?.let {
            it.setTag(jsObject, key, value)
            return
        }
        jsScoped(jsObject.context) {
            val read =
                JsFunction {
                    context.core.tag = value
                    context.UNDEFINED
                }
            initTagReaderAndSetter(context)
            tagSetter!!(jsObject, JsString(key), read)
        }
    }

    fun removeTag(
        jsObject: JsObject,
        key: String,
    ) {
        (_scope?.context as? JsWebViewContext)?.let {
            it.removeTag(jsObject, key)
            return
        }
        jsScoped(jsObject.context) {
            initTagReaderAndSetter(context)
            tagSetter!!(jsObject, JsString(key), context.UNDEFINED)
        }
    }

    private fun <T> withPlainValueState(block: JsScope.(JsPlainValueState) -> T): T {
        plainValueFrame?.let {
            return it.scope.block(it.state)
        }
        return jsScoped(scope.context) {
            val frame = PlainValueFrame(this, JsPlainValueState())
            plainValueFrame = frame
            try {
                block(frame.state)
            } finally {
                plainValueFrame = null
            }
        }
    }

    private fun JsScope.toPlainValue(
        value: JsValue,
        state: JsPlainValueState,
    ): Any? {
        if (value in state) {
            return state[value]
        }
        return context.getPlainValueOf(this, value, state).also { plainValue ->
            if (value is JsObject && plainValue.isReferencePlainValue()) {
                state[value] = plainValue
            }
        }
    }

    // Only the default conversion can discard scalar wrappers immediately. Objects may
    // be keys in the graph, and a custom converter can keep any value in its scope.
    private fun JsScope.convertMember(
        value: JsValue,
        state: JsPlainValueState,
    ): Any? =
        if (value !is JsObject && context.getPlainValueOf === defaultPlainValueOf) {
            value.use { toPlainValue(it, state) }
        } else {
            toPlainValue(value.autoClose(), state)
        }

    private fun JsScope.toPlainMap(
        value: JsObject,
        state: JsPlainValueState,
    ): Map<String, Any?> {
        if (value in state) {
            @Suppress("UNCHECKED_CAST")
            return state[value] as Map<String, Any?>
        }
        val result = linkedMapOf<String, Any?>()
        state[value] = result
        try {
            value.keys.forEach { property ->
                result[property] = convertMember(value.getValue(property), state)
            }
            return result
        } catch (e: Throwable) {
            if (state[value] === result) {
                state.remove(value)
            }
            throw e
        }
    }

    private fun JsScope.toPlainList(
        value: JsArray,
        state: JsPlainValueState,
    ): List<Any?> {
        if (value in state) {
            @Suppress("UNCHECKED_CAST")
            return state[value] as List<Any?>
        }
        val size = value.size
        val result = ArrayList<Any?>(size)
        state[value] = result
        try {
            for (index in 0 until size) {
                result.add(convertMember(value.getValue(index), state))
            }
            return result
        } catch (e: Throwable) {
            if (state[value] === result) {
                state.remove(value)
            }
            throw e
        }
    }

    private fun initTagReaderAndSetter(context: JsContext) {
        if (tagReader == null) {
            tagReader =
                context.evaluateScript(
                    """
                    (function (object, key) {
                        const getter = object[Symbol.for('appZenmoneyTag' + key)];
                        if (getter) {
                            getter();
                        }
                    })
                    """.trimIndent(),
                ) as JsFunction
            tagSetter =
                context.evaluateScript(
                    """
                    (function (object, key, getter) {
                        object[Symbol.for('appZenmoneyTag' + key)] = getter;
                    })
                    """.trimIndent(),
                ) as JsFunction
        }
    }

    /**
     * Releases context-owned values before running [cleanup] once on the owning thread.
     * Return null for synchronous cleanup or a deferred result for [closeAsync] to wait for.
     */
    fun close(cleanup: () -> Deferred<Unit>?) {
        beginClose()
        // A close handler may call close() recursively while beginClose() is still notifying handlers.
        // The original close call will perform cleanup after notification finishes.
        if (state.load() == STATE_NOTIFYING_CLOSE) return
        if (!isCloseCleanupStarted.compareAndSet(0, 1)) return

        var failure = closeHandlerFailure.load()

        fun recordFailure(error: Throwable) {
            val first = failure
            if (first == null) {
                failure = error
            } else if (first !== error) {
                first.addSuppressed(error)
            }
        }

        runCatching { _valueReferences?.close() }.onFailure(::recordFailure)
        _valueReferences = null
        // Public close handlers may run on another thread. This callback runs before releasing JS values.
        runCatching { eventLoop?.detachFrom(context) }.onFailure(::recordFailure)
        scopeValuesPool = null
        runCatching { _scope.also { _scope = null }?.close() }.onFailure(::recordFailure)
        eventLoop = null
        tag = null
        tagReader = null
        tagSetter = null
        plainValueFrame = null

        val completion = runCatching(cleanup).onFailure(::recordFailure).getOrNull()
        if (completion != null && !completion.isCompleted) {
            val previousFailure = failure
            completion.invokeOnCompletion { cleanupFailure ->
                val combined = previousFailure ?: cleanupFailure
                if (previousFailure != null && cleanupFailure != null && previousFailure !== cleanupFailure) {
                    previousFailure.addSuppressed(cleanupFailure)
                }
                completeClose(combined)
            }
        } else {
            // A completed native cleanup can already have failed synchronously.
            if (completion != null) runCatching { completion.getCompleted() }.onFailure(::recordFailure)
            completeClose(failure)
        }
        failure?.let { throw it }
    }

    private fun completeClose(failure: Throwable?) {
        state.store(STATE_CLOSED)
        if (failure == null) {
            closeJob.complete()
        } else {
            closeJob.completeExceptionally(failure)
        }
    }

    private fun createClosedWaiter(): Job {
        val waiter = Job()
        val registration =
            closeJob.invokeOnCompletion { cause ->
                if (cause == null) {
                    waiter.complete()
                } else {
                    waiter.completeExceptionally(cause)
                }
            }
        waiter.invokeOnCompletion { registration.dispose() }
        return waiter
    }

    private fun beginClose(requestedCause: Throwable? = null): Boolean {
        val handlers =
            withCloseHandlers {
                if (state.load() != STATE_ACTIVE) return false
                if (closeCause == null) closeCause = requestedCause
                state.store(STATE_NOTIFYING_CLOSE)
                it.toList().also { closeHandlers -> it.clear() }
            }
        val cause = closeCause
        if (cause != null) {
            closeJob.invokeOnCompletion { failure ->
                if (failure != null && failure !== cause) cause.addSuppressed(failure)
            }
        }
        var failure: Throwable? = null
        handlers.forEach { closeHandler ->
            try {
                closeHandler.handler(cause)
            } catch (e: Throwable) {
                // Rethrowing the close cause does not introduce a new notification/cleanup failure.
                if (e === cause) return@forEach
                if (failure == null) {
                    failure = e
                } else if (failure !== e) {
                    failure.addSuppressed(e)
                }
            }
        }
        closeHandlerFailure.store(failure)
        state.store(STATE_CLOSING)
        return true
    }

    private inline fun <T> withCloseHandlers(block: (MutableSet<CloseHandler>) -> T): T =
        closeHandlersLock.withLock { block(closeHandlers) }

    private fun Any?.isReferencePlainValue(): Boolean = this != null && this !is Boolean && this !is Number && this !is String

    private data class PlainValueFrame(
        val scope: JsScope,
        val state: JsPlainValueState,
    )
}

val JsContext.isClosed: Boolean
    get() = core.isClosed

/** Stable identifier that distinguishes this context for its lifetime. */
val JsContext.id: Int
    get() = core.id

val JsContext.eventLoop: JsEventLoop?
    get() = core.eventLoop

internal fun JsContext.setEventLoop(loop: JsEventLoop?) {
    core.eventLoop = loop
}
