package app.zenmoney.jsbridge

import app.zenmoney.jsbridge.webview.JsWebViewBlockingRequest
import app.zenmoney.jsbridge.webview.JsWebViewEvaluationDiagnostics
import app.zenmoney.jsbridge.webview.JsWebViewRequestDiagnostics
import app.zenmoney.jsbridge.webview.assertWebViewRequestPhaseRenewal
import app.zenmoney.jsbridge.webview.assertWebViewShorterExecutionBudget
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

class JsWebViewRequestTimeoutJvmTest {
    @Test
    fun preparedScriptCanCompleteAfterThePreparationDeadline() {
        val executor = Executors.newSingleThreadScheduledExecutor()
        try {
            assertWebViewRequestPhaseRenewal { delay, action -> executor.schedule(action, delay, TimeUnit.MILLISECONDS) }
        } finally {
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun shorterExecutionBudgetInterruptsPreparationWait() {
        val executor = Executors.newSingleThreadScheduledExecutor()
        try {
            assertWebViewShorterExecutionBudget { delay, action -> executor.schedule(action, delay, TimeUnit.MILLISECONDS) }
        } finally {
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun missingExecutionReplyStillTimesOut() {
        val diagnostics = JsWebViewRequestDiagnostics(7, "eval", JsWebViewEvaluationDiagnostics(), baseTimeoutMillis = 50)
        val request = JsWebViewBlockingRequest<Int>(diagnostics)
        request.beginRequest(100)
        request.beginScriptExecution(100)
        val failure =
            assertFailsWith<JsWebViewContextTimeoutException> {
                request.await()
            }
        assertEquals("eval", failure.operation)
    }

    @Test
    fun completedFailureIsNotMistakenForAnExpiredWait() {
        val diagnostics = JsWebViewRequestDiagnostics(7, "eval", JsWebViewEvaluationDiagnostics(), baseTimeoutMillis = 50)
        val request = JsWebViewBlockingRequest<Int>(diagnostics)
        request.beginRequest(100)
        val failure = JsWebViewContextTimeoutException("eval")
        request.complete(Result.failure(failure))
        assertSame(
            failure,
            assertFailsWith<JsWebViewContextTimeoutException> {
                request.await()
            },
        )
    }
}
