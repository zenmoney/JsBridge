package app.zenmoney.jsbridge

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class JsWebViewRequestDiagnosticsTest {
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
        assertTrue(Regex("requestElapsedMs=\\d+ phaseElapsedMs=\\d+ scriptChars=120$").containsMatchIn(completed.toString()))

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
        val onExecutionEvent = diagnostics.beginEvaluation(JsWebViewRequestPhase.SCRIPT_EXECUTION, 150)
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
                JsWebViewEvaluationEvent.NATIVE_EVALUATION_SUCCEEDED,
            )
        val runtimeEvents = mutableListOf<JsWebViewEvaluationEvent>()
        val ready = JsWebViewBlockingRequest<Unit>()
        webView.initializeRuntime { event ->
            runtimeEvents.add(event)
            if (event >= JsWebViewEvaluationEvent.NATIVE_EVALUATION_SUCCEEDED) ready.complete(Result.success(Unit))
        }
        ready.await("runtime installation events test")
        assertEquals(expected, runtimeEvents)

        val evaluationEvents = mutableListOf<JsWebViewEvaluationEvent>()
        val completed = JsWebViewBlockingRequest<Unit>()
        webView.evaluateJavaScript("42", { event ->
            evaluationEvents.add(event)
            if (event == JsWebViewEvaluationEvent.NATIVE_EVALUATION_SUCCEEDED) completed.complete(Result.success(Unit))
        }, { failure -> completed.complete(Result.failure(failure)) })
        completed.await("native evaluation events test")
        assertEquals(expected, evaluationEvents)

        val failureEvents = mutableListOf<JsWebViewEvaluationEvent>()
        val failed = JsWebViewBlockingRequest<Unit>()
        webView.evaluateJavaScript("throw new Error('native probe')", failureEvents::add) { failure ->
            failed.complete(Result.failure(failure))
        }
        assertFailsWith<IllegalStateException> { failed.await("failed native evaluation events test") }
        assertEquals(expected.dropLast(1) + JsWebViewEvaluationEvent.NATIVE_EVALUATION_FAILED, failureEvents)
    }
}
