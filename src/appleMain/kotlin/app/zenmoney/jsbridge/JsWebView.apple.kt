package app.zenmoney.jsbridge

import app.zenmoney.jsbridge.webview.AppleJsWebView
import app.zenmoney.jsbridge.webview.createJsWebView
import kotlinx.cinterop.ExperimentalForeignApi
import platform.WebKit.WKWebView
import platform.WebKit.WKWebViewConfiguration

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
        createJsWebView(contextId, configuration)
    }
