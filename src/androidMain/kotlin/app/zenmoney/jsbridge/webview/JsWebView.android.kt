package app.zenmoney.jsbridge.webview

import android.annotation.TargetApi
import android.content.Context
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebView
import android.webkit.WebViewClient
import app.zenmoney.jsbridge.AndroidMainThread
import app.zenmoney.jsbridge.JsWebViewBinding
import app.zenmoney.jsbridge.jsPromiseRejectionTrackingScript
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

internal actual val jsWebViewPauseMonitor: JsWebViewPauseMonitor? = null

private var defaultAndroidContext: Context? = null

internal fun setDefaultWebViewContext(context: Context) {
    defaultAndroidContext = context.applicationContext
}

internal actual fun createJsWebView(creation: JsWebViewCreation): JsWebView =
    creation.attachOwnedWebView {
        val context =
            checkNotNull(defaultAndroidContext) {
                "Call JsWebViewContext.setDefaultAndroidContext(context) before using JsWebViewContext() on Android"
            }
        WebView(context)
    }

internal fun JsWebViewCreation.attachOwnedWebView(createWebView: () -> WebView): JsWebView =
    attachOnWebViewThread(
        acquireWebView = { JsWebViewBinding(createWebView()) },
        releaseWebView = { binding ->
            if (!binding.rendererTermination.isTerminated) binding.webView.destroy()
        },
        createAdapter = { binding, id, release ->
            binding.installWebViewClient(onDocumentDetached)
            AndroidJsWebView(binding, id, release)
        },
    )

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

    override fun evaluateOnWebViewThread(
        script: String,
        onComplete: ((Boolean?, Throwable?) -> Unit)?,
    ) {
        if (onComplete == null) {
            webView.evaluateJavascript(script, null)
        } else {
            webView.evaluateJavascript(script) { result -> onComplete(result?.toBooleanStrictOrNull(), null) }
        }
    }
}

private fun JsWebViewBinding<WebView>.installWebViewClient(onDocumentDetached: () -> Unit) {
    webView.webViewClient =
        object : WebViewClient() {
            override fun onPageCommitVisible(
                view: WebView,
                url: String?,
            ) {
                onDocumentDetached()
            }

            @TargetApi(26)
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
