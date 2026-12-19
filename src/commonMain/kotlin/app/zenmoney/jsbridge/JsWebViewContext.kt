package app.zenmoney.jsbridge

import androidx.collection.MutableIntObjectMap
import androidx.collection.mutableIntIntMapOf
import androidx.collection.mutableIntListOf
import androidx.collection.mutableIntObjectMapOf
import app.zenmoney.jsbridge.serialization.JsValueWire
import app.zenmoney.jsbridge.webview.JsWebView
import app.zenmoney.jsbridge.webview.JsWebViewBlockingRequest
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
import app.zenmoney.jsbridge.webview.JsWebViewReply
import app.zenmoney.jsbridge.webview.JsWebViewRequestDiagnostics
import app.zenmoney.jsbridge.webview.createJsWebView
import app.zenmoney.jsbridge.webview.jsWebViewPauseMonitor
import co.touchlab.stately.concurrency.Lock
import co.touchlab.stately.concurrency.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile
import kotlin.time.TimeSource

private class JsWebViewThrownError(
    val error: JsWebViewProtocolValue,
) : Exception()

private const val NATIVE_EXCEPTION_TAG = "app.zenmoney.jsbridge.nativeException"

private typealias JsWebViewRequestCompletion = (result: Result<JsWebViewReply>, nativeFailure: Boolean) -> Unit

private class JsWebViewPendingRequest(
    val request: JsWebViewBlockingRequest<JsWebViewReply>,
    val complete: JsWebViewRequestCompletion,
) {
    // Only the first wrapping reply may schedule execution or supersede a preparation failure.
    var isScriptPrepared = false
}
private typealias JsWebViewPendingRequests = MutableIntObjectMap<JsWebViewPendingRequest>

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

    override val core = JsContextCore(this)
    override var getPlainValueOf: JsScope.(value: JsValue, state: JsPlainValueState) -> Any? = { value, state ->
        toBasicPlainValue(value, state)
    }

    // Only the owning thread changes the depth. The renderer callback may observe it from Main.
    @Volatile
    private var blockingCallDepth = 0
    private var requestId = 1
    private val pendingRequestsLock = Lock()
    private val pendingRequests: JsWebViewPendingRequests = mutableIntObjectMapOf()
    private val pendingDeallocatedHandles = mutableIntListOf()
    private val pendingHandleRefCountChanges = mutableIntIntMapOf()

    private var createAdapter: ((JsWebViewCreation) -> JsWebView)? = createAdapter
    private var creatingWebView: JsWebViewCreation? = null
    private var webView: JsWebView? = null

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
                ) {
                    completeRequest(
                        requestId,
                        Result.success(result),
                    )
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

                override fun onFunction(
                    jsCallbackId: Int,
                    callbackId: Int,
                    thiz: JsWebViewProtocolValue,
                    args: List<JsWebViewProtocolValue>,
                ) {
                    dispatchWebViewNativeCallback {
                        invokeWebViewFunctionCallback(
                            jsCallbackId = jsCallbackId,
                            callbackId = callbackId,
                            thiz = thiz,
                            args = args,
                        )
                    }
                }

                override fun onDeallocate(handle: Int) {
                    pendingRequestsLock.withLock {
                        if (core.isClosed) return
                        pendingDeallocatedHandles.add(handle)
                    }
                    // GC notifications also arrive during synchronous use, before an event loop
                    // is attached. Only touch context-owned maps on its thread, never WebKit's callback thread.
                    // Housekeeping is not pending JavaScript work. A checkpoint itself releases
                    // handles; counting their cleanup as child jobs can keep run() checking forever.
                    core.eventLoop?.dispatch { drainDeallocatedHandles() }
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
                            pending.request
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
    ): JsWebViewMessage =
        JsWebViewMessage.CallFunction(
            functionHandle = (f as JsWebViewObject).handle,
            thisHandle = (thiz as? JsWebViewObject)?.handle,
            args = args.map(::createWebViewProtocolValue),
        )

    internal fun dispatchFunctionCall(
        f: JsFunction,
        args: List<JsValue>,
    ) {
        drainDeallocatedHandles()
        evaluateWebViewMessage(functionCall(f, args, globalThis), onFailure = { error ->
            // A missing session cannot deliver the callback that completes the posted work.
            if (error !is JsWebViewContextNativeEvaluationException || !error.isResultTypeUnsupported) {
                onSessionFailure(error)
            }
        })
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

    @OptIn(DelicateCoroutinesApi::class)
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
                dispatchWebViewNativeCallback(start = CoroutineStart.ATOMIC) {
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
            functionByCallbackId.clear()
            functionCallbackIds.clear()
            tagsByHandle.clear()
            refCounts.clear()
            pendingRequestsLock.withLock {
                pendingHandleRefCountChanges.clear()
                pendingDeallocatedHandles.clear()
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

    private fun drainDeallocatedHandles() {
        pendingRequestsLock.withLock {
            pendingDeallocatedHandles.forEach(::onWebViewValueDeallocated)
            pendingDeallocatedHandles.clear()
        }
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
                if (core.isClosed) return@jsFunctionScoped
                sendWebViewCommand(
                    JsWebViewMessage.CompleteNativeCallback(
                        jsCallbackId = jsCallbackId,
                        result = createWebViewProtocolValue(result),
                    ),
                )
            }
        } catch (e: Throwable) {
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
    ): T {
        pauseMonitor?.enter()
        blockingCallDepth++
        try {
            val reply = awaitWebViewReply(message, operation, scriptChars)
            if (reply !is R) unexpectedReply(operation, reply)
            return decode(reply)
        } catch (e: JsWebViewThrownError) {
            throw createWebViewValue(e.error).use { createException(it) }
        } finally {
            blockingCallDepth--
            pauseMonitor?.leave()
        }
    }

    private fun unexpectedReply(
        operation: String,
        reply: JsWebViewReply,
    ): Nothing {
        // Even a reply of the wrong kind transfers ownership of its handles.
        fun release(value: JsWebViewProtocolValue) {
            if (value.type == JsWebViewProtocolValueType.HANDLE) createWebViewValue(value).close()
        }

        when (reply) {
            is JsWebViewProtocolValue -> {
                release(reply)
            }

            is JsWebViewPromiseReply -> {
                release(reply.resolve)
                release(reply.reject)
                release(reply.promise)
            }
        }
        error("Unexpected WebView reply for $operation")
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
        drainDeallocatedHandles()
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
        val termination =
            withPendingRequests {
                core.checkOpen()
                val failure = webView?.rendererTermination?.terminationCause
                if (failure == null) {
                    id = requestId++
                    it[id] = JsWebViewPendingRequest(request, complete)
                }
                failure
            }
        if (termination != null) {
            complete(Result.failure(termination), true)
            return -1
        }
        try {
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
    ) {
        val request = withPendingRequests { it.remove(requestId) }
        request?.complete?.invoke(result, nativeFailure)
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
                    pending.request.awaitBridgeReplyAfter(error)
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
                    is JsWebViewContextTimeoutException -> JsWebViewContextTimeoutException(pending.request.operation)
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
            buildList(requests.size) { requests.forEachValue { add(it) } }.also { requests.clear() }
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
        val creation = JsWebViewCreation(id)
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

    private fun dispatchWebViewNativeCallback(
        start: CoroutineStart = CoroutineStart.DEFAULT,
        block: CoroutineScope.() -> Unit,
    ) {
        val loop = core.eventLoop
        if (core.isClosed) return
        checkNotNull(loop) { "JsContext has no event loop attached" }.launch(start = start) {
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
