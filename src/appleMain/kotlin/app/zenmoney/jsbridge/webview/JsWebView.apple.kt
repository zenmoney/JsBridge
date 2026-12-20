package app.zenmoney.jsbridge.webview

import app.zenmoney.jsbridge.JsWebViewBinding
import app.zenmoney.jsbridge.JsWebViewContextNativeEvaluationException
import app.zenmoney.jsbridge.JsWebViewRendererTerminationSignal
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.cValue
import kotlinx.cinterop.objcPtr
import platform.CoreFoundation.CFRunLoopGetMain
import platform.CoreFoundation.CFRunLoopPerformBlock
import platform.CoreFoundation.CFRunLoopRunInMode
import platform.CoreFoundation.CFRunLoopWakeUp
import platform.CoreFoundation.kCFRunLoopDefaultMode
import platform.CoreGraphics.CGRectMake
import platform.Foundation.NSError
import platform.Foundation.NSHashTable
import platform.Foundation.NSHashTableObjectPointerPersonality
import platform.Foundation.NSHashTableWeakMemory
import platform.Foundation.NSNumber
import platform.Foundation.NSOperatingSystemVersion
import platform.Foundation.NSProcessInfo
import platform.Foundation.NSString
import platform.Foundation.NSThread
import platform.WebKit.WKErrorDomain
import platform.WebKit.WKErrorJavaScriptResultTypeIsUnsupported
import platform.WebKit.WKInactiveSchedulingPolicy
import platform.WebKit.WKNavigation
import platform.WebKit.WKNavigationDelegateProtocol
import platform.WebKit.WKScriptMessage
import platform.WebKit.WKScriptMessageHandlerProtocol
import platform.WebKit.WKUserContentController
import platform.WebKit.WKWebView
import platform.WebKit.WKWebViewConfiguration
import platform.darwin.DISPATCH_QUEUE_PRIORITY_DEFAULT
import platform.darwin.DISPATCH_TIME_NOW
import platform.darwin.NSObject
import platform.darwin.dispatch_after
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_global_queue
import platform.darwin.dispatch_get_main_queue
import platform.darwin.dispatch_semaphore_create
import platform.darwin.dispatch_semaphore_signal
import platform.darwin.dispatch_semaphore_wait
import platform.darwin.dispatch_sync
import platform.darwin.dispatch_time
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.OsFamily
import kotlin.native.Platform
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

@OptIn(ExperimentalNativeApi::class, ExperimentalForeignApi::class)
internal actual val jsWebViewPauseMonitor: JsWebViewPauseMonitor? =
    if (Platform.osFamily == OsFamily.IOS) {
        JsWebViewPauseMonitor(
            TimeSource.Monotonic,
            postToMain = { respond ->
                // Main can be inside a synchronous bridge call pumping this run loop mode.
                val main = CFRunLoopGetMain()
                CFRunLoopPerformBlock(main, kCFRunLoopDefaultMode) { respond() }
                CFRunLoopWakeUp(main)
            },
        ) { delayMs, tick ->
            val queue = dispatch_get_global_queue(DISPATCH_QUEUE_PRIORITY_DEFAULT.toLong(), 0u)
            dispatch_after(dispatch_time(DISPATCH_TIME_NOW, delayMs * 1_000_000L), queue) { tick() }
        }
    } else {
        null
    }

@OptIn(ExperimentalNativeApi::class, ExperimentalForeignApi::class)
internal actual fun createJsWebView(creation: JsWebViewCreation): JsWebView {
    // WKWebView holds its delegate weakly. The release callback keeps it alive until cleanup.
    val delegate = OwnedWebViewDelegate(creation.onDocumentDetached)
    return creation.attachOnWebViewThread(
        acquireWebView = {
            val config = WKWebViewConfiguration().apply { userContentController = WKUserContentController() }
            // This runtime never enters a window. Keep it runnable between bridge calls.
            if (Platform.osFamily == OsFamily.IOS &&
                NSProcessInfo.processInfo.isOperatingSystemAtLeastVersion(cValue<NSOperatingSystemVersion> { majorVersion = 17 })
            ) {
                config.preferences.inactiveSchedulingPolicy = WKInactiveSchedulingPolicy.WKInactiveSchedulingPolicyThrottle
            }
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

private class OwnedWebViewDelegate(
    private val onDocumentDetached: () -> Unit,
) : NSObject(),
    WKNavigationDelegateProtocol {
    val rendererTermination = JsWebViewRendererTerminationSignal()

    override fun webView(
        webView: WKWebView,
        didCommitNavigation: WKNavigation?,
    ) {
        onDocumentDetached()
    }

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

    override fun evaluateOnWebViewThread(
        script: String,
        onComplete: ((Boolean?, Throwable?) -> Unit)?,
    ) {
        if (onComplete == null) {
            webView.evaluateJavaScript(script, null)
        } else {
            webView.evaluateJavaScript(script) { result, error ->
                onComplete((result as? NSNumber)?.boolValue, error?.toEvaluationException())
            }
        }
    }

    @OptIn(ExperimentalForeignApi::class)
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

private fun NSError.toEvaluationException(): JsWebViewContextNativeEvaluationException =
    JsWebViewContextNativeEvaluationException(
        domain.orEmpty(),
        code,
        domain == WKErrorDomain && code == WKErrorJavaScriptResultTypeIsUnsupported,
        message = localizedDescription,
    )
