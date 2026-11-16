package app.zenmoney.jsbridge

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
    fun missingExecutionReplyStillTimesOut() {
        val request = JsWebViewBlockingRequest<Int>()
        val diagnostics = JsWebViewRequestDiagnostics(7, "eval", JsWebViewEvaluationDiagnostics())
        diagnostics.beginRequest(100)
        diagnostics.beginScriptExecution(100)
        val failure =
            assertFailsWith<JsWebViewContextTimeoutException> {
                request.await("eval", diagnostics, timeoutMillis = 50)
            }
        assertEquals("eval", failure.operation)
    }

    @Test
    fun completedFailureIsNotMistakenForAnExpiredWait() {
        val request = JsWebViewBlockingRequest<Int>()
        val failure = JsWebViewContextTimeoutException("eval")
        request.complete(Result.failure(failure))
        val diagnostics = JsWebViewRequestDiagnostics(7, "eval", JsWebViewEvaluationDiagnostics())
        diagnostics.beginRequest(100)
        assertSame(
            failure,
            assertFailsWith<JsWebViewContextTimeoutException> {
                request.await("eval", diagnostics, timeoutMillis = 1_000)
            },
        )
    }
}
