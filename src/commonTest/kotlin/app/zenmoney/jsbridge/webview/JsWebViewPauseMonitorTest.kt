package app.zenmoney.jsbridge.webview

import app.zenmoney.jsbridge.JsWebViewContextTimeoutException
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource

class JsWebViewPauseMonitorTest {
    private val clock = TestTimeSource()
    private var scheduled: (() -> Unit)? = null
    private val monitor =
        JsWebViewPauseMonitor(clock) { interval, tick ->
            assertEquals(1_000L, interval)
            assertNull(scheduled)
            scheduled = tick
        }

    private fun tickAfter(millis: Long = 1_000L) {
        clock += millis.milliseconds
        val tick = assertNotNull(scheduled)
        scheduled = null
        tick()
    }

    private fun diagnostics(operation: String = "get"): JsWebViewRequestDiagnostics {
        monitor.enter()
        return JsWebViewRequestDiagnostics(7, operation, JsWebViewEvaluationDiagnostics(), clock, pauseMonitor = monitor)
    }

    @Test
    fun lateWaiterAloneDoesNotRenewTheBudget() {
        val diagnostics = diagnostics()
        var waits = 0
        val request =
            JsWebViewBlockingRequest<Unit>(diagnostics) {
                assertEquals(1, ++waits)
                repeat(9) { tickAfter() }
                repeat(4) { tickAfter(1_500) }
            }
        request.beginRequest(42)
        assertFailsWith<JsWebViewContextTimeoutException> { request.await() }
        assertContains(diagnostics.snapshot(1).toString(), "extensions=0")
    }

    @Test
    fun otherContextMakingProgressRulesOutProcessSuspension() {
        val first = diagnostics()
        val second = diagnostics()
        val request = JsWebViewBlockingRequest<Unit>(first) { error("The active process exhausted its budget") }
        request.beginRequest(42)
        repeat(15) {
            clock += 1_000.milliseconds
            second.beginRequest(42)
        }
        assertFailsWith<JsWebViewContextTimeoutException> { request.await() }
        assertContains(first.snapshot(1).toString(), "extensions=0")
    }

    @Test
    fun pauseBeforeFirstWaitAllowsAQueuedReplyToArrive() {
        val diagnostics = diagnostics()
        lateinit var request: JsWebViewBlockingRequest<Int>
        request =
            JsWebViewBlockingRequest(diagnostics) { interval ->
                assertEquals(9_000L, interval)
                tickAfter(10)
                request.complete(Result.success(42))
            }
        request.beginRequest(42)
        clock += 1_200_000.milliseconds
        assertEquals(42, request.await())
        assertContains(diagnostics.snapshot(1).toString(), "extensions=1")
        assertEquals(1_199_000L, monitor.totalPausedMillis())
    }

    @Test
    fun pauseEndingBeforeDeadlineRestoresOnlyTheMissedTime() {
        val diagnostics = diagnostics()
        val waits = mutableListOf<Long>()
        val request =
            JsWebViewBlockingRequest<Unit>(diagnostics) { interval ->
                waits += interval
                check(waits.size <= 2)
                if (waits.size == 1) {
                    repeat(3) { tickAfter() }
                    tickAfter(4_000)
                }
                repeat(3) { tickAfter() }
            }
        request.beginRequest(42)
        assertFailsWith<JsWebViewContextTimeoutException> { request.await() }
        assertEquals(listOf(10_000L, 3_000L), waits)
        assertEquals(13_000L, diagnostics.snapshot(1).phaseElapsedMs)
    }

    @Test
    fun repeatedPausesAtDeadlineAreBoundedAndLateReplyCannotReviveTheRequest() {
        val diagnostics = diagnostics()
        val waits = mutableListOf<Long>()
        val request =
            JsWebViewBlockingRequest<Int>(diagnostics) { interval ->
                waits += interval
                check(waits.size <= 3)
                if (waits.size == 1) repeat(9) { tickAfter() }
                clock += 1_200_000.milliseconds
            }
        request.beginRequest(42)
        val timeout = assertFailsWith<JsWebViewContextTimeoutException> { request.await() }
        assertEquals(listOf(10_000L, 1_000L, 1_000L), waits)
        assertContains(diagnostics.snapshot(1).toString(), "extensions=2")
        request.complete(Result.success(42))
        assertSame(timeout, assertFailsWith<JsWebViewContextTimeoutException> { request.await() })
    }

    @Test
    fun readyPreparationWinsAndItsPauseDoesNotExtendExecution() {
        val diagnostics = diagnostics("eval")
        var executions = 0
        val request =
            JsWebViewBlockingRequest<Int>(diagnostics) { interval ->
                assertEquals(10_000L, interval)
                repeat(10) { tickAfter() }
            }
        request.beginRequest(2_000_000)
        clock += 1_200_000.milliseconds
        request.submitScriptOnWaitingThread {
            executions++
            request.beginScriptExecution(42)
        }
        assertFailsWith<JsWebViewContextTimeoutException> { request.await() }
        assertEquals(1, executions)
        val snapshot = diagnostics.snapshot(1)
        assertEquals("script-execution", snapshot.phase)
        assertEquals(10_000L, snapshot.phaseElapsedMs)
        assertContains(snapshot.toString(), "extensions=0")
    }

    @Test
    fun overlappingRequestsShareOneTimerAndIdleGapsAreIgnored() {
        monitor.enter()
        monitor.enter()
        monitor.leave()
        tickAfter(1_501)
        assertEquals(501L, monitor.totalPausedMillis())
        monitor.leave()
        clock += 60_000.milliseconds
        monitor.enter()
        tickAfter(10)
        assertEquals(501L, monitor.totalPausedMillis())
        monitor.leave()
        tickAfter()
        assertNull(scheduled)
    }
}
