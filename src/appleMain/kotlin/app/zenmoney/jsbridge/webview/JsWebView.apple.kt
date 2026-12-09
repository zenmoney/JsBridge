package app.zenmoney.jsbridge.webview

import app.zenmoney.jsbridge.JsWebViewBinding
import app.zenmoney.jsbridge.JsWebViewContextDetachedException
import app.zenmoney.jsbridge.JsWebViewRendererTerminationSignal
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.objcPtr
import platform.CoreFoundation.CFRunLoopRunInMode
import platform.CoreFoundation.kCFRunLoopDefaultMode
import platform.CoreGraphics.CGRectMake
import platform.Foundation.NSHashTable
import platform.Foundation.NSHashTableObjectPointerPersonality
import platform.Foundation.NSHashTableWeakMemory
import platform.Foundation.NSNumber
import platform.Foundation.NSString
import platform.Foundation.NSThread
import platform.WebKit.WKNavigationDelegateProtocol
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
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

@OptIn(ExperimentalForeignApi::class)
internal actual fun createJsWebView(creation: JsWebViewCreation): JsWebView {
    // WKWebView holds its delegate weakly. The release callback keeps it alive until cleanup.
    val delegate = RendererTerminationDelegate()
    return creation.attachOnWebViewThread(
        acquireWebView = {
            val config = WKWebViewConfiguration().apply { userContentController = WKUserContentController() }
            val webView = WKWebView(frame = CGRectMake(0.0, 0.0, 0.0, 0.0), configuration = config)
            webView.navigationDelegate = delegate
            JsWebViewBinding(webView, delegate.rendererTermination)
        },
        releaseWebView = { binding ->
            if (binding.webView.navigationDelegate === delegate) binding.webView.navigationDelegate = null
            binding.webView.stopLoading()
        },
        createAdapter = ::AppleJsWebView,
    )
}

private class RendererTerminationDelegate :
    NSObject(),
    WKNavigationDelegateProtocol {
    val rendererTermination = JsWebViewRendererTerminationSignal()

    override fun webViewWebContentProcessDidTerminate(webView: WKWebView) {
        rendererTermination.notifyTerminated(IllegalStateException("WKWebView content process terminated"))
    }
}

internal actual fun runOnWebViewThreadBlocking(block: () -> JsWebView): JsWebView {
    if (NSThread.isMainThread()) return block()
    var result: Result<JsWebView>? = null
    dispatch_sync(dispatch_get_main_queue()) { result = runCatching(block) }
    return checkNotNull(result).getOrThrow()
}

@OptIn(ExperimentalForeignApi::class)
internal actual class JsWebViewRequestSignal {
    private val semaphore = dispatch_semaphore_create(0)

    actual fun signal() {
        dispatch_semaphore_signal(semaphore)
    }

    actual fun await(timeoutMillis: Long) {
        if (!NSThread.isMainThread()) {
            dispatch_semaphore_wait(semaphore, dispatch_time(DISPATCH_TIME_NOW, timeoutMillis * 1_000_000L))
            return
        }
        val deadline = TimeSource.Monotonic.markNow() + timeoutMillis.milliseconds
        while (dispatch_semaphore_wait(semaphore, DISPATCH_TIME_NOW) != 0L && !deadline.hasPassedNow()) {
            CFRunLoopRunInMode(kCFRunLoopDefaultMode, 0.001, true)
        }
    }
}

// Main-thread only. WebKit registers message handler names per controller, including across WebViews.
private val attachedContentControllers = NSHashTable.hashTableWithOptions(NSHashTableWeakMemory or NSHashTableObjectPointerPersonality)

internal class AppleJsWebView(
    binding: JsWebViewBinding<WKWebView>,
    contextId: Int,
    releaseWebView: (JsWebViewBinding<WKWebView>) -> Unit,
) : AbstractJsWebView<WKWebView>(contextId, binding, releaseWebView) {
    private val contentController = webView.configuration.userContentController

    override var onMessage: (String) -> Unit = {}

    init {
        check(!attachedContentControllers.containsObject(contentController)) {
            "Close the previous JsWebViewContext before reusing its WKUserContentController"
        }
        contentController.addScriptMessageHandler(AppleMessageHandler(this), JS_WEB_VIEW_IOS_HANDLER)
        attachedContentControllers.addObject(contentController)
    }

    override fun closeOnWebViewThread() {
        contentController.removeScriptMessageHandlerForName(JS_WEB_VIEW_IOS_HANDLER)
        attachedContentControllers.removeObject(contentController)
    }

    override fun disposeRuntimeOnWebViewThread(script: String) {
        webView.evaluateJavaScript(script, null)
    }

    override fun initializeRuntime(onEvaluationEvent: (JsWebViewEvaluationEvent) -> Unit) {
        onEvaluationEvent(JsWebViewEvaluationEvent.DISPATCH_REQUESTED)
        runOnWebViewThread {
            if (!isSessionActive) {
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
        onEvaluationEvent: (JsWebViewEvaluationEvent) -> Unit,
        onFailure: (Throwable) -> Unit,
    ) {
        onEvaluationEvent(JsWebViewEvaluationEvent.DISPATCH_REQUESTED)
        runOnWebViewThread {
            if (!isSessionActive) {
                onFailure(rendererTermination.terminationCause ?: IllegalStateException("JsWebView is closed"))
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
            if (isSessionActive) webView.evaluateJavaScript(script, null)
        }
    }

    fun receiveMessage(message: WKScriptMessage) {
        // Capture completed results before a later WK navigation callback closes the context.
        // Native function and Promise callbacks dispatch onto their event loop in the protocol handler.
        if (isClosed || message.webView.objcPtr() != webView.objcPtr()) return
        (message.body as? NSString)?.let { onMessage(it.toString()) }
    }

    override fun runOnWebViewThread(block: () -> Unit) {
        if (NSThread.isMainThread()) {
            block()
        } else {
            dispatch_async(dispatch_get_main_queue()) {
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
        webView.receiveMessage(didReceiveScriptMessage)
    }
}
