package app.zenmoney.jsbridge.webview

import app.zenmoney.jsbridge.JsWebViewContextTimeoutException
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource

class JsWebViewRequestDiagnosticsTest {
    @Test
    fun recordsDispatchAndSynchronousCallSeparatelyFromTheCallback() {
        val clock = TestTimeSource()
        val diagnostics = JsWebViewRequestDiagnostics(7, "get", JsWebViewEvaluationDiagnostics(), clock)
        val record = diagnostics.beginRequest(80)
        clock += 5.milliseconds
        record(JsWebViewEvaluationEvent.DISPATCH_REQUESTED)
        clock += 27.milliseconds
        assertNull(diagnostics.snapshot(1).mainDispatchMs)
        record(JsWebViewEvaluationEvent.NATIVE_EVALUATION_REQUESTED)
        clock += 12.milliseconds
        assertNull(diagnostics.snapshot(1).nativeCallDurationMs)
        record(JsWebViewEvaluationEvent.NATIVE_EVALUATION_RETURNED)
        clock += 9_956.milliseconds
        diagnostics.complete()
        record(JsWebViewEvaluationEvent.NATIVE_EVALUATION_SUCCEEDED)

        val failure = diagnostics.snapshot(1)
        assertEquals(27L, failure.mainDispatchMs)
        assertEquals(12L, failure.nativeCallDurationMs)
        assertEquals("native-evaluation-returned", failure.lastEvent)
        assertEquals(10_000L, failure.phaseElapsedMs)
        assertContains(failure.toString(), "mainDispatchMs=27 nativeCallDurationMs=12")
        assertNull(failure.mainThreadLagMs)
        assertNull(failure.mainThreadProbePending)
    }

    @Test
    fun synchronousCallbackKeepsItsOutcomeAndPreparationTimingsStayInTheirPhase() {
        val clock = TestTimeSource()
        val diagnostics = JsWebViewRequestDiagnostics(7, "eval", JsWebViewEvaluationDiagnostics(), clock)
        val prepare = diagnostics.beginRequest(200)
        prepare(JsWebViewEvaluationEvent.NATIVE_EVALUATION_REQUESTED)
        clock += 7.milliseconds
        prepare(JsWebViewEvaluationEvent.NATIVE_EVALUATION_SUCCEEDED)
        prepare(JsWebViewEvaluationEvent.NATIVE_EVALUATION_RETURNED)
        assertEquals("native-evaluation-succeeded", diagnostics.snapshot(1).lastEvent)
        assertEquals(7L, diagnostics.snapshot(1).nativeCallDurationMs)

        diagnostics.beginScriptExecution(325)
        assertNull(diagnostics.snapshot(1).mainDispatchMs)
        assertNull(diagnostics.snapshot(1).nativeCallDurationMs)
    }

    @Test
    fun delayedPreparationBeforeWaiterResumesCanStartExecutionOnce() {
        val clock = TestTimeSource()
        val diagnostics = JsWebViewRequestDiagnostics(7, "eval", JsWebViewEvaluationDiagnostics(), clock)
        diagnostics.beginRequest(42)
        clock += 9_000.milliseconds
        val wait = diagnostics.beginWait()
        assertEquals(1_000, wait.timeoutMillis)
        clock += 1_201.milliseconds

        diagnostics.beginScriptExecution(100)
        assertEquals(10_000, diagnostics.remainingTimeoutMillis())
        // Returning from the old wait neither expires nor extends the execution phase.
        assertTrue(diagnostics.shouldWaitAgain(wait))
        val snapshot = diagnostics.snapshot(1)
        assertEquals("script-execution", snapshot.phase)
        assertEquals(10_201, snapshot.requestElapsedMs)
        assertEquals(0, snapshot.phaseElapsedMs)
        assertContains(snapshot.toString(), "timeoutMs=10000 extensions=0")
    }

    @Test
    fun budgetsUseOriginalSourceAndWrappedLengthsWithoutOverflowOrCap() {
        for (size in listOf(0, 42, 2_000_000, Int.MAX_VALUE)) {
            val clock = TestTimeSource()
            val diagnostics = JsWebViewRequestDiagnostics(7, "eval", JsWebViewEvaluationDiagnostics(), clock)
            diagnostics.beginRequest(size)
            assertEquals(10_000L + size.toLong() * 10_000 / 1_000_000, diagnostics.remainingTimeoutMillis())
            assertEquals(size, diagnostics.snapshot(1).scriptChars)
            val wrappedSize = size / 2
            diagnostics.beginScriptExecution(wrappedSize)
            assertEquals(10_000L + wrappedSize.toLong() * 2_000 / 1_000_000, diagnostics.remainingTimeoutMillis())
            assertEquals(wrappedSize, diagnostics.snapshot(1).scriptChars)
        }
    }

    @Test
    fun scriptExecutionGetsItsOwnBoundedTimeout() {
        val clock = TestTimeSource()
        val diagnostics = JsWebViewRequestDiagnostics(7, "eval", JsWebViewEvaluationDiagnostics(), clock)
        val preparationEvent = diagnostics.beginRequest(42)
        clock += 9_400.milliseconds
        assertEquals(600, diagnostics.remainingTimeoutMillis())

        val executionEvent = diagnostics.beginScriptExecution(100)
        assertEquals(10_000, diagnostics.remainingTimeoutMillis())
        clock += 700.milliseconds
        assertEquals(9_300, diagnostics.remainingTimeoutMillis())

        // Native acknowledgements, including a late preparation callback, do not extend the deadline.
        preparationEvent(JsWebViewEvaluationEvent.NATIVE_EVALUATION_SUCCEEDED)
        executionEvent(JsWebViewEvaluationEvent.NATIVE_EVALUATION_SUCCEEDED)
        assertEquals(9_300, diagnostics.remainingTimeoutMillis())
        clock += 9_300.milliseconds
        assertEquals(0, diagnostics.remainingTimeoutMillis())
        clock += 1.milliseconds
        assertEquals(0, diagnostics.remainingTimeoutMillis())
    }

    @Test
    fun bridgeCommandsKeepTheirOriginalTimeout() {
        val clock = TestTimeSource()
        val diagnostics = JsWebViewRequestDiagnostics(7, "call", JsWebViewEvaluationDiagnostics(), clock)
        val onEvent = diagnostics.beginRequest(205)
        clock += 9_999.milliseconds
        onEvent(JsWebViewEvaluationEvent.NATIVE_EVALUATION_SUCCEEDED)
        assertEquals(1, diagnostics.remainingTimeoutMillis())
        clock += 1.milliseconds
        assertEquals(0, diagnostics.remainingTimeoutMillis())
    }

    @Test
    fun distinguishesMainQueueNativeExecutionAndMissingBridgeReply() {
        // [model] Timeout diagnostics distinguish waiting for Main from an outstanding native or protocol reply.
        val runtimeInstallation = JsWebViewEvaluationDiagnostics()
        val diagnostics = JsWebViewRequestDiagnostics(7, "eval", runtimeInstallation)
        val onEvaluationEvent = diagnostics.beginRequest(120)
        val queued = diagnostics.snapshot(1)
        assertEquals("script-preparation", queued.phase)
        assertEquals("dispatch-requested", queued.lastEvent)
        assertEquals("none", queued.runtimeLastEvent)

        runtimeInstallation.record(JsWebViewEvaluationEvent.NATIVE_EVALUATION_REQUESTED)
        onEvaluationEvent(JsWebViewEvaluationEvent.NATIVE_EVALUATION_REQUESTED)
        val running = diagnostics.snapshot(1)
        assertEquals("native-evaluation-requested", running.lastEvent)
        assertEquals("native-evaluation-requested", running.runtimeLastEvent)

        runtimeInstallation.record(JsWebViewEvaluationEvent.NATIVE_EVALUATION_SUCCEEDED)
        onEvaluationEvent(JsWebViewEvaluationEvent.NATIVE_EVALUATION_SUCCEEDED)
        val completed = diagnostics.snapshot(1)
        assertEquals(7, completed.contextId)
        assertEquals(1, completed.requestId)
        assertEquals("script-preparation", completed.phase)
        assertEquals("native-evaluation-succeeded", completed.lastEvent)
        assertEquals("native-evaluation-succeeded", completed.runtimeLastEvent)
        assertEquals(120, completed.scriptChars)
        assertTrue(completed.requestElapsedMs >= 0)
        assertTrue(completed.phaseElapsedMs >= 0)
        assertContains(
            completed.toString(),
            "contextId=7 requestId=1 phase=script-preparation " +
                "lastEvent=native-evaluation-succeeded runtimeLastEvent=native-evaluation-succeeded",
        )
        assertTrue(Regex("requestElapsedMs=\\d+ phaseElapsedMs=\\d+ scriptChars=120 ").containsMatchIn(completed.toString()))

        // Previously captured snapshots must not change when native callbacks arrive.
        assertEquals("dispatch-requested", queued.lastEvent)
        assertEquals("none", queued.runtimeLastEvent)
        assertEquals("native-evaluation-requested", running.lastEvent)
        assertEquals("native-evaluation-requested", running.runtimeLastEvent)
    }

    @Test
    fun latePreparationEventsDoNotReplaceExecutionEvents() {
        // [model] Native completion may arrive after the wrapping protocol reply already started execution.
        val diagnostics = JsWebViewRequestDiagnostics(7, "eval", JsWebViewEvaluationDiagnostics())
        val onPreparationEvent = diagnostics.beginRequest(120)
        val onExecutionEvent = diagnostics.beginScriptExecution(150)
        onPreparationEvent(JsWebViewEvaluationEvent.NATIVE_EVALUATION_SUCCEEDED)
        val queued = diagnostics.snapshot(2)
        assertEquals("script-execution", queued.phase)
        assertEquals("dispatch-requested", queued.lastEvent)
        onExecutionEvent(JsWebViewEvaluationEvent.NATIVE_EVALUATION_REQUESTED)
        onPreparationEvent(JsWebViewEvaluationEvent.NATIVE_EVALUATION_FAILED)
        val running = diagnostics.snapshot(2)
        assertEquals("script-execution", running.phase)
        assertEquals("native-evaluation-requested", running.lastEvent)
    }

    @Test
    fun commandsDoNotReportScriptPreparation() {
        // [model] A function call has no Acorn wrapping phase.
        val diagnostics = JsWebViewRequestDiagnostics(7, "call", JsWebViewEvaluationDiagnostics())
        diagnostics.beginRequest(80)
        val snapshot = diagnostics.snapshot(3)
        assertEquals("bridge-command", snapshot.phase)
        assertEquals("dispatch-requested", snapshot.lastEvent)
    }

    @Test
    fun timeoutMessageIsStableAcrossOperationsAndDiagnostics() {
        // [model] Timeout messages must not vary with operations or per-request diagnostic values.
        val evalTimeout = JsWebViewContextTimeoutException("eval")
        val callTimeout = JsWebViewContextTimeoutException("call")
        val diagnostics = JsWebViewRequestDiagnostics(7, "call", JsWebViewEvaluationDiagnostics())
        diagnostics.beginRequest(80)
        callTimeout.attachDiagnostics(diagnostics.snapshot(3))
        assertEquals("Timed out executing JsWebViewContext", evalTimeout.message)
        assertEquals(evalTimeout.message, callTimeout.message)
        assertEquals("eval", evalTimeout.operation)
        assertEquals("call", callTimeout.operation)
    }
}

internal fun assertNativeWebViewEvaluationEvents(webView: JsWebView) {
    webView.use {
        val expected =
            listOf(
                JsWebViewEvaluationEvent.DISPATCH_REQUESTED,
                JsWebViewEvaluationEvent.NATIVE_EVALUATION_REQUESTED,
                JsWebViewEvaluationEvent.NATIVE_EVALUATION_RETURNED,
                JsWebViewEvaluationEvent.NATIVE_EVALUATION_SUCCEEDED,
            )
        val runtimeEvents = mutableListOf<JsWebViewEvaluationEvent>()
        val ready = createTestWebViewRequest<Unit>("runtime installation events test")
        webView.initializeRuntime({ event ->
            runtimeEvents.add(event)
            if (event >= JsWebViewEvaluationEvent.NATIVE_EVALUATION_SUCCEEDED) ready.complete(Result.success(Unit))
        }, { failure -> ready.complete(Result.failure(failure)) })
        ready.await()
        assertEquals(expected, runtimeEvents)

        val evaluationEvents = mutableListOf<JsWebViewEvaluationEvent>()
        val completed = createTestWebViewRequest<Unit>("native evaluation events test")
        webView.evaluateJavaScript("42", { event ->
            evaluationEvents.add(event)
            if (event == JsWebViewEvaluationEvent.NATIVE_EVALUATION_SUCCEEDED) completed.complete(Result.success(Unit))
        }, { failure -> completed.complete(Result.failure(failure)) })
        completed.await()
        assertEquals(expected, evaluationEvents)

        val failureEvents = mutableListOf<JsWebViewEvaluationEvent>()
        val failed = createTestWebViewRequest<Unit>("failed native evaluation events test")
        webView.evaluateJavaScript("throw new Error('native probe')", failureEvents::add) { failure ->
            failed.complete(Result.failure(failure))
        }
        assertFailsWith<IllegalStateException> { failed.await() }
        assertEquals(expected.dropLast(1) + JsWebViewEvaluationEvent.NATIVE_EVALUATION_FAILED, failureEvents)
    }
}
