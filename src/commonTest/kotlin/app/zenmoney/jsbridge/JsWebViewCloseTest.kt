package app.zenmoney.jsbridge

import app.zenmoney.jsbridge.webview.JsWebView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class JsWebViewCloseTest {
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

    private fun initializedContext(webView: JsWebView): JsWebViewContext =
        JsWebViewContext(webView).also { it.evaluateScript("42").close() }
}

private class DeferredCloseWebView : JsWebView {
    override var onMessage: (String) -> Unit = {}
    val cleanup = CompletableDeferred<Unit>()
    var requestFailure: Throwable? = null
    var closeCalls = 0
        private set

    override fun initializeRuntime() = Unit

    override fun evaluateJavaScript(script: String) {
        val requestId = checkNotNull(Regex(""",(\d+)\);$""").find(script)).groupValues[1]
        onMessage("""["r",$requestId,42]""")
    }

    override fun evaluateJavaScript(
        script: String,
        onFailure: (Throwable) -> Unit,
    ) {
        val failure = requestFailure
        if (failure == null) evaluateJavaScript(script) else onFailure(failure)
    }

    override fun disposeAndClose(): Deferred<Unit> {
        closeCalls++
        return cleanup
    }

    override fun close() = error("Use disposeAndClose")
}
