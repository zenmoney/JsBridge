package app.zenmoney.jsbridge.webview

import app.zenmoney.jsbridge.JsWebViewContextTimeoutException
import kotlinx.coroutines.CancellationException
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource

class JsWebViewBlockingRequestTest {
    @Test
    fun completedNullableResultIsAvailableWithNoTimeRemaining() {
        val request = createTestWebViewRequest<Int?>("get", timeoutMillis = 0)
        request.complete(Result.success(null))
        assertNull(request.await())
    }

    @Test
    fun completedFailureIsPreservedWithNoTimeRemaining() {
        val request = createTestWebViewRequest<Int>("eval", timeoutMillis = 0)
        val failure = JsWebViewContextTimeoutException("eval")
        request.complete(Result.failure(failure))
        assertSame(failure, assertFailsWith<JsWebViewContextTimeoutException> { request.await() })
    }

    @Test
    fun cancellationResultIsNotMistakenForAnExpiredWait() {
        val request = createTestWebViewRequest<Int>("call", timeoutMillis = 50)
        val failure = CancellationException("Operation cancelled")
        request.complete(Result.failure(failure))
        assertSame(failure, assertFailsWith<CancellationException> { request.await() })
    }

    @Test
    fun absentReplyStillTimesOut() {
        val request = createTestWebViewRequest<Int>("get", timeoutMillis = 20)
        val failure = assertFailsWith<JsWebViewContextTimeoutException> { request.await() }
        assertEquals("get", failure.operation)
    }

    @Test
    fun delayedWaitGetsFullBudgetAndThenReturnsTheSameRequestResult() {
        val clock = TestTimeSource()
        val diagnostics = JsWebViewRequestDiagnostics(7, "get", JsWebViewEvaluationDiagnostics(), clock)
        var waits = 0
        lateinit var request: JsWebViewBlockingRequest<Int>
        request =
            JsWebViewBlockingRequest(diagnostics) { interval ->
                waits++
                if (waits == 1) {
                    assertEquals(1_000, interval)
                    clock += 1_201.milliseconds
                } else {
                    assertEquals(10_000, interval)
                    clock += 100.milliseconds
                    request.complete(Result.success(42))
                }
            }
        request.beginRequest(42)
        clock += 9_000.milliseconds
        assertEquals(42, request.await())
        assertEquals(2, waits)
        val snapshot = diagnostics.snapshot(1)
        assertEquals(10_301, snapshot.requestElapsedMs)
        assertEquals(10_301, snapshot.phaseElapsedMs)
        assertContains(snapshot.toString(), "timeoutMs=10000 extensions=1")
    }

    @Test
    fun exactlyTwentyPercentDelayExpiresButLargerDelayExtendsWithoutALimit() {
        for (overrun in listOf(0L, 2_000L, 2_001L)) {
            val clock = TestTimeSource()
            val diagnostics = JsWebViewRequestDiagnostics(7, "get", JsWebViewEvaluationDiagnostics(), clock)
            var waits = 0
            val request =
                JsWebViewBlockingRequest<Unit>(diagnostics) { interval ->
                    assertEquals(10_000, interval)
                    waits++
                    clock += (interval + if (waits <= 3) overrun else 0).milliseconds
                }
            request.beginRequest(42)
            assertFailsWith<JsWebViewContextTimeoutException> { request.await() }
            assertEquals(if (overrun > 2_000) 4 else 1, waits)
            assertContains(diagnostics.snapshot(1).toString(), "timeoutMs=10000 extensions=${waits - 1}")
        }
    }

    @Test
    fun zeroRemainderDoesNotEnterNativeWaitOrRenewItsBudget() {
        val clock = TestTimeSource()
        val diagnostics = JsWebViewRequestDiagnostics(7, "get", JsWebViewEvaluationDiagnostics(), clock)
        val request = JsWebViewBlockingRequest<Unit>(diagnostics) { error("A zero-duration poll must not enter a native event loop") }
        request.beginRequest(42)
        clock += 150_000.milliseconds
        assertFailsWith<JsWebViewContextTimeoutException> { request.await() }
        assertContains(diagnostics.snapshot(1).toString(), "timeoutMs=10000 extensions=0")
    }

    @Test
    fun readyNullFailureAndCancellationWinAtDeadlineAndAfterDelay() {
        val failure = IllegalArgumentException("Native failure")
        val cancellation = CancellationException("Cancelled")
        for (elapsed in listOf(10_000L, 150_000L)) {
            for (reply in listOf(Result.success(null), Result.failure(failure), Result.failure(cancellation))) {
                val clock = TestTimeSource()
                val diagnostics = JsWebViewRequestDiagnostics(7, "get", JsWebViewEvaluationDiagnostics(), clock)
                lateinit var request: JsWebViewBlockingRequest<Int?>
                request =
                    JsWebViewBlockingRequest(diagnostics) {
                        clock += elapsed.milliseconds
                        request.complete(reply)
                    }
                request.beginRequest(42)
                assertEquals(reply, runCatching { request.await() })
                val snapshot = diagnostics.snapshot(1)
                assertContains(snapshot.toString(), "timeoutMs=10000 extensions=0")
            }
        }
    }

    @Test
    fun readyReplyWinsEvenIfNativeWaitAlsoThrows() {
        val clock = TestTimeSource()
        val diagnostics = JsWebViewRequestDiagnostics(7, "get", JsWebViewEvaluationDiagnostics(), clock)
        lateinit var request: JsWebViewBlockingRequest<Int>
        request =
            JsWebViewBlockingRequest(diagnostics) {
                clock += 150_000.milliseconds
                request.complete(Result.success(42))
                throw CancellationException("Wait was cancelled")
            }
        request.beginRequest(42)
        assertEquals(42, request.await())
        assertContains(diagnostics.snapshot(1).toString(), "timeoutMs=10000 extensions=0")
    }

    @Test
    fun preparationReplyWinsUntilWaiterActuallyThrowsTimeout() {
        for (elapsed in listOf(10_000L, 12_000L, 150_000L)) {
            val clock = TestTimeSource()
            val diagnostics = JsWebViewRequestDiagnostics(7, "eval", JsWebViewEvaluationDiagnostics(), clock)
            val request = JsWebViewBlockingRequest<Int>(diagnostics)
            request.beginRequest(42)
            clock += elapsed.milliseconds
            assertNotNull(request.beginScriptExecution(100))
            assertEquals(10_000, diagnostics.remainingTimeoutMillis())
            request.complete(Result.success(42))
            assertEquals(42, request.await())
        }
    }

    @Test
    fun finalTimeoutCannotBeRevivedByLatePreparationOrCompletion() {
        val clock = TestTimeSource()
        val diagnostics = JsWebViewRequestDiagnostics(7, "eval", JsWebViewEvaluationDiagnostics(), clock)
        val request = JsWebViewBlockingRequest<Int>(diagnostics) { interval -> clock += interval.milliseconds }
        request.beginRequest(42)
        val timeout = assertFailsWith<JsWebViewContextTimeoutException> { request.await() }
        clock += 150_000.milliseconds
        assertNull(request.beginScriptExecution(100))
        request.complete(Result.success(42))
        assertSame(timeout, assertFailsWith<JsWebViewContextTimeoutException> { request.await() })
        assertEquals(10_000, diagnostics.snapshot(1).requestElapsedMs)
    }

    @Test
    fun phaseChangeRecalculatesTheRemainingExecutionBudget() {
        val clock = TestTimeSource()
        val diagnostics = JsWebViewRequestDiagnostics(7, "eval", JsWebViewEvaluationDiagnostics(), clock)
        var waits = 0
        lateinit var request: JsWebViewBlockingRequest<Int>
        request =
            JsWebViewBlockingRequest(diagnostics) { interval ->
                waits++
                if (waits == 1) {
                    assertEquals(30_000, interval)
                    clock += 1_000.milliseconds
                    request.beginScriptExecution(2_000_000)
                } else {
                    assertEquals(14_000, interval)
                    clock += interval.milliseconds
                }
            }
        request.beginRequest(2_000_000)
        assertFailsWith<JsWebViewContextTimeoutException> { request.await() }
        assertEquals(2, waits)
        val snapshot = diagnostics.snapshot(1)
        assertEquals(15_000, snapshot.requestElapsedMs)
        assertEquals(14_000, snapshot.phaseElapsedMs)
        assertContains(snapshot.toString(), "timeoutMs=14000 extensions=0")
    }

    @Test
    fun completedResultCanBeReadRepeatedlyAndCannotBeOverwritten() {
        val request = createTestWebViewRequest<Int?>("get", timeoutMillis = 0)
        request.complete(Result.success(null))
        request.complete(Result.failure(IllegalStateException("Duplicate callback")))
        repeat(3) { assertNull(request.await()) }
    }
}

internal fun <T> createTestWebViewRequest(
    operation: String,
    timeoutMillis: Long = JS_WEB_VIEW_REQUEST_TIMEOUT_MILLIS,
): JsWebViewBlockingRequest<T> =
    JsWebViewBlockingRequest(
        JsWebViewRequestDiagnostics(0, operation, JsWebViewEvaluationDiagnostics(), baseTimeoutMillis = timeoutMillis),
    )

internal fun assertWebViewRequestPhaseRenewal(schedule: (Long, () -> Unit) -> Unit) {
    val diagnostics = JsWebViewRequestDiagnostics(7, "eval", JsWebViewEvaluationDiagnostics(), baseTimeoutMillis = 1_000)
    val request = JsWebViewBlockingRequest<Int>(diagnostics)
    request.beginRequest(42)
    schedule(600) {
        request.beginScriptExecution(100)
        schedule(600) { request.complete(Result.success(42)) }
    }
    // The reply arrives after 1.2s: beyond the preparation deadline, within the execution budget.
    assertEquals(42, request.await())
}

internal fun assertWebViewShorterExecutionBudget(schedule: (Long, () -> Unit) -> Unit) {
    val diagnostics = JsWebViewRequestDiagnostics(7, "eval", JsWebViewEvaluationDiagnostics(), baseTimeoutMillis = 100)
    val request = JsWebViewBlockingRequest<Int>(diagnostics)
    request.beginRequest(100_000) // 1.1s preparation budget.
    schedule(20) { request.beginScriptExecution(50_000) } // 200ms execution budget.
    assertFailsWith<JsWebViewContextTimeoutException> { request.await() }
    val snapshot = diagnostics.snapshot(1)
    assertEquals("script-execution", snapshot.phase)
    assertContains(snapshot.toString(), "timeoutMs=200 ")
    assertTrue(snapshot.phaseElapsedMs < 800, "Execution waited ${snapshot.phaseElapsedMs}ms with a 200ms budget")
}
