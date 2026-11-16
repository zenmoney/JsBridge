package app.zenmoney.jsbridge

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.completeWith
import kotlinx.coroutines.withTimeoutOrNull
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private var defaultAndroidContext: Context? = null
private val pendingWebViewCleanups = JsWebViewDeferredCleanup<WebView>()

fun JsWebViewContext.Companion.setDefaultAndroidContext(context: Context) {
    defaultAndroidContext = context.applicationContext
}

@Suppress("FunctionName")
fun JsWebViewContext(context: Context): JsWebViewContext {
    val applicationContext = context.applicationContext
    return JsWebViewContext { contextId ->
        AndroidJsWebView(createWebView(applicationContext), contextId)
    }
}

/**
 * Initializes the adapter, native bridge and runtime lazily on the first JavaScript operation.
 * Use the first context before loading a page so the native bridge is registered before navigation.
 * After navigation, close the old context before using a new context for the same WebView.
 * Use `disposeWebView = {}` when the caller owns the WebView and wants to reuse it across documents.
 */
@Suppress("FunctionName")
fun JsWebViewContext(
    webView: WebView,
    disposeWebView: (WebView) -> Unit = WebView::destroy,
): JsWebViewContext =
    JsWebViewContext(
        createWebView = { contextId -> AndroidJsWebView(webView, contextId, disposeWebView) },
    )

internal actual fun createJsWebView(contextId: Int): JsWebView =
    AndroidJsWebView(
        createWebView(
            checkNotNull(defaultAndroidContext) {
                "Call JsWebViewContext.setDefaultAndroidContext(context) before using JsWebViewContext() on Android"
            },
        ),
        contextId,
    )

private fun createWebView(context: Context): WebView {
    if (Looper.myLooper() == Looper.getMainLooper()) {
        return WebView(context)
    }
    val latch = CountDownLatch(1)
    var result: Result<WebView>? = null
    Handler(Looper.getMainLooper()).post {
        result = runCatching { WebView(context) }
        latch.countDown()
    }
    check(latch.await(10, TimeUnit.SECONDS)) { "Timed out creating Android WebView" }
    return result!!.getOrThrow()
}

internal actual class JsWebViewBlockingRequest<T> {
    private val latch = CountDownLatch(1)
    private val completion = CompletableDeferred<Unit>()
    private var result: Result<T>? = null

    actual fun complete(result: Result<T>) {
        this.result = result
        completion.complete(Unit)
        latch.countDown()
    }

    actual fun awaitResult(timeoutMillis: Long): Result<T>? {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            // Preparing a script replies on WebView's bridge thread and queues native execution
            // back to main. Keep processing bridge tasks while this synchronous API waits.
            return AndroidMainThread.runBlocking {
                if (completion.isCompleted) return@runBlocking checkNotNull(result)
                if (withTimeoutOrNull(timeoutMillis) {
                        completion.await()
                        true
                    } != true
                ) {
                    return@runBlocking null
                }
                checkNotNull(result)
            }
        }
        return if (latch.await(timeoutMillis, TimeUnit.MILLISECONDS)) checkNotNull(result) else null
    }
}

private class AndroidJsWebView(
    private val webView: WebView,
    contextId: Int,
    private val disposeWebView: (WebView) -> Unit = WebView::destroy,
) : JsWebView {
    private val session = AndroidBridgeSession(contextId)
    private lateinit var nativeBridge: NativeBridge

    @Volatile
    private var isClosed = false

    private val closeCompletion = CompletableDeferred<Unit>()

    override var onMessage: (String) -> Unit
        get() = session.onMessage
        set(value) {
            session.onMessage = value
        }

    init {
        runOnMainThreadBlocking {
            pendingWebViewCleanups.finish(webView)
            nativeBridge = getOrCreateNativeBridge(webView)
            check(nativeBridge.session == null) { "Close the previous JsWebViewContext before reusing its WebView" }
            webView.evaluateJavascript(jsPromiseRejectionTrackingScript, null)
            nativeBridge.session = session
        }
    }

    override fun close() {
        val completion = disposeAndClose()
        if (completion.isCompleted) completion.getCompleted()
    }

    override fun disposeAndClose(): Deferred<Unit> {
        if (isClosed) return closeCompletion
        isClosed = true
        session.onMessage = {}
        val cleanup =
            pendingWebViewCleanups.enqueue(webView) {
                closeCompletion.completeWith(
                    runCatching {
                        try {
                            if (nativeBridge.session === session) {
                                webView.evaluateJavascript(
                                    "if ($JS_WEB_VIEW_BRIDGE && $JS_WEB_VIEW_BRIDGE.sessionId === ${session.id}) { $jsWebViewDisposeRuntimeScript }",
                                    null,
                                )
                            }
                        } finally {
                            closeOnMainThread()
                        }
                    },
                )
            }
        // Any cross-thread wait can deadlock if Main is waiting for this caller.
        AndroidMainThread.dispatch { cleanup() }
        return closeCompletion
    }

    private fun closeOnMainThread() {
        isClosed = true
        session.onMessage = {}
        if (nativeBridge.session === session) {
            nativeBridge.session = null
            // The interface must survive when disposeWebView keeps the WebView alive.
            disposeWebView(webView)
        }
    }

    override fun initializeRuntime() = initializeRuntime({})

    override fun initializeRuntime(onEvaluationEvent: (JsWebViewEvaluationEvent) -> Unit) {
        onEvaluationEvent(JsWebViewEvaluationEvent.DISPATCH_REQUESTED)
        AndroidMainThread.dispatch {
            if (isClosed || nativeBridge.session !== session) {
                onEvaluationEvent(JsWebViewEvaluationEvent.NATIVE_EVALUATION_FAILED)
                return@dispatch
            }
            onEvaluationEvent(JsWebViewEvaluationEvent.NATIVE_EVALUATION_REQUESTED)
            webView.evaluateJavascript(createJsWebViewRuntimeScript(session.id) + "\n; true;") { result ->
                onEvaluationEvent(
                    if (result == "true") {
                        JsWebViewEvaluationEvent.NATIVE_EVALUATION_SUCCEEDED
                    } else {
                        JsWebViewEvaluationEvent.NATIVE_EVALUATION_FAILED
                    },
                )
            }
        }
    }

    override fun evaluateJavaScript(script: String) {
        // A command already queued in WebView must not operate on a replacement runtime.
        evaluateInSession(
            "if ($JS_WEB_VIEW_BRIDGE && $JS_WEB_VIEW_BRIDGE.sessionId === ${session.id}) { $script }",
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
        AndroidMainThread.dispatch {
            if (isClosed || nativeBridge.session !== session) {
                onFailure(IllegalStateException("JsWebView is closed"))
                return@dispatch
            }
            // Preserve Script scope and report a missing session even when no bridge reply can arrive.
            val guardedScript =
                "if ($JS_WEB_VIEW_BRIDGE && " +
                    "$JS_WEB_VIEW_BRIDGE.sessionId === ${session.id}) { $script\n; true; } else { false; }"
            onEvaluationEvent(JsWebViewEvaluationEvent.NATIVE_EVALUATION_REQUESTED)
            webView.evaluateJavascript(guardedScript) { result ->
                onEvaluationEvent(
                    if (result == "true") {
                        JsWebViewEvaluationEvent.NATIVE_EVALUATION_SUCCEEDED
                    } else {
                        JsWebViewEvaluationEvent.NATIVE_EVALUATION_FAILED
                    },
                )
                when (result) {
                    "true" -> Unit
                    "false" -> onFailure(JsWebViewContextDetachedException())
                    else -> onFailure(IllegalStateException("JsWebView native JavaScript execution failed"))
                }
            }
        }
    }

    private fun evaluateInSession(script: String) {
        AndroidMainThread.dispatch {
            if (!isClosed && nativeBridge.session === session) {
                webView.evaluateJavascript(script, null)
            }
        }
    }
}

private fun runOnMainThreadBlocking(block: () -> Unit) {
    val latch = CountDownLatch(1)
    var result: Result<Unit>? = null
    AndroidMainThread.dispatch {
        result = runCatching { block() }
        latch.countDown()
    }
    check(latch.await(10, TimeUnit.SECONDS)) { "Timed out running WebView initialization on main thread" }
    result!!.getOrThrow()
}

// WebView retains its JavascriptInterface. Both registry references are weak so an active
// session's handler (which can refer back to the WebView) cannot keep the WebView alive here.
// Access is confined to the main thread.
private val nativeBridges = WeakHashMap<WebView, WeakReference<NativeBridge>>()

private fun getOrCreateNativeBridge(webView: WebView): NativeBridge {
    webView.settings.javaScriptEnabled = true
    return nativeBridges[webView]?.get() ?: NativeBridge().also {
        webView.addJavascriptInterface(it, JS_WEB_VIEW_ANDROID_INTERFACE)
        nativeBridges[webView] = WeakReference(it)
    }
}

private class AndroidBridgeSession(
    val id: Int,
) {
    @Volatile
    var onMessage: (String) -> Unit = {}
}

private class NativeBridge {
    @Volatile
    var session: AndroidBridgeSession? = null

    @JavascriptInterface
    fun postMessage(
        message: String,
        sessionId: Int,
    ) {
        val target = session
        if (target != null && target.id == sessionId) target.onMessage(message)
    }
}
