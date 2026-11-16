package app.zenmoney.jsbridge

import kotlinx.coroutines.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame

class JsWebViewBlockingRequestTest {
    @Test
    fun completedNullableResultIsAvailableWithNoTimeRemaining() {
        val request = JsWebViewBlockingRequest<Int?>()
        request.complete(Result.success(null))

        assertNull(request.await("get", timeoutMillis = 0))
    }

    @Test
    fun completedFailureIsPreservedWithNoTimeRemaining() {
        val request = JsWebViewBlockingRequest<Int>()
        val failure = JsWebViewContextTimeoutException("eval")
        request.complete(Result.failure(failure))

        assertSame(failure, assertFailsWith<JsWebViewContextTimeoutException> { request.await("eval", timeoutMillis = 0) })
    }

    @Test
    fun cancellationResultIsNotMistakenForAnExpiredWait() {
        val request = JsWebViewBlockingRequest<Int>()
        val failure = CancellationException("Operation cancelled")
        request.complete(Result.failure(failure))

        assertSame(failure, assertFailsWith<CancellationException> { request.await("call", timeoutMillis = 50) })
    }

    @Test
    fun absentReplyStillTimesOut() {
        val request = JsWebViewBlockingRequest<Int>()

        val failure = assertFailsWith<JsWebViewContextTimeoutException> { request.await("get", timeoutMillis = 20) }

        assertEquals("get", failure.operation)
    }
}

internal fun assertWebViewRequestPhaseRenewal(schedule: (Long, () -> Unit) -> Unit) {
    val request = JsWebViewBlockingRequest<Int>()
    val diagnostics = JsWebViewRequestDiagnostics(7, "eval", JsWebViewEvaluationDiagnostics())
    diagnostics.beginRequest(2_000_000)
    schedule(600) {
        try {
            diagnostics.beginScriptExecution(2_000_000, timeoutMillis = 1_000)
            schedule(600) { request.complete(Result.success(42)) }
        } catch (failure: Throwable) {
            request.complete(Result.failure(failure))
        }
    }

    // The reply arrives after 1.2s: beyond the preparation deadline, within the execution budget.
    assertEquals(42, request.await("eval", diagnostics, timeoutMillis = 1_000))
}
