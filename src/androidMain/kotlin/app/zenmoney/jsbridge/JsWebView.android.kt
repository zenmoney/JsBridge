package app.zenmoney.jsbridge

import android.content.Context
import android.webkit.WebView
import app.zenmoney.jsbridge.webview.createJsWebView
import app.zenmoney.jsbridge.webview.setDefaultWebViewContext

fun JsWebViewContext.Companion.setDefaultAndroidContext(context: Context) = setDefaultWebViewContext(context)

@Suppress("FunctionName")
fun JsWebViewContext(context: Context): JsWebViewContext {
    val applicationContext = context.applicationContext
    return JsWebViewContext { contextId ->
        createJsWebView(applicationContext, contextId)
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
        createWebView = { contextId ->
            createJsWebView(webView, contextId, disposeWebView)
        },
    )
