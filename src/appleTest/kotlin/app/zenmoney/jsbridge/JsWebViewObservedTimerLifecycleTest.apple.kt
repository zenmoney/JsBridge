package app.zenmoney.jsbridge

import app.zenmoney.jsbridge.JsEventLoopPolicy.ExistingApiAction.KEEP
import app.zenmoney.jsbridge.JsEventLoopPolicy.ExistingApiAction.OBSERVE
import app.zenmoney.jsbridge.JsEventLoopPolicy.MissingApiAction.SKIP
import app.zenmoney.jsbridge.webview.JS_WEB_VIEW_BRIDGE
import app.zenmoney.jsbridge.webview.createTestWebViewRequest
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import platform.CoreGraphics.CGRectMake
import platform.Foundation.NSThread
import platform.WebKit.WKWebView
import platform.WebKit.WKWebViewConfiguration
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import platform.darwin.dispatch_queue_create
import platform.darwin.dispatch_sync
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalForeignApi::class)
class JsWebViewObservedTimerLifecycleTest {
    @Test
    fun closingObserverContextRestoresBrowserTimersAndPreservesCallbacksAcrossReuse() =
        runBrowserTimerTest {
            lateinit var webView: WKWebView
            onMainThread {
                webView = WKWebView(CGRectMake(0.0, 0.0, 0.0, 0.0), WKWebViewConfiguration())
            }
            val binding = JsWebViewBinding(webView)
            val context = JsWebViewContext(acquireWebView = { binding }, releaseWebView = {})
            val eventLoop = JsEventLoop(coroutineContext)
            try {
                context
                    .evaluateScript(
                        """
                        globalThis.originalBrowserTimers = [setTimeout, clearTimeout, setInterval, clearInterval];
                        """.trimIndent(),
                    ).close()
                eventLoop.attachTo(
                    context,
                    policies =
                        JsEventLoopPolicies(
                            timers = JsEventLoopPolicy(OBSERVE, SKIP),
                            immediate = JsEventLoopPolicy(KEEP, SKIP),
                            nextTick = JsEventLoopPolicy(KEEP, SKIP),
                        ),
                )
                context
                    .evaluateScript(
                        """
                        globalThis.oldTimerCanFinish = false;
                        globalThis.oldTimerFinished = false;
                        globalThis.oldTimerDone = new Promise(resolve => {
                            globalThis.oldTimer = setInterval(() => {
                                if (!oldTimerCanFinish) return;
                                clearInterval(oldTimer);
                                oldTimerFinished = true;
                                resolve('survived');
                            }, 10);
                        });
                        """.trimIndent(),
                    ).close()
                val running = async(start = CoroutineStart.UNDISPATCHED) { eventLoop.run() }
                assertFalse(running.isCompleted)

                context.close()

                // Native evaluation is a barrier after runtime disposal, when context RPCs are unavailable.
                assertEquals("undefined", webView.evaluateString("typeof $JS_WEB_VIEW_BRIDGE"))
                assertEquals(
                    "true",
                    webView.evaluateString(
                        "String([setTimeout, clearTimeout, setInterval, clearInterval].every((fn, i) => fn === originalBrowserTimers[i]))",
                    ),
                )
                running.awaitBrowserResult()

                JsWebViewContext(acquireWebView = { binding }, releaseWebView = {}).use { replacement ->
                    eventLoop.attachTo(
                        replacement,
                        policies =
                            JsEventLoopPolicies(
                                timers = JsEventLoopPolicy(OBSERVE, SKIP),
                                immediate = JsEventLoopPolicy(KEEP, SKIP),
                                nextTick = JsEventLoopPolicy(KEEP, SKIP),
                            ),
                    )
                    replacement
                        .evaluateScript(
                            """
                            globalThis.newTimerFinished = false;
                            oldTimerCanFinish = true;
                            setTimeout(() => { newTimerFinished = true; }, 20);
                            """.trimIndent(),
                        ).close()
                    val oldTimer =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            jsScoped(replacement) { eval("oldTimerDone").await().string }
                        }

                    async(start = CoroutineStart.UNDISPATCHED) { eventLoop.runAndComplete() }.awaitBrowserResult()

                    assertEquals("survived", oldTimer.awaitBrowserResult())
                    assertTrue(replacement.evaluateScript("oldTimerFinished && newTimerFinished").use { it.boolean })
                }
            } finally {
                eventLoop.cancel()
                context.close()
                webView.evaluateString("clearInterval(globalThis.oldTimer); 'cleared'")
                onMainThread { webView.stopLoading() }
            }
        }

    private fun runBrowserTimerTest(block: suspend CoroutineScope.() -> Unit) {
        val request = createTestWebViewRequest<Unit>("browser timer lifecycle test with active main run loop")
        val queue = dispatch_queue_create("app.zenmoney.jsbridge.browser.timer.lifecycle.test", null)
        dispatch_async(queue) {
            request.complete(runCatching { runTest { withContext(Dispatchers.Default.limitedParallelism(1), block) } })
        }
        request.await()
    }

    private suspend fun <T> Deferred<T>.awaitBrowserResult(): T =
        withContext(Dispatchers.Default) {
            withTimeout(5_000) { await() }
        }

    private fun WKWebView.evaluateString(script: String): String {
        val request = createTestWebViewRequest<String>("native WebView timer lifecycle inspection")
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
