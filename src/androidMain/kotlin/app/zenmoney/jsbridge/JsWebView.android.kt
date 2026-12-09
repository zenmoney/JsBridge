package app.zenmoney.jsbridge

import android.content.Context
import android.webkit.WebView
import app.zenmoney.jsbridge.webview.AndroidJsWebView
import app.zenmoney.jsbridge.webview.setDefaultWebViewContext

fun JsWebViewContext.Companion.setDefaultAndroidContext(context: Context) = setDefaultWebViewContext(context)

/**
 * Acquires a binding on Main on the first JavaScript operation. Each successful acquisition is
 * paired with one release of the same binding on Main, including when attachment fails.
 * Use the first context before loading a page so the native bridge is registered before navigation.
 * Close the previous document context before attaching another to the same binding.
 * Forward native renderer termination to the binding's signal.
 */
@Suppress("FunctionName")
fun JsWebViewContext(
    acquireWebView: () -> JsWebViewBinding<WebView>,
    releaseWebView: (JsWebViewBinding<WebView>) -> Unit,
): JsWebViewContext =
    JsWebViewContext(createAdapter = { creation ->
        creation.attachOnWebViewThread(acquireWebView, releaseWebView, ::AndroidJsWebView)
    })
