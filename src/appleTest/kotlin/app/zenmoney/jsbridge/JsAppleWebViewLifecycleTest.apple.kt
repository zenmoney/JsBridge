package app.zenmoney.jsbridge

import app.zenmoney.jsbridge.webview.AppleJsWebView
import app.zenmoney.jsbridge.webview.JS_WEB_VIEW_BRIDGE
import app.zenmoney.jsbridge.webview.JS_WEB_VIEW_IOS_HANDLER
import app.zenmoney.jsbridge.webview.createTestWebViewRequest
import kotlinx.cinterop.ExperimentalForeignApi
import platform.CoreGraphics.CGRectMake
import platform.Foundation.NSThread
import platform.WebKit.WKUserContentController
import platform.WebKit.WKWebView
import platform.WebKit.WKWebViewConfiguration
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import platform.darwin.dispatch_queue_create
import platform.darwin.dispatch_sync
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

@OptIn(ExperimentalForeignApi::class)
class JsAppleWebViewLifecycleTest {
    @Test
    fun sharedControllerRejectsASecondAttachmentUntilTheFirstCloses() {
        onMainThread {
            val configuration = WKWebViewConfiguration()
            val first = JsWebViewBinding(WKWebView(CGRectMake(0.0, 0.0, 0.0, 0.0), configuration))
            val second = JsWebViewBinding(WKWebView(CGRectMake(0.0, 0.0, 0.0, 0.0), configuration))
            val releases = mutableListOf<JsWebViewBinding<WKWebView>>()

            fun attach(binding: JsWebViewBinding<WKWebView>) =
                JsWebViewContext(acquireWebView = { binding }, releaseWebView = { releases += it })

            attach(first).use { active ->
                active.evaluateScript("globalThis.value = 41").close()
                attach(second).use { rejected ->
                    val error = assertFailsWith<IllegalStateException> { rejected.evaluateScript("0").close() }
                    assertContains(error.message.orEmpty(), "WKUserContentController")
                }
                assertEquals(listOf(second), releases)
                assertEquals(42, active.evaluateScript("value + 1").use { it.int })
            }
            attach(second).use { replacement ->
                assertEquals(43, replacement.evaluateScript("43").use { it.int })
            }
            assertEquals(listOf(second, first, second), releases)
        }
    }

    @Test
    fun sharedControllerDeliversMessagesOnlyFromTheAttachedWebView() {
        onMainThread {
            val configuration = WKWebViewConfiguration()
            val owner = WKWebView(CGRectMake(0.0, 0.0, 0.0, 0.0), configuration)
            val sibling = WKWebView(CGRectMake(0.0, 0.0, 0.0, 0.0), configuration)
            AppleJsWebView(JsWebViewBinding(owner), 1, {}).use { adapter ->
                val messages = mutableListOf<String>()
                val received = createTestWebViewRequest<Unit>("message from the attached WebView")
                adapter.onMessage = { message ->
                    messages += message
                    if (message == "owner") received.complete(Result.success(Unit))
                }
                val handler = "window.webkit.messageHandlers.$JS_WEB_VIEW_IOS_HANDLER"
                sibling.evaluateString("$handler.postMessage('sibling'); 'sent'")
                owner.evaluateString("$handler.postMessage('owner'); 'sent'")
                received.await()
                assertEquals(listOf("owner"), messages)
            }
        }
    }

    @Test
    fun closingExternalWebViewContextOnMainThreadPreservesEvaluationOrdering() {
        onMainThread {
            assertExternalWebViewCanBeReused()
        }
    }

    @Test
    fun closingExternalWebViewContextOnBackgroundThreadPreservesEvaluationOrdering() {
        val request = createTestWebViewRequest<Unit>("background WebView disposal test")
        val queue = dispatch_queue_create("app.zenmoney.jsbridge.lifecycle.test", null)
        dispatch_async(queue) {
            request.complete(runCatching { assertExternalWebViewCanBeReused() })
        }

        request.await()
    }

    private fun assertExternalWebViewCanBeReused() {
        lateinit var webView: WKWebView
        onMainThread {
            val configuration = WKWebViewConfiguration()
            configuration.userContentController = WKUserContentController()
            webView = WKWebView(frame = CGRectMake(0.0, 0.0, 0.0, 0.0), configuration = configuration)
        }
        val binding = JsWebViewBinding(webView)
        val context = JsWebViewContext(acquireWebView = { binding }, releaseWebView = {})
        try {
            webView.evaluateString(
                """
                globalThis.__bridgeMaps = [];
                globalThis.Map = class extends Map {
                    constructor(...args) { super(...args); __bridgeMaps.push(this); }
                };
                'ready';
                """.trimIndent(),
            )
            context
                .evaluateScript(
                    """
                    globalThis.__lifecycleEvents = [];
                    globalThis.__oldBridge = $JS_WEB_VIEW_BRIDGE;
                    __oldBridge.dispose = (() => {
                        const dispose = __oldBridge.dispose;
                        return function () {
                            __lifecycleEvents.push('dispose');
                            dispose.call(__oldBridge);
                        };
                    })();
                    new Uint8Array(1024 * 1024);
                    """.trimIndent(),
                ).close()
            onMainThread {
                // Deliberately submit without waiting, then close while this evaluation is queued in WebKit.
                webView.evaluateJavaScript(
                    "__lifecycleEvents.push(typeof $JS_WEB_VIEW_BRIDGE === 'object' ? 'queued-before-close' : 'already-disposed');",
                    null,
                )
            }

            context.close()

            // Native evaluateJavaScript completion provides a barrier after the queued disposal evaluation.
            assertEquals("undefined", webView.evaluateString("typeof $JS_WEB_VIEW_BRIDGE"))
            assertEquals("queued-before-close,dispose", webView.evaluateString("__lifecycleEvents.join(',')"))
            assertEquals("true", webView.evaluateString("String(__bridgeMaps.length > 0 && __bridgeMaps.every(map => map.size === 0))"))
            JsWebViewContext(acquireWebView = { binding }, releaseWebView = {}).use { replacement ->
                assertEquals(
                    42,
                    replacement.evaluateScript("globalThis.__replacementBridge = $JS_WEB_VIEW_BRIDGE; 6 * 7").use { it.int },
                )
                assertEquals(
                    "true",
                    webView.evaluateString(
                        """
                        __oldBridge.dispose();
                        __oldBridge.dispatch(['w', 'globalThis.__lateOldDispatchRan = true'], 999);
                        String($JS_WEB_VIEW_BRIDGE === __replacementBridge);
                        """.trimIndent(),
                    ),
                )
                assertEquals("undefined", replacement.evaluateScript("typeof __lateOldDispatchRan").use { it.string })
                assertEquals(43, replacement.evaluateScript("43").use { it.int })
            }
            assertEquals("undefined", webView.evaluateString("typeof $JS_WEB_VIEW_BRIDGE"))
        } finally {
            context.close()
            onMainThread { webView.stopLoading() }
        }
    }

    private fun WKWebView.evaluateString(script: String): String {
        val request = createTestWebViewRequest<String>("native WebView lifecycle inspection")
        onMainThread {
            evaluateJavaScript(script) { result, error ->
                request.complete(
                    if (error == null) {
                        Result.success(result.toString())
                    } else {
                        Result.failure(IllegalStateException(error.localizedDescription))
                    },
                )
            }
        }
        return request.await()
    }

    private fun onMainThread(block: () -> Unit) {
        if (NSThread.isMainThread()) {
            block()
        } else {
            dispatch_sync(dispatch_get_main_queue()) { block() }
        }
    }
}
