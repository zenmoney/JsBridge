package app.zenmoney.jsbridge

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.completeWith
import platform.CoreFoundation.CFRunLoopRunInMode
import platform.CoreFoundation.kCFRunLoopDefaultMode
import platform.CoreGraphics.CGRectMake
import platform.Foundation.NSDate
import platform.Foundation.NSNumber
import platform.Foundation.NSString
import platform.Foundation.NSThread
import platform.WebKit.WKScriptMessage
import platform.WebKit.WKScriptMessageHandlerProtocol
import platform.WebKit.WKUserContentController
import platform.WebKit.WKWebView
import platform.WebKit.WKWebViewConfiguration
import platform.darwin.DISPATCH_TIME_NOW
import platform.darwin.NSObject
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import platform.darwin.dispatch_semaphore_create
import platform.darwin.dispatch_semaphore_signal
import platform.darwin.dispatch_semaphore_wait
import platform.darwin.dispatch_sync
import platform.darwin.dispatch_time
import kotlin.concurrent.Volatile

private val pendingWebViewCleanups = JsWebViewDeferredCleanup<WKWebView>()

@OptIn(ExperimentalForeignApi::class)
@Suppress("FunctionName")
fun JsWebViewContext(
    webView: WKWebView,
    disposeWebView: (WKWebView) -> Unit = WKWebView::stopLoading,
): JsWebViewContext =
    JsWebViewContext(
        createWebView = { contextId -> AppleJsWebView(webView, contextId, disposeWebView) },
    )

@OptIn(ExperimentalForeignApi::class)
@Suppress("FunctionName")
fun JsWebViewContext(configuration: WKWebViewConfiguration): JsWebViewContext =
    JsWebViewContext { contextId ->
        AppleJsWebView(createWebView(configuration), contextId)
    }

@OptIn(ExperimentalForeignApi::class)
internal actual fun createJsWebView(contextId: Int): JsWebView = AppleJsWebView(createWebView(), contextId)

@OptIn(ExperimentalForeignApi::class)
private fun createWebView(): WKWebView {
    if (NSThread.isMainThread()) {
        return createWebViewOnMainThread()
    }
    var webView: WKWebView? = null
    dispatch_sync(dispatch_get_main_queue()) {
        webView = createWebViewOnMainThread()
    }
    return checkNotNull(webView)
}

@OptIn(ExperimentalForeignApi::class)
private fun createWebViewOnMainThread(): WKWebView {
    val configuration = WKWebViewConfiguration()
    configuration.userContentController = WKUserContentController()
    return WKWebView(frame = CGRectMake(0.0, 0.0, 0.0, 0.0), configuration = configuration)
}

@OptIn(ExperimentalForeignApi::class)
private fun createWebView(configuration: WKWebViewConfiguration): WKWebView {
    if (NSThread.isMainThread()) {
        return WKWebView(frame = CGRectMake(0.0, 0.0, 0.0, 0.0), configuration = configuration)
    }
    var webView: WKWebView? = null
    dispatch_sync(dispatch_get_main_queue()) {
        webView = WKWebView(frame = CGRectMake(0.0, 0.0, 0.0, 0.0), configuration = configuration)
    }
    return checkNotNull(webView)
}

@OptIn(ExperimentalForeignApi::class)
internal actual class JsWebViewBlockingRequest<T> {
    private val semaphore = dispatch_semaphore_create(0)

    @Volatile
    private var result: Result<T>? = null

    actual fun complete(result: Result<T>) {
        this.result = result
        dispatch_semaphore_signal(semaphore)
    }

    actual fun await(operation: String): T {
        if (!NSThread.isMainThread()) {
            if (dispatch_semaphore_wait(semaphore, dispatch_time(DISPATCH_TIME_NOW, 10_000_000_000L)) != 0L) {
                throw JsWebViewContextTimeoutException(operation)
            }
            return checkNotNull(result).getOrThrow()
        }

        val deadline = NSDate().timeIntervalSinceReferenceDate + 10.0
        while (true) {
            result?.let { return it.getOrThrow() }
            if (NSDate().timeIntervalSinceReferenceDate >= deadline) {
                throw JsWebViewContextTimeoutException(operation)
            }
            CFRunLoopRunInMode(kCFRunLoopDefaultMode, 0.001, true)
        }
    }
}

internal class AppleJsWebView(
    private val webView: WKWebView,
    private val contextId: Int,
    private val disposeWebView: (WKWebView) -> Unit = WKWebView::stopLoading,
) : JsWebView {
    private val messageHandler = AppleMessageHandler(this)

    @Volatile
    private var isClosed = false

    private val closeCompletion = CompletableDeferred<Unit>()

    // Accessed only on the WebView thread; logical closure can precede deferred native disposal.
    private var nativeCleanupStarted = false

    override var onMessage: (String) -> Unit = {}

    init {
        runOnWebViewThreadBlocking {
            pendingWebViewCleanups.finish(webView)
            webView.configuration.userContentController.addScriptMessageHandler(messageHandler, JS_WEB_VIEW_IOS_HANDLER)
        }
    }

    private val isOnWebViewThread: Boolean
        get() = NSThread.isMainThread()

    override fun close() {
        val completion = disposeAndClose()
        if (completion.isCompleted) completion.getCompleted()
    }

    override fun disposeAndClose(): Deferred<Unit> {
        if (isClosed) return closeCompletion
        isClosed = true
        onMessage = {}
        val cleanup =
            pendingWebViewCleanups.enqueue(webView) {
                closeCompletion.completeWith(
                    runCatching {
                        try {
                            // Queued evaluations now skip this adapter, so submit disposal directly with its session guard.
                            webView.evaluateJavaScript(
                                "if ($JS_WEB_VIEW_BRIDGE && $JS_WEB_VIEW_BRIDGE.sessionId === $contextId) { $jsWebViewDisposeRuntimeScript }",
                                null,
                            )
                        } finally {
                            closeOnWebViewThread()
                        }
                    },
                )
            }
        // Any cross-thread wait can deadlock if Main is waiting for this caller.
        runOnWebViewThread { cleanup() }
        return closeCompletion
    }

    private fun closeOnWebViewThread() {
        if (nativeCleanupStarted) return
        nativeCleanupStarted = true
        isClosed = true
        onMessage = {}
        webView.configuration.userContentController.removeScriptMessageHandlerForName(JS_WEB_VIEW_IOS_HANDLER)
        disposeWebView(webView)
    }

    override fun initializeRuntime() = initializeRuntime({})

    override fun initializeRuntime(onEvaluationEvent: (JsWebViewEvaluationEvent) -> Unit) {
        onEvaluationEvent(JsWebViewEvaluationEvent.DISPATCH_REQUESTED)
        runOnWebViewThread {
            if (isClosed) {
                onEvaluationEvent(JsWebViewEvaluationEvent.NATIVE_EVALUATION_FAILED)
                return@runOnWebViewThread
            }
            onEvaluationEvent(JsWebViewEvaluationEvent.NATIVE_EVALUATION_REQUESTED)
            webView.evaluateJavaScript(createJsWebViewRuntimeScript(contextId) + "\n; true;") { result, error ->
                onEvaluationEvent(
                    if (error == null && (result as? NSNumber)?.boolValue == true) {
                        JsWebViewEvaluationEvent.NATIVE_EVALUATION_SUCCEEDED
                    } else {
                        JsWebViewEvaluationEvent.NATIVE_EVALUATION_FAILED
                    },
                )
            }
        }
    }

    override fun evaluateJavaScript(script: String) {
        // A queued command can reach WebKit after a replacement context installs its runtime.
        evaluateInSession(
            "if ($JS_WEB_VIEW_BRIDGE && $JS_WEB_VIEW_BRIDGE.sessionId === $contextId) { $script }",
        )
    }

    override fun evaluateJavaScript(
        script: String,
        onFailure: (Throwable) -> Unit,
    ) = evaluateJavaScript(script, {}, onFailure)

    override fun evaluateJavaScript(
        script: String,
        onEvaluationEvent: (JsWebViewEvaluationEvent) -> Unit,
        onFailure: (Throwable) -> Unit,
    ) {
        onEvaluationEvent(JsWebViewEvaluationEvent.DISPATCH_REQUESTED)
        runOnWebViewThread {
            if (isClosed) {
                onFailure(IllegalStateException("JsWebView is closed"))
                return@runOnWebViewThread
            }
            val guardedScript =
                // Keep Script scope: a function wrapper would make plugin var declarations local.
                "if ($JS_WEB_VIEW_BRIDGE && " +
                    "$JS_WEB_VIEW_BRIDGE.sessionId === $contextId) { $script\n; true; } else { false; }"
            onEvaluationEvent(JsWebViewEvaluationEvent.NATIVE_EVALUATION_REQUESTED)
            webView.evaluateJavaScript(guardedScript) { result, error ->
                onEvaluationEvent(
                    if (error == null && (result as? NSNumber)?.boolValue == true) {
                        JsWebViewEvaluationEvent.NATIVE_EVALUATION_SUCCEEDED
                    } else {
                        JsWebViewEvaluationEvent.NATIVE_EVALUATION_FAILED
                    },
                )
                when {
                    error != null -> {
                        onFailure(IllegalStateException(error.localizedDescription))
                    }

                    (result as? NSNumber)?.boolValue == false -> {
                        onFailure(JsWebViewContextDetachedException())
                    }

                    (result as? NSNumber)?.boolValue != true -> {
                        onFailure(IllegalStateException("Unexpected JsWebView native execution result"))
                    }
                }
            }
        }
    }

    private fun evaluateInSession(script: String) {
        runOnWebViewThread {
            if (!isClosed) webView.evaluateJavaScript(script, null)
        }
    }

    fun receiveMessage(message: NSString) {
        // Capture completed results before a later WK navigation callback closes the context.
        // Native function and Promise callbacks dispatch onto their event loop in the protocol handler.
        if (!isClosed) onMessage(message.toString())
    }

    private fun runOnWebViewThread(block: () -> Unit) {
        if (isOnWebViewThread) {
            block()
        } else {
            dispatch_async(dispatch_get_main_queue()) {
                block()
            }
        }
    }

    private fun runOnWebViewThreadBlocking(block: () -> Unit) {
        if (isOnWebViewThread) {
            block()
        } else {
            dispatch_sync(dispatch_get_main_queue()) {
                block()
            }
        }
    }
}

private class AppleMessageHandler(
    private val webView: AppleJsWebView,
) : NSObject(),
    WKScriptMessageHandlerProtocol {
    override fun userContentController(
        userContentController: WKUserContentController,
        didReceiveScriptMessage: WKScriptMessage,
    ) {
        (didReceiveScriptMessage.body as? NSString)?.let { message ->
            webView.receiveMessage(message)
        }
    }
}
