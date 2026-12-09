package app.zenmoney.jsbridge.webview

import android.annotation.TargetApi
import android.content.Context
import android.os.Build
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebView
import android.webkit.WebViewClient
import app.zenmoney.jsbridge.AndroidMainThread
import app.zenmoney.jsbridge.JsWebViewBinding
import app.zenmoney.jsbridge.JsWebViewContextDetachedException
import app.zenmoney.jsbridge.jsPromiseRejectionTrackingScript
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

private var defaultAndroidContext: Context? = null

internal fun setDefaultWebViewContext(context: Context) {
    defaultAndroidContext = context.applicationContext
}

internal actual fun createJsWebView(creation: JsWebViewCreation): JsWebView =
    creation.attachOnWebViewThread(
        acquireWebView = {
            val context =
                checkNotNull(defaultAndroidContext) {
                    "Call JsWebViewContext.setDefaultAndroidContext(context) before using JsWebViewContext() on Android"
                }
            JsWebViewBinding(WebView(context))
        },
        releaseWebView = ::destroyOwnedWebView,
        createAdapter = ::attachOwnedWebView,
    )

internal fun attachOwnedWebView(
    binding: JsWebViewBinding<WebView>,
    contextId: Int,
    releaseWebView: (JsWebViewBinding<WebView>) -> Unit,
): JsWebView {
    if (Build.VERSION.SDK_INT >= 26) binding.installRendererClient()
    return AndroidJsWebView(binding, contextId, releaseWebView)
}

internal fun destroyOwnedWebView(binding: JsWebViewBinding<WebView>) {
    if (!binding.rendererTermination.isTerminated) binding.webView.destroy()
}

internal actual fun runOnWebViewThreadBlocking(block: () -> JsWebView): JsWebView {
    if (Looper.myLooper() == Looper.getMainLooper()) return block()
    val latch = CountDownLatch(1)
    var result: Result<JsWebView>? = null
    AndroidMainThread.dispatch {
        result = runCatching(block)
        latch.countDown()
    }
    check(latch.await(10, TimeUnit.SECONDS)) { "Timed out creating Android WebView" }
    return checkNotNull(result).getOrThrow()
}

internal actual class JsWebViewRequestSignal {
    // A request is created and awaited on the context's owning thread; callbacks may signal from any thread.
    private val semaphore = if (Looper.myLooper() != Looper.getMainLooper()) Semaphore(0) else null
    private val notifications = if (semaphore == null) Channel<Unit>(Channel.CONFLATED) else null

    actual fun signal() {
        if (semaphore != null) semaphore.release() else checkNotNull(notifications).trySend(Unit)
    }

    actual fun await(timeoutMillis: Long) {
        if (semaphore != null) {
            semaphore.tryAcquire(timeoutMillis, TimeUnit.MILLISECONDS)
            return
        }
        // Only Main pumps bridge tasks; background waits must not run unrelated coroutine work.
        AndroidMainThread.runBlocking {
            withTimeoutOrNull(timeoutMillis) { checkNotNull(notifications).receive() }
        }
    }
}

internal class AndroidJsWebView(
    binding: JsWebViewBinding<WebView>,
    contextId: Int,
    releaseWebView: (JsWebViewBinding<WebView>) -> Unit,
) : AbstractJsWebView<WebView>(contextId, binding, releaseWebView) {
    private val session = AndroidBridgeSession(contextId)
    private val nativeBridge: NativeBridge

    override var onMessage: (String) -> Unit
        get() = session.onMessage
        set(value) {
            session.onMessage = value
        }

    init {
        nativeBridge = getOrCreateNativeBridge(webView)
        check(nativeBridge.session == null) { "Close the previous JsWebViewContext before reusing its WebView" }
        webView.evaluateJavascript(jsPromiseRejectionTrackingScript, null)
        nativeBridge.session = session
    }

    override fun closeOnWebViewThread() {
        if (nativeBridge.session === session) nativeBridge.session = null
    }

    override val isCurrentSession: Boolean
        get() = nativeBridge.session === session

    override fun runOnWebViewThread(block: () -> Unit) = AndroidMainThread.dispatch(block)

    override fun disposeRuntimeOnWebViewThread(script: String) {
        webView.evaluateJavascript(script, null)
    }

    override fun initializeRuntime(onEvaluationEvent: (JsWebViewEvaluationEvent) -> Unit) {
        onEvaluationEvent(JsWebViewEvaluationEvent.DISPATCH_REQUESTED)
        AndroidMainThread.dispatch {
            if (!isSessionActive) {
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
        onEvaluationEvent: (JsWebViewEvaluationEvent) -> Unit,
        onFailure: (Throwable) -> Unit,
    ) {
        onEvaluationEvent(JsWebViewEvaluationEvent.DISPATCH_REQUESTED)
        AndroidMainThread.dispatch {
            if (!isSessionActive) {
                onFailure(rendererTermination.terminationCause ?: IllegalStateException("JsWebView is closed"))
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
            if (isSessionActive) {
                webView.evaluateJavascript(script, null)
            }
        }
    }
}

@TargetApi(26)
private fun JsWebViewBinding<WebView>.installRendererClient() {
    webView.webViewClient =
        object : WebViewClient() {
            override fun onRenderProcessGone(
                view: WebView,
                detail: RenderProcessGoneDetail,
            ): Boolean {
                val failure = IllegalStateException("Android WebView renderer terminated (didCrash=${detail.didCrash()})")
                if (rendererTermination.notifyTerminated(failure)) view.destroy()
                return true
            }
        }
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
