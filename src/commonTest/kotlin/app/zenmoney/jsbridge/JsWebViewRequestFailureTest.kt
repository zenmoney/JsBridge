package app.zenmoney.jsbridge

import app.zenmoney.jsbridge.webview.JsWebView
import app.zenmoney.jsbridge.webview.JsWebViewEvaluationEvent
import app.zenmoney.jsbridge.webview.JsWebViewPauseMonitor
import app.zenmoney.jsbridge.webview.TestJsWebView
import app.zenmoney.jsbridge.webview.testJsWebViewContext
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource

class JsWebViewRequestFailureTest {
    @Test
    fun detachmentDuringAcquisitionSkipsRuntimeInstallation() {
        var installed = false
        val view = FailureReportingWebView { _, _ -> error("Submitted to the replacement document") }
        view.install = { event, _ ->
            installed = true
            event(JsWebViewEvaluationEvent.NATIVE_EVALUATION_SUCCEEDED)
        }
        val context =
            JsWebViewContext(createAdapter = { creation ->
                creation.create {
                    creation.onDocumentDetached()
                    view
                }
            })
        context.use {
            assertFailsWith<JsWebViewContextDetachedException> { it.evaluateScript("42").close() }
            assertFalse(installed)
        }
        assertTrue(view.closed)
    }

    @Test
    fun creatingAnObjectSubmitsOneCommandWithoutWrappingAScript() {
        val commands = mutableListOf<String>()
        val webView =
            FailureReportingWebView { script, _ ->
                commands += script
                onMessage("""["r",1,["h",1]]""")
            }
        testJsWebViewContext { webView }.use { context ->
            context.createObject().close()
            assertContains(commands.single(), """dispatch(["o"],1);""")
        }
    }

    @Test
    fun pendingRequestKeepsDiagnosticsFromTheNestedFailure() {
        for (timeout in listOf(false, true)) {
            val clock = TestTimeSource()
            lateinit var context: JsWebViewContext
            lateinit var nested: IllegalStateException
            val webView =
                FailureReportingWebView { script, onFailure ->
                    if (script.contains("""dispatch(["w",""")) {
                        nested = assertFailsWith<IllegalStateException> { jsScoped(context) { context.globalThis["value"] } }
                    } else if (timeout) {
                        clock += 10_000.milliseconds
                    } else {
                        onFailure(JsWebViewContextNativeEvaluationException("WKErrorDomain", 4, false))
                    }
                }
            context = testJsWebViewContext(clock) { webView }
            context.use {
                val outer = assertFailsWith<IllegalStateException> { context.evaluateScript("42") }
                assertSame(nested, outer)
                val diagnostics =
                    if (timeout) {
                        assertIs<JsWebViewContextTimeoutException>(outer).diagnostics
                    } else {
                        assertIs<JsWebViewContextNativeEvaluationException>(outer).diagnostics
                    }
                assertEquals(2, assertNotNull(diagnostics).requestId)
            }
        }
    }

    @Test
    fun nestedRequestsEachReportTheirOwnRuntimeInstallationTimeout() {
        val clock = TestTimeSource()
        val webView = FailureReportingWebView { _, _ -> error("Submitted before runtime installation") }
        testJsWebViewContext(clock) { webView }.use { context ->
            lateinit var nested: JsWebViewContextTimeoutException
            webView.install = { _, _ ->
                clock += 10_000.milliseconds
                nested = assertFailsWith<JsWebViewContextTimeoutException> { jsScoped(context) { context.globalThis["value"] } }
            }

            val outer = assertFailsWith<JsWebViewContextTimeoutException> { context.evaluateScript("42") }
            assertEquals("eval", outer.operation)
            assertEquals(1, assertNotNull(outer.diagnostics).requestId)
            assertEquals("get", nested.operation)
            assertEquals(2, assertNotNull(nested.diagnostics).requestId)
            assertEquals("context-initialization", outer.diagnostics?.phase)
            assertEquals("context-initialization", nested.diagnostics?.phase)
            context.invokeOnClose { assertSame(nested, it) }
        }
    }

    @Test
    fun slowFactoryLeavesTheFullRuntimeInstallationBudget() {
        val clock = TestTimeSource()
        val waits = mutableListOf<Long>()
        var submissions = 0
        val webView =
            FailureReportingWebView { _, _ ->
                submissions++
                onMessage("""["r",1,["h",8589934593]]""")
            }
        lateinit var installed: () -> Unit
        webView.install = { record, _ ->
            installed = { record(JsWebViewEvaluationEvent.NATIVE_EVALUATION_SUCCEEDED) }
        }
        val context =
            JsWebViewContext(
                createAdapter = { creation ->
                    clock += 9_990.milliseconds
                    creation.create { webView }
                },
                timeSource = clock,
                awaitSignal = { timeoutMillis ->
                    waits += timeoutMillis
                    assertEquals(10_000L, timeoutMillis)
                    clock += 50.milliseconds
                    installed()
                },
            )
        context.use {
            context.createFunction { context.UNDEFINED }.close()
            assertEquals(listOf(10_000L), waits)
            assertEquals(1, submissions)
            assertFalse(context.isClosed)
        }
        assertTrue(webView.closed)
    }

    @Test
    fun runtimeFailureReportsNativeTimingsFromInstallation() {
        val clock = TestTimeSource()
        val webView = FailureReportingWebView { _, _ -> error("Submitted before runtime installation") }
        webView.install = { record, _ ->
            clock += 24.milliseconds
            record(JsWebViewEvaluationEvent.NATIVE_EVALUATION_REQUESTED)
            clock += 4.milliseconds
            record(JsWebViewEvaluationEvent.NATIVE_EVALUATION_RETURNED)
            clock += 9_972.milliseconds
        }
        testJsWebViewContext(clock) { webView }.use { context ->
            val timeout = assertFailsWith<JsWebViewContextTimeoutException> { context.createObject() }
            assertEquals("createObject", timeout.operation)
            val failure = assertNotNull(timeout.diagnostics)
            assertEquals("context-initialization", failure.phase)
            assertEquals("none", failure.lastEvent)
            assertEquals("native-evaluation-returned", failure.runtimeLastEvent)
            assertEquals(24L, failure.mainDispatchMs)
            assertEquals(4L, failure.nativeCallDurationMs)
        }
    }

    @Test
    fun failedRuntimeWaitReportsItsOwnExtensionsAndExcludesFactoryTime() {
        val clock = TestTimeSource()
        val webView = FailureReportingWebView { _, _ -> error("Submitted before runtime installation") }
        lateinit var lateReply: () -> Unit
        webView.install = { record, _ ->
            lateReply = { record(JsWebViewEvaluationEvent.NATIVE_EVALUATION_SUCCEEDED) }
        }
        lateinit var tick: () -> Unit
        var waits = 0
        val context =
            JsWebViewContext(
                createAdapter = { creation ->
                    clock += 9_990.milliseconds
                    creation.create { webView }
                },
                timeSource = clock,
                pauseMonitor = JsWebViewPauseMonitor(clock) { _, action -> tick = action },
                awaitSignal = { timeoutMillis ->
                    assertTrue(++waits <= 2)
                    if (waits == 1) {
                        assertEquals(10_000L, timeoutMillis)
                        clock += 1_200_000.milliseconds
                    } else {
                        assertEquals(9_000L, timeoutMillis)
                        repeat(9) {
                            clock += 1_000.milliseconds
                            tick()
                        }
                    }
                },
            )
        context.use {
            val timeout = assertFailsWith<JsWebViewContextTimeoutException> { context.createFunction { context.UNDEFINED } }
            val diagnostics = assertNotNull(timeout.diagnostics)
            assertEquals("createFunction", timeout.operation)
            assertEquals(1, diagnostics.requestId)
            assertEquals("context-initialization", diagnostics.phase)
            assertEquals(2, waits)
            assertEquals(1_218_990L, diagnostics.requestElapsedMs)
            assertEquals(1_209_000L, diagnostics.phaseElapsedMs)
            assertEquals(1_199_000L, diagnostics.pausedMs)
            assertContains(diagnostics.toString(), "timeoutMs=10000 extensions=1")
            lateReply()
            assertEquals("dispatch-requested", diagnostics.runtimeLastEvent)
            assertTrue(context.isClosed)
            assertTrue(webView.closed)
            context.invokeOnClose { assertSame(timeout, it) }
        }
    }

    @Test
    fun firstRequestNeedsAReplyFromItsOwnRuntime() {
        val clock = TestTimeSource()
        val webView = FailureReportingWebView { _, _ -> error("Submitted before runtime installation") }
        webView.install = { _, _ ->
            webView.onMessage("""["i",2147483647]""")
            clock += 10_000.milliseconds
        }
        testJsWebViewContext(clock) { webView }.use { context ->
            val failure = assertFailsWith<JsWebViewContextTimeoutException> { context.evaluateScript("42") }
            assertEquals("eval", failure.operation)
            assertEquals("context-initialization", assertNotNull(failure.diagnostics).phase)
            assertTrue(webView.closed)
        }
    }

    @Test
    fun runtimeBridgeReplyCanArriveBeforeNativeCompletion() {
        var submissions = 0
        val webView =
            FailureReportingWebView { script, _ ->
                submissions++
                reply(script, 42)
            }
        createContext(webView).use { context ->
            webView.install = { _, _ -> webView.onMessage("""["i",${context.id}]""") }
            assertEquals(42, context.evaluateScript("42").use { it.int })
            assertEquals(1, submissions)
        }
    }

    @Test
    fun runtimeDiagnosticsFollowNativeEvaluationAfterTheBridgeIsReady() {
        for (nativeFailure in listOf(false, true)) {
            val clock = TestTimeSource()
            val webView = FailureReportingWebView { _, _ -> clock += 10_001.milliseconds }
            testJsWebViewContext(clock) { webView }.use { context ->
                webView.install = { record, onFailure ->
                    record(JsWebViewEvaluationEvent.NATIVE_EVALUATION_REQUESTED)
                    webView.onMessage("""["i",${context.id}]""")
                    if (nativeFailure) onFailure(JsWebViewContextNativeEvaluationException("WKErrorDomain", 5, true))
                }

                val timeout = assertFailsWith<JsWebViewContextTimeoutException> { context.evaluateScript("42") }
                val expectedEvent = if (nativeFailure) "native-evaluation-failed" else "native-evaluation-requested"
                assertEquals(expectedEvent, assertNotNull(timeout.diagnostics).runtimeLastEvent)
            }
        }
    }

    @Test
    fun failedRuntimeInstallationRetiresTheContextBeforeSubmission() {
        val original = IllegalStateException("Runtime installation failed")
        val webView = FailureReportingWebView { _, _ -> error("Submitted after failed runtime installation") }
        webView.install = { _, onFailure -> onFailure(original) }
        createContext(webView).use { context ->
            assertSame(original, assertFailsWith<IllegalStateException> { context.evaluateScript("42") })
            assertObservedFailure(context, original)
            assertTrue(webView.closed)
        }
    }

    @Test
    fun bridgeReplySurvivesUnsupportedNativeResultWithoutReplayingTheRequest() {
        var submissions = 0
        val webView =
            FailureReportingWebView { script, onFailure ->
                submissions++
                onFailure(JsWebViewContextNativeEvaluationException("WKErrorDomain", 5, true))
                reply(script, 42)
            }
        createContext(webView).use { context ->
            assertEquals(42, context.evaluateScript("42").use { it.int })
            assertEquals(1, submissions)
            assertFalse(context.isClosed)
        }
    }

    @Test
    fun missingBridgeReplyPreservesTheNativeErrorAndRequestDiagnostics() {
        val clock = TestTimeSource()
        val nativeFailure = JsWebViewContextNativeEvaluationException("WKErrorDomain", 5, true)
        val webView =
            FailureReportingWebView { _, onFailure ->
                reportEvaluationEvent(JsWebViewEvaluationEvent.NATIVE_EVALUATION_FAILED)
                onFailure(nativeFailure)
                clock += 10_001.milliseconds
            }
        testJsWebViewContext(clock) { webView }.use { context ->
            var reportedDiagnostics: JsWebViewContextRequestDiagnostics? = null
            context.invokeOnClose { reportedDiagnostics = (it as? JsWebViewContextNativeEvaluationException)?.diagnostics }
            val failure = assertFailsWith<JsWebViewContextNativeEvaluationException> { context.evaluateScript("42") }
            assertSame(nativeFailure, failure.cause)
            assertEquals("WKErrorDomain", failure.domain)
            assertEquals(5L, failure.code)
            assertEquals("eval", failure.operation)
            val diagnostics = assertNotNull(failure.diagnostics)
            assertSame(diagnostics, reportedDiagnostics)
            assertEquals(context.id, diagnostics.contextId)
            assertEquals(1, diagnostics.requestId)
            assertEquals("script-preparation", diagnostics.phase)
            assertEquals("native-evaluation-failed", diagnostics.lastEvent)
            assertEquals("native-evaluation-succeeded", diagnostics.runtimeLastEvent)
            assertEquals(10_001L, diagnostics.requestElapsedMs)
            assertEquals(10_001L, diagnostics.phaseElapsedMs)
            assertEquals(2, diagnostics.scriptChars)
            assertTrue(context.isClosed)
        }
    }

    @Test
    fun rendererTerminationAfterReplyPreservesTheValueOrTheOriginalCloseCause() =
        runTest {
            val loop = JsEventLoop(coroutineContext)
            try {
                for (closeBeforeDecode in listOf(false, true)) {
                    val failure = IllegalStateException("Renderer terminated")
                    val webView =
                        FailureReportingWebView { script, _ ->
                            reply(script, 42)
                            rendererTermination.notifyTerminated(failure)
                            if (closeBeforeDecode) testScheduler.runCurrent()
                        }
                    testJsWebViewContext { webView }.use { context ->
                        context.core.eventLoop = loop
                        jsScoped(context) {
                            if (closeBeforeDecode) {
                                assertSame(failure, assertFailsWith<IllegalStateException> { eval("42") })
                            } else {
                                assertEquals(42, eval("42").int)
                            }
                        }
                        testScheduler.runCurrent()
                        assertTrue(context.isClosed)
                        context.invokeOnClose { assertSame(failure, it) }
                    }
                }
            } finally {
                loop.cancel()
            }
        }

    @Test
    fun explicitCloseAfterAReplyPreservesTheReportedRendererFailure() =
        runTest {
            val loop = JsEventLoop(coroutineContext)
            try {
                for (closeAsync in listOf(false, true)) {
                    val failure = IllegalStateException("Renderer terminated")
                    val webView =
                        FailureReportingWebView { script, _ ->
                            reply(script, 42)
                            rendererTermination.notifyTerminated(failure)
                        }
                    val context = testJsWebViewContext { webView }
                    val causes = mutableListOf<Throwable?>()
                    context.use {
                        it.core.eventLoop = loop
                        it.invokeOnClose { cause -> causes += cause }
                        assertEquals(42, it.evaluateScript("42").use { value -> value.int })
                        if (closeAsync) it.closeAsync()
                    }
                    testScheduler.runCurrent()
                    context.invokeOnClose { causes += it }
                    assertEquals(listOf<Throwable?>(failure, failure), causes)
                }
            } finally {
                loop.cancel()
            }
        }

    @Test
    fun rendererTerminationReachesAnActiveOrIdleContext() {
        for (terminateDuringRequest in listOf(true, false)) {
            val original = IllegalStateException("Renderer terminated")
            var submissions = 0
            val webView =
                FailureReportingWebView { script, _ ->
                    submissions++
                    if (terminateDuringRequest) rendererTermination.notifyTerminated(original) else reply(script, 42)
                }
            testJsWebViewContext { webView }.use { context ->
                if (!terminateDuringRequest) {
                    assertEquals(42, context.evaluateScript("42").use { it.int })
                    webView.rendererTermination.notifyTerminated(original)
                }
                assertSame(original, assertFailsWith<IllegalStateException> { context.evaluateScript("43") })
                assertTrue(context.isClosed)
                assertEquals(1, submissions)
            }
        }
    }

    @Test
    fun aTerminatedRendererRejectsReplacementDocumentsBeforeTheirFirstSubmission() {
        val failure = IllegalStateException("Renderer terminated")
        val webView = FailureReportingWebView { _, _ -> error("Submitted to a dead renderer") }
        assertTrue(webView.rendererTermination.notifyTerminated(failure))
        assertFalse(webView.rendererTermination.notifyTerminated(IllegalStateException("Duplicate notification")))
        testJsWebViewContext { webView }.use { context ->
            assertSame(failure, assertFailsWith<IllegalStateException> { context.evaluateScript("42") })
            assertTrue(context.isClosed)
        }
    }

    @Test
    fun terminationAfterWrappingSkipsPendingScriptSubmission() {
        val failure = IllegalStateException("Renderer terminated")
        val webView =
            FailureReportingWebView { script, _ ->
                check(script != "prepared")
                onMessage("""["x",1,"prepared"]""")
                rendererTermination.notifyTerminated(failure)
            }
        testJsWebViewContext { webView }.use { context ->
            assertSame(failure, assertFailsWith<IllegalStateException> { context.evaluateScript("42") })
            assertTrue(context.isClosed)
        }
    }

    @Test
    fun preparationReplyAtExpiredDeadlineCanExecuteBeforeWaiterTimesOut() {
        val clock = TestTimeSource()
        var executions = 0
        val webView =
            FailureReportingWebView { script, _ ->
                if (script == "prepared") {
                    executions++
                    onMessage("""["r",1,42]""")
                } else {
                    clock += 10_000.milliseconds
                    onMessage("""["x",1,"prepared"]""")
                    onMessage("""["x",1,"prepared"]""")
                }
            }
        testJsWebViewContext(clock) { webView }.use { context ->
            assertEquals(42, context.evaluateScript("42").use { it.int })
            assertEquals(1, executions)
            assertFalse(context.isClosed)
        }
    }

    @Test
    fun suspendedPreparationExecutesOnceAndReturnsReadyReply() {
        val clock = TestTimeSource()
        var preparations = 0
        var executions = 0
        val source = "\"".repeat(2_000_000)
        val webView =
            FailureReportingWebView { script, _ ->
                if (script == "prepared") {
                    executions++
                    clock += 6_000.milliseconds
                    onMessage("""["r",1,42]""")
                } else {
                    preparations++
                    // The callback arrives before await begins, after a long scheduling delay.
                    clock += 150_000.milliseconds
                    onMessage("""["x",1,"prepared"]""")
                    onMessage("""["x",1,"prepared"]""")
                }
            }
        testJsWebViewContext(clock) { webView }.use { context ->
            assertEquals(42, context.evaluateScript(source).use { it.int })
            assertEquals(1, preparations)
            assertEquals(1, executions)
            assertFalse(context.isClosed)
        }
    }

    @Test
    fun timeoutDiagnosticsUseOriginalSourceAndWrappedLengths() {
        val source = "\"".repeat(2_000_000)
        for (startExecution in listOf(false, true)) {
            val clock = TestTimeSource()
            val webView =
                FailureReportingWebView { script, _ ->
                    if (script == "prepared") {
                        clock += 10_000.milliseconds
                    } else {
                        clock += 150_000.milliseconds
                        if (startExecution) onMessage("""["x",1,"prepared"]""")
                    }
                }
            testJsWebViewContext(clock) { webView }.use { context ->
                val failure = assertFailsWith<JsWebViewContextTimeoutException> { context.evaluateScript(source) }
                val snapshot = assertNotNull(failure.diagnostics)
                assertEquals(if (startExecution) "script-execution" else "script-preparation", snapshot.phase)
                assertEquals(if (startExecution) 8 else source.length, snapshot.scriptChars)
                assertContains(snapshot.toString(), "timeoutMs=${if (startExecution) 10_000 else 30_000} extensions=0")
                assertEquals(if (startExecution) 10_000L else 150_000L, snapshot.phaseElapsedMs)
                assertEquals(if (startExecution) 160_000L else 150_000L, snapshot.requestElapsedMs)
                assertTrue(context.isClosed)
            }
        }
    }

    @Test
    fun nativeFailureAfterLongDelayIsPreservedWithoutStartingExecution() {
        val clock = TestTimeSource()
        val failure = IllegalStateException("Native evaluation failed")
        val webView =
            FailureReportingWebView { _, onFailure ->
                clock += 150_000.milliseconds
                onFailure(failure)
                onMessage("""["x",1,"prepared"]""")
            }
        testJsWebViewContext(clock) { webView }.use { context ->
            assertSame(failure, assertFailsWith<IllegalStateException> { context.evaluateScript("42") })
            assertTrue(context.isClosed)
            assertTrue(webView.closed)
        }
    }

    private val observed = mutableListOf<Pair<JsWebViewContext, Throwable?>>()

    private fun createContext(webView: JsWebView): JsWebViewContext =
        testJsWebViewContext { webView }.also { context ->
            context.invokeOnClose { error -> observed += context to error }
        }

    private fun assertObservedFailure(
        context: JsWebViewContext,
        error: Throwable?,
    ) {
        assertEquals(1, observed.size)
        assertSame(context, observed.single().first)
        assertSame(error, observed.single().second)
    }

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
        createContext(webView).use { context ->
            val events = mutableListOf<String>()
            var reportedDiagnostics: JsWebViewContextTimeoutDiagnostics? = null
            context.invokeOnClose { error ->
                reportedDiagnostics = (error as? JsWebViewContextTimeoutException)?.diagnostics
                events += "failure"
            }
            context.invokeOnClose { events += "close" }
            val failure =
                assertFailsWith<JsWebViewContextTimeoutException> {
                    context.evaluateScript("globalThis.token = 'private-test-value'; 42")
                }
            assertEquals("Timed out executing JsWebViewContext", failure.message)
            assertEquals("eval", failure.operation)
            val diagnostics = assertNotNull(failure.diagnostics)
            assertSame(diagnostics, reportedDiagnostics)
            assertEquals(listOf("failure", "close"), events)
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
            assertObservedFailure(context, failure)
        }
    }

    @Test
    fun errorConversionTimeoutPreservesOriginalFailure() {
        // [model] Failure to report an exception to JavaScript must retain the original native exception.
        val original = IllegalArgumentException("Original callback failure")
        val webView = FailureReportingWebView { _, _ -> reportEvaluationEvent(JsWebViewEvaluationEvent.NATIVE_EVALUATION_SUCCEEDED) }
        createContext(webView).use { context ->
            val failure = assertFailsWith<IllegalArgumentException> { context.createError(original) }
            assertSame(original, failure)
            val timeout = assertIs<JsWebViewContextTimeoutException>(failure.suppressedExceptions.single())
            assertObservedFailure(context, timeout)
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
        val context = createContext(FailureReportingWebView { _, _ -> error("Unexpected script submission") })
        context.close()
        assertSame(original, assertFailsWith<IllegalArgumentException> { context.createError(original) })
        assertTrue(original.suppressedExceptions.isEmpty())
        assertObservedFailure(context, null)
    }

    @Test
    fun explicitCloseAsyncReportsNullCauseEvenWhenCleanupFails() =
        runTest {
            val teardown = IllegalArgumentException("WebView disposal failed")
            val webView = FailureReportingWebView(closeFailure = teardown) { script, _ -> reply(script, 42) }
            createContext(webView).use { context ->
                context.evaluateScript("42").close()
                var cleanupFailure: Throwable? = null
                val closing = context.closeAsync()
                closing.invokeOnCompletion { cleanupFailure = it }
                closing.join()

                assertSame(teardown, cleanupFailure)
                assertTrue(context.isClosed)
                assertTrue(webView.closed)
                assertObservedFailure(context, null)
                val lateCauses = mutableListOf<Throwable?>()
                context.invokeOnClose { lateCauses += it }
                assertEquals(listOf<Throwable?>(null), lateCauses)
            }
        }

    @Test
    fun observerFailureDoesNotReplaceRequestFailureOrPreventCleanup() {
        val original = IllegalStateException("Native execution failed")
        val observerFailure = IllegalArgumentException("Reporter failed")
        val teardown = IllegalArgumentException("WebView disposal failed")
        val webView = FailureReportingWebView(closeFailure = teardown) { _, onFailure -> onFailure(original) }
        createContext(webView).use { context ->
            context.invokeOnClose { throw observerFailure }
            var laterHandlerCalled = false
            context.invokeOnClose { laterHandlerCalled = true }
            assertSame(original, assertFailsWith<IllegalStateException> { context.evaluateScript("42") })
            assertObservedFailure(context, original)
            assertEquals(listOf(observerFailure), original.suppressedExceptions)
            assertEquals(listOf(teardown), observerFailure.suppressedExceptions)
            var cleanupFailure: Throwable? = null
            context.closeAsync().invokeOnCompletion { cleanupFailure = it }
            assertSame(observerFailure, cleanupFailure)
            assertTrue(laterHandlerCalled)
            assertTrue(context.isClosed)
            assertTrue(webView.closed)
        }
    }

    @Test
    fun observerCanCloseContextWithoutRepeatedNotificationOrSelfSuppression() {
        val original = IllegalStateException("Native execution failed")
        val webView = FailureReportingWebView { _, onFailure -> onFailure(original) }
        createContext(webView).use { context ->
            context.invokeOnClose { error ->
                context.close()
                throw checkNotNull(error)
            }
            assertSame(original, assertFailsWith<IllegalStateException> { context.evaluateScript("42") })
            assertObservedFailure(context, original)
            assertTrue(original.suppressedExceptions.isEmpty())
            assertTrue(context.isClosed)
            assertTrue(webView.closed)
        }
    }

    @Test
    fun disposingObserverDoesNotPreventFailureCleanup() {
        val original = IllegalStateException("Native execution failed")
        val webView = FailureReportingWebView { _, onFailure -> onFailure(original) }
        testJsWebViewContext { webView }.use { context ->
            val registration = context.invokeOnClose { error -> observed += context to error }
            registration.dispose()
            registration.dispose()
            assertSame(original, assertFailsWith<IllegalStateException> { context.evaluateScript("42") })
            assertTrue(observed.isEmpty())
            assertTrue(context.isClosed)
            assertTrue(webView.closed)
        }
    }

    @Test
    fun disposingOneRegistrationKeepsAnotherForTheSameHandler() {
        val failure = IllegalStateException("Native execution failed")
        val webView = FailureReportingWebView { _, onFailure -> onFailure(failure) }
        testJsWebViewContext { webView }.use { context ->
            val handler: (Throwable?) -> Unit = { error -> observed += context to error }
            val first = context.invokeOnClose(handler)
            val second = context.invokeOnClose(handler)
            first.dispose()
            first.dispose()

            assertSame(failure, assertFailsWith<IllegalStateException> { context.evaluateScript("42") })
            assertObservedFailure(context, failure)
            second.dispose()
        }
    }

    @Test
    fun subscriptionsOnlyObserveTheirOwnContext() {
        val firstFailure = IllegalStateException("First context failed")
        val secondFailure = IllegalStateException("Second context failed")
        val firstWebView = FailureReportingWebView { _, onFailure -> onFailure(firstFailure) }
        val secondWebView = FailureReportingWebView { _, onFailure -> onFailure(secondFailure) }
        val firstObserved = mutableListOf<Throwable?>()
        val secondObserved = mutableListOf<Throwable?>()
        testJsWebViewContext { firstWebView }.use { first ->
            testJsWebViewContext { secondWebView }.use { second ->
                first.invokeOnClose { firstObserved += it }
                second.invokeOnClose { secondObserved += it }

                assertSame(firstFailure, assertFailsWith<IllegalStateException> { first.evaluateScript("42") })
                assertSame(firstFailure, firstObserved.single())
                assertTrue(secondObserved.isEmpty())
                assertFalse(second.isClosed)

                assertSame(secondFailure, assertFailsWith<IllegalStateException> { second.evaluateScript("42") })
                assertSame(secondFailure, secondObserved.single())
                assertEquals(1, firstObserved.size)
            }
        }
    }

    @Test
    fun lateSubscriptionsReceiveOriginalCauseAfterRepeatedClosing() {
        val failure = IllegalStateException("Native execution failed")
        val webView = FailureReportingWebView { _, onFailure -> onFailure(failure) }
        createContext(webView).use { context ->
            assertSame(failure, assertFailsWith<IllegalStateException> { context.evaluateScript("42") })
            context.close()
            context.core.closeWithCause(IllegalArgumentException("Later failure"))
            val cleanup = context.closeAsync()
            assertTrue(cleanup.isCompleted)
            assertFalse(cleanup.isCancelled)
            val lateCauses = mutableListOf<Throwable?>()
            val registration = context.invokeOnClose { lateCauses += it }
            context.close()

            assertSame(failure, lateCauses.single())
            assertObservedFailure(context, failure)
            registration.dispose()
        }
    }

    @Test
    fun timeoutInNativePromiseIsReportedBeforeItsScopeIsClosed() =
        runTest {
            val webView =
                FailureReportingWebView { script, _ ->
                    if (script.contains("""dispatch(["p"]""")) {
                        val requestId = checkNotNull(Regex(""",(\d+)\);$""").find(script)).groupValues[1]
                        onMessage("""["p",$requestId,["h",8589934594],["h",8589934595],["h",12884901889]]""")
                    }
                    // Leave the promise body's eval request unanswered to trigger a real timeout.
                }
            val eventLoop = JsEventLoop(coroutineContext)
            createContext(webView).use { context ->
                // The protocol fake needs native coroutine dispatch, not the JS attachment script.
                context.core.eventLoop = eventLoop
                var promiseScope: JsPromiseScope? = null
                var scopeWasAliveAtNotification = false
                context.invokeOnClose {
                    scopeWasAliveAtNotification = promiseScope?._context === context
                }
                try {
                    jsScoped(context) {
                        JsPromise {
                            promiseScope = this
                            eval("42")
                        }.escape()
                    }
                    testScheduler.runCurrent()

                    assertSame(context, observed.single().first)
                    val timeout = assertIs<JsWebViewContextTimeoutException>(observed.single().second)
                    assertNotNull(timeout.diagnostics)
                    assertTrue(scopeWasAliveAtNotification)
                    assertTrue(context.isClosed)
                    assertTrue(webView.closed)
                } finally {
                    eventLoop.cancel()
                    testScheduler.runCurrent()
                }
            }
        }

    @Test
    fun closeFailureDoesNotReplaceRequestFailure() {
        // [model] Context teardown must not mask the request failure that caused it.
        val original = IllegalStateException("Native execution failed")
        val teardown = IllegalArgumentException("WebView disposal failed")
        val webView = FailureReportingWebView(closeFailure = teardown) { _, onFailure -> onFailure(original) }
        createContext(webView).use { context ->
            assertSame(original, assertFailsWith<IllegalStateException> { context.evaluateScript("42") })
            assertSame(teardown, original.suppressedExceptions.single())
            assertObservedFailure(context, original)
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
        createContext(webView).use { context ->
            assertSame(failure, assertFailsWith<IllegalStateException> { context.evaluateScript("42") })
            assertObservedFailure(context, failure)
            assertTrue(context.isClosed)
        }
    }

    @Test
    fun preparedScriptExecutesOnceAndOwnsItsNativeFailureCallback() {
        var executions = 0
        lateinit var failPreparation: (Throwable) -> Unit
        val webView =
            FailureReportingWebView { script, onFailure ->
                if (script == "prepared") {
                    executions++
                    failPreparation(IllegalStateException("Late preparation failure during execution"))
                    onMessage("""["r",1,42]""")
                    onMessage("""["x",1,"prepared"]""")
                } else {
                    failPreparation = onFailure
                    onMessage("""["x",1,"prepared"]""")
                    onMessage("""["x",1,"prepared"]""")
                    onFailure(IllegalStateException("Late preparation failure before execution"))
                }
            }
        createContext(webView).use { context ->
            assertEquals(42, context.evaluateScript("42").use { it.int })
            assertEquals(1, executions)
            assertFalse(context.isClosed)
            assertTrue(observed.isEmpty())
        }
    }

    @Test
    fun nativeExecutionFailureCompletesItsRequestAndClosesTheContext() {
        val failure = IllegalStateException("Native evaluation failed")
        val webView = FailureReportingWebView { _, onFailure -> onFailure(failure) }
        createContext(webView).use { context ->
            assertSame(failure, assertFailsWith<IllegalStateException> { context.evaluateScript("42") })
            assertObservedFailure(context, failure)
            assertTrue(context.isClosed)
            assertTrue(webView.closed)
        }
    }

    @Test
    fun nativeFailureOriginClosesContextRegardlessOfExceptionType() {
        val failure = JsException("Failure reported by the native callback")
        val webView = FailureReportingWebView { _, onFailure -> onFailure(failure) }
        createContext(webView).use { context ->
            assertSame(failure, assertFailsWith<JsException> { context.evaluateScript("42") })
            assertObservedFailure(context, failure)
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
        createContext(webView).use { context ->
            assertSame(failure, assertFailsWith<IllegalStateException> { context.evaluateScript("42") })
            assertFalse(context.isClosed)
            assertFalse(webView.closed)
            failSubmission = false
            assertEquals(43, context.evaluateScript("43").use { it.int })
            assertTrue(observed.isEmpty())
        }
    }

    @Test
    fun detachedSessionClosesOnlyTheContextWhoseRequestFailed() {
        lateinit var failure: JsWebViewContextDetachedException
        val webView = FailureReportingWebView { _, onFailure -> onFailure(failure) }
        val context = createContext(webView)
        failure = JsWebViewContextDetachedException(context.id)
        try {
            assertSame(failure, assertFailsWith<JsWebViewContextDetachedException> { context.evaluateScript("42") })
            assertObservedFailure(context, failure)
            assertTrue(context.isClosed)
            assertTrue(webView.closed)
        } finally {
            context.close()
        }
    }

    @Test
    fun lateNativeFailureCannotReplaceACompletedReplyOrCloseItsContext() {
        var answer = 42
        lateinit var context: JsWebViewContext
        val webView =
            FailureReportingWebView { script, onFailure ->
                reply(script, answer++)
                onFailure(IllegalStateException("Late native execution failure"))
                onFailure(JsWebViewContextDetachedException(context.id))
            }
        context = createContext(webView)
        context.use {
            assertEquals(42, context.evaluateScript("42").use { it.int })
            assertFalse(context.isClosed)
            assertEquals(43, context.evaluateScript("43").use { it.int })
            assertFalse(webView.closed)
            assertTrue(observed.isEmpty())
        }
    }
}

private class FailureReportingWebView(
    private val closeFailure: Throwable? = null,
    private val execute: FailureReportingWebView.(String, (Throwable) -> Unit) -> Unit,
) : TestJsWebView() {
    var closed = false
        private set

    var reportEvaluationEvent: (JsWebViewEvaluationEvent) -> Unit = {}
        private set

    var install: ((JsWebViewEvaluationEvent) -> Unit, (Throwable) -> Unit) -> Unit = { record, _ ->
        record(JsWebViewEvaluationEvent.NATIVE_EVALUATION_SUCCEEDED)
    }

    override fun initializeRuntime(
        onEvaluationEvent: (JsWebViewEvaluationEvent) -> Unit,
        onFailure: (Throwable) -> Unit,
    ) {
        install(onEvaluationEvent, onFailure)
    }

    override fun evaluateJavaScript(script: String) = Unit

    override fun evaluateJavaScript(
        script: String,
        onEvaluationEvent: (JsWebViewEvaluationEvent) -> Unit,
        onFailure: (Throwable) -> Unit,
    ) {
        reportEvaluationEvent = onEvaluationEvent
        onEvaluationEvent(JsWebViewEvaluationEvent.NATIVE_EVALUATION_REQUESTED)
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
