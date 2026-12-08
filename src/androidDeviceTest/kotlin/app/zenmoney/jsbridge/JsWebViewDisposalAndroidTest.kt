package app.zenmoney.jsbridge

import android.content.Context
import android.webkit.WebView
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import app.zenmoney.jsbridge.webview.JS_WEB_VIEW_BRIDGE
import app.zenmoney.jsbridge.webview.createJsWebViewRuntimeScript
import kotlinx.coroutines.Job
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class JsWebViewDisposalAndroidTest {
    @Test
    fun timeoutReturnsWhileMainIsBlockedAndReplacementCanReuseWebView() {
        lateinit var webView: WebView
        onMain { webView = WebView(ApplicationProvider.getApplicationContext<Context>()) }
        var disposals = 0
        val context = JsWebViewContext(webView, disposeWebView = { disposals++ })
        val completed = CountDownLatch(1)
        var failure: Throwable? = null
        var returnedWithoutMain = false
        try {
            context.evaluateScript("42").close()
            onMain {
                Thread {
                    try {
                        context.evaluateScript("globalThis.__timedOutRequestRan = true").close()
                    } catch (error: Throwable) {
                        failure = error
                    } finally {
                        completed.countDown()
                    }
                }.start()
                returnedWithoutMain = completed.await(12, TimeUnit.SECONDS)
                if (returnedWithoutMain) {
                    assertIs<JsWebViewContextTimeoutException>(failure)
                    assertTrue(context.isClosed)
                    assertEquals(0, disposals)
                    val cleanup = context.closeAsync()
                    assertFalse(cleanup.isCompleted)
                    // Reuse before Main processes the old adapter's queued cleanup.
                    JsWebViewContext(webView, disposeWebView = {}).use { replacement ->
                        assertEquals("undefined", replacement.evaluateScript("typeof __timedOutRequestRan").use { it.string })
                        assertEquals(1, disposals)
                        assertTrue(cleanup.isCompleted)
                        assertEquals(43, replacement.evaluateScript("43").use { it.int })
                    }
                }
            }
            // Let a broken implementation finish before failing, rather than leaving a blocked worker.
            check(completed.await(5, TimeUnit.SECONDS))
            assertTrue(returnedWithoutMain, "The timeout must reach its caller without waiting for Main")
        } finally {
            context.close()
            onMain { webView.destroy() }
        }
    }

    @Test
    fun closeDoesNotWaitForMainAndCloseAsyncTracksNativeCleanup() =
        assertDeferredClose { context ->
            context.close()
            context.closeAsync()
        }

    @Test
    fun closeAsyncDoesNotWaitForMainAndReportsNativeCleanupFailure() =
        assertDeferredClose(IllegalArgumentException("Native disposal failed")) { it.closeAsync() }

    @Test
    fun closeOnMainCompletesNativeCleanupBeforeReturning() {
        lateinit var webView: WebView
        onMain { webView = WebView(ApplicationProvider.getApplicationContext<Context>()) }
        var disposed = false
        val context = JsWebViewContext(webView, disposeWebView = { disposed = true })
        try {
            context.evaluateScript("42").close()
            onMain {
                context.close()
                assertTrue(disposed)
                assertTrue(context.closeAsync().isCompleted)
            }
        } finally {
            context.close()
            onMain { webView.destroy() }
        }
    }

    private fun assertDeferredClose(
        failure: Throwable? = null,
        close: (JsWebViewContext) -> Job,
    ) {
        lateinit var webView: WebView
        onMain { webView = WebView(ApplicationProvider.getApplicationContext<Context>()) }
        var disposed = false
        val context =
            JsWebViewContext(webView, disposeWebView = {
                disposed = true
                failure?.let { throw it }
            })
        val returned = CountDownLatch(1)
        val cleanupCompleted = CountDownLatch(1)
        var returnedWithoutMain = false
        var completion: Job? = null
        var closeFailure: Throwable? = null
        var reportedFailure: Throwable? = null
        try {
            context.evaluateScript("42").close()
            onMain {
                Thread {
                    try {
                        completion = close(context)
                    } catch (error: Throwable) {
                        closeFailure = error
                    } finally {
                        returned.countDown()
                    }
                }.start()
                returnedWithoutMain = returned.await(2, TimeUnit.SECONDS)
                if (returnedWithoutMain) {
                    assertEquals(null, closeFailure)
                    assertTrue(context.isClosed)
                    assertFalse(disposed)
                    assertFalse(checkNotNull(completion).isCompleted)
                }
                context.closeAsync().invokeOnCompletion {
                    reportedFailure = it
                    cleanupCompleted.countDown()
                }
            }
            check(cleanupCompleted.await(5, TimeUnit.SECONDS))
            assertTrue(disposed)
            assertEquals(failure, reportedFailure)
            assertTrue(returnedWithoutMain, "Closing must not wait for a blocked Main queue")
            assertTrue(checkNotNull(completion).isCompleted)
        } finally {
            context.close()
            onMain { webView.destroy() }
        }
    }

    @Test
    fun closingContextDisposesRuntimeAndKeepsExternalWebViewReusable() {
        lateinit var webView: WebView
        onMain {
            webView = WebView(ApplicationProvider.getApplicationContext<Context>())
            webView.settings.javaScriptEnabled = true
        }
        val context = JsWebViewContext(webView, disposeWebView = {})
        try {
            // Let the adapter install its JavascriptInterface before the first document execution.
            // This scalar result leaves no retained handles when replacing the runtime below.
            context.evaluateScript("0").close()
            // Reinstall the same session with test-only access to its retained maps.
            val runtime =
                createJsWebViewRuntimeScript(context.id).replace(
                    "const unpublishedHandles = new Set();",
                    "const unpublishedHandles = new Set(); " +
                        "globalThis.__retainedBridgeState = { objectByHandle, refCountByHandle, pendingJsCallbacks };",
                )
            evaluate(webView, "$JS_WEB_VIEW_BRIDGE.dispose(); $runtime")
            val retained =
                context.evaluateScript(
                    "globalThis.__previousBridge = $JS_WEB_VIEW_BRIDGE; ({payload: new Array(1024).fill(1)})",
                )
            assertEquals("true", evaluate(webView, "__retainedBridgeState.objectByHandle.size > 1"))
            assertEquals("true", evaluate(webView, "__retainedBridgeState.refCountByHandle.size > 0"))

            context.close()

            assertTrue(retained.isClosed)
            assertEquals("true", evaluate(webView, "typeof $JS_WEB_VIEW_BRIDGE === 'undefined'"))
            assertEquals(
                "[0,0,0]",
                evaluate(
                    webView,
                    "[__retainedBridgeState.objectByHandle.size, " +
                        "__retainedBridgeState.refCountByHandle.size, __retainedBridgeState.pendingJsCallbacks.size]",
                ),
            )
            assertEquals("42", evaluate(webView, "6 * 7"))

            JsWebViewContext(webView, disposeWebView = {}).use { replacement ->
                assertEquals(replacement.id, replacement.evaluateScript("$JS_WEB_VIEW_BRIDGE.sessionId").use { it.int })
                context.close()
                assertEquals(
                    replacement.id,
                    replacement.evaluateScript("__previousBridge.dispose(); $JS_WEB_VIEW_BRIDGE.sessionId").use { it.int },
                )
                assertEquals(42, replacement.evaluateScript("40 + 2").use { it.int })
            }
            assertEquals("true", evaluate(webView, "typeof $JS_WEB_VIEW_BRIDGE === 'undefined'"))
        } finally {
            context.close()
            onMain { webView.destroy() }
        }
    }

    private fun evaluate(
        webView: WebView,
        script: String,
    ): String {
        val completed = CountDownLatch(1)
        var result: String? = null
        onMain {
            webView.evaluateJavascript(script) {
                result = it
                completed.countDown()
            }
        }
        check(completed.await(10, TimeUnit.SECONDS)) { "Timed out evaluating WebView disposal probe" }
        return checkNotNull(result)
    }

    private fun onMain(block: () -> Unit) {
        InstrumentationRegistry.getInstrumentation().runOnMainSync(block)
    }
}
