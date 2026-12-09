package app.zenmoney.jsbridge

import app.zenmoney.jsbridge.webview.AppleJsWebView
import kotlinx.cinterop.ExperimentalForeignApi
import platform.WebKit.WKWebView

/**
 * Acquires a binding on Main on the first JavaScript operation. Each successful acquisition is
 * paired with one release of the same binding on Main, including when attachment fails.
 * Return the same binding across documents and forward native renderer termination to its signal.
 * The active context reserves the controller's `appZenmoneyJsBridge` message handler. Close it before
 * attaching another context to a WebView that shares the same WKUserContentController.
 */
@OptIn(ExperimentalForeignApi::class)
@Suppress("FunctionName")
fun JsWebViewContext(
    acquireWebView: () -> JsWebViewBinding<WKWebView>,
    releaseWebView: (JsWebViewBinding<WKWebView>) -> Unit,
): JsWebViewContext =
    JsWebViewContext(createAdapter = { creation ->
        creation.attachOnWebViewThread(acquireWebView, releaseWebView, ::AppleJsWebView)
    })
