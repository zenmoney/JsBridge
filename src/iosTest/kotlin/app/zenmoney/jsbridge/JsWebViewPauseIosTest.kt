package app.zenmoney.jsbridge

import app.zenmoney.jsbridge.webview.JsWebViewBlockingRequest
import app.zenmoney.jsbridge.webview.JsWebViewEvaluationDiagnostics
import app.zenmoney.jsbridge.webview.JsWebViewRequestDiagnostics
import app.zenmoney.jsbridge.webview.jsWebViewPauseMonitor
import platform.Foundation.NSThread
import platform.posix.usleep
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class JsWebViewPauseIosTest {
    @Test
    fun mainThreadStallDoesNotStopTheIndependentQueue() {
        assertTrue(NSThread.isMainThread())
        val monitor = assertNotNull(jsWebViewPauseMonitor)
        monitor.enter()
        try {
            val diagnostics =
                JsWebViewRequestDiagnostics(7, "get", JsWebViewEvaluationDiagnostics(), baseTimeoutMillis = 1_000, pauseMonitor = monitor)
            var waits = 0
            val request =
                JsWebViewBlockingRequest<Unit>(diagnostics) {
                    assertEquals(1, ++waits)
                    // Stall the waiting thread past both its deadline and the missed tick threshold.
                    repeat(3) { usleep(850_000u) }
                }
            request.beginRequest(42)
            assertFailsWith<JsWebViewContextTimeoutException> { request.await() }
            val failure = diagnostics.snapshot(1)
            assertEquals(true, failure.mainThreadProbePending)
            assertTrue(assertNotNull(failure.mainThreadLagMs) > 0)
            assertEquals(0L, failure.pausedMs)
            assertContains(failure.toString(), "extensions=0")
        } finally {
            monitor.leave()
        }
    }

    @Test
    fun mainCanServiceTheProbeWhileWaitingForWebKit() {
        assertTrue(NSThread.isMainThread())
        val monitor = assertNotNull(jsWebViewPauseMonitor)
        monitor.enter()
        try {
            val diagnostics =
                JsWebViewRequestDiagnostics(7, "get", JsWebViewEvaluationDiagnostics(), baseTimeoutMillis = 2_500, pauseMonitor = monitor)
            val request = JsWebViewBlockingRequest<Unit>(diagnostics)
            request.beginRequest(42)
            assertFailsWith<JsWebViewContextTimeoutException> { request.await() }
            val failure = diagnostics.snapshot(1)
            assertEquals(false, failure.mainThreadProbePending)
            assertNotNull(failure.mainThreadLagMs)
            assertEquals(0L, failure.pausedMs)
        } finally {
            monitor.leave()
        }
    }
}
