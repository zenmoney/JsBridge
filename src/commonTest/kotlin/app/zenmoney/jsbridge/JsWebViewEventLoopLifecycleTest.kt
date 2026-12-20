package app.zenmoney.jsbridge

import app.zenmoney.jsbridge.TimerProtocol.withDocument
import app.zenmoney.jsbridge.TimerProtocol.withTimerWebView
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class JsWebViewEventLoopLifecycleTest {
    @Test
    fun cancellingPendingCallsAfterFailedAttachmentDoesNotBlockTheNextLoop() = checkFailedAttachmentRecovery(cancelBeforeDelivery = true)

    @Test
    fun deliveringPendingCallsBeforeCancellationAllowsReattachment() = checkFailedAttachmentRecovery(cancelBeforeDelivery = false)

    private fun checkFailedAttachmentRecovery(cancelBeforeDelivery: Boolean) =
        runTest {
            withTimerWebView(policies = null) { context, replacement, view ->
                val first = JsEventLoop(coroutineContext)
                view.failTickExtraction = true
                assertFailsWith<IllegalStateException> { first.attachTo(context) }
                assertNull(context.eventLoop)
                assertEquals(listOf("schedule"), view.nativeEvents)
                if (!cancelBeforeDelivery) testScheduler.runCurrent()
                first.cancel()
                testScheduler.runCurrent()
                assertEquals(1, view.callbackReplies)
                replacement.attachTo(context)
                withTimeout(1_000) {
                    replacement.run()
                    replacement.runAndComplete()
                }
                assertEquals(0L, testScheduler.currentTime)
            }
        }

    @Test
    fun cancellingChildrenBeforeTimerRegistrationKeepsFutureIdleChecksWorking() =
        runTest {
            withTimerWebView(JsEventLoopPolicies()) { context, loop, view ->
                context.evaluateScript("globalThis.calls = 0; setTimeout(() => calls++, 1)").close()
                loop.coroutineContext.cancelChildren()
                testScheduler.runCurrent()
                assertEquals(1, view.callbackReplies)
                assertEquals(0, view.callbackReplyAcknowledgements)
                withTimeout(1_000) {
                    loop.run()
                    context.evaluateScript("setTimeout(() => calls++, 1)").close()
                    loop.runAndComplete()
                }
                assertEquals(1, context.evaluateScript("calls").use { it.int })
            }
        }

    @Test
    fun cancellingChildrenPreservesAClearDeliveredBeforeItsRegistration() =
        runTest {
            withTimerWebView(JsEventLoopPolicies()) { context, loop, view ->
                view.delayTimerNotifications = true
                context.evaluateScript("clearInterval(setInterval(() => {}, 10))").close()
                assertEquals(listOf("schedule", "cancel"), view.nativeEvents)
                view.onMessage(view.delayedNotifications.removeLast())
                loop.coroutineContext.cancelChildren()
                testScheduler.runCurrent()

                view.flushTimerNotifications()
                testScheduler.runCurrent()
                view.resetTraffic()
                withTimeout(100) { loop.runAndComplete() }
                assertEquals(0, view.blockingFunctionCalls)
            }
        }

    @Test
    fun replacementTimersAfterLoopCompletionReleaseTheirCallbacksWithoutSchedulingRejections() =
        runTest {
            withTimerWebView(policies = null) { context, loop, view ->
                context.evaluateScript(jsCaptureTimerMaps).close()
                loop.attachTo(context)
                context.evaluateScript("globalThis.Map = __originalMap").close()
                assertEquals(1, context.evaluateScript("__timerMaps.length").use { it.int })
                loop.runAndComplete()
                view.resetTraffic()
                context.evaluateScript("for (let i = 0; i < 100; ++i) setTimeout(() => {}, 0)").close()
                // Bound any recursive scheduling by the rejection observer before delivering the replies.
                context.evaluateScript(jsBoundTimerScheduling).close()
                testScheduler.runCurrent()
                assertEquals(0, context.evaluateScript("__timerMaps[0].size").use { it.int })
                assertEquals(0, context.evaluateScript("__timerScheduleCount").use { it.int })
                assertEquals(100, view.callbackReplies)
                assertEquals(0, view.callbackReplyAcknowledgements)
            }
        }

    @Test
    fun lateWakeupAfterCompletionReleasesQueuesWithoutChangingOrdinaryCallbackResults() =
        runTest {
            withTimerWebView(JsEventLoopPolicies()) { context, loop, view ->
                var called = false
                context.globalThis["ordinary"] =
                    JsFunction(context) {
                        called = true
                        JsUndefined()
                    }
                view.resetTraffic()
                loop.runAndComplete()
                assertEquals(1, view.schedulerRequests)
                view.resetTraffic()
                view.delayCallbackReplies = true
                context.captureReplacementQueues()
                context.evaluateScript("ordinary().then(value => { globalThis.wasUndefined = value === undefined; })").close()
                testScheduler.runCurrent()
                assertEquals("1,1", context.queueSizes())
                view.flushCallbackReplies()
                assertEquals("0,0", context.queueSizes())
                assertFalse(called)
                assertTrue(context.evaluateScript("wasUndefined").use { it.boolean })
                assertEquals(listOf("queued"), view.nativeEvents)
                assertEquals(2, view.callbackReplies)
                assertEquals(0, view.callbackReplyAcknowledgements)
                assertEquals(0, view.schedulerRequests)
            }
        }

    @Test
    fun cancellingChildrenPreservesTheWakeupNeededToResolveAPromise() =
        runTest {
            withTimerWebView(JsEventLoopPolicies()) { context, loop, view ->
                var ordinaryCalled = false
                context.globalThis["ordinary"] =
                    JsFunction(context) {
                        ordinaryCalled = true
                        JsUndefined()
                    }
                context.evaluateScript("ordinary(); new Promise(resolve => setImmediate(() => resolve(42)))").use { promise ->
                    assertEquals(listOf("queued"), view.nativeEvents)
                    loop.coroutineContext.cancelChildren()
                    testScheduler.runCurrent()
                    assertFalse(ordinaryCalled)
                    assertEquals(2, view.callbackReplies)
                    val result = async(start = CoroutineStart.UNDISPATCHED) { promise.awaitEscaped().use { it.int } }
                    withTimeout(1_000) {
                        loop.run()
                        assertEquals(42, result.await())
                    }
                }
            }
        }

    @Test
    fun cancellingChildrenPreservesTheLastObservedTimerNotification() =
        runTest {
            withTimerWebView { context, loop, _ ->
                context.evaluateScript("globalThis.timer = setInterval(() => {}, 100)").close()
                val running = async { loop.run() }
                testScheduler.runCurrent()
                assertFalse(running.isCompleted)
                context.evaluateScript("clearInterval(timer)").close()
                loop.coroutineContext.cancelChildren()
                testScheduler.runCurrent()
                assertTrue(running.isCompleted)
                running.await()
            }
        }

    private fun JsContext.captureReplacementQueues() {
        evaluateScript(
            """
            globalThis.queues = [];
            const callback = () => {};
            // Keep the two queue objects so we can inspect retention after shutdown.
            const push = Array.prototype.push;
            Array.prototype.push = function (item) {
                if (item && item.callback === callback) push.call(queues, this);
                return push.apply(this, arguments);
            };
            try {
                setImmediate(callback);
                process.nextTick(callback);
            } finally {
                Array.prototype.push = push;
            }
            """.trimIndent(),
        ).close()
    }

    private fun JsContext.queueSizes() = evaluateScript("queues.map(q => q.length).join(',')").use { it.string }

    @Test
    fun cancellingTheLoopReleasesTimersAndQueuedCallbacksInOneAsynchronousCall() =
        runTest {
            withTimerWebView(policies = null) { context, loop, view ->
                context.evaluateScript(jsCaptureTimerMaps).close()
                loop.attachTo(context)
                view.delayCallbackReplies = true
                context.evaluateScript("globalThis.Map = __originalMap; setInterval(() => {}, 100); setTimeout(() => {}, 100)").close()
                context.captureReplacementQueues()
                testScheduler.runCurrent()
                assertEquals(2, context.evaluateScript("__timerMaps[0].size").use { it.int })
                assertEquals("1,1", context.queueSizes())
                view.resetTraffic()
                loop.cancel()
                withTimeout(1_000) { loop.run() }
                view.flushCallbackReplies()
                assertEquals(1, view.functionCalls)
                assertEquals(0, view.blockingFunctionCalls)
                assertEquals(0, context.evaluateScript("__timerMaps[0].size").use { it.int })
                assertEquals("0,0", context.queueSizes())
                for (api in listOf("setTimeout", "setInterval", "setImmediate", "process.nextTick")) {
                    val failure = assertFailsWith<JsException> { context.evaluateScript("$api(() => {})") }
                    assertEquals("JsEventLoop is closed", failure.message)
                }
                assertEquals(emptyList(), view.nativeEvents)
            }
        }

    @Test
    fun repeatedChildCancellationCannotDiscardPendingTimerCleanup() =
        runTest {
            withTimerWebView(policies = null) { context, loop, view ->
                context.evaluateScript(jsCaptureTimerMaps).close()
                loop.attachTo(context)
                context.evaluateScript("globalThis.Map = __originalMap; for (let i = 0; i < 10; ++i) setInterval(() => {}, 100)").close()
                testScheduler.runCurrent()
                assertEquals(10, context.evaluateScript("__timerMaps[0].size").use { it.int })
                view.resetTraffic()
                loop.coroutineContext.cancelChildren()
                loop.coroutineContext.cancelChildren()
                withTimeout(1_000) { loop.run() }
                assertEquals(2, view.functionCalls)
                assertEquals(emptyList(), view.nativeEvents)
                assertEquals(0, view.blockingFunctionCalls)
                assertEquals(0, context.evaluateScript("__timerMaps[0].size").use { it.int })
            }
        }

    @Test
    fun completingAfterChildCancellationReleasesAlreadyRegisteredTimers() =
        runTest {
            withTimerWebView(policies = null) { context, loop, view ->
                context.evaluateScript(jsCaptureTimerMaps).close()
                loop.attachTo(context)
                context.evaluateScript("globalThis.Map = __originalMap; setInterval(() => {}, 100)").close()
                testScheduler.runCurrent()
                assertEquals(1, context.evaluateScript("__timerMaps[0].size").use { it.int })
                loop.coroutineContext.cancelChildren()
                view.resetTraffic()
                loop.runAndComplete()
                assertEquals(0, view.blockingFunctionCalls)
                assertEquals(0, context.evaluateScript("__timerMaps[0].size").use { it.int })
            }
        }

    @Test
    fun failingTimerReleasesOtherReplacementTimers() =
        runTest {
            val loop = JsEventLoop(coroutineContext)
            try {
                withDocument(loop, policies = null) { context, _ ->
                    context.evaluateScript(jsCaptureTimerMaps).close()
                    loop.attachTo(context)
                    context
                        .evaluateScript(
                            """
                            globalThis.Map = __originalMap;
                            setTimeout(() => {}, 60000);
                            setInterval(() => { throw new Error('timer failed') }, 1);
                            """.trimIndent(),
                        ).close()
                    val failure = assertFailsWith<JsException> { withTimeout(1_000) { loop.run() } }
                    assertEquals("timer failed", failure.message)
                    assertEquals(0, context.evaluateScript("__timerMaps[0].size").use { it.int })
                }
            } finally {
                loop.cancel()
            }
        }

    @Test
    fun closingTheDocumentReleasesTheIntervalWithoutPolling() = checkIntervalShutdown(rendererFailure = false)

    @Test
    fun rendererTerminationReleasesTheIntervalWithoutPolling() = checkIntervalShutdown(rendererFailure = true)

    private fun checkIntervalShutdown(rendererFailure: Boolean) =
        runTest {
            withTimerWebView { context, loop, view ->
                context.evaluateScript("setInterval(() => {}, 30000)").close()
                val running = async { loop.run() }
                testScheduler.runCurrent()
                assertFalse(running.isCompleted)
                view.resetTraffic()
                if (rendererFailure) {
                    view.rendererTermination.notifyTerminated(IllegalStateException("Renderer stopped"))
                } else {
                    context.closeAsync().join()
                }
                withTimeout(1_000) { running.await() }
                assertTrue(context.isClosed)
                assertEquals(0, view.schedulerRequests)
            }
        }

    @Test
    fun navigationWithoutAnEventLoopRejectsTheNextRequestBeforeSubmission() =
        runTest {
            withTimerWebView(policies = null) { context, _, webView ->
                context.evaluateScript("42").close()
                webView.onDocumentDetached()
                webView.onNextRequest = { error("Submitted a request to the replacement document") }
                val failure = assertFailsWith<JsWebViewContextDetachedException> { context.evaluateScript("43") }
                assertEquals(context.id, failure.contextId)
                assertTrue(context.isClosed)
            }
        }

    @Test
    fun navigationBeforeAttachmentClosesTheDocumentOnTheFirstIdleCheck() =
        runTest {
            withTimerWebView(policies = null) { context, loop, webView ->
                context.evaluateScript("42").close()
                val causes = mutableListOf<Throwable?>()
                context.invokeOnClose { causes += it }
                webView.onDocumentDetached()
                webView.onNextRequest = { error("Submitted a request to the replacement document") }
                val keep = TimerProtocol.keep
                loop.attachTo(context, JsEventLoopPolicies(keep, keep, keep))
                withTimeout(1_000) {
                    loop.run()
                    assertTrue(context.isClosed)
                    assertTrue(causes.single() is JsWebViewContextDetachedException)
                    loop.runAndComplete()
                }
            }
        }

    @Test
    fun navigationDuringIdleCheckReleasesANewPromiseAwaiter() =
        runTest {
            withTimerWebView { context, loop, webView ->
                JsEngineContext().use { plugin ->
                    loop.attachTo(plugin)
                    val forward = webView.onMessage
                    val replies = mutableListOf<String>()
                    webView.onMessage = { message ->
                        if (message.startsWith("""["r",""")) replies += message else forward(message)
                    }
                    val running = async { loop.run() }
                    testScheduler.runCurrent()
                    webView.onMessage = forward
                    assertEquals(1, replies.size)

                    context.evaluateScript("new Promise(() => {})").use { promise ->
                        val waiting = async(start = CoroutineStart.UNDISPATCHED) { runCatching { promise.awaitEscaped() } }
                        plugin.evaluateScript("globalThis.called = false; setTimeout(() => { called = true }, 1)").close()
                        webView.onDocumentDetached()
                        testScheduler.advanceTimeBy(2)
                        assertTrue(plugin.evaluateScript("called").use { it.boolean })

                        // Release the idle check started before the awaiter, navigation and timer.
                        forward(replies.single())
                        withTimeout(1_000) { running.await() }
                        assertTrue(context.isClosed)
                        assertTrue(waiting.await().exceptionOrNull() is JsWebViewContextDetachedException)
                    }
                }
            }
        }

    @Test
    fun cancellingChildrenPreservesNativeFailureUnlessTheContextAlreadyClosed() =
        runTest {
            for (closeFirst in listOf(false, true)) {
                withTimerWebView { context, loop, view ->
                    val failure = IllegalStateException("Native evaluation failed")
                    val causes = mutableListOf<Throwable?>()
                    context.invokeOnClose { causes += it }
                    view.onNextRequest = { reject ->
                        reject(failure)
                        loop.coroutineContext.cancelChildren()
                        if (closeFirst) context.closeAsync()
                    }
                    withTimeout(1_000) { loop.run() }
                    assertTrue(context.isClosed)
                    assertSame(if (closeFirst) null else failure, causes.single())
                }
            }
        }

    @Test
    fun idleCheckDetachmentUnblocksAConcurrentSynchronousRequest() =
        runTest {
            withTimerWebView { context, loop, webView ->
                lateinit var failIdleCheck: (Throwable) -> Unit
                webView.onNextRequest = { failIdleCheck = it }
                val running = async { loop.run() }
                testScheduler.runCurrent()

                // The idle check reports loss of the bridge while the dispatcher is making
                // another call. The other call never gets its own reply from the old document.
                webView.onNextRequest = { failIdleCheck(JsWebViewContextDetachedException(context.id)) }
                assertFailsWith<JsWebViewContextDetachedException> { context.evaluateScript("42").close() }
                withTimeout(1_000) { running.await() }
            }
        }

    @Test
    fun detachmentAfterIdleCheckTimeoutReleasesAPromiseAwaiter() =
        runTest {
            withTimerWebView { context, loop, webView ->
                context.evaluateScript("new Promise(() => {})").use { promise ->
                    lateinit var failIdleCheck: (Throwable) -> Unit
                    webView.onNextRequest = { failIdleCheck = it }
                    val running = async { loop.run() }
                    testScheduler.runCurrent()
                    val waiting = async(start = CoroutineStart.UNDISPATCHED) { runCatching { promise.awaitEscaped() } }
                    testScheduler.advanceTimeBy(10_001)
                    assertFalse(context.isClosed)
                    failIdleCheck(JsWebViewContextDetachedException(context.id))
                    withTimeout(1_000) { running.await() }
                    assertTrue(waiting.await().exceptionOrNull() is JsWebViewContextDetachedException)
                }
            }
        }

    @Test
    fun detachmentAfterIdleCheckTimeoutStopsWaitingForAnObservedInterval() =
        runTest {
            withTimerWebView { context, loop, webView ->
                context.evaluateScript("setInterval(() => {}, 100)").close()
                testScheduler.runCurrent()
                assertDetachmentAfterIdleCheckTimeout(context, loop, webView)
            }
        }

    private suspend fun TestScope.assertDetachmentAfterIdleCheckTimeout(
        context: JsWebViewContext,
        loop: JsEventLoop,
        webView: TimerProtocolWebView,
    ) {
        lateinit var failIdleCheck: (Throwable) -> Unit
        webView.onNextRequest = { failIdleCheck = it }
        val running = async { loop.run() }
        testScheduler.advanceTimeBy(10_001)
        assertFalse(context.isClosed, "Timeout alone should not close the context")
        assertFalse(running.isCompleted)

        failIdleCheck(JsWebViewContextDetachedException(context.id))
        withTimeout(1_000) { running.await() }
        assertTrue(context.isClosed)
    }

    @Test
    fun detachmentDuringObserverDisposalDoesNotSkipOtherDocuments() =
        runTest {
            // Closing a context can synchronously detach it from the list being drained.
            val loop = JsEventLoop(UnconfinedTestDispatcher(testScheduler))
            withDocument(loop) { first, firstView ->
                withDocument(loop) { second, secondView ->
                    firstView.detachOnNextRequest(first.id)
                    secondView.detachOnNextRequest(second.id)
                    loop.cancel()
                    withTimeout(1_000) { loop.run() }
                    for (context in listOf(first, second)) {
                        assertTrue(context.isClosed)
                        context.invokeOnClose { assertTrue(it is JsWebViewContextDetachedException) }
                    }
                }
            }
        }

    @Test
    fun aLostWebViewDuringIdleCheckDoesNotCancelOtherContextsOrTheirTimers() =
        assertOtherTimersSurvive { context, webView ->
            webView.detachOnNextRequest(context.id)
        }

    @Test
    fun rendererLossDuringIdleCheckDoesNotCancelOtherTimers() =
        assertOtherTimersSurvive { _, webView ->
            webView.onNextRequest = { webView.rendererTermination.notifyTerminated(IllegalArgumentException("Renderer failed")) }
        }

    @Test
    fun rendererLossDuringSuspendingPromiseEvaluationDoesNotCancelOtherTimers() =
        assertOtherTimersSurvive { context, webView ->
            jsScoped(context) {
                JsPromise {
                    yield()
                    webView.onNextRequest = { webView.rendererTermination.notifyTerminated(IllegalStateException("Renderer failed")) }
                    eval("42")
                }
            }
        }

    @Test
    fun closingAfterDetachmentBeforeIdleCheckResumesDoesNotCancelOtherTimers() =
        assertOtherTimersSurvive { context, webView ->
            webView.onNextRequest = { onFailure ->
                onFailure(JsWebViewContextDetachedException(context.id))
                context.closeAsync()
            }
        }

    @Test
    fun navigationReleasesSuspendedProducerWithoutCancellingOtherTimers() =
        assertOtherTimersSurvive { context, webView ->
            jsScoped(context) {
                JsPromise {
                    webView.onDocumentDetached()
                    awaitCancellation()
                }
            }
        }

    @Test
    fun detachingDuringPromiseEvalDoesNotCancelOtherTimers() =
        assertOtherTimersSurvive { context, webView ->
            jsScoped(context) {
                JsPromise {
                    webView.detachOnNextRequest(context.id)
                    eval("42")
                }
            }
        }

    @Test
    fun detachingAcrossCoroutineBoundaryDoesNotCancelOtherTimers() =
        assertOtherTimersSurvive { context, webView ->
            jsScoped(context) {
                JsPromise {
                    coroutineScope {
                        yield()
                        webView.detachOnNextRequest(context.id)
                        eval("42")
                    }
                }
            }
        }

    @Test
    fun detachingDuringPromiseResolutionDoesNotCancelOtherTimers() =
        assertOtherTimersSurvive { context, webView ->
            jsScoped(context) {
                JsPromise {
                    webView.detachOnNextRequest(context.id)
                    JsNumber(42)
                }
            }
        }

    @Test
    fun detachingDuringNativeCallbackDoesNotCancelOtherTimers() =
        assertOtherTimersSurvive { context, webView ->
            jsScoped(context) {
                context.globalThis["nativeCallback"] =
                    JsFunction {
                        webView.detachOnNextRequest(context.id)
                        eval("42")
                    }
                eval("nativeCallback()")
            }
        }

    @Test
    fun closingWebViewDuringIdleCheckDoesNotCancelOtherContextsOrTheirTimers() =
        assertOtherTimersSurvive { context, webView -> webView.onNextRequest = { context.closeAsync() } }

    @Test
    fun closingWebViewBeforeReturningASingletonDoesNotCancelOtherTimers() {
        for (returnNull in listOf(false, true)) {
            assertOtherTimersSurvive { context, _ ->
                jsScoped(context) {
                    context.globalThis["closeWebView"] =
                        JsFunction {
                            val result = if (returnNull) JsNull() else JsUndefined()
                            context.close()
                            result
                        }
                    eval("closeWebView()")
                }
            }
        }
    }

    @Test
    fun closingDuringEvalInSuspendingPromiseDoesNotCancelOtherTimers() =
        assertOtherTimersSurvive { context, webView ->
            jsScoped(context) {
                JsPromise {
                    webView.onNextRequest = { context.closeAsync() }
                    eval("42")
                }
            }
        }

    @Test
    fun closingBeforePromiseExecutorRunsSkipsTheProducer() =
        assertOtherTimersSurvive { context, _ ->
            jsScoped(context) {
                JsPromise { error("Queued producer started after close") }
                JsPromise(start = CoroutineStart.UNDISPATCHED) { error("Producer started before receiving its callbacks") }
            }
            context.closeAsync()
        }

    @Test
    fun closingTheOwnerCancelsNestedAsyncAndKeepsOtherContextsRunning() =
        runTest {
            withTimerWebView { owner, loop, _ ->
                JsEngineContext().use { other ->
                    loop.attachTo(other)
                    var started = false
                    var stopped = false
                    jsScoped(owner) {
                        JsPromise {
                            async {
                                started = true
                                try {
                                    awaitCancellation()
                                } finally {
                                    stopped = true
                                }
                            }.await()
                        }
                    }
                    testScheduler.runCurrent()
                    assertTrue(started)
                    owner.closeAsync().join()
                    withTimeout(1_000) {
                        jsScoped(other) { assertEquals(42, JsPromise { JsNumber(42) }.await().int) }
                        loop.runAndComplete()
                    }
                    assertTrue(stopped)
                }
            }
        }

    @Test
    fun closingWhilePromiseIsSuspendedReleasesItsEventLoopJob() =
        runTest {
            withTimerWebView { context, eventLoop, _ ->
                var started = false
                jsScoped(context) {
                    JsPromise {
                        started = true
                        awaitCancellation()
                    }
                }
                testScheduler.runCurrent()
                assertTrue(started)
                context.closeAsync()

                withTimeout(1_000) { eventLoop.runAndComplete() }
            }
        }

    private fun assertOtherTimersSurvive(interruptWebView: (JsWebViewContext, TimerProtocolWebView) -> Unit) =
        runTest {
            withTimerWebView { context, eventLoop, webView ->
                JsEngineContext().use { plugin ->
                    eventLoop.attachTo(plugin)
                    plugin.evaluateScript("globalThis.timerFinished = false; setTimeout(() => { timerFinished = true; }, 1)").close()
                    interruptWebView(context, webView)

                    withTimeout(1_000) { eventLoop.run() }

                    assertTrue(context.isClosed)
                    assertFalse(plugin.isClosed)
                    assertTrue(plugin.evaluateScript("timerFinished").use { it.boolean })
                    assertTrue(eventLoop.coroutineContext[Job]!!.isActive)
                }
            }
        }

    @Test
    fun detachmentReleasesAnAwaiterWhileThePluginIsRunning() =
        runTest {
            withTimerWebView { context, loop, webView ->
                JsEngineContext().use { plugin ->
                    loop.attachTo(plugin)
                    plugin.evaluateScript("setTimeout(() => {}, 1)").close()
                    val running = async { loop.run() }
                    testScheduler.runCurrent()

                    context.evaluateScript("new Promise(() => {})").use { promise ->
                        val waiting = async(start = CoroutineStart.UNDISPATCHED) { runCatching { promise.awaitEscaped() } }
                        webView.onDocumentDetached()
                        withTimeout(1_000) { running.await() }
                        assertTrue(waiting.await().exceptionOrNull() is JsWebViewContextDetachedException)
                        assertTrue(context.isClosed)
                    }
                }
            }
        }
}
