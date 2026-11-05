package app.zenmoney.jsbridge

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class JsWebViewRequestFailureTest {
    @Test
    fun missingReplyClosesContextAndIgnoresLateCallbacks() {
        // [model] A submitted request with no reply invalidates its context; late callbacks cannot revive it.
        var executions = 0
        var lateReply: (() -> Unit)? = null
        var lateFailure: ((Throwable) -> Unit)? = null
        val webView =
            FailureReportingWebView { script, onFailure ->
                if (script == "prepared") {
                    executions++
                    lateReply = { onMessage("""["r",1,42]""") }
                    lateFailure = onFailure
                } else {
                    val onPreparationEvent = reportEvaluationEvent
                    onMessage("""["x",1,"prepared"]""")
                    onPreparationEvent(JsWebViewEvaluationEvent.NATIVE_EVALUATION_SUCCEEDED)
                }
            }
        JsWebViewContext(webView).use { context ->
            val failure =
                assertFailsWith<JsWebViewContextTimeoutException> {
                    context.evaluateScript("globalThis.token = 'private-test-value'; 42")
                }
            assertEquals("Timed out executing JsWebViewContext", failure.message)
            assertEquals("eval", failure.operation)
            val diagnostics = assertNotNull(failure.diagnostics)
            assertEquals(context.id, diagnostics.contextId)
            assertEquals(1, diagnostics.requestId)
            assertEquals("script-execution", diagnostics.phase)
            assertEquals("native-evaluation-requested", diagnostics.lastEvent)
            assertEquals("native-evaluation-succeeded", diagnostics.runtimeLastEvent)
            assertEquals(8, diagnostics.scriptChars)
            assertFalse(diagnostics.toString().contains("private-test-value"))
            assertFalse(failure.stackTraceToString().contains("contextId="))
            assertTrue(context.isClosed)
            assertTrue(webView.closed)
            checkNotNull(lateReply).invoke()
            checkNotNull(lateFailure).invoke(IllegalStateException("Late native failure"))
            assertFailsWith<IllegalStateException> { context.evaluateScript("43") }
            assertEquals(1, executions)
        }
    }

    @Test
    fun errorConversionTimeoutPreservesOriginalFailure() {
        // [model] Failure to report an exception to JavaScript must retain the original native exception.
        val original = IllegalArgumentException("Original callback failure")
        val webView = FailureReportingWebView { _, _ -> reportEvaluationEvent(JsWebViewEvaluationEvent.NATIVE_EVALUATION_SUCCEEDED) }
        JsWebViewContext(webView).use { context ->
            val failure = assertFailsWith<IllegalArgumentException> { context.createError(original) }
            assertSame(original, failure)
            val timeout = assertIs<JsWebViewContextTimeoutException>(failure.suppressedExceptions.single())
            assertEquals("Timed out executing JsWebViewContext", timeout.message)
            assertEquals("eval", timeout.operation)
            val diagnostics = assertNotNull(timeout.diagnostics)
            assertEquals("script-preparation", diagnostics.phase)
            assertEquals("native-evaluation-succeeded", diagnostics.lastEvent)
            assertEquals("native-evaluation-succeeded", diagnostics.runtimeLastEvent)
            assertFalse(diagnostics.toString().contains(original.message!!))
            assertTrue(context.isClosed)
            assertTrue(webView.closed)
        }
    }

    @Test
    fun closedContextPreservesOriginalFailureWithoutSubmittingScript() {
        // [model] Reporting a native failure after closure must not submit another WebView request.
        val original = IllegalArgumentException("Original callback failure")
        val context = JsWebViewContext(FailureReportingWebView { _, _ -> error("Unexpected script submission") })
        context.close()
        assertSame(original, assertFailsWith<IllegalArgumentException> { context.createError(original) })
        assertTrue(original.suppressedExceptions.isEmpty())
    }

    @Test
    fun closeFailureDoesNotReplaceRequestFailure() {
        // [model] Context teardown must not mask the request failure that caused it.
        val original = IllegalStateException("Native execution failed")
        val teardown = IllegalArgumentException("WebView disposal failed")
        val webView = FailureReportingWebView(closeFailure = teardown) { _, onFailure -> onFailure(original) }
        JsWebViewContext(webView).use { context ->
            assertSame(original, assertFailsWith<IllegalStateException> { context.evaluateScript("42") })
            assertSame(teardown, original.suppressedExceptions.single())
            assertTrue(context.isClosed)
            assertTrue(webView.closed)
        }
    }

    @Test
    fun preparedScriptFailureCompletesTheRequestWithoutWaitingForTimeout() {
        val failure = IllegalStateException("Prepared script failed natively")
        val webView =
            FailureReportingWebView { script, onFailure ->
                if (script == "prepared") {
                    onFailure(failure)
                } else {
                    val requestId = checkNotNull(Regex(""",(\d+)\);$""").find(script)).groupValues[1]
                    onMessage("""["x",$requestId,"prepared"]""")
                }
            }
        JsWebViewContext(webView).use { context ->
            assertSame(failure, assertFailsWith<IllegalStateException> { context.evaluateScript("42") })
            assertTrue(context.isClosed)
        }
    }

    @Test
    fun preparedScriptExecutesOnceAndOwnsItsNativeFailureCallback() {
        var executions = 0
        var reply: (() -> Unit)? = null
        val webView =
            FailureReportingWebView { script, onFailure ->
                if (script == "prepared") {
                    executions++
                    reply = { onMessage("""["r",1,42]""") }
                } else {
                    onMessage("""["x",1,"prepared"]""")
                    onMessage("""["x",1,"prepared"]""")
                    onFailure(IllegalStateException("Late preparation failure"))
                    checkNotNull(reply).invoke()
                    onMessage("""["x",1,"prepared"]""")
                }
            }
        JsWebViewContext(webView).use { context ->
            assertEquals(42, context.evaluateScript("42").use { it.int })
            assertEquals(1, executions)
            assertFalse(context.isClosed)
        }
    }

    @Test
    fun nativeExecutionFailureCompletesItsRequestAndClosesTheContext() {
        val failure = IllegalStateException("Native evaluation failed")
        val webView = FailureReportingWebView { _, onFailure -> onFailure(failure) }
        JsWebViewContext(webView).use { context ->
            assertSame(failure, assertFailsWith<IllegalStateException> { context.evaluateScript("42") })
            assertTrue(context.isClosed)
            assertTrue(webView.closed)
        }
    }

    @Test
    fun nativeFailureOriginClosesContextRegardlessOfExceptionType() {
        val failure = JsException("Failure reported by the native callback")
        val webView = FailureReportingWebView { _, onFailure -> onFailure(failure) }
        JsWebViewContext(webView).use { context ->
            assertSame(failure, assertFailsWith<JsException> { context.evaluateScript("42") })
            assertTrue(context.isClosed)
            assertTrue(webView.closed)
        }
    }

    @Test
    fun submissionFailurePreservesTheContextAndItsNextRequest() {
        val failure = IllegalStateException("Request could not be submitted")
        var failSubmission = true
        val webView =
            FailureReportingWebView { script, _ ->
                if (failSubmission) throw failure
                reply(script, 43)
            }
        JsWebViewContext(webView).use { context ->
            assertSame(failure, assertFailsWith<IllegalStateException> { context.evaluateScript("42") })
            assertFalse(context.isClosed)
            assertFalse(webView.closed)
            failSubmission = false
            assertEquals(43, context.evaluateScript("43").use { it.int })
        }
    }

    @Test
    fun detachedSessionClosesOnlyTheContextWhoseRequestFailed() {
        val failure = JsWebViewContextDetachedException()
        val webView = FailureReportingWebView { _, onFailure -> onFailure(failure) }
        val context = JsWebViewContext(webView)
        try {
            assertSame(failure, assertFailsWith<JsWebViewContextDetachedException> { context.evaluateScript("42") })
            assertTrue(context.isClosed)
            assertTrue(webView.closed)
        } finally {
            context.close()
        }
    }

    @Test
    fun lateNativeFailureCannotReplaceACompletedReplyOrCloseItsContext() {
        var answer = 42
        val webView =
            FailureReportingWebView { script, onFailure ->
                reply(script, answer++)
                onFailure(IllegalStateException("Late native execution failure"))
                onFailure(JsWebViewContextDetachedException())
            }
        JsWebViewContext(webView).use { context ->
            assertEquals(42, context.evaluateScript("42").use { it.int })
            assertFalse(context.isClosed)
            assertEquals(43, context.evaluateScript("43").use { it.int })
            assertFalse(webView.closed)
        }
    }
}

private class FailureReportingWebView(
    private val closeFailure: Throwable? = null,
    private val execute: FailureReportingWebView.(String, (Throwable) -> Unit) -> Unit,
) : JsWebView {
    override var onMessage: (String) -> Unit = {}
    var closed = false
        private set

    var reportEvaluationEvent: (JsWebViewEvaluationEvent) -> Unit = {}
        private set

    override fun initializeRuntime() = Unit

    override fun initializeRuntime(onEvaluationEvent: (JsWebViewEvaluationEvent) -> Unit) {
        onEvaluationEvent(JsWebViewEvaluationEvent.NATIVE_EVALUATION_SUCCEEDED)
    }

    override fun evaluateJavaScript(script: String) = Unit

    override fun evaluateJavaScript(
        script: String,
        onEvaluationEvent: (JsWebViewEvaluationEvent) -> Unit,
        onFailure: (Throwable) -> Unit,
    ) {
        reportEvaluationEvent = onEvaluationEvent
        onEvaluationEvent(JsWebViewEvaluationEvent.NATIVE_EVALUATION_REQUESTED)
        evaluateJavaScript(script, onFailure)
    }

    override fun evaluateJavaScript(
        script: String,
        onFailure: (Throwable) -> Unit,
    ) {
        execute(script, onFailure)
    }

    fun reply(
        script: String,
        value: Int,
    ) {
        val requestId = checkNotNull(requestIdRegex.find(script)).groupValues[1]
        onMessage("""["r",$requestId,$value]""")
    }

    override fun close() {
        closed = true
        closeFailure?.let { throw it }
    }

    private companion object {
        val requestIdRegex = Regex(""",(\d+)\);$""")
    }
}
