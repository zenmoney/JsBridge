package app.zenmoney.jsbridge

import app.zenmoney.jsbridge.webview.JS_WEB_VIEW_BRIDGE
import app.zenmoney.jsbridge.webview.createTestWebViewRequest
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.Job
import platform.CoreFoundation.CFRunLoopGetMain
import platform.CoreFoundation.CFRunLoopPerformBlock
import platform.CoreFoundation.CFRunLoopRunInMode
import platform.CoreFoundation.kCFRunLoopDefaultMode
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
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.TimeSource

@OptIn(ExperimentalForeignApi::class)
class JsAppleWebViewRequestFailureTest {
    @Test
    fun nestedEvaluationWakesBothCallersDuringRuntimeInstallation() {
        onMain {
            JsWebViewContext().use { context ->
                var nested: Result<Int>? = null
                CFRunLoopPerformBlock(CFRunLoopGetMain(), kCFRunLoopDefaultMode) {
                    nested = runCatching { context.evaluateScript("7 * 6").use { it.int } }
                }
                val start = TimeSource.Monotonic.markNow()
                assertEquals(43, context.evaluateScript("40 + 3").use { it.int })
                assertEquals(42, checkNotNull(nested).getOrThrow())
                assertTrue(start.elapsedNow().inWholeSeconds < 5, "The outer caller waited for the 10-second timeout")
            }
        }
    }

    @Test
    fun timeoutReturnsWhileMainIsBlockedAndReplacementCanReuseWebView() {
        onMain {
            val webView = WKWebView(CGRectMake(0.0, 0.0, 0.0, 0.0), WKWebViewConfiguration())
            val binding = JsWebViewBinding(webView)
            var disposals = 0
            val context = JsWebViewContext(acquireWebView = { binding }, releaseWebView = { disposals++ })
            val started = dispatch_semaphore_create(0)
            val completed = dispatch_semaphore_create(0)
            var failure: Throwable? = null
            try {
                context.evaluateScript("42").close()
                dispatch_async(dispatch_get_global_queue(DISPATCH_QUEUE_PRIORITY_DEFAULT.toLong(), 0u)) {
                    dispatch_semaphore_signal(started)
                    try {
                        context.evaluateScript("globalThis.__timedOutRequestRan = true").close()
                    } catch (error: Throwable) {
                        failure = error
                    } finally {
                        dispatch_semaphore_signal(completed)
                    }
                }
                check(dispatch_semaphore_wait(started, dispatch_time(DISPATCH_TIME_NOW, 5_000_000_000L)) == 0L)
                // Main cannot process either the evaluation or native cleanup while waiting here.
                val returnedWithoutMain = dispatch_semaphore_wait(completed, dispatch_time(DISPATCH_TIME_NOW, 12_000_000_000L)) == 0L
                if (!returnedWithoutMain) {
                    // Let a broken implementation finish so the regression fails without hanging the test process.
                    val drainStarted = TimeSource.Monotonic.markNow()
                    while (dispatch_semaphore_wait(completed, DISPATCH_TIME_NOW) != 0L) {
                        check(drainStarted.elapsedNow().inWholeSeconds < 5) { "Worker did not finish after Main resumed" }
                        CFRunLoopRunInMode(kCFRunLoopDefaultMode, 0.001, true)
                    }
                }
                assertTrue(returnedWithoutMain, "The timeout must reach its caller without waiting for Main")
                assertIs<JsWebViewContextTimeoutException>(failure)
                assertTrue(context.isClosed)
                assertEquals(0, disposals)
                val cleanup = context.closeAsync()
                assertFalse(cleanup.isCompleted)

                // Reuse directly on Main, before it has processed the queued cleanup task.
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
            } finally {
                context.close()
                webView.stopLoading()
            }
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
    fun throwingScopeStillReleasesTheAcquiredBindingOnce() {
        onMain {
            val webView = WKWebView(CGRectMake(0.0, 0.0, 0.0, 0.0), WKWebViewConfiguration())
            val binding = JsWebViewBinding(webView)
            var releases = 0
            val context = JsWebViewContext(acquireWebView = { binding }, releaseWebView = { releases++ })
            context.evaluateScript("42").close()
            object : JsScope(context) {
                override fun close() {
                    super.close()
                    error("Scope cleanup failed")
                }
            }

            assertEquals("Scope cleanup failed", assertFailsWith<IllegalStateException> { context.close() }.message)
            assertTrue(context.closeAsync().isCancelled)
            context.close()
            assertEquals(1, releases)
        }
    }

    @Test
    fun closeOnMainCompletesNativeCleanupBeforeReturning() {
        onMain {
            val webView = WKWebView(CGRectMake(0.0, 0.0, 0.0, 0.0), WKWebViewConfiguration())
            val binding = JsWebViewBinding(webView)
            var disposed = false
            val context = JsWebViewContext(acquireWebView = { binding }, releaseWebView = { disposed = true })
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
            val binding = JsWebViewBinding(webView)
            var disposed = false
            val context =
                JsWebViewContext(acquireWebView = { binding }, releaseWebView = {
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
            val cleanupCompleted = createTestWebViewRequest<Throwable?>("deferred native cleanup")
            context.closeAsync().invokeOnCompletion { cleanupCompleted.complete(Result.success(it)) }
            // Pump Main only after verifying that the caller returned and native cleanup is still pending.
            assertEquals(failure, cleanupCompleted.await())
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
            val nativeFailure = assertFailsWith<IllegalStateException> { webView.evaluateString("$JS_WEB_VIEW_BRIDGE.dispatch()") }
            val started = NSDate().timeIntervalSinceReferenceDate

            val failure = assertFailsWith<JsWebViewContextNativeEvaluationException> { context.evaluateScript("42") }

            assertTrue(NSDate().timeIntervalSinceReferenceDate - started < 2.0, "A native failure must not wait for the RPC timeout")
            assertEquals(assertNotNull(nativeFailure.message), failure.cause?.message)
            assertEquals("WKErrorDomain", failure.domain)
            assertEquals("eval", failure.operation)
            val diagnostics = assertNotNull(failure.diagnostics)
            assertEquals(context.id, diagnostics.contextId)
            assertEquals("script-preparation", diagnostics.phase)
            assertEquals("native-evaluation-failed", diagnostics.lastEvent)
            assertEquals(2, diagnostics.scriptChars)
            assertContains(failure.message.orEmpty(), "operation=eval phase=script-preparation")
            assertTrue(context.isClosed)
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

            val failure = assertFailsWith<JsWebViewContextDetachedException> { context.evaluateScript("42") }
            assertEquals(context.id, failure.contextId)

            assertTrue(NSDate().timeIntervalSinceReferenceDate - started < 2.0, "A lost session must not wait for the RPC timeout")
            assertTrue(context.isClosed)
        }
    }

    private fun withWebView(block: (WKWebView, JsWebViewContext) -> Unit) {
        lateinit var webView: WKWebView
        onMain {
            webView = WKWebView(CGRectMake(0.0, 0.0, 0.0, 0.0), WKWebViewConfiguration())
        }
        val binding = JsWebViewBinding(webView)
        val context = JsWebViewContext(acquireWebView = { binding }, releaseWebView = {})
        try {
            assertEquals(42, context.evaluateScript("42").use { it.int })
            block(webView, context)
        } finally {
            context.close()
            onMain { webView.stopLoading() }
        }
    }

    private fun WKWebView.evaluateString(script: String): String {
        val request = createTestWebViewRequest<String>("native failure test setup")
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
        return request.await()
    }

    private fun onMain(block: () -> Unit) {
        if (NSThread.isMainThread()) {
            block()
        } else {
            dispatch_sync(dispatch_get_main_queue()) { block() }
        }
    }
}
