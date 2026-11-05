package app.zenmoney.jsbridge

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.Job
import platform.CoreGraphics.CGRectMake
import platform.Foundation.NSDate
import platform.Foundation.NSThread
import platform.WebKit.WKWebView
import platform.WebKit.WKWebViewConfiguration
import platform.darwin.DISPATCH_QUEUE_PRIORITY_DEFAULT
import platform.darwin.DISPATCH_TIME_NOW
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_global_queue
import platform.darwin.dispatch_get_main_queue
import platform.darwin.dispatch_semaphore_create
import platform.darwin.dispatch_semaphore_signal
import platform.darwin.dispatch_semaphore_wait
import platform.darwin.dispatch_sync
import platform.darwin.dispatch_time
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalForeignApi::class)
class JsAppleWebViewRequestFailureTest {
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
        onMain {
            val webView = WKWebView(CGRectMake(0.0, 0.0, 0.0, 0.0), WKWebViewConfiguration())
            var disposed = false
            val context = JsWebViewContext(webView, disposeWebView = { disposed = true })
            context.evaluateScript("42").close()
            context.close()
            assertTrue(disposed)
            assertTrue(context.closeAsync().isCompleted)
            webView.stopLoading()
        }
    }

    private fun assertDeferredClose(
        failure: Throwable? = null,
        close: (JsWebViewContext) -> Job,
    ) {
        onMain {
            val webView = WKWebView(CGRectMake(0.0, 0.0, 0.0, 0.0), WKWebViewConfiguration())
            var disposed = false
            val context =
                JsWebViewContext(webView, disposeWebView = {
                    disposed = true
                    failure?.let { throw it }
                })
            context.evaluateScript("42").close()
            val returned = dispatch_semaphore_create(0)
            var completion: Job? = null
            var closeFailure: Throwable? = null
            dispatch_async(dispatch_get_global_queue(DISPATCH_QUEUE_PRIORITY_DEFAULT.toLong(), 0u)) {
                try {
                    completion = close(context)
                } catch (error: Throwable) {
                    closeFailure = error
                } finally {
                    dispatch_semaphore_signal(returned)
                }
            }
            val returnedWithoutMain = dispatch_semaphore_wait(returned, dispatch_time(DISPATCH_TIME_NOW, 2_000_000_000L)) == 0L
            if (returnedWithoutMain) {
                assertEquals(null, closeFailure)
                assertTrue(context.isClosed)
                assertFalse(disposed)
                assertFalse(checkNotNull(completion).isCompleted)
            }
            val cleanupCompleted = JsWebViewBlockingRequest<Throwable?>()
            context.closeAsync().invokeOnCompletion { cleanupCompleted.complete(Result.success(it)) }
            // Pump Main only after verifying that the caller returned and native cleanup is still pending.
            assertEquals(failure, cleanupCompleted.await("deferred native cleanup"))
            assertTrue(disposed)
            assertTrue(returnedWithoutMain, "Closing must not wait for a blocked Main queue")
            assertTrue(checkNotNull(completion).isCompleted)
            webView.stopLoading()
        }
    }

    @Test
    fun missingPageBridgeRejectsTheRequestImmediately() {
        assertLostSession("delete $JS_WEB_VIEW_BRIDGE")
    }

    @Test
    fun replacementSessionRejectsTheOldRequestImmediately() {
        assertLostSession("$JS_WEB_VIEW_BRIDGE.sessionId = -1")
    }

    @Test
    fun nativeEvaluationExceptionRejectsTheRequestImmediatelyAndDisposesUncertainRefcounts() {
        withWebView { webView, context ->
            // Queue a release whose prefix cannot execute after dispatch starts throwing.
            context.evaluateScript("({ retained: true })").close()
            webView.evaluateString("$JS_WEB_VIEW_BRIDGE.dispatch = () => { throw new Error('native failure'); }; 'ready'")
            val started = NSDate().timeIntervalSinceReferenceDate

            val failure = assertFailsWith<IllegalStateException> { context.evaluateScript("42") }

            assertTrue(NSDate().timeIntervalSinceReferenceDate - started < 2.0, "A native failure must not wait for the RPC timeout")
            assertFalse(failure is JsWebViewContextDetachedException)
            assertTrue(context.isClosed)
            assertTrue(failure.message.orEmpty().isNotEmpty())
            assertEquals("undefined", webView.evaluateString("typeof $JS_WEB_VIEW_BRIDGE"))
        }
    }

    @Test
    fun ordinaryJavaScriptExceptionPreservesTheContextAndItsNextEvaluation() {
        withWebView { _, context ->
            val failure = assertFailsWith<JsException> { context.evaluateScript("throw new Error('ordinary page failure')") }

            assertTrue(failure.message.orEmpty().contains("ordinary page failure"))
            assertFalse(context.isClosed)
            assertEquals(43, context.evaluateScript("43").use { it.int })
        }
    }

    private fun assertLostSession(invalidate: String) {
        withWebView { webView, context ->
            webView.evaluateString("$invalidate; 'ready'")
            val started = NSDate().timeIntervalSinceReferenceDate

            assertFailsWith<JsWebViewContextDetachedException> { context.evaluateScript("42") }

            assertTrue(NSDate().timeIntervalSinceReferenceDate - started < 2.0, "A lost session must not wait for the RPC timeout")
            assertTrue(context.isClosed)
        }
    }

    private fun withWebView(block: (WKWebView, JsWebViewContext) -> Unit) {
        lateinit var webView: WKWebView
        onMain {
            webView = WKWebView(CGRectMake(0.0, 0.0, 0.0, 0.0), WKWebViewConfiguration())
        }
        val context = JsWebViewContext(webView, disposeWebView = {})
        try {
            assertEquals(42, context.evaluateScript("42").use { it.int })
            block(webView, context)
        } finally {
            context.close()
            onMain { webView.stopLoading() }
        }
    }

    private fun WKWebView.evaluateString(script: String): String {
        val request = JsWebViewBlockingRequest<String>()
        onMain {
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
        return request.await("native failure test setup")
    }

    private fun onMain(block: () -> Unit) {
        if (NSThread.isMainThread()) {
            block()
        } else {
            dispatch_sync(dispatch_get_main_queue()) { block() }
        }
    }
}
