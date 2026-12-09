package app.zenmoney.jsbridge.webview

import app.zenmoney.jsbridge.JsEngineContext
import app.zenmoney.jsbridge.JsFunction
import app.zenmoney.jsbridge.JsObject
import app.zenmoney.jsbridge.JsUndefined
import app.zenmoney.jsbridge.JsWebViewContext
import app.zenmoney.jsbridge.JsWebViewRendererTerminationSignal
import app.zenmoney.jsbridge.eval
import app.zenmoney.jsbridge.jsScoped
import app.zenmoney.jsbridge.string
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.completeWith
import kotlin.time.TimeSource

internal val jsWebViewRuntimeScript: String by lazy { "$jsWebViewRuntimeInstaller(null);" }

internal fun testJsWebViewContext(
    timeSource: TimeSource = TimeSource.Monotonic,
    createWebView: () -> JsWebView,
): JsWebViewContext = JsWebViewContext(createAdapter = { creation -> creation.create(createWebView) }, timeSource = timeSource)

internal abstract class TestJsWebView : JsWebView {
    override val rendererTermination = JsWebViewRendererTerminationSignal()
    override var onMessage: (String) -> Unit = {}

    override fun initializeRuntime(
        onEvaluationEvent: (JsWebViewEvaluationEvent) -> Unit,
        onFailure: (Throwable) -> Unit,
    ) {
        evaluateJavaScript(jsWebViewRuntimeScript)
        onEvaluationEvent(JsWebViewEvaluationEvent.NATIVE_EVALUATION_SUCCEEDED)
    }

    override fun evaluateJavaScript(
        script: String,
        onEvaluationEvent: (JsWebViewEvaluationEvent) -> Unit,
        onFailure: (Throwable) -> Unit,
    ) = evaluateJavaScript(script)

    override fun closeAsync(): Deferred<Unit> =
        CompletableDeferred<Unit>().apply {
            completeWith(
                runCatching {
                    try {
                        evaluateJavaScript(jsWebViewDisposeRuntimeScript)
                    } finally {
                        close()
                    }
                },
            )
        }

    override fun close() = Unit
}

internal inline fun withEngineBackedWebView(block: (JsEngineContext, JsWebView) -> Unit) {
    JsEngineContext().use { backing ->
        val webView =
            object : TestJsWebView() {
                override fun evaluateJavaScript(script: String) {
                    backing.evaluateScript(script).close()
                }
            }
        jsScoped(backing) {
            eval("globalThis.window = globalThis; globalThis.$JS_WEB_VIEW_ANDROID_INTERFACE = {}")
            val native = eval(JS_WEB_VIEW_ANDROID_INTERFACE) as JsObject
            native["postMessage"] =
                JsFunction { args ->
                    webView.onMessage(args[0].string)
                    JsUndefined()
                }
        }
        block(backing, webView)
    }
}
