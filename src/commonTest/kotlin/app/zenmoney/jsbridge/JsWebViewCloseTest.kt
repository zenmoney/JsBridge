package app.zenmoney.jsbridge

import app.zenmoney.jsbridge.webview.JsWebView
import app.zenmoney.jsbridge.webview.JsWebViewEvaluationEvent
import app.zenmoney.jsbridge.webview.TestJsWebView
import app.zenmoney.jsbridge.webview.testJsWebViewContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class JsWebViewCloseTest {
    @Test
    fun failedAttachmentReportsReleaseFailureThroughCloseAsync() {
        val attachFailure = IllegalStateException("Attachment failed")
        val releaseFailure = IllegalStateException("Release failed")
        var releases = 0
        val context =
            JsWebViewContext(createAdapter = { creation ->
                creation.attachOnWebViewThread(
                    acquireWebView = { JsWebViewBinding(Unit) },
                    releaseWebView = {
                        releases++
                        throw releaseFailure
                    },
                    createAdapter = { _, _, _ -> throw attachFailure },
                )
            })

        assertSame(attachFailure, assertFailsWith<IllegalStateException> { context.evaluateScript("42") })
        assertSame(releaseFailure, attachFailure.suppressedExceptions.single())
        val close = context.closeAsync()
        assertTrue(close.isCompleted)
        var cleanupFailure: Throwable? = null
        close.invokeOnCompletion { cleanupFailure = it }
        assertSame(releaseFailure, cleanupFailure)
        assertEquals(1, releases)
    }

    @Test
    fun closeAsyncWaitsForNativeCleanupAfterCloseAndSurvivesWaiterCancellation() {
        val webView = DeferredCloseWebView()
        val context = initializedContext(webView)
        context.close()
        assertTrue(context.isClosed)
        context.closeAsync().cancel()
        val completion = context.closeAsync()
        assertFalse(completion.isCompleted)
        assertFalse(webView.cleanup.isCancelled)
        context.close()
        assertEquals(1, webView.closeCalls)

        webView.cleanup.complete(Unit)

        assertTrue(completion.isCompleted)
        assertFalse(completion.isCancelled)
        assertTrue(context.closeAsync().isCompleted)
    }

    @Test
    fun scopeFailureStillWaitsForNativeCleanupAndRetainsBothErrors() {
        val webView = DeferredCloseWebView()
        val context = initializedContext(webView)
        val scopeFailure = IllegalStateException("Scope cleanup failed")
        object : JsScope(context) {
            override fun close() {
                super.close()
                throw scopeFailure
            }
        }

        assertSame(scopeFailure, assertFailsWith<IllegalStateException> { context.close() })
        val completion = context.closeAsync()
        assertFalse(completion.isCompleted)
        var reported: Throwable? = null
        completion.invokeOnCompletion { reported = it }
        val releaseFailure = IllegalStateException("Native cleanup failed")
        webView.cleanup.completeExceptionally(releaseFailure)

        assertTrue(completion.isCompleted)
        assertSame(scopeFailure, reported)
        assertSame(releaseFailure, scopeFailure.suppressedExceptions.single())
        assertEquals(1, webView.closeCalls)
    }

    @Test
    fun closeAsyncReportsDeferredCleanupFailure() {
        val webView = DeferredCloseWebView()
        val context = initializedContext(webView)
        val causes = mutableListOf<Throwable?>()
        context.invokeOnClose { causes += it }
        val completion = context.closeAsync()
        val failure = IllegalStateException("Native cleanup failed")
        var reported: Throwable? = null
        completion.invokeOnCompletion { reported = it }
        assertFalse(completion.isCompleted)

        webView.cleanup.completeExceptionally(failure)

        assertTrue(completion.isCancelled)
        assertSame(failure, reported)
        var repeated: Throwable? = null
        context.closeAsync().invokeOnCompletion { repeated = it }
        assertSame(failure, repeated)
        context.invokeOnClose { causes += it }
        assertEquals(listOf<Throwable?>(null, null), causes)
    }

    @Test
    fun idleRendererTerminationRetainsDeferredCleanupFailure() =
        runTest {
            val webView = DeferredCloseWebView()
            val renderer = webView.rendererTermination
            val eventLoop = JsEventLoop(coroutineContext)
            try {
                testJsWebViewContext { webView }.use { context ->
                    context.evaluateScript("42").close()
                    context.core.eventLoop = eventLoop
                    val failure = IllegalStateException("Renderer terminated")
                    val cleanupFailure = IllegalStateException("Native cleanup failed")
                    renderer.notifyTerminated(failure)
                    assertTrue(context.isClosed)
                    testScheduler.runCurrent()
                    webView.cleanup.completeExceptionally(cleanupFailure)
                    assertSame(cleanupFailure, failure.suppressedExceptions.single())
                }
            } finally {
                eventLoop.cancel()
            }
        }

    @Test
    fun deferredCleanupFailureIsSuppressedOnTheOriginalRequestFailure() {
        val webView = DeferredCloseWebView()
        val context = initializedContext(webView)
        val requestFailure = IllegalArgumentException("Native request failed")
        val cleanupFailure = IllegalStateException("Native cleanup failed")
        val causes = mutableListOf<Throwable?>()
        context.invokeOnClose { causes += it }
        webView.requestFailure = requestFailure
        assertSame(requestFailure, assertFailsWith<IllegalArgumentException> { context.evaluateScript("43") })
        assertTrue(context.isClosed)
        assertTrue(requestFailure.suppressedExceptions.isEmpty())
        assertSame(requestFailure, causes.single())
        var reportedCleanup: Throwable? = null
        val completion = context.closeAsync()
        completion.invokeOnCompletion { reportedCleanup = it }
        assertFalse(completion.isCompleted)

        webView.cleanup.completeExceptionally(cleanupFailure)

        assertSame(cleanupFailure, requestFailure.suppressedExceptions.single())
        assertSame(cleanupFailure, reportedCleanup)
        context.invokeOnClose { causes += it }
        assertEquals(listOf<Throwable?>(requestFailure, requestFailure), causes)
    }

    @Test
    fun successfulDeferredCleanupDoesNotReportTheCloseCauseAsCleanupFailure() {
        val webView = DeferredCloseWebView()
        val context = initializedContext(webView)
        val requestFailure = IllegalArgumentException("Native request failed")
        webView.requestFailure = requestFailure
        assertSame(requestFailure, assertFailsWith<IllegalArgumentException> { context.evaluateScript("43") })
        val completion = context.closeAsync()
        var cleanupNotified = false
        var cleanupFailure: Throwable? = requestFailure
        completion.invokeOnCompletion {
            cleanupNotified = true
            cleanupFailure = it
        }
        assertFalse(completion.isCompleted)

        webView.cleanup.complete(Unit)

        assertTrue(cleanupNotified)
        assertNull(cleanupFailure)
        assertFalse(completion.isCancelled)
    }

    @Test
    fun handlerFailureDoesNotCompleteCloseBeforeNativeCleanup() {
        val webView = DeferredCloseWebView()
        val context = initializedContext(webView)
        val handlerFailure = IllegalArgumentException("Close notification failed")
        val cleanupFailure = IllegalStateException("Native cleanup failed")
        context.invokeOnClose { throw handlerFailure }
        assertSame(handlerFailure, assertFailsWith<IllegalArgumentException> { context.close() })
        val completion = context.closeAsync()
        assertFalse(completion.isCompleted)
        var reported: Throwable? = null
        completion.invokeOnCompletion { reported = it }

        webView.cleanup.completeExceptionally(cleanupFailure)

        assertSame(handlerFailure, reported)
        assertSame(cleanupFailure, handlerFailure.suppressedExceptions.single())
    }

    @Test
    fun closingBeforeDispatchedCreationStartsSkipsTheFactory() {
        lateinit var context: JsWebViewContext
        var created = false
        context =
            JsWebViewContext(createAdapter = { creation ->
                assertTrue(context.closeAsync().isCompleted)
                creation.create {
                    created = true
                    DeferredCloseWebView()
                }
            })

        assertFailsWith<IllegalStateException> { context.evaluateScript("42") }
        assertFalse(created)
    }

    @Test
    fun closingDuringCreationWaitsForTheReturnedWebViewToClose() {
        val webView = DeferredCloseWebView()
        lateinit var context: JsWebViewContext
        lateinit var completion: Job
        context =
            testJsWebViewContext {
                completion = context.closeAsync()
                webView
            }

        assertFailsWith<IllegalStateException> { context.evaluateScript("42") }
        assertEquals(1, webView.closeCalls)
        assertFalse(completion.isCompleted)
        webView.cleanup.complete(Unit)
        assertTrue(completion.isCompleted)
        assertFalse(completion.isCancelled)
    }

    @Test
    fun closingDuringCreationCompletesWhenTheFactoryThrows() {
        lateinit var context: JsWebViewContext
        lateinit var completion: Job
        var closeWasPending = false
        context =
            testJsWebViewContext {
                completion = context.closeAsync()
                closeWasPending = !completion.isCompleted
                error("Cannot create WebView")
            }

        assertFailsWith<IllegalStateException> { context.evaluateScript("42") }
        assertTrue(closeWasPending)
        assertTrue(completion.isCompleted)
        assertFalse(completion.isCancelled)
    }

    private fun initializedContext(webView: JsWebView): JsWebViewContext =
        testJsWebViewContext { webView }.also { it.evaluateScript("42").close() }
}

private class DeferredCloseWebView : TestJsWebView() {
    val cleanup = CompletableDeferred<Unit>()
    var requestFailure: Throwable? = null
    var closeCalls = 0
        private set

    override fun initializeRuntime(
        onEvaluationEvent: (JsWebViewEvaluationEvent) -> Unit,
        onFailure: (Throwable) -> Unit,
    ) = onEvaluationEvent(JsWebViewEvaluationEvent.NATIVE_EVALUATION_SUCCEEDED)

    override fun evaluateJavaScript(script: String) {
        val requestId = checkNotNull(Regex(""",(\d+)\);$""").find(script)).groupValues[1]
        onMessage("""["r",$requestId,42]""")
    }

    override fun evaluateJavaScript(
        script: String,
        onEvaluationEvent: (JsWebViewEvaluationEvent) -> Unit,
        onFailure: (Throwable) -> Unit,
    ) {
        val failure = requestFailure
        if (failure == null) evaluateJavaScript(script) else onFailure(failure)
    }

    override fun closeAsync(): Deferred<Unit> {
        closeCalls++
        return cleanup
    }

    override fun close() = error("Use closeAsync")
}
