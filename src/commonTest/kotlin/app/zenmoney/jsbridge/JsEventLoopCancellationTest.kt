package app.zenmoney.jsbridge

import app.zenmoney.jsbridge.TimerProtocol.withDocument
import app.zenmoney.jsbridge.TimerProtocol.withTimerWebView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

class JsEventLoopCancellationTest {
    @Test
    fun attachingToACompletedLoopDiscardsWorkQueuedDuringInstallation() =
        runTest {
            JsEngineContext().use { context ->
                val loop = JsEventLoop(coroutineContext)
                loop.runAndComplete()
                context
                    .evaluateScript(
                        """
                        Object.defineProperty(globalThis, "process", { configurable: true, get() {
                            setImmediate(() => {});
                            return {};
                        }});
                        """.trimIndent(),
                    ).close()
                loop.attachTo(context)
                val failure = assertFailsWith<JsException> { context.evaluateScript("setImmediate(() => {})") }
                assertEquals("JsEventLoop is closed", failure.message)
            }
        }

    @Test
    fun fractionalDelaysKeepTheirWholeMilliseconds() =
        runTest {
            withEngineEventLoop { context, loop ->
                context
                    .evaluateScript(
                        """
                        globalThis.calls = [];
                        setTimeout(() => calls.push("timeout"), 2500.5);
                        const interval = setInterval(() => {
                            calls.push("interval");
                            if (calls.length >= 3) clearInterval(interval);
                        }, 2000.9);
                        """.trimIndent(),
                    ).close()
                loop.runAndComplete()
                assertEquals("interval,timeout,interval", context.evaluateScript("calls.join(',')").use { it.string })
                assertEquals(4000L, testScheduler.currentTime)
            }
        }

    @Test
    fun retryAfterThrowingNextTickPreservesTheQueueAndNestedCallbacks() =
        runTest {
            withEngineEventLoop { context, loop ->
                context
                    .evaluateScript(
                        """
                        globalThis.calls = [];
                        for (let i = 0; i < 3000; ++i) process.nextTick(() => {
                            calls.push(i);
                            if (i === 1800) {
                                process.nextTick(() => calls.push(3000));
                                throw new Error("stop");
                            }
                        });
                        """.trimIndent(),
                    ).close()
                assertEquals("stop", assertFailsWith<JsException> { loop.run() }.message)
                assertEquals(1801, context.evaluateScript("calls.length").use { it.int })
                loop.runAndComplete()
                assertTrue(context.evaluateScript("calls.length === 3001 && calls.every((n, i) => n === i)").use { it.boolean })
            }
        }

    @Test
    fun cancellingChildrenInsideAnInstallationGetterReleasesTheTimer() =
        runTest(UnconfinedTestDispatcher()) {
            JsEngineContext().use { context ->
                val loop = JsEventLoop(coroutineContext)
                try {
                    context.globalThis["cancelJobs"] =
                        JsFunction(context) {
                            loop.coroutineContext.cancelChildren()
                            JsUndefined()
                        }
                    context.evaluateScript(jsCaptureTimerMaps).close()
                    context
                        .evaluateScript(
                            """
                            Object.defineProperty(globalThis, "process", { configurable: true, get() {
                                setInterval(() => {}, 1000);
                                cancelJobs();
                                return {};
                            }});
                            """.trimIndent(),
                        ).close()
                    loop.attachTo(context)
                    assertEquals(0, context.evaluateScript("__timerMaps[0].size").use { it.int })
                    withTimeout(100) { loop.runAndComplete() }
                } finally {
                    loop.cancel()
                }
            }
        }

    @Test
    fun drainedQueueStopsWaitingForItsOutstandingConfirmation() =
        runTest {
            withTimerWebView(JsEventLoopPolicies()) { context, loop, view ->
                val child = loop.launch(start = CoroutineStart.LAZY) { error("The owner did not start this child") }
                context.evaluateScript("globalThis.id = setImmediate(() => {})").close()
                testScheduler.runCurrent()
                val releaseClear = view.holdMessage { it.contains("\"drained\"") }
                context.evaluateScript("clearImmediate(id)").close()
                val releaseRead = view.holdReply()
                val running = async { loop.runAndComplete() }
                testScheduler.runCurrent()
                releaseClear()
                testScheduler.runCurrent()
                assertFalse(running.isCompleted)
                child.cancel()
                withTimeout(1_000) { running.await() }
                releaseRead()
            }
        }

    @Test
    fun clearingAnIntervalDuringDelayConversionDoesNotRegisterIt() =
        runTest {
            withTimerWebView(JsEventLoopPolicies()) { context, loop, view ->
                context
                    .evaluateScript(
                        """
                        const previous = setImmediate(() => {});
                        clearImmediate(previous);
                        setInterval(() => {}, { valueOf() {
                            clearInterval(previous + 1);
                            return 100000;
                        }});
                        """.trimIndent(),
                    ).close()
                withTimeout(1_000) { loop.runAndComplete() }
                assertEquals(emptyList(), view.nativeEvents)
                assertEquals(0, view.blockingFunctionCalls)
            }
        }

    @Test
    fun aDelayedUnrelatedCallDoesNotDelayTimerCancellation() =
        runTest {
            withTimerWebView(JsEventLoopPolicies()) { context, loop, view ->
                context.globalThis["native"] = JsFunction(context) { JsUndefined() }
                val release = view.holdMessage { it.startsWith("""["f",""") }
                context.evaluateScript("native(); clearInterval(setInterval(() => {}, 1))").close()
                testScheduler.advanceTimeBy(5)
                release()
                withTimeout(1_000) { loop.run() }
                assertEquals(0, view.blockingFunctionCalls)
            }
        }

    @Test
    fun timerCancellationWithoutOrderedNotificationsFollowsRegistration() =
        runTest {
            withTimerWebView(null) { context, loop, view ->
                context.evaluateScript("delete $JS_RUNTIME_BRIDGE.asNotification").close()
                loop.attachTo(context)
                view.delayTimerNotifications = true
                context.evaluateScript("clearInterval(setInterval(() => {}, 100000))").close()
                assertEquals(listOf("schedule"), view.nativeEvents)
                view.flushTimerNotifications()
                withTimeout(1_000) { loop.run() }
                assertEquals(listOf("schedule", "cancel"), view.nativeEvents)
                assertEquals(0L, testScheduler.currentTime)
                assertEquals(0, view.blockingFunctionCalls)
            }
        }

    @Test
    fun interruptedIdleCheckCannotLoseACancellationDeliveredBeforeRegistration() =
        runTest {
            withTimerWebView(JsEventLoopPolicies()) { context, loop, view ->
                JsEngineContext().use { plugin ->
                    loop.attachTo(plugin)
                    val oldSnapshot = view.holdReply()
                    val running = async { loop.run() }
                    testScheduler.runCurrent()
                    plugin.evaluateScript("setImmediate(() => {})").close()
                    view.delayTimerNotifications = true
                    context.evaluateScript("clearInterval(setInterval(() => {}, 100000))").close()
                    assertEquals(listOf("schedule", "cancel"), view.nativeEvents.takeLast(2))
                    view.onMessage(view.delayedNotifications.removeLast())
                    oldSnapshot()
                    testScheduler.runCurrent()
                    view.flushTimerNotifications()
                    withTimeout(1_000) { running.await() }
                    assertEquals(0L, testScheduler.currentTime)
                    assertEquals(0, view.blockingFunctionCalls)
                }
            }
        }

    @Test
    fun completionListenerRunsBeforeCallersOnOtherDispatchersResume() =
        runTest {
            val loop = JsEventLoop(StandardTestDispatcher(testScheduler))
            val events = mutableListOf<String>()
            loop.onCompletion = { _, _ -> events += "listener" }
            val caller =
                async(UnconfinedTestDispatcher(testScheduler), start = CoroutineStart.UNDISPATCHED) {
                    loop.runAndComplete()
                    events += "returned"
                }
            caller.await()
            assertEquals(listOf("listener", "returned"), events)
        }

    @Test
    fun throwingCompletionListenerReleasesAllWaitersAndPreservesTheOriginalFailure() =
        runTest {
            for (cause in listOf(null, IllegalArgumentException("cancelled"))) {
                val loop = JsEventLoop(coroutineContext)
                val failure = IllegalStateException("listener")
                loop.onCompletion = { _, _ -> throw failure }
                if (cause != null) loop.cancel(cause)
                val first = async { runCatching { loop.runAndComplete() }.exceptionOrNull() }
                val second = async { runCatching { loop.run() }.exceptionOrNull() }
                assertSame(cause ?: failure, first.await())
                assertSame(cause ?: failure, second.await())
                if (cause != null) assertSame(failure, cause.suppressedExceptions.single())
            }
        }

    @Test
    fun cancellingRunDoesNotStrandATimerResolvingAPromise() =
        runTest {
            withEngineEventLoop { context, loop ->
                context.evaluateScript("new Promise(resolve => setTimeout(() => resolve(42), 0))").use { promise ->
                    val result = async(start = CoroutineStart.UNDISPATCHED) { promise.awaitEscaped().use { it.int } }
                    val running = launch { loop.run() }
                    // Cancel the waiter in the dispatcher turn immediately after the timer fires.
                    launch {
                        yield()
                        running.cancel()
                    }
                    testScheduler.advanceUntilIdle()
                    assertTrue(running.isCancelled)
                    assertTrue(result.isCompleted, "The timer must not require another run()")
                    assertEquals(42, result.await())
                }
            }
        }

    @Test
    fun timersKeepTheirOrderAcrossNextTickMicrotasks() =
        runTest {
            withEngineEventLoop { context, loop ->
                context
                    .evaluateScript(
                        """
                        globalThis.calls = [];
                        let remaining = 150;
                        function work() {
                            if (--remaining > 0) Promise.resolve().then(() => process.nextTick(work));
                        }
                        process.nextTick(work);
                        for (let i = 1; i <= 3; i++) setTimeout(() => calls.push(i), 0);
                        """.trimIndent(),
                    ).close()
                testScheduler.runCurrent()
                assertEquals("1,2,3", context.evaluateScript("calls.join(',')").use { it.string })
                loop.runAndComplete()
            }
        }

    @Test
    fun timerFailureCancelsTheLoopEvenWhenAnotherCallbackIsReady() =
        runTest {
            for (schedule in listOf("setTimeout", "setInterval")) {
                for (count in listOf(0, 200)) {
                    JsEngineContext().use { context ->
                        val loop = JsEventLoop(coroutineContext).apply { attachTo(context) }
                        try {
                            context
                                .evaluateScript(
                                    """
                                    globalThis.calls = 0;
                                    let remaining = $count;
                                    function work() { if (--remaining > 0) setImmediate(work); }
                                    if (remaining) setImmediate(work);
                                    const id = $schedule(() => {
                                        if (++calls === 1) throw Error("boom");
                                        clearInterval(id);
                                    }, 0);
                                    setTimeout(() => calls++, 5);
                                    """.trimIndent(),
                                ).close()

                            assertEquals("boom", assertFailsWith<JsException> { loop.runAndComplete() }.message)
                            testScheduler.advanceUntilIdle()
                            assertFalse(loop.coroutineContext[Job]!!.isActive)
                            assertEquals(1, context.evaluateScript("calls").use { it.int })
                        } finally {
                            loop.cancel()
                        }
                    }
                }
            }
        }

    @Test
    fun changingCallbackReceiverDoesNotAffectTheNextInterval() =
        runTest {
            withEngineEventLoop { context, loop ->
                context
                    .evaluateScript(
                        """
                        globalThis.calls = 0;
                        const timer = setInterval(function () {
                            this.callback = null;
                            if (++calls === 2) clearInterval(timer);
                        }, 1);
                        """.trimIndent(),
                    ).close()
                withTimeout(1_000) { loop.runAndComplete() }
                assertEquals(2, context.evaluateScript("calls").use { it.int })
            }
        }

    @Test
    fun intervalCanFireAgainWhileItsImmediateCallbacksKeepRunning() =
        runTest {
            for (beforeRun in listOf(false, true)) {
                withEngineEventLoop { context, eventLoop ->
                    context
                        .evaluateScript(
                            """
                            globalThis.ticks = 0;
                            globalThis.polls = 0;
                            function poll() {
                                if (ticks < 2 && ++polls < 500) setImmediate(poll);
                            }
                            const id = setInterval(() => {
                                if (++ticks === 1) setImmediate(poll);
                                else clearInterval(id);
                            }, 0);
                            """.trimIndent(),
                        ).close()
                    if (beforeRun) testScheduler.advanceUntilIdle()
                    eventLoop.runAndComplete()
                    assertEquals(2, context.evaluateScript("ticks").use { it.int })
                    assertTrue(context.evaluateScript("polls < 500").use { it.boolean })
                }
            }
        }

    @Test
    fun cancellingChildrenInsideImmediateDoesNotCancelTheCaller() =
        runTest {
            for (complete in listOf(false, true)) {
                withEngineEventLoop { context, loop ->
                    context.globalThis["cancelChildren"] =
                        JsFunction(context) {
                            loop.coroutineContext.cancelChildren()
                            JsUndefined()
                        }
                    context
                        .evaluateScript(
                            """
                            globalThis.calls = 0;
                            setImmediate(cancelChildren);
                            for (let i = 0; i < 40; ++i) setImmediate(() => calls++);
                            """.trimIndent(),
                        ).close()

                    if (complete) loop.runAndComplete() else loop.run()

                    assertEquals(40, context.evaluateScript("calls").use { it.int })
                    assertEquals(!complete, loop.coroutineContext[Job]!!.isActive)
                }
            }
        }

    @Test
    fun immediateThatCancelsThenThrowsReportsBothFailuresBeforeRunReturns() =
        runTest {
            for (cause in listOf(null, IllegalArgumentException("cancelled"))) {
                JsEngineContext().use { context ->
                    val loop = JsEventLoop(coroutineContext).apply { attachTo(context) }
                    var reported: Throwable? = null
                    loop.onCompletion = { _, failure -> reported = failure }
                    context.globalThis["cancelLoop"] =
                        JsFunction(context) {
                            loop.cancel(cause)
                            JsUndefined()
                        }
                    context.evaluateScript("setImmediate(() => { cancelLoop(); throw Error('callback failed'); })").close()

                    val failure = assertFailsWith<Exception> { loop.runAndComplete() }
                    assertSame(failure, reported)
                    if (cause != null) assertSame(cause, failure)
                    val callbackFailure = if (cause == null) failure else cause.suppressedExceptions.single()
                    assertEquals("callback failed", assertIs<JsException>(callbackFailure).message)
                    assertSame(failure, assertFailsWith<Exception> { loop.run() })
                }
            }
        }

    @Test
    fun lateClearWhileWaitingForALazyChildDoesNotTickOrPollOtherPages() =
        runTest {
            withTimerWebView(JsEventLoopPolicies()) { context, loop, view ->
                withDocument(loop) { _, other ->
                    val child = loop.launch(start = CoroutineStart.LAZY) { error("The owner did not start this child") }
                    context.evaluateScript("globalThis.id = setImmediate(() => {})").close()
                    testScheduler.runCurrent()
                    val release = view.holdMessage { it.contains("\"drained\"") }
                    context.evaluateScript("clearImmediate(id)").close()
                    view.resetTraffic()
                    other.resetTraffic()

                    val running = async { loop.runAndComplete() }
                    testScheduler.runCurrent()
                    assertFalse(running.isCompleted)
                    assertFalse(child.isActive || child.isCompleted)
                    assertEquals(0, view.blockingFunctionCalls)
                    assertEquals(1, view.functionCalls)
                    assertEquals(0, other.schedulerRequests)
                    release()
                    child.cancel()
                    withTimeout(1_000) { running.await() }
                }
            }
        }

    @Test
    fun repeatingLocalCallbacksDoNotStarveAWebViewTurnThatNeedsConfirmation() =
        runTest {
            withTimerWebView(JsEventLoopPolicies()) { page, loop, _ ->
                JsEngineContext().use { plugin ->
                    loop.attachTo(plugin)
                    page.globalThis["stop"] =
                        JsFunction(page) {
                            plugin.evaluateScript("stopped = true").close()
                            JsUndefined()
                        }
                    page.evaluateScript("setImmediate(stop)").close()
                    testScheduler.runCurrent()
                    (page.evaluateScript("() => 42") as JsFunction).use { page.invokeAfterPendingTasks(it) }
                    plugin
                        .evaluateScript(
                            """
                            globalThis.stopped = false;
                            globalThis.iterations = 0;
                            function poll() {
                                if (!stopped && ++iterations < 256) setImmediate(poll);
                            }
                            setImmediate(poll);
                            """.trimIndent(),
                        ).close()

                    loop.runAndComplete()

                    assertTrue(plugin.evaluateScript("stopped && iterations < 256").use { it.boolean })
                }
            }
        }

    @Test
    fun recheckingAClearedTurnDoesNotBlockAnotherPagesPromise() =
        runTest {
            withTimerWebView(JsEventLoopPolicies()) { context, loop, view ->
                withDocument(loop, JsEventLoopPolicies()) { other, otherView ->
                    context.evaluateScript("globalThis.id = setImmediate(() => {})").close()
                    other.evaluateScript("new Promise(resolve => setImmediate(() => resolve(42)))").use { promise ->
                        testScheduler.runCurrent()
                        val releaseClear = view.holdMessage { it.contains("\"drained\"") }
                        context.evaluateScript("clearImmediate(id)").close()
                        val result = async(start = CoroutineStart.UNDISPATCHED) { promise.awaitEscaped().use { it.int } }
                        (other.evaluateScript("() => 42") as JsFunction).use { other.invokeAfterPendingTasks(it) }
                        view.resetTraffic()
                        otherView.resetTraffic()
                        val releaseRead = view.holdReply()

                        val running = async { loop.run() }
                        assertEquals(42, withTimeout(1_000) { result.await() })
                        releaseRead()
                        releaseClear()
                        withTimeout(1_000) { running.await() }
                        assertEquals(0, view.blockingFunctionCalls)
                        assertEquals(1, otherView.blockingFunctionCalls)
                    }
                }
            }
        }

    @Test
    fun retryAfterFailedTickSubmissionCanResolveAPendingPromise() =
        runTest {
            withTimerWebView(JsEventLoopPolicies()) { context, loop, view ->
                context.evaluateScript("new Promise(resolve => setImmediate(() => resolve(42)))").use { promise ->
                    val result = async(start = CoroutineStart.UNDISPATCHED) { promise.awaitEscaped().use { it.int } }
                    testScheduler.runCurrent()
                    view.failNextEvaluation = true
                    assertFailsWith<IllegalStateException> { loop.run() }
                    assertFalse(context.isClosed)

                    withTimeout(1_000) {
                        loop.runAndComplete()
                        assertEquals(42, result.await())
                    }
                }
            }
        }

    @Test
    fun cancellingInsideImmediateDefersCompletionUntilTheCallbackReturns() =
        runTest(UnconfinedTestDispatcher()) {
            withEngineEventLoop { context, eventLoop ->
                var wasContextOpenAfterCancel = false
                eventLoop.onCompletion = { _, _ -> context.close() }
                jsScoped(context) {
                    context.globalThis["cancelLoop"] =
                        JsFunction {
                            eventLoop.cancel()
                            wasContextOpenAfterCancel = !context.isClosed
                            JsUndefined()
                        }
                    eval("setImmediate(cancelLoop)")
                }

                eventLoop.run()

                assertTrue(wasContextOpenAfterCancel, "onCompletion closed the context inside the callback")
                assertTrue(context.isClosed)
            }
        }

    @Test
    fun nonPositiveIntervalsYieldToIndependentCancellation() =
        runTest {
            for (delay in listOf(0, -1)) {
                withEngineEventLoop { context, eventLoop ->
                    val firstTick = CompletableDeferred<Unit>()
                    var callCount = 0
                    var observedCallCount = 0
                    val canceller =
                        launch {
                            firstTick.await()
                            observedCallCount = callCount
                            eventLoop.cancel()
                        }
                    jsScoped(context) {
                        context.globalThis["onInterval"] =
                            JsFunction {
                                callCount++
                                firstTick.complete(Unit)
                                // Bound the regression: without yielding the independent canceller cannot run.
                                if (callCount == 10) {
                                    eval("clearInterval(intervalId)")
                                }
                                JsUndefined()
                            }
                        eval("for (let i = 0; i < 200; i++) setTimeout(() => {}, 0)")
                        eval("globalThis.intervalId = setInterval(onInterval, $delay)")
                    }

                    eventLoop.runAndComplete()
                    canceller.join()

                    assertEquals(1, observedCallCount, "Interval delay: $delay")
                    assertEquals(1, callCount, "Interval delay: $delay")
                    assertFalse(eventLoop.coroutineContext[Job]!!.isActive)
                }
            }
        }

    @Test
    fun nonPositiveIntervalsHonorCancellationInsideTheirCallback() =
        runTest {
            for (delay in listOf(0, -1)) {
                withEngineEventLoop { context, eventLoop ->
                    var callCount = 0
                    lateinit var timerJob: Job
                    jsScoped(context) {
                        context.globalThis["onInterval"] =
                            JsFunction {
                                callCount++
                                if (callCount == 1) {
                                    timerJob.cancel()
                                }
                                // A missing cancellation checkpoint must fail without hanging the test runner.
                                if (callCount == 3) {
                                    eval("clearInterval(intervalId)")
                                }
                                JsUndefined()
                            }
                        eval("globalThis.intervalId = setInterval(onInterval, $delay)")
                    }
                    timerJob = eventLoop.coroutineContext[Job]!!.children.single()

                    eventLoop.runAndComplete()

                    assertTrue(timerJob.isCancelled)
                    assertEquals(1, callCount, "Interval delay: $delay")
                }
            }
        }

    @Test
    fun cancellingNeverSettlingAwaitRemovesItsEventLoopChild() =
        runTest {
            withEngineEventLoop { context, eventLoop ->
                val promise = jsScoped(context) { eval("new Promise(() => {})").escape() }
                val waiting =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        promise.awaitEscaped()
                    }
                assertTrue(eventLoop.coroutineContext[Job]!!.children.any())

                waiting.cancelAndJoin()
                testScheduler.runCurrent()

                assertTrue(eventLoop.coroutineContext[Job]!!.children.none())
                withTimeout(1_000) {
                    eventLoop.runAndComplete()
                }
            }
        }

    @Test
    fun cancellingLoopDoesNotRejectPendingPromise() =
        runTest {
            withEngineEventLoop { context, eventLoop ->
                jsScoped(context) {
                    val promise = JsPromise(start = CoroutineStart.UNDISPATCHED) { awaitCancellation() }
                    evalBlockScoped(
                        "globalThis.rejected = false; promise.catch(() => { globalThis.rejected = true; })",
                        "promise" to promise,
                    )

                    eventLoop.cancel()
                    eventLoop.run()

                    assertFalse(eval("rejected").boolean)
                }
            }
        }

    @Test
    fun cancellingOneAwaitPreservesTheOtherAwaitAndPromiseProducer() =
        runTest {
            withEngineEventLoop { context, eventLoop ->
                val finishProducer = CompletableDeferred<Unit>()
                var producerCompleted = false
                var producerCancelled = false
                val promise =
                    jsScoped(context) {
                        JsPromise {
                            try {
                                finishProducer.await()
                            } catch (e: CancellationException) {
                                producerCancelled = true
                                throw e
                            }
                            producerCompleted = true
                            JsNumber(42)
                        }.escape()
                    }
                val first = async(start = CoroutineStart.UNDISPATCHED) { promise.awaitEscaped() }
                val second = async(start = CoroutineStart.UNDISPATCHED) { promise.awaitEscaped() }
                testScheduler.runCurrent()

                first.cancelAndJoin()
                testScheduler.runCurrent()

                assertFalse(producerCancelled)
                assertFalse(producerCompleted)
                assertTrue(second.isActive)
                finishProducer.complete(Unit)
                eventLoop.runAndComplete()

                assertEquals(42, second.await().use { it.int })
                assertTrue(producerCompleted)
                assertFalse(producerCancelled)
            }
        }

    private suspend fun TestScope.withEngineEventLoop(block: suspend (JsEngineContext, JsEventLoop) -> Unit) {
        JsEngineContext().use { context ->
            val eventLoop = JsEventLoop(coroutineContext).apply { attachTo(context) }
            try {
                block(context, eventLoop)
            } finally {
                eventLoop.cancel()
                eventLoop.run()
            }
        }
    }
}
