package app.zenmoney.jsbridge

import app.zenmoney.jsbridge.webview.AbstractJsWebView
import app.zenmoney.jsbridge.webview.JS_WEB_VIEW_ANDROID_INTERFACE
import app.zenmoney.jsbridge.webview.JS_WEB_VIEW_BRIDGE
import app.zenmoney.jsbridge.webview.jsWebViewRuntimeScript
import app.zenmoney.jsbridge.webview.testJsWebViewContext
import app.zenmoney.jsbridge.webview.withEngineBackedWebView
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

class JsWebViewLifecycleTest {
    @Test
    fun accessorsReleaseTemporaryWrappers() =
        withEngineBackedWebView { _, webView ->
            testJsWebViewContext { webView }.use { context ->
                jsScoped(context) {
                    val array = eval("[1, 2, 3]") as JsArray
                    val bytes = eval("new Uint8Array(4)") as JsUint8Array
                    val boolean = eval("new Boolean(false)") as JsBoolean
                    val number = eval("new Number(42)") as JsNumber
                    val string = eval("new String('hello')") as JsString
                    val date = eval("new Date(1234)") as JsDate
                    val baseline = ownedCount(context)
                    repeat(100) {
                        assertEquals(3, array.size)
                        assertEquals(4, bytes.size)
                        assertEquals(false, boolean.toBoolean())
                        assertEquals(42, number.toNumber().toInt())
                        assertEquals("hello", string.toString())
                        assertEquals(1234L, date.toMillis())
                    }
                    assertEquals(baseline, ownedCount(context))
                }
            }
        }

    @Test
    fun closingContextClearsRuntimeHandlesAndAllowsWebViewReuse() =
        withEngineBackedWebView { backing, webView ->
            jsScoped(backing) {
                eval(
                    """
                    globalThis.__maps = [];
                    globalThis.Map = class extends Map {
                        constructor(...args) { super(...args); __maps.push(this); }
                    };
                    """.trimIndent(),
                )
            }
            val context = testJsWebViewContext { webView }
            context.evaluateScript("new Uint8Array(1024 * 1024)").close()
            backing.evaluateScript("globalThis.__oldBridge = $JS_WEB_VIEW_BRIDGE").close()
            context.close()
            jsScoped(backing) {
                assertTrue(eval("__maps.length > 0 && __maps.every(map => map.size === 0)").boolean)
                assertEquals("undefined", eval("typeof $JS_WEB_VIEW_BRIDGE").string)
            }
            testJsWebViewContext { webView }.use { replacement ->
                assertEquals(42, replacement.evaluateScript("6 * 7").use { it.int })
                backing.evaluateScript("__oldBridge.dispose(); __oldBridge.dispatch(['w', 'throw 1'], 999)").close()
                assertEquals(43, replacement.evaluateScript("43").use { it.int })
            }
        }

    @Test
    fun disposingRuntimeRejectsPendingAndFutureCallbacks() =
        runTest {
            JsEngineContext().use { context ->
                val eventLoop = JsEventLoop(coroutineContext).apply { attachTo(context) }
                try {
                    jsScoped(context) {
                        eval(
                            """
                            globalThis.window = globalThis;
                            globalThis.messages = [];
                            globalThis.$JS_WEB_VIEW_ANDROID_INTERFACE = {
                                postMessage(message) { messages.push(JSON.parse(message)); }
                            };
                            """.trimIndent(),
                        )
                        eval(jsWebViewRuntimeScript)
                        val result =
                            eval(
                                """
                                (() => {
                                    const bridge = $JS_WEB_VIEW_BRIDGE;
                                    bridge.dispatch(["f", 1], 1);
                                    bridge.dispatch(["s", 0, "__callback", messages.pop()[2]], 2);
                                    const pending = __callback({}).catch(error => error.message);
                                    bridge.dispose();
                                    const messageCount = messages.length;
                                    let late;
                                    try {
                                        __callback({});
                                        throw new Error("Closed callback must throw");
                                    } catch (error) {
                                        late = error.message;
                                    }
                                    bridge.dispatch(["w", "throw 1"], 3);
                                    if (messages.length !== messageCount) throw new Error("Closed runtime posted a message");
                                    return Promise.all([pending, late]).then(values => values.join(";"));
                                })()
                                """.trimIndent(),
                            )
                        assertEquals("JsContext is closed;JsContext is closed", result.await().string)
                    }
                    eventLoop.runAndComplete()
                } finally {
                    eventLoop.cancel()
                }
            }
        }

    @Test
    fun disposalFailureStillClosesWebView() {
        val webView = ThrowingWebView()
        repeat(2) {
            assertSame(webView.failure, assertFailsWith<IllegalStateException> { webView.close() })
        }
        assertEquals(1, webView.closeCalls)
    }

    @Test
    fun queuedNativeSubmissionExceptionReachesItsRequest() {
        lateinit var runOnMain: () -> Unit
        val webView = ThrowingWebView { runOnMain = it }
        var reported: Throwable? = null
        webView.evaluateJavaScript("42", {}) { reported = it }
        runOnMain()
        assertSame(webView.failure, reported)
    }

    @Test
    fun rendererTerminationSuppressesQueuedScriptsAndDisposalEvaluation() {
        val renderer = JsWebViewRendererTerminationSignal()
        val queue = mutableListOf<() -> Unit>()
        val webView = ThrowingWebView(renderer) { queue += it }
        webView.evaluateJavaScript("42")
        renderer.notifyTerminated(IllegalStateException("Renderer terminated"))
        queue.removeAt(0).invoke()
        val closed = webView.closeAsync()
        queue.single().invoke()
        closed.getCompleted()
        assertEquals(1, webView.closeCalls)
    }

    private class ThrowingWebView(
        renderer: JsWebViewRendererTerminationSignal = JsWebViewRendererTerminationSignal(),
        private val dispatch: (() -> Unit) -> Unit = { it() },
    ) : AbstractJsWebView<Unit>(1, JsWebViewBinding(Unit, renderer), {}) {
        val failure = IllegalStateException("Cannot submit evaluation")
        var closeCalls = 0
            private set
        override var onMessage: (String) -> Unit = {}

        override fun runOnWebViewThread(block: () -> Unit) = dispatch(block)

        override fun evaluateOnWebViewThread(
            script: String,
            onComplete: ((Boolean?, Throwable?) -> Unit)?,
        ): Unit = throw failure

        override fun closeOnWebViewThread() {
            closeCalls++
        }
    }

    private fun ownedCount(context: JsContext): Int = context.createNumber(0).use { it.core.indexInScope }
}
