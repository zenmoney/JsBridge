package app.zenmoney.jsbridge

import android.content.Context
import android.os.Looper
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebView
import androidx.test.core.app.ApplicationProvider
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import app.zenmoney.jsbridge.webview.JS_WEB_VIEW_BRIDGE
import app.zenmoney.jsbridge.webview.JsWebViewCreation
import app.zenmoney.jsbridge.webview.attachOwnedWebView
import app.zenmoney.jsbridge.webview.createJsWebViewRuntimeScript
import app.zenmoney.jsbridge.webview.destroyOwnedWebView
import kotlinx.coroutines.Job
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

class JsWebViewDisposalAndroidTest {
    @Test
    fun releasesAnAlreadyTerminatedBindingOnMainWithoutInstallingTheBridge() {
        val failure = IllegalStateException("Renderer terminated")
        lateinit var binding: JsWebViewBinding<WebView>
        var releases = 0
        val context =
            JsWebViewContext(
                acquireWebView = {
                    assertSame(Looper.getMainLooper(), Looper.myLooper())
                    binding = JsWebViewBinding(WebView(ApplicationProvider.getApplicationContext<Context>()))
                    binding.rendererTermination.notifyTerminated(failure)
                    binding
                },
                releaseWebView = {
                    assertSame(Looper.getMainLooper(), Looper.myLooper())
                    assertSame(binding, it)
                    it.webView.destroy()
                    releases++
                },
            )
        context.use { assertSame(failure, assertFailsWith<IllegalStateException> { it.evaluateScript("42") }) }
        assertEquals(1, releases)
    }

    @Test
    fun interruptedCreationTracksLateDisposalAndItsFailure() = assertInterruptedCreationCleanup(failAttachment = false)

    @Test
    fun interruptedCreationReportsReleaseFailureAfterAttachmentFails() = assertInterruptedCreationCleanup(failAttachment = true)

    private fun assertInterruptedCreationCleanup(failAttachment: Boolean) {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        lateinit var view: WebView
        onMain {
            view =
                object : WebView(ApplicationProvider.getApplicationContext<Context>()) {
                    override fun evaluateJavascript(
                        script: String,
                        resultCallback: ValueCallback<String>?,
                    ) {
                        entered.countDown()
                        check(resume.await(10, TimeUnit.SECONDS))
                        if (failAttachment) error("Attachment failed")
                        super.evaluateJavascript(script, resultCallback)
                    }
                }
        }
        val disposalFailure = IllegalStateException("Native disposal failed")
        val context = JsWebViewContext(acquireWebView = { JsWebViewBinding(view) }, releaseWebView = { throw disposalFailure })
        var requestFailure: Throwable? = null
        val caller = Thread { requestFailure = runCatching { context.evaluateScript("42").close() }.exceptionOrNull() }
        try {
            caller.start()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            caller.interrupt()
            caller.join(2_000)
            assertFalse(caller.isAlive)
            assertIs<InterruptedException>(requestFailure)
            val close = context.closeAsync()
            assertFalse(close.isCompleted)
            val completed = CountDownLatch(1)
            var reported: Throwable? = null
            close.invokeOnCompletion {
                reported = it
                completed.countDown()
            }
            resume.countDown()
            assertTrue(completed.await(5, TimeUnit.SECONDS))
            assertSame(disposalFailure, reported)
            assertSame(disposalFailure, requestFailure?.suppressedExceptions?.single())
        } finally {
            resume.countDown()
            context.closeAsync()
            onMain { view.destroy() }
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = 26)
    @Suppress("DEPRECATION")
    fun ownedViewHandlesRendererLossBeforeItsFirstEvaluationReturns() {
        onMain {
            val detail =
                object : RenderProcessGoneDetail() {
                    override fun didCrash() = false

                    override fun rendererPriorityAtExit() = WebView.RENDERER_PRIORITY_WAIVED
                }
            var handled = false
            var destructions = 0
            val view =
                object : WebView(ApplicationProvider.getApplicationContext<Context>()) {
                    override fun evaluateJavascript(
                        script: String,
                        resultCallback: ValueCallback<String>?,
                    ) {
                        handled = webViewClient.onRenderProcessGone(this, detail)
                    }

                    override fun destroy() {
                        destructions++
                        super.destroy()
                    }
                }
            JsWebViewCreation(1).attachOnWebViewThread({ JsWebViewBinding(view) }, ::destroyOwnedWebView, ::attachOwnedWebView).use {
                assertTrue(handled)
                assertIs<IllegalStateException>(it.rendererTermination.terminationCause)
            }
            assertEquals(1, destructions)
        }
    }

    @Test
    fun timeoutReturnsWhileMainIsBlockedAndReplacementCanReuseWebView() {
        lateinit var webView: WebView
        onMain { webView = WebView(ApplicationProvider.getApplicationContext<Context>()) }
        val binding = JsWebViewBinding(webView)
        var disposals = 0
        val context = JsWebViewContext(acquireWebView = { binding }, releaseWebView = { disposals++ })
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
                    JsWebViewContext(
                        acquireWebView = {
                            assertEquals(1, disposals)
                            binding
                        },
                        releaseWebView = {},
                    ).use { replacement ->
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
        val binding = JsWebViewBinding(webView)
        var disposed = false
        val context = JsWebViewContext(acquireWebView = { binding }, releaseWebView = { disposed = true })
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
        val binding = JsWebViewBinding(webView)
        var disposed = false
        val context =
            JsWebViewContext(acquireWebView = { binding }, releaseWebView = {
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
        val binding = JsWebViewBinding(webView)
        val context = JsWebViewContext(acquireWebView = { binding }, releaseWebView = {})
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

            JsWebViewContext(acquireWebView = { binding }, releaseWebView = {}).use { replacement ->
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
