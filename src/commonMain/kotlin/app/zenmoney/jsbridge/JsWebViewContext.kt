package app.zenmoney.jsbridge

import androidx.collection.MutableIntObjectMap
import androidx.collection.mutableIntIntMapOf
import androidx.collection.mutableIntListOf
import androidx.collection.mutableIntObjectMapOf
import androidx.collection.mutableIntSetOf
import app.zenmoney.jsbridge.serialization.JsValueWire
import app.zenmoney.jsbridge.webview.JsWebView
import app.zenmoney.jsbridge.webview.JsWebViewBlockingRequest
import app.zenmoney.jsbridge.webview.JsWebViewCallbackKind
import app.zenmoney.jsbridge.webview.JsWebViewCreation
import app.zenmoney.jsbridge.webview.JsWebViewEvaluationDiagnostics
import app.zenmoney.jsbridge.webview.JsWebViewEvaluationEvent
import app.zenmoney.jsbridge.webview.JsWebViewMessage
import app.zenmoney.jsbridge.webview.JsWebViewMessageHandler
import app.zenmoney.jsbridge.webview.JsWebViewPauseMonitor
import app.zenmoney.jsbridge.webview.JsWebViewPromiseReply
import app.zenmoney.jsbridge.webview.JsWebViewProtocolHandleType
import app.zenmoney.jsbridge.webview.JsWebViewProtocolValue
import app.zenmoney.jsbridge.webview.JsWebViewProtocolValueType
import app.zenmoney.jsbridge.webview.JsWebViewReadyResult
import app.zenmoney.jsbridge.webview.JsWebViewReply
import app.zenmoney.jsbridge.webview.JsWebViewRequestDiagnostics
import app.zenmoney.jsbridge.webview.JsWebViewRetainedResult
import app.zenmoney.jsbridge.webview.createJsWebView
import app.zenmoney.jsbridge.webview.jsWebViewPauseMonitor
import co.touchlab.stately.concurrency.Lock
import co.touchlab.stately.concurrency.withLock
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.TimeSource

private class JsWebViewThrownError(
    val error: JsWebViewProtocolValue,
) : Exception()

private const val NATIVE_EXCEPTION_TAG = "app.zenmoney.jsbridge.nativeException"

private typealias JsWebViewRequestCompletion = (result: Result<JsWebViewReply>, nativeFailure: Boolean) -> Unit

private class JsWebViewPendingRequest(
    val request: JsWebViewBlockingRequest<JsWebViewReply>?,
    val complete: JsWebViewRequestCompletion,
) {
    // Only the first wrapping reply may schedule execution or supersede a preparation failure.
    var isScriptPrepared = false
}
private typealias JsWebViewPendingRequests = MutableIntObjectMap<JsWebViewPendingRequest>

private class JsWebViewWaitingReply(
    val afterCall: Int,
    val request: JsWebViewPendingRequest,
    val result: Result<JsWebViewReply>,
)

/**
 * A JavaScript context backed by a native WebView.
 *
 * [close] immediately invalidates the context and prevents queued dispatches from starting new native evaluations.
 * Native cleanup runs immediately on the main thread; from other threads it is dispatched without waiting, since
 * the main thread may be waiting for the caller. Pending releases run on the main thread before the next
 * context acquires its WebView binding.
 *
 * The job returned by [closeAsync] completes after context cleanup and the native WebView disposal callback have
 * finished, including cleanup deferred by a previous [close]. Runtime disposal JavaScript is submitted before
 * native disposal; completion does not wait for a renderer acknowledgement.
 */
class JsWebViewContext internal constructor(
    createAdapter: (JsWebViewCreation) -> JsWebView,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    private val pauseMonitor: JsWebViewPauseMonitor? = jsWebViewPauseMonitor,
    private val awaitSignal: ((timeoutMillis: Long) -> Unit)? = null,
) : JsContext(Unit) {
    companion object {}

    constructor() : this(createAdapter = ::createJsWebView)

    override val core = JsContextCore(this, hasAsyncNativeCallbacks = true)
    override var getPlainValueOf: JsScope.(value: JsValue, state: JsPlainValueState) -> Any? = { value, state ->
        toBasicPlainValue(value, state)
    }

    // Only the owning thread changes the depth. The renderer callback may observe it from Main.
    @Volatile
    private var blockingCallDepth = 0

    // Reentrant execution invalidates a queue confirmation in the outer script's reply.
    private var blockingRequestId = 0
    private var requestId = 1
    private val pendingRequestsLock = Lock()

    // Guarded by pendingRequestsLock. Without a loop, the owner closes on its next request.
    private var sessionFailure: Throwable? = null
    private val pendingRequests: JsWebViewPendingRequests = mutableIntObjectMapOf()

    // The WebView can deliver a later idle reply before an earlier call reaches the owner.
    // Retain such replies on the native side so disposing a check needs no WebView message.
    private val waitingReplies = mutableMapOf<Int, JsWebViewWaitingReply>()
    private var completedCalls = 0
    private val completedOutOfOrder = mutableIntSetOf()
    private var pendingCallbackReleases: MutableList<Runnable>? = null

    // Owner thread only. Ordered notifications (e.g. clearInterval) must follow their
    // registrations even if the native channel delivers them in reverse order.
    private val waitingNotifications = mutableIntObjectMapOf<MutableList<() -> Unit>>()
    private val pendingDeallocatedHandles = mutableIntListOf()
    private val pendingHandleRefCountChanges = mutableIntIntMapOf()

    private var createAdapter: ((JsWebViewCreation) -> JsWebView)? = createAdapter
    private var creatingWebView: JsWebViewCreation? = null
    private var webView: JsWebView? = null

    @Volatile
    private var callbackDispatcher: CoroutineDispatcher? = null

    @Volatile
    private var runtimeReady: JsWebViewBlockingRequest<Unit>? = null
    private val runtimeDiagnostics = JsWebViewEvaluationDiagnostics(timeSource)

    // Owner thread only. Keep the failed wait's timing for all requests, including nested callers.
    private var runtimeInitDiagnostics: JsWebViewRequestDiagnostics? = null
    private val webViewMessageHandler =
        JsWebViewMessageHandler(
            object : JsWebViewMessageHandler.Listener {
                override fun onRuntimeReady(sessionId: Int) {
                    if (sessionId != id) return
                    runtimeReady?.complete(Result.success(Unit))
                }

                override fun onSuccess(
                    requestId: Int,
                    result: JsWebViewReply,
                    afterCall: Int,
                ) {
                    completeRequest(requestId, Result.success(result), afterCall = afterCall)
                }

                override fun onFailure(
                    requestId: Int,
                    error: JsWebViewProtocolValue,
                ) {
                    completeRequest(
                        requestId,
                        Result.failure(JsWebViewThrownError(error)),
                    )
                }

                override fun onException(
                    requestId: Int,
                    name: String,
                    message: String,
                    afterCall: Int,
                ) {
                    completeRequest(requestId, Result.failure(JsException(message, name = name)), afterCall = afterCall)
                }

                override fun onFunction(
                    jsCallbackId: Int,
                    callbackId: Int,
                    thiz: JsWebViewProtocolValue,
                    args: List<JsWebViewProtocolValue>,
                    call: Int,
                    kind: JsWebViewCallbackKind,
                    dependency: Int,
                ) {
                    val loop = core.eventLoop
                    val notification = kind != JsWebViewCallbackKind.CALL

                    fun deliver(invoke: Boolean) {
                        try {
                            if (invoke) {
                                invokeWebViewFunctionCallback(jsCallbackId, callbackId, thiz, args)
                            } else {
                                discardCallback(jsCallbackId, thiz, args, closedNotification = notification && loop?.isActive == false)
                            }
                            // Unnumbered notifications are covered by the snapshot. Their
                            // acknowledgements cannot resume user JS or invalidate that snapshot.
                            if (jsCallbackId == 0 || call == 0) return
                            // An ordinary reply can resume user JS and clear a queued callback.
                            if (!notification) blockingRequestId = 0
                            core.eventLoop?.onNativeReply(this@JsWebViewContext, if (notification) null else -jsCallbackId)
                        } finally {
                            if (call > 0) onNativeCallCompleted(call)
                            if (kind == JsWebViewCallbackKind.CANCELLABLE_NOTIFICATION) {
                                waitingNotifications.remove(call)?.forEach { runIfOpen { it() } }
                            }
                        }
                    }

                    if (loop == null) {
                        val release = Runnable { runIfOpen { deliver(false) } }
                        // A failed attachment can leave a call in transit on its original dispatcher.
                        // Before the first attachment only the next owner entry can release the
                        // arguments and reply. Recheck under the same lock used to drain that queue.
                        val dispatcher =
                            pendingRequestsLock.withLock {
                                if (core.isClosed) return
                                core.eventLoop?.dispatcher ?: callbackDispatcher ?: run {
                                    val releases =
                                        pendingCallbackReleases ?: mutableListOf<Runnable>().also { pendingCallbackReleases = it }
                                    releases.add(release)
                                    return
                                }
                            }
                        if (dispatcher.isDispatchNeeded(EmptyCoroutineContext)) {
                            dispatcher.dispatch(EmptyCoroutineContext, release)
                        } else {
                            release.run()
                        }
                        return
                    }
                    // Cancellation must still release the handles and advance the native call sequence.
                    dispatchWebViewNativeCallback(loop = loop) {
                        if (dependency > completedCalls && dependency !in completedOutOfOrder) {
                            waitingNotifications.getOrPut(dependency) { mutableListOf() }.add {
                                deliver(loop.isActive && core.eventLoop === loop)
                            }
                            return@dispatchWebViewNativeCallback
                        }
                        // State changes must still reach a live loop after cancelChildren().
                        // Ordinary callbacks obey their own job's cancellation.
                        val active = if (kind == JsWebViewCallbackKind.NOTIFICATION) loop.isActive else isActive
                        deliver(active && core.eventLoop === loop)
                    }
                }

                override fun onDeallocate(handle: Int) {
                    pendingRequestsLock.withLock {
                        if (core.isClosed) return
                        pendingDeallocatedHandles.add(handle)
                    }
                    // GC notifications also arrive during synchronous use, before an event loop
                    // is attached. Only touch context-owned maps on its thread, never WebKit's callback thread.
                    // Housekeeping is not pending JavaScript work. An idle check releases
                    // handles; counting their cleanup as child jobs can keep run() checking forever.
                    core.eventLoop?.dispatch { drainPendingReleases() }
                }

                override fun onScriptWrapped(
                    requestId: Int,
                    readScript: () -> String,
                ) {
                    val request =
                        withPendingRequests {
                            val pending = it[requestId] ?: return
                            if (pending.isScriptPrepared) return
                            pending.isScriptPrepared = true
                            pending.request ?: return
                        }
                    request.submitScriptOnWaitingThread {
                        try {
                            val script = readScript()
                            val onEvaluationEvent = request.beginScriptExecution(script.length) ?: return@submitScriptOnWaitingThread
                            webView?.evaluateJavaScript(script, onEvaluationEvent) { error ->
                                onNativeEvaluationFailure(requestId, error)
                            }
                        } catch (error: Throwable) {
                            completeRequest(requestId, Result.failure(error), nativeFailure = true)
                        }
                    }
                }
            },
        )

    private var callbackId = 0
    private val refCounts = mutableIntIntMapOf()
    private val tagsByHandle = mutableIntObjectMapOf<MutableMap<String, Any>>()
    private val functionCallbackIds = mutableIntIntMapOf()
    private val functionByCallbackId = mutableIntObjectMapOf<JsFunctionScope.(args: List<JsValue>) -> JsValue>()

    override val globalThis: JsObject =
        createWebViewObject(0, JsWebViewProtocolHandleType.OBJECT)
            .also { registerWebViewValue(it) }
    override val NULL: JsNull = JsWebViewNull(this).also { registerWebViewValue(it) }
    override val UNDEFINED: JsUndefined = JsWebViewUndefined(this).also { registerWebViewValue(it) }

    init {
        invokeOnClose { cause ->
            pendingRequestsLock.withLock { creatingWebView }?.cancelIfNotStarted()
            failPendingRequests(cause, nativeFailure = false)
        }
    }

    override fun evaluateScript(script: String): JsValue =
        executeWebViewMessageBlockingAndDecode(JsWebViewMessage.WrapScript(script), "eval", scriptChars = script.length)

    /**
     * Evaluates [expression] and applies [transform] to its completion value in the same native
     * WebView evaluation, before queued microtasks run. Uses the same block-scoped Script wrapping
     * as regular WebView evaluation, with a single Acorn parse and no page-side eval or Function.
     *
     * The scope and [transform] must belong to this context. The result is owned by the scope.
     * A script error skips the transform. Promises are not awaited: the transform receives the raw
     * completion value, and its own return value is returned as-is.
     */
    @Throws(JsException::class)
    context(scope: JsScope)
    fun eval(
        expression: String,
        transform: JsFunction,
    ): JsValue {
        require(scope.context === this) { "JsScope belongs to another JsContext" }
        scope.requireSameContext(transform)
        return executeWebViewMessageBlockingAndDecode(
            JsWebViewMessage.WrapScript(expression, (transform as JsWebViewObject).handle),
            "eval",
            scriptChars = expression.length,
        ).autoClose()
    }

    override fun callFunction(
        f: JsFunction,
        args: List<JsValue>,
        thiz: JsValue,
    ): JsValue = executeWebViewMessageBlockingAndDecode(functionCall(f, args, thiz), "call")

    private fun functionCall(
        f: JsFunction,
        args: List<JsValue>,
        thiz: JsValue,
        inlineError: Boolean = false,
    ): JsWebViewMessage =
        JsWebViewMessage.CallFunction(
            functionHandle = (f as JsWebViewObject).handle,
            thisHandle = (thiz as? JsWebViewObject)?.handle,
            args = args.map(::createWebViewProtocolValue),
            inlineError = inlineError,
        )

    override fun invokeAfterPendingTasks(
        function: JsFunction?,
        args: List<JsValue>,
        onResult: ((Result<JsValue?>) -> Unit)?,
    ): DisposableHandle? {
        core.requireEventLoop()
        require(function != null || (onResult != null && args.isEmpty()))
        require(function == null || function.context === this) { "Function belongs to another JsContext" }
        require(args.all { it.context === this }) { "Argument belongs to another JsContext" }
        if (function == null && webView == null && createAdapter != null) {
            // No script has been submitted. An idle check should not create a WebView.
            checkNotNull(onResult)(Result.success(null))
            return null
        }
        drainPendingReleases()
        val call =
            if (function == null) {
                JsWebViewMessage.barrier
            } else {
                functionCall(function, args, globalThis, inlineError = onResult != null)
            }
        // A reply leaves pendingRequests before delivery on the context's dispatcher.
        var listener = onResult
        val id =
            withLiveSession { requests ->
                if (onResult == null) {
                    0
                } else {
                    registerDispatchedCall(requests) { result ->
                        withPendingRequests { listener }?.invoke(result.map { if (function == null) null else it })
                    }
                }
            }
        val pendingCall =
            if (id == 0) {
                null
            } else {
                DisposableHandle {
                    withPendingRequests {
                        listener = null
                        it.remove(id)
                        waitingReplies.remove(id)
                    }?.let { discardReply(it.result) }
                }
            }

        fun submit() {
            evaluateWebViewMessage(call, id, onFailure = { error ->
                handleDispatchFailure(id, error)
            })
            if (function != null) eventLoop?.onScriptSubmitted(this, function)
        }

        // A nested Main loop can reenter us between script preparation and execution.
        // The serialized command owns its primitives but still borrows object handles.
        val retained = if (core.shouldDeferNativeAction) JsScope(this) else null
        try {
            if (retained == null) {
                submit()
            } else {
                if (function != null) retained.autoClose(createValueAlias(function))
                args.forEach { if (it is JsWebViewObject) retained.autoClose(createValueAlias(it)) }
                core.afterNativeCalls {
                    retained.use {
                        if (isClosed || (id != 0 && withPendingRequests { id !in it })) return@afterNativeCalls
                        try {
                            submit()
                        } catch (error: Throwable) {
                            if (id == 0) throw error
                            completeRequest(id, Result.failure(error))
                        }
                    }
                }
            }
        } catch (error: Throwable) {
            retained?.close()
            pendingCall?.dispose()
            throw error
        }
        return pendingCall
    }

    private inline fun withLiveSession(block: (JsWebViewPendingRequests) -> Int): Int {
        val failure =
            withPendingRequests { requests ->
                core.checkOpen()
                sessionFailure ?: return block(requests)
            }
        // Navigation may have happened before loop attachment. Close on the owner outside the request lock.
        runCatching { core.closeWithCause(failure) }.exceptionOrNull()?.let { if (it !== failure) failure.addSuppressed(it) }
        throw failure
    }

    private fun registerDispatchedCall(
        requests: JsWebViewPendingRequests,
        onResult: (Result<JsValue?>) -> Unit,
    ): Int {
        val pending =
            JsWebViewPendingRequest(null) { result, nativeFailure ->
                core.eventLoop?.dispatch {
                    val failure = result.exceptionOrNull()
                    if (failure != null && failure !is JsWebViewThrownError) {
                        if (nativeFailure || !isClosed) onResult(Result.failure(failure))
                        return@dispatch
                    }
                    runIfOpen {
                        if (failure is JsWebViewThrownError) {
                            // A plain error reply may own a handle. Never inspect it via another JS call.
                            releaseReplyHandles(failure.error)
                            onResult(Result.failure(JsException("JavaScript exception")))
                            return@runIfOpen
                        }
                        val value =
                            when (val reply = result.getOrThrow()) {
                                is JsWebViewProtocolValue -> {
                                    createWebViewValue(reply)
                                }

                                is JsWebViewReadyResult -> {
                                    createWebViewValue(reply.value)
                                }

                                is JsWebViewRetainedResult -> {
                                    acceptRetainedResult(reply)
                                }

                                is JsWebViewPromiseReply -> {
                                    releaseReplyHandles(reply)
                                    onResult(Result.failure(IllegalStateException("Unexpected WebView reply for call")))
                                    return@runIfOpen
                                }
                            }
                        value.use { onResult(Result.success(it)) }
                    }
                }
            }
        val id = requestId++
        requests[id] = pending
        return id
    }

    private fun handleDispatchFailure(
        id: Int,
        error: Throwable,
    ) {
        // A failed session guard means the call never ran. Release blocking callers
        // even if the idle check timed out or the loop has already stopped.
        if (error is JsWebViewContextDetachedException) {
            onSessionFailure(error)
            return
        }
        if (error is JsWebViewContextNativeEvaluationException && error.isResultTypeUnsupported) return
        // Process failure on the same queue as bridge callbacks. A reply already in
        // that queue must complete its call before we decide whether it failed.
        dispatchWebViewNativeCallback {
            if (id == 0 || withPendingRequests { id in it }) onSessionFailure(error)
        }
    }

    override fun callFunctionAsConstructor(
        f: JsFunction,
        args: List<JsValue>,
    ): JsValue =
        executeWebViewMessageBlockingAndDecode(
            JsWebViewMessage.Construct(
                functionHandle = (f as JsWebViewObject).handle,
                args = args.map(::createWebViewProtocolValue),
            ),
            "construct",
        )

    override fun createArray(value: Iterable<JsValue>): JsArray =
        executeWebViewMessageBlockingAndDecode(
            JsWebViewMessage.CreateArray(value.map(::createWebViewProtocolValue)),
            "createArray",
        ) as JsArray

    override fun createBoolean(value: Boolean): JsBoolean = JsWebViewBoolean(this, value).also { registerWebViewValue(it) }

    override fun createBooleanObject(value: Boolean): JsBooleanObject =
        evaluateScript("new Boolean(${if (value) "true" else "false"})") as JsBooleanObject

    override fun createDate(millis: Long): JsDate = evaluateScript("new Date($millis)") as JsDate

    override fun createError(exception: Throwable): JsObject {
        if (core.isClosed) throw exception
        return try {
            (evaluateScript("new Error(${(exception.message ?: exception.toString()).toJson()})") as JsObject).also {
                it.setTag(NATIVE_EXCEPTION_TAG, exception)
            }
        } catch (failure: Throwable) {
            // Reporting a native error must not replace it with a bridge or JavaScript failure.
            if (failure !== exception) exception.addSuppressed(failure)
            throw exception
        }
    }

    private var creatingException = false

    override fun createException(error: JsValue): JsException {
        // Reading an error can execute getters, coercions and Object.keys in the page. If that
        // throws too, never recursively inspect its error.
        val fallbackMessage = if (error is JsObject) "JavaScript exception" else error.toString()
        val fallbackName = if (error is JsString) "Error" else ""
        val cause = (error as? JsObject)?.let { getTag(it, NATIVE_EXCEPTION_TAG) as? Throwable }
        if (creatingException) return JsException(fallbackMessage, cause, name = fallbackName)
        creatingException = true
        try {
            return JsException(
                message =
                    runCatching {
                        if (error is JsString) {
                            error.toString()
                        } else {
                            (error as? JsObject)
                                ?.getValue("message")
                                ?.use { it.takeIf { it !is JsUndefined }?.toString() }
                                ?: fallbackMessage
                        }
                    }.getOrDefault(fallbackMessage),
                cause = cause,
                data = runCatching { (error as? JsObject)?.toPlainMap() ?: emptyMap() }.getOrDefault(emptyMap()),
                name =
                    runCatching {
                        (error as? JsObject)
                            ?.getValue("name")
                            ?.use { (it as? JsString)?.toString() }
                            ?: fallbackName
                    }.getOrDefault(fallbackName),
            )
        } finally {
            creatingException = false
        }
    }

    override fun createFunction(value: JsFunctionScope.(args: List<JsValue>) -> JsValue): JsFunction {
        // Keep only the dispatcher for late messages if installation subsequently fails.
        eventLoop?.let { callbackDispatcher = it.dispatcher }
        val callbackId = registerFunctionCallback(value)
        val function =
            try {
                executeWebViewMessageBlockingAndDecode(
                    JsWebViewMessage.CreateFunction(callbackId),
                    "createFunction",
                ) as JsFunction
            } catch (e: Throwable) {
                functionByCallbackId.remove(callbackId)
                throw e
            }
        functionCallbackIds[(function as JsWebViewObject).handle] = callbackId
        return function
    }

    override fun createNumber(value: Number): JsNumber = JsWebViewNumber(this, value.toDouble()).also { registerWebViewValue(it) }

    override fun createNumberObject(value: Number): JsNumberObject = evaluateScript("new Number(${value.toDouble()})") as JsNumberObject

    override fun createObject(): JsObject =
        executeWebViewMessageBlockingAndDecode(JsWebViewMessage.CreateObject(), "createObject") as JsObject

    override fun createPromise(executor: JsScope.(resolve: JsFunction, reject: JsFunction) -> Unit): JsPromise {
        core.requireEventLoop()
        return executeWebViewMessageBlocking(JsWebViewMessage.CreatePromise(), "createPromise") { reply: JsWebViewPromiseReply ->
            // Adopt all three handles on the owner thread before validating their types.
            jsScoped(this) {
                val promise = createWebViewValue(reply.promise).autoClose()
                val resolve = createWebViewValue(reply.resolve).autoClose()
                val reject = createWebViewValue(reply.reject).autoClose()
                check(promise is JsPromise) { "Expected a WebView promise" }
                check(reject is JsFunction) { "Expected a WebView promise reject function" }
                // Even a cancelled dispatch must release the exported callbacks on the owner thread.
                resolve.escape()
                reject.escape()
                dispatchWebViewNativeCallback {
                    invokeWebViewPromiseExecutor(executor, resolve, reject)
                }
                promise.escape()
            }
        }
    }

    override fun createString(value: String): JsString = JsWebViewString(this, value).also { registerWebViewValue(it) }

    override fun createStringObject(value: String): JsStringObject = evaluateScript("new String(${value.toJson()})") as JsStringObject

    override fun createUint8Array(value: ByteArray): JsUint8Array =
        executeWebViewMessageBlockingAndDecode(
            JsWebViewMessage.CreateUint8Array(value),
            "createUint8Array",
        ) as JsUint8Array

    override fun <T : JsValue> createValueAlias(value: T): T {
        if (value.isSingleton()) {
            return value
        }
        @Suppress("UNCHECKED_CAST")
        return when (value) {
            is JsWebViewObject -> {
                createWebViewObject(value.handle, value.handleType)
                    .also { registerWebViewValue(it) }
            }

            is JsBoolean -> {
                createBoolean(value.toBoolean())
            }

            is JsNumber -> {
                createNumber(value.toNumber())
            }

            is JsString -> {
                createString(value.toString())
            }

            else -> {
                value
            }
        } as T
    }

    override fun closeValue(value: JsValue) {
        if (value is JsWebViewObject && !value.isSingleton()) {
            if (releaseWebViewHandle(value.handle)) {
                enqueueHandleRefCountChange(value.handle, -1)
            }
        }
        core.removeValue(value)
    }

    /**
     * Closes the context on its owning thread. Native WebView cleanup runs immediately on the main thread or is
     * dispatched without waiting from other threads. Use [closeAsync] to await deferred cleanup.
     */
    override fun close() {
        pendingRequestsLock.withLock { createAdapter = null }
        core.close {
            callbackDispatcher = null
            functionByCallbackId.clear()
            functionCallbackIds.clear()
            tagsByHandle.clear()
            refCounts.clear()
            pendingRequestsLock.withLock {
                pendingHandleRefCountChanges.clear()
                pendingDeallocatedHandles.clear()
                pendingCallbackReleases = null
            }
            closeWebView()
        }
    }

    override fun getObjectValue(
        obj: JsArray,
        index: Int,
    ): JsValue =
        executeWebViewMessageBlockingAndDecode(
            JsWebViewMessage.GetObjectValue((obj as JsWebViewObject).handle, index),
            "get",
        )

    override fun getObjectValue(
        obj: JsObject,
        key: String,
    ): JsValue =
        executeWebViewMessageBlockingAndDecode(
            JsWebViewMessage.GetObjectValue((obj as JsWebViewObject).handle, key),
            "get",
        )

    internal fun registerWebViewValue(value: JsValue) {
        if (value is JsWebViewObject && !value.isSingleton()) {
            retainWebViewHandle(value.handle)
        }
        core.addValue(value)
    }

    private fun drainPendingReleases() {
        val releases =
            pendingRequestsLock.withLock {
                pendingDeallocatedHandles.forEach(::onWebViewValueDeallocated)
                pendingDeallocatedHandles.clear()
                pendingCallbackReleases.also { pendingCallbackReleases = null }
            }
        // A release can submit JavaScript and reenter the bridge. Never hold the request lock here.
        releases?.forEach { release -> runCatching { release.run() }.onFailure(::onSessionFailure) }
    }

    private fun onWebViewValueDeallocated(handle: Int) {
        refCounts.remove(handle)
        tagsByHandle.remove(handle)
        val callbackId = functionCallbackIds.getOrElse(handle) { return }
        functionCallbackIds.remove(handle)
        functionByCallbackId.remove(callbackId)
    }

    internal fun getTag(
        jsObject: JsObject,
        key: String,
    ): Any? = tagsByHandle[(jsObject as JsWebViewObject).handle]?.get(key)

    internal fun setTag(
        jsObject: JsObject,
        key: String,
        value: Any,
    ) {
        tagsByHandle
            .getOrPut((jsObject as JsWebViewObject).handle) { mutableMapOf() }[key] = value
    }

    internal fun removeTag(
        jsObject: JsObject,
        key: String,
    ) {
        val handle = (jsObject as JsWebViewObject).handle
        tagsByHandle[handle]?.let {
            it.remove(key)
            if (it.isEmpty()) {
                tagsByHandle.remove(handle)
            }
        }
    }

    private fun discardCallback(
        jsCallbackId: Int,
        thiz: JsWebViewProtocolValue,
        args: List<JsWebViewProtocolValue>,
        closedNotification: Boolean,
    ) {
        releaseReplyHandles(thiz)
        args.forEach(::releaseReplyHandles)
        if (jsCallbackId == 0) return
        val result = if (closedNotification) JsWebViewProtocolValue.Boolean(false) else JsWebViewProtocolValue.Undefined()
        sendWebViewCommand(JsWebViewMessage.CompleteNativeCallback(jsCallbackId, result))
    }

    private fun invokeWebViewFunctionCallback(
        jsCallbackId: Int,
        callbackId: Int,
        thiz: JsWebViewProtocolValue,
        args: List<JsWebViewProtocolValue>,
    ) {
        try {
            val callback = checkNotNull(functionByCallbackId[callbackId]) { "unknown WebView function callback $callbackId" }
            jsFunctionScoped(this) {
                _thiz = createWebViewValue(thiz).autoClose()
                val result = callback(args.map(::createWebViewValue).autoClose())
                if (core.isClosed || jsCallbackId == 0) return@jsFunctionScoped
                sendWebViewCommand(
                    JsWebViewMessage.CompleteNativeCallback(
                        jsCallbackId = jsCallbackId,
                        result = createWebViewProtocolValue(result),
                    ),
                )
            }
        } catch (e: Throwable) {
            if (jsCallbackId == 0) return
            if (e is JsWebViewThrownError) {
                sendWebViewCommand(
                    JsWebViewMessage.FailNativeCallback(
                        jsCallbackId = jsCallbackId,
                        error = e.error,
                    ),
                )
            } else {
                createError(e).use { error ->
                    sendWebViewCommand(
                        JsWebViewMessage.FailNativeCallback(
                            jsCallbackId = jsCallbackId,
                            error = createWebViewProtocolValue(error),
                        ),
                    )
                }
            }
        }
    }

    private fun CoroutineScope.invokeWebViewPromiseExecutor(
        executor: JsScope.(resolve: JsFunction, reject: JsFunction) -> Unit,
        resolve: JsValue,
        reject: JsFunction,
    ) {
        jsScoped(this@JsWebViewContext) {
            autoClose(resolve)
            autoClose(reject)
            try {
                if (isActive) executor(resolve as JsFunction, reject)
            } catch (e: Throwable) {
                val error =
                    if (e is JsWebViewThrownError) {
                        createWebViewValue(e.error)
                    } else {
                        createError(e)
                    }.autoClose()
                reject(error)
            }
        }
    }

    internal fun readWebViewUint8Array(handle: Int): ByteArray =
        executeWebViewMessageBlocking(
            JsWebViewMessage.ReadUint8Array(handle),
            "readUint8Array",
            decode = JsWebViewProtocolValue::decodeUint8Array,
        )

    internal fun executeWebViewMessageBlockingAndDecode(
        message: JsWebViewMessage,
        operation: String,
        scriptChars: Int? = null,
    ): JsValue = executeWebViewMessageBlocking(message, operation, scriptChars, ::createWebViewValue)

    private inline fun <reified R : JsWebViewReply, T> executeWebViewMessageBlocking(
        message: JsWebViewMessage,
        operation: String,
        scriptChars: Int? = null,
        decode: (R) -> T,
    ): T =
        withNativeCall {
            pauseMonitor?.enter()
            blockingCallDepth++
            var confirmed = false
            try {
                val result = awaitWebViewReply(message, operation, scriptChars)
                val reply =
                    if (result is JsWebViewReadyResult) {
                        confirmed = true
                        result.value
                    } else {
                        result
                    }
                if (reply !is R) {
                    releaseReplyHandles(reply)
                    error("Unexpected WebView reply for $operation")
                }
                decode(reply)
            } catch (e: JsWebViewThrownError) {
                throw createWebViewValue(e.error).use { createException(it) }
            } finally {
                blockingCallDepth--
                pauseMonitor?.leave()
                if (blockingCallDepth == 0) {
                    eventLoop?.onScriptSubmitted(this, confirmed = confirmed && blockingRequestId != 0, replyId = blockingRequestId)
                }
            }
        }

    private fun acceptRetainedResult(reply: JsWebViewRetainedResult): JsObject {
        val handle = reply.handle
        val value = createWebViewObject(handle.handle, handle.type)
        registerWebViewValue(value)
        // The wrapper now shares the normal native reference. Batch the transit release with the next script.
        enqueueHandleRefCountChange(handle.handle, -1)
        return value
    }

    private fun releaseReplyHandles(reply: JsWebViewReply) {
        fun release(value: JsWebViewProtocolValue) {
            if (value.type == JsWebViewProtocolValueType.HANDLE) createWebViewValue(value).close()
        }

        when (reply) {
            is JsWebViewRetainedResult -> {
                acceptRetainedResult(reply).close()
            }

            is JsWebViewReadyResult -> {
                release(reply.value)
            }

            is JsWebViewProtocolValue -> {
                release(reply)
            }

            is JsWebViewPromiseReply -> {
                release(reply.resolve)
                release(reply.reject)
                release(reply.promise)
            }
        }
    }

    internal fun decodeExpressionValue(
        decoder: JsFunction,
        wire: JsValueWire,
        resolvedReferenceValues: List<JsValue>,
    ): JsValue {
        require(decoder.context === this) { "Expression decoder belongs to another JsContext" }
        return executeWebViewMessageBlockingAndDecode(
            JsWebViewMessage.DecodeExpression(
                decoderHandle = (decoder as JsWebViewObject).handle,
                expression = wire.value,
                resolvedReferenceValues = resolvedReferenceValues.map(::createWebViewProtocolValue),
            ),
            "decodeExpression",
        )
    }

    private fun awaitWebViewReply(
        message: JsWebViewMessage,
        operation: String,
        scriptChars: Int?,
    ): JsWebViewReply {
        drainPendingReleases()
        val diagnostics = requestDiagnostics(operation)
        val request = JsWebViewBlockingRequest<JsWebViewReply>(diagnostics, awaitSignal)
        var nativeFailure = false
        val id =
            executeWebViewMessage(message, request, scriptChars) { result, failedNativeExecution ->
                // Publish the failure origin together with the result through the blocking request.
                nativeFailure = failedNativeExecution
                request.complete(result)
            }
        try {
            return request.await()
        } catch (failure: Throwable) {
            // A nested request may have closed the context and already published its own diagnostics.
            val error =
                if (failure is JsWebViewContextNativeEvaluationException && failure.diagnostics == null) {
                    JsWebViewContextNativeEvaluationException(
                        domain = failure.domain,
                        code = failure.code,
                        isResultTypeUnsupported = failure.isResultTypeUnsupported,
                        operation = operation,
                        diagnostics = diagnostics.snapshot(id, runtimeInitDiagnostics),
                        cause = failure,
                    )
                } else {
                    failure
                }
            if (error is JsWebViewContextTimeoutException && error.diagnostics == null) {
                error.attachDiagnostics(diagnostics.snapshot(id, runtimeInitDiagnostics))
            }
            // A timeout or native failure leaves execution and refcounts uncertain. Retire the
            // context even if a reply arrives later; the submitted operation must not be retried.
            // This runs on the context's dispatcher after completed replies have been decoded.
            if (nativeFailure || error is JsWebViewContextTimeoutException || error is JsWebViewContextNativeEvaluationException) {
                // The close job records cleanup failures on the original error, including deferred native disposal.
                runCatching { core.closeWithCause(error) }
            }
            throw error
        } finally {
            withPendingRequests {
                it.remove(id)
            }
        }
    }

    private fun executeWebViewMessage(
        message: JsWebViewMessage,
        request: JsWebViewBlockingRequest<JsWebViewReply>,
        scriptChars: Int?,
        complete: JsWebViewRequestCompletion,
    ): Int {
        var id = -1
        val failure =
            withPendingRequests {
                core.checkOpen()
                if (sessionFailure == null) {
                    id = requestId++
                    it[id] = JsWebViewPendingRequest(request, complete)
                }
                sessionFailure
            }
        if (failure != null) {
            complete(Result.failure(failure), true)
            return -1
        }
        try {
            blockingRequestId = if (blockingCallDepth == 1) id else 0
            evaluateWebViewMessage(message, id, request, scriptChars)
        } catch (e: Throwable) {
            completeRequest(id, Result.failure(e))
        }
        return id
    }

    private fun sendWebViewCommand(message: JsWebViewMessage) {
        if (core.isClosed) return
        evaluateWebViewMessage(message)
    }

    private fun enqueueHandleRefCountChange(
        handle: Int,
        change: Int,
    ) {
        pendingRequestsLock.withLock {
            if (core.isClosed) return
            // Keep zero deltas: reacquire (+1) followed by close (-1) must still remove a
            // re-exported value that JS holds in transit without a counted reference.
            pendingHandleRefCountChanges[handle] = pendingHandleRefCountChanges.getOrDefault(handle, 0) + change
        }
    }

    private fun evaluateWebViewMessage(
        message: JsWebViewMessage,
        requestId: Int = 0,
        request: JsWebViewBlockingRequest<JsWebViewReply>? = null,
        scriptChars: Int? = null,
        onFailure: ((Throwable) -> Unit)? = null,
    ) {
        val initializedWebView =
            try {
                getOrCreateWebView()
            } catch (error: Throwable) {
                failRequestsWaitingForRuntime(error)
                if (request == null) throw error
                return
            }
        val changes =
            pendingRequestsLock.withLock {
                if (pendingHandleRefCountChanges.isEmpty()) {
                    null
                } else {
                    JsWebViewMessage.UpdateRefCounts(pendingHandleRefCountChanges).also { pendingHandleRefCountChanges.clear() }
                }
            }
        try {
            val script = if (requestId == 0) message.toScript(changes) else message.toScript(requestId, changes)
            if (onFailure != null) {
                initializedWebView.evaluateJavaScript(script, {}, onFailure)
            } else if (requestId == 0) {
                // Commands have no waiting request. Avoid a renderer acknowledgement for
                // each native callback reply whose result and execution failure are unused.
                initializedWebView.evaluateJavaScript(script)
            } else {
                val onEvaluationEvent = checkNotNull(request).beginRequest(scriptChars ?: script.length) ?: return
                initializedWebView.evaluateJavaScript(script, onEvaluationEvent) { error ->
                    // A completed reply has already removed its request. A later native completion
                    // must not replace that reply or invalidate its context.
                    onNativeEvaluationFailure(requestId, error, duringPreparation = true)
                }
            }
        } catch (e: Throwable) {
            // Decode the saved batch only on submission failure; the normal path reuses the map.
            changes?.forEachRefCountChange(::enqueueHandleRefCountChange)
            throw e
        }
    }

    private fun completeRequest(
        requestId: Int,
        result: Result<JsWebViewReply>,
        nativeFailure: Boolean = false,
        afterCall: Int = 0,
    ) {
        val request =
            withPendingRequests {
                val pending = it.remove(requestId)
                if (pending != null && pending.request == null && afterCall > completedCalls) {
                    waitingReplies[requestId] = JsWebViewWaitingReply(afterCall, pending, result)
                    return
                }
                pending
            }
        if (request != null) {
            request.complete(result, nativeFailure)
            return
        }
        discardReply(result)
    }

    private fun onNativeCallCompleted(call: Int) {
        val ready =
            withPendingRequests {
                if (call <= completedCalls) return
                if (call != completedCalls + 1) {
                    completedOutOfOrder.add(call)
                    return
                }
                completedCalls++
                while (completedOutOfOrder.remove(completedCalls + 1)) completedCalls++
                if (waitingReplies.isEmpty()) return
                waitingReplies.filterValues { it.afterCall <= completedCalls }.also { replies ->
                    replies.keys.forEach { id -> waitingReplies.remove(id) }
                }
            }
        ready.values.forEach { it.request.complete(it.result, false) }
    }

    private fun discardReply(result: Result<JsWebViewReply>) {
        // A dispatched call can time out before JS transfers its result or thrown value.
        val reply = result.getOrNull() ?: (result.exceptionOrNull() as? JsWebViewThrownError)?.error ?: return
        core.eventLoop?.dispatch { runIfOpen { releaseReplyHandles(reply) } }
    }

    private fun onNativeEvaluationFailure(
        requestId: Int,
        error: Throwable,
        duringPreparation: Boolean = false,
    ) {
        val request =
            withPendingRequests {
                val pending = it[requestId] ?: return
                if (duringPreparation && pending.isScriptPrepared) return
                // WebKit can fail to convert its return value before the separate bridge reply arrives.
                if (error is JsWebViewContextNativeEvaluationException && error.isResultTypeUnsupported) {
                    pending.request?.awaitBridgeReplyAfter(error)
                    return
                }
                it.remove(requestId)
            }
        request?.complete?.invoke(Result.failure(error), true)
    }

    private fun failRequestsWaitingForRuntime(error: Throwable) {
        // Claim every request before a nested caller can close the context and mask the cause.
        for (pending in takePendingRequests()) {
            val cause =
                when (error) {
                    is JsWebViewContextTimeoutException -> JsWebViewContextTimeoutException(pending.request?.operation ?: "call")
                    else -> error
                }
            pending.complete(Result.failure(cause), true)
        }
    }

    private fun failPendingRequests(
        cause: Throwable?,
        nativeFailure: Boolean,
    ) {
        val requests = takePendingRequests()
        runtimeReady?.complete(Result.failure(cause ?: JsContextClosedException(id)))
        for (pending in requests) {
            pending.complete(Result.failure(cause ?: JsContextClosedException(id)), nativeFailure)
        }
    }

    private fun takePendingRequests(): List<JsWebViewPendingRequest> =
        withPendingRequests { requests ->
            buildList(requests.size + waitingReplies.size) {
                requests.forEachValue { add(it) }
                waitingReplies.values.forEach { add(it.request) }
            }.also {
                requests.clear()
                waitingReplies.clear()
                completedOutOfOrder.clear()
            }
        }

    private fun requestDiagnostics(operation: String) =
        JsWebViewRequestDiagnostics(id, operation, runtimeDiagnostics, timeSource, pauseMonitor = pauseMonitor)

    private fun getOrCreateWebView(): JsWebView {
        core.checkOpen()
        val existing = webView
        if (existing != null) {
            existing.rendererTermination.terminationCause?.let { throw it }
            runtimeReady?.await()
            return existing
        }
        val creation = JsWebViewCreation(id) { onSessionFailure(JsWebViewContextDetachedException(id)) }
        val acquire =
            pendingRequestsLock.withLock {
                core.checkOpen()
                checkNotNull(createAdapter) { "JsWebView factory has already been used" }.also {
                    createAdapter = null
                    creatingWebView = creation
                }
            }
        try {
            val created = acquire(creation)
            // Acquisition has its own platform wait. Start the installation budget only once the adapter exists.
            val installation = requestDiagnostics("initializeRuntime")
            val ready = JsWebViewBlockingRequest<Unit>(installation, awaitSignal)
            pendingRequestsLock.withLock {
                if (creatingWebView === creation) {
                    runtimeInitDiagnostics = installation
                    runtimeReady = ready
                    created.onMessage = webViewMessageHandler::handle
                    webView = created
                    creatingWebView = null
                }
                // A navigation can detach the document during acquisition, before runtimeReady exists.
                sessionFailure?.let { throw it }
            }
            val observer = created.rendererTermination.invokeOnTermination(::onSessionFailure)
            invokeOnClose { observer.dispose() }
            created.rendererTermination.terminationCause?.let { throw it }
            core.checkOpen()
            runtimeDiagnostics.record(JsWebViewEvaluationEvent.DISPATCH_REQUESTED)
            created.initializeRuntime({ event ->
                runtimeDiagnostics.record(event)
                if (event == JsWebViewEvaluationEvent.NATIVE_EVALUATION_SUCCEEDED) ready.complete(Result.success(Unit))
            }, { error ->
                runtimeDiagnostics.record(JsWebViewEvaluationEvent.NATIVE_EVALUATION_FAILED)
                if (error is JsWebViewContextNativeEvaluationException && error.isResultTypeUnsupported) {
                    ready.awaitBridgeReplyAfter(error)
                } else {
                    ready.complete(Result.failure(error))
                }
            })
            ready.await()
            runtimeInitDiagnostics = null
            return created
        } finally {
            creation.cancelIfNotStarted()
            runtimeReady = null
        }
    }

    private fun onSessionFailure(error: Throwable) {
        pendingRequestsLock.withLock {
            if (core.isClosed || sessionFailure != null) return
            sessionFailure = error
        }
        core.recordCloseCause(error)
        failPendingRequests(error, nativeFailure = true)
        // Only the owning thread may release JS handles. An unattached context observes the failure on its next request.
        val loop = core.eventLoop ?: return
        if (blockingCallDepth == 0) {
            core.closeAsync()
        } else {
            // A bridge reply can already be published while its caller is still building the JsValue.
            try {
                loop.dispatch(force = true) { core.closeAsync() }
            } catch (_: Exception) {
                // A dispatcher that rejects the task cannot deliver the reply on a later turn.
                core.closeAsync()
            }
        }
    }

    private fun closeWebView(): Deferred<Unit>? {
        waitingNotifications.clear()
        val creation = pendingRequestsLock.withLock { creatingWebView.also { creatingWebView = null } }
        if (creation != null) return creation.closeAsync()
        val initializedWebView = webView
        webView = null
        if (initializedWebView != null) {
            initializedWebView.onMessage = {}
            return initializedWebView.closeAsync()
        }
        return null
    }

    // Even a cancelled child must release transferred handles or report a native failure.
    // Callback bodies check their own job before running user code.
    @OptIn(DelicateCoroutinesApi::class)
    private fun dispatchWebViewNativeCallback(
        loop: JsEventLoop? = core.eventLoop,
        block: CoroutineScope.() -> Unit,
    ) {
        if (core.isClosed) return
        checkNotNull(loop) { "JsContext has no event loop attached" }.launch(start = CoroutineStart.ATOMIC) {
            runIfOpen { block() }
        }
    }

    private inline fun <T> withPendingRequests(block: (JsWebViewPendingRequests) -> T): T =
        pendingRequestsLock.withLock { block(pendingRequests) }

    private fun registerFunctionCallback(value: JsFunctionScope.(args: List<JsValue>) -> JsValue): Int {
        val callbackId = callbackId++
        functionByCallbackId[callbackId] = value
        return callbackId
    }

    private fun retainWebViewHandle(handle: Int) {
        if (handle == 0) return
        val count = refCounts.getOrDefault(handle, -1)
        refCounts[handle] = if (count == -1) 1 else count + 1
        // JS supplies the first reference when allocating a handle; only reacquisition needs a command.
        if (count == 0) {
            enqueueHandleRefCountChange(handle, 1)
        }
    }

    private fun releaseWebViewHandle(handle: Int): Boolean {
        val count = refCounts.getOrElse(handle) { return true }
        if (count <= 1) {
            // Remember previously received handles until onWebViewValueDeallocated removes them.
            refCounts[handle] = 0
            return true
        }
        refCounts[handle] = count - 1
        return false
    }
}

private fun JsWebViewContext.createWebViewProtocolValue(value: JsValue): JsWebViewProtocolValue =
    when (value) {
        NULL -> JsWebViewProtocolValue.Null()
        UNDEFINED -> JsWebViewProtocolValue.Undefined()
        is JsWebViewObject -> JsWebViewProtocolValue.Handle(value.handle, value.handleType)
        is JsBoolean -> JsWebViewProtocolValue.Boolean(value.toBoolean())
        is JsNumber -> JsWebViewProtocolValue.Number(value.toNumber())
        is JsString -> JsWebViewProtocolValue.String(value.toString())
        else -> throw IllegalArgumentException("Cannot pass $value to JsWebViewContext")
    }

private fun JsWebViewContext.createWebViewValue(value: JsWebViewProtocolValue): JsValue {
    core.checkOpen()
    return when (value.type) {
        JsWebViewProtocolValueType.NULL -> {
            NULL
        }

        JsWebViewProtocolValueType.UNDEFINED -> {
            UNDEFINED
        }

        JsWebViewProtocolValueType.BOOLEAN -> {
            createBoolean(value.decodeBoolean())
        }

        JsWebViewProtocolValueType.NUMBER -> {
            createNumber(value.decodeNumber())
        }

        JsWebViewProtocolValueType.BIGINT -> {
            createNumber(value.decodeBigInt())
        }

        JsWebViewProtocolValueType.STRING -> {
            createString(value.decodeString())
        }

        JsWebViewProtocolValueType.UINT8_ARRAY -> {
            createUint8Array(value.decodeUint8Array())
        }

        JsWebViewProtocolValueType.HANDLE -> {
            val handle = value.decodeHandle()
            if (handle.handle == 0 && handle.type == JsWebViewProtocolHandleType.OBJECT) {
                globalThis
            } else {
                createWebViewObject(handle.handle, handle.type).also { registerWebViewValue(it) }
            }
        }
    }
}

private fun JsWebViewContext.createWebViewObject(
    handle: Int,
    type: JsWebViewProtocolHandleType,
): JsObject =
    when (type) {
        JsWebViewProtocolHandleType.OBJECT -> JsWebViewObject(this, handle)
        JsWebViewProtocolHandleType.ARRAY -> JsWebViewArray(this, handle)
        JsWebViewProtocolHandleType.FUNCTION -> JsWebViewFunction(this, handle)
        JsWebViewProtocolHandleType.PROMISE -> JsWebViewPromise(this, handle)
        JsWebViewProtocolHandleType.BOOLEAN_OBJECT -> JsWebViewBooleanObject(this, handle)
        JsWebViewProtocolHandleType.NUMBER_OBJECT -> JsWebViewNumberObject(this, handle)
        JsWebViewProtocolHandleType.STRING_OBJECT -> JsWebViewStringObject(this, handle)
        JsWebViewProtocolHandleType.DATE -> JsWebViewDate(this, handle)
        JsWebViewProtocolHandleType.ERROR -> JsWebViewObject(this, handle)
        JsWebViewProtocolHandleType.UINT8_ARRAY -> JsWebViewUint8Array(this, handle)
    }

internal abstract class JsWebViewValue(
    context: JsContext,
) : JsValueCoreOwner {
    override val _core = JsValueCore(context)
    override val context: JsContext
        get() = _core.context

    override fun close() {
        _core.close(this)
    }
}

private class JsWebViewNull(
    context: JsContext,
) : JsWebViewValue(context),
    JsNull {
    override fun toString(): String = "null"

    override fun equals(other: Any?): Boolean = other is JsNull && context === other.context

    override fun hashCode(): Int = 0
}

private class JsWebViewUndefined(
    context: JsContext,
) : JsWebViewValue(context),
    JsUndefined {
    override fun toString(): String = "undefined"

    override fun equals(other: Any?): Boolean = other is JsUndefined && context === other.context

    override fun hashCode(): Int = 1
}

private class JsWebViewBoolean(
    context: JsContext,
    private val value: Boolean,
) : JsWebViewValue(context),
    JsBoolean {
    override fun toBoolean(): Boolean = value

    override fun toString(): String = value.toString()

    override fun equals(other: Any?): Boolean =
        other is JsBoolean && other !is JsObject && context === other.context && value == other.toBoolean()

    override fun hashCode(): Int = value.hashCode()
}

private class JsWebViewNumber(
    context: JsContext,
    private val value: Double,
) : JsWebViewValue(context),
    JsNumber {
    override fun toNumber(): Number = value

    override fun toString(): String = value.toString()

    override fun equals(other: Any?): Boolean =
        other is JsNumber && other !is JsObject && context === other.context && toNumber() == other.toNumber()

    override fun hashCode(): Int = value.hashCode()
}

private class JsWebViewString(
    context: JsContext,
    private val value: String,
) : JsWebViewValue(context),
    JsString {
    override fun toString(): String = value

    override fun equals(other: Any?): Boolean =
        other is JsString && other !is JsObject && context === other.context && value == other.toString()

    override fun hashCode(): Int = value.hashCode()
}

internal open class JsWebViewObject(
    context: JsWebViewContext,
    val handle: Int,
    val handleType: JsWebViewProtocolHandleType = JsWebViewProtocolHandleType.OBJECT,
) : JsWebViewValue(context),
    JsObject {
    override fun equals(other: Any?): Boolean = other is JsWebViewObject && context === other.context && handle == other.handle

    override fun hashCode(): Int = 31 * context.hashCode() + handle

    override fun set(
        key: String,
        value: JsValue?,
    ) {
        val webViewContext = context as JsWebViewContext
        webViewContext.executeWebViewMessageBlockingAndDecode(
            JsWebViewMessage.SetObjectValue(
                handle,
                key,
                webViewContext.createWebViewProtocolValue(value ?: webViewContext.NULL),
            ),
            "set",
        )
    }
}

private class JsWebViewArray(
    context: JsWebViewContext,
    handle: Int,
) : JsWebViewObject(context, handle, JsWebViewProtocolHandleType.ARRAY),
    JsArray {
    override val size: Int
        get() =
            (context as JsWebViewContext)
                .executeWebViewMessageBlockingAndDecode(JsWebViewMessage.GetObjectValue(handle, "length"), "get")
                .use { (it as JsNumber).toNumber().toInt() }
}

private class JsWebViewFunction(
    context: JsWebViewContext,
    handle: Int,
) : JsWebViewObject(context, handle, JsWebViewProtocolHandleType.FUNCTION),
    JsFunction

private class JsWebViewPromise(
    context: JsWebViewContext,
    handle: Int,
) : JsWebViewObject(context, handle, JsWebViewProtocolHandleType.PROMISE),
    JsPromise

private class JsWebViewBooleanObject(
    context: JsWebViewContext,
    handle: Int,
) : JsWebViewObject(context, handle, JsWebViewProtocolHandleType.BOOLEAN_OBJECT),
    JsBooleanObject {
    override fun toBoolean(): Boolean {
        val context = context as JsWebViewContext
        return context.getObjectValue(this, "valueOf").use { valueOf ->
            context.callFunction(valueOf as JsFunction, emptyList(), this).use { (it as JsBoolean).toBoolean() }
        }
    }
}

private class JsWebViewNumberObject(
    context: JsWebViewContext,
    handle: Int,
) : JsWebViewObject(context, handle, JsWebViewProtocolHandleType.NUMBER_OBJECT),
    JsNumberObject {
    override fun toNumber(): Number {
        val context = context as JsWebViewContext
        return context.getObjectValue(this, "valueOf").use { valueOf ->
            context.callFunction(valueOf as JsFunction, emptyList(), this).use { (it as JsNumber).toNumber() }
        }
    }
}

private class JsWebViewStringObject(
    context: JsWebViewContext,
    handle: Int,
) : JsWebViewObject(context, handle, JsWebViewProtocolHandleType.STRING_OBJECT),
    JsStringObject {
    override fun toString(): String {
        val context = context as JsWebViewContext
        return context.getObjectValue(this, "valueOf").use { valueOf ->
            context.callFunction(valueOf as JsFunction, emptyList(), this).use { (it as JsString).toString() }
        }
    }
}

private class JsWebViewDate(
    context: JsWebViewContext,
    handle: Int,
) : JsWebViewObject(context, handle, JsWebViewProtocolHandleType.DATE),
    JsDate {
    private val millis by lazy(LazyThreadSafetyMode.NONE) {
        context.getObjectValue(this, "getTime").use { getTime ->
            context.callFunction(getTime as JsFunction, emptyList(), this).use { (it as JsNumber).toNumber().toLong() }
        }
    }

    override fun toMillis(): Long = millis

    override fun equals(other: Any?): Boolean = other is JsDate && context === other.context && toMillis() == other.toMillis()

    override fun hashCode(): Int = toMillis().toInt()
}

private class JsWebViewUint8Array(
    context: JsWebViewContext,
    handle: Int,
) : JsWebViewObject(context, handle, JsWebViewProtocolHandleType.UINT8_ARRAY),
    JsUint8Array {
    override val size: Int
        get() {
            val context = context as JsWebViewContext
            return context.getObjectValue(this, "byteLength").use { (it as JsNumber).toNumber().toInt() }
        }

    override fun toByteArray(): ByteArray {
        val context = context as JsWebViewContext
        return context.readWebViewUint8Array(handle)
    }
}
