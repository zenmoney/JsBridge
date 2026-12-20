package app.zenmoney.jsbridge

import app.zenmoney.jsbridge.TimerProtocol.keep
import app.zenmoney.jsbridge.TimerProtocol.observe
import app.zenmoney.jsbridge.TimerProtocol.observeAll
import app.zenmoney.jsbridge.TimerProtocol.withDocument
import app.zenmoney.jsbridge.TimerProtocol.withTimerWebView
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JsEventLoopIdleCheckTest {
    @Test
    fun idleLocalContextReturnsWithoutPostingAnotherDispatcherTurn() =
        runTest {
            JsEngineContext().use { context ->
                val loop = JsEventLoop(coroutineContext).apply { attachTo(context) }
                try {
                    val running = async(start = CoroutineStart.UNDISPATCHED) { loop.run() }
                    assertTrue(running.isCompleted)
                    running.await()
                } finally {
                    loop.cancel()
                }
            }
        }

    @Test
    fun aDeferredFailureAfterTickLeavesTheNextTurnReady() =
        runTest {
            JsEngineContext().use { context ->
                val loop = JsEventLoop(coroutineContext)
                try {
                    loop.attachTo(context)
                    context.globalThis["failLater"] =
                        JsFunction(context) {
                            context.invokeAfterPendingTasks { throw JsException("deferred") }
                            JsUndefined()
                        }
                    context.evaluateScript("globalThis.called = false; setImmediate(failLater); setImmediate(() => called = true)").close()
                    assertEquals("deferred", assertFailsWith<JsException> { loop.run() }.message)
                    loop.runAndComplete()
                    assertTrue(context.evaluateScript("called").use { it.boolean })
                } finally {
                    loop.cancel()
                }
            }
        }

    @Test
    fun localBarrierDoesNotDiscardWorkQueuedAfterReentrantRun() =
        runTest {
            JsEngineContext().use { context ->
                val loop = JsEventLoop(coroutineContext)
                val caller = this
                try {
                    loop.attachTo(context)
                    lateinit var running: Deferred<Unit>
                    context.globalThis["startLoop"] =
                        JsFunction(context) {
                            running = caller.async(start = CoroutineStart.UNDISPATCHED) { loop.runAndComplete() }
                            JsUndefined()
                        }
                    context.evaluateScript("globalThis.called = false; startLoop(); setImmediate(() => called = true)").close()
                    withTimeout(1_000) { running.await() }
                    assertTrue(context.evaluateScript("called").use { it.boolean })
                } finally {
                    loop.cancel()
                }
            }
        }

    @Test
    fun cancellingBeforeTheWakeupArrivesDoesNotBlockTheDispatcher() =
        runTest {
            for (clear in listOf("clearImmediate(id)", "Promise.resolve().then(() => {}).then(() => clearImmediate(id))")) {
                withTimerWebView(JsEventLoopPolicies()) { context, loop, view ->
                    context.evaluateScript("globalThis.id = setImmediate(() => {})").close()
                    val release = view.holdMessage { it.contains("\"drained\"") }
                    context.evaluateScript(clear).close()
                    testScheduler.runCurrent()
                    view.resetTraffic()
                    loop.run()
                    release()
                    assertEquals(0, view.blockingFunctionCalls, clear)
                    assertEquals(1, view.functionCalls, clear)
                }
            }
        }

    @Test
    fun lateWakeupFromAPageOrPromiseCannotRestoreACancelledTurn() =
        runTest {
            for (fromPage in listOf(true, false)) {
                withTimerWebView(JsEventLoopPolicies()) { context, loop, view ->
                    val schedule = "globalThis.id = setImmediate(() => {})"
                    if (fromPage) {
                        view.evaluateJavaScript(schedule)
                    } else {
                        context.evaluateScript("Promise.resolve().then(() => $schedule)").close()
                    }
                    val release = view.holdMessage { it.contains("\"drained\"") }
                    context.evaluateScript("clearImmediate(id)").close()
                    testScheduler.runCurrent()
                    view.resetTraffic()
                    loop.run()
                    release()
                    assertEquals(0, view.blockingFunctionCalls)
                    assertEquals(1, view.functionCalls)
                }
            }
        }

    @Test
    fun earlierDrainDoesNotConfirmALaterCancelledWakeup() =
        runTest {
            for (fromPage in listOf(false, true)) {
                withTimerWebView(JsEventLoopPolicies()) { context, loop, view ->
                    fun submit(script: String) {
                        if (fromPage) view.evaluateJavaScript(script) else context.evaluateScript(script).close()
                    }
                    submit("globalThis.id = setImmediate(() => {})")
                    submit("clearImmediate(id)")
                    submit("globalThis.id = setImmediate(() => {})")
                    val release = view.holdMessage { it.contains("\"drained\"") }
                    context.evaluateScript("clearImmediate(id)").close()
                    testScheduler.runCurrent()
                    view.resetTraffic()
                    loop.run()
                    release()
                    assertEquals(0, view.blockingFunctionCalls)
                    assertEquals(1, view.functionCalls)
                }
            }
        }

    @Test
    fun postedClearAfterALongPromiseChainPrecedesTheNextTurn() = checkPostedClear(localTurnFirst = false)

    @Test
    fun postedClearIsDeliveredEvenWhenALocalContextRunsFirst() = checkPostedClear(localTurnFirst = true)

    private fun checkPostedClear(localTurnFirst: Boolean) =
        runTest {
            withTimerWebView(JsEventLoopPolicies()) { context, loop, view ->
                val local = if (localTurnFirst) JsEngineContext() else null
                local.use {
                    if (local != null) {
                        loop.attachTo(local)
                        local.evaluateScript("setImmediate(() => {})").close()
                    }
                    context.evaluateScript("globalThis.id = setImmediate(() => {})").close()
                    testScheduler.runCurrent()
                    context
                        .evaluateScript(
                            """
                            let chain = Promise.resolve();
                            for (let i = 0; i < 100; i++) chain = chain.then(() => {});
                            chain.then(() => clearImmediate(id));
                            """.trimIndent(),
                        ).close()
                    view.resetTraffic()
                    loop.run()
                    assertEquals(0, view.blockingFunctionCalls)
                    assertEquals(1, view.functionCalls)
                }
            }
        }

    @Test
    fun pageWorkAfterANativeReplyOrACancelledWakeupNeedsNoPreliminaryCheck() =
        runTest {
            val scripts =
                listOf(
                    "native()",
                    "clearImmediate(setImmediate(() => {}))",
                    "const id = setImmediate(() => {}); Promise.resolve().then(() => clearImmediate(id))",
                )
            for (script in scripts) {
                withTimerWebView(JsEventLoopPolicies()) { context, loop, view ->
                    context.globalThis["native"] = JsFunction(context) { JsUndefined() }
                    context.evaluateScript(script).close()
                    testScheduler.runCurrent()
                    view.evaluateJavaScript("setImmediate(() => {})")
                    testScheduler.runCurrent()
                    view.resetTraffic()
                    loop.run()
                    assertEquals(1, view.blockingFunctionCalls, script)
                    assertEquals(2, view.functionCalls, script)
                }
            }
        }

    @Test
    fun pageCancellationReachesTheDispatcherBeforeItsTurn() =
        runTest {
            withTimerWebView(JsEventLoopPolicies()) { _, loop, view ->
                view.evaluateJavaScript("globalThis.id = setImmediate(() => {})")
                testScheduler.runCurrent()
                view.evaluateJavaScript("clearImmediate(id)")
                view.resetTraffic()
                loop.run()
                assertEquals(0, view.blockingFunctionCalls)
                assertEquals(1, view.functionCalls)
            }
        }

    @Test
    fun dispatchedClearCanOvertakeAnInFlightWakeup() =
        runTest {
            for (withResult in listOf(false, true)) {
                withTimerWebView(JsEventLoopPolicies()) { context, loop, view ->
                    val clear = context.evaluateScript("() => clearImmediate(id)") as JsFunction
                    view.evaluateJavaScript("globalThis.id = setImmediate(() => {})")
                    val release = view.holdMessage { it.contains("\"drained\"") }
                    clear.use {
                        if (withResult) context.invokeAfterPendingTasks(it) {} else context.invokeAfterPendingTasks(it)
                    }
                    testScheduler.runCurrent()
                    view.resetTraffic()
                    loop.run()
                    release()
                    assertEquals(0, view.blockingFunctionCalls)
                    assertEquals(1, view.functionCalls)
                }
            }
        }

    @Test
    fun pageWorkAfterPromiseCreationNeedsNoPreliminaryCheck() =
        runTest {
            withTimerWebView(JsEventLoopPolicies()) { context, loop, view ->
                context.createPromise { _, _ -> }.close()
                testScheduler.runCurrent()
                view.evaluateJavaScript("setImmediate(() => {})")
                testScheduler.runCurrent()
                view.resetTraffic()
                loop.run()
                assertEquals(1, view.blockingFunctionCalls)
                assertEquals(2, view.functionCalls)
            }
        }

    @Test
    fun aPageWithoutAWorkProbeCanCancelAnInFlightWakeup() =
        runTest {
            withTimerWebView(null) { context, loop, view ->
                context.evaluateScript("delete $JS_RUNTIME_BRIDGE.setWorkProbe").close()
                loop.attachTo(context)
                view.evaluateJavaScript("globalThis.id = setImmediate(() => {})")
                val release = view.holdMessage { it.contains("\"drained\"") }
                context.evaluateScript("clearImmediate(id)").close()
                testScheduler.runCurrent()
                view.resetTraffic()
                loop.run()
                release()
                assertEquals(0, view.blockingFunctionCalls)
                assertEquals(1, view.functionCalls)
            }
        }

    @Test
    fun aThrowingScriptCanRetractAnInFlightWakeup() =
        runTest {
            withTimerWebView(JsEventLoopPolicies()) { context, loop, view ->
                context.evaluateScript("Promise.resolve().then(() => { globalThis.id = setImmediate(() => {}); }); 42").close()
                val release = view.holdMessage { it.contains("\"drained\"") }
                assertFailsWith<JsException> { context.evaluateScript("clearImmediate(id); throw 1") }
                testScheduler.runCurrent()
                view.resetTraffic()
                loop.run()
                release()
                assertEquals(0, view.blockingFunctionCalls)
                assertEquals(1, view.functionCalls)
            }
        }

    @Test
    fun aReentrantNativeReplySupersedesThePendingScriptResult() = checkReentrantClear(fromNativeReply = true)

    @Test
    fun aReentrantScriptCanCancelBeforeTheOuterScriptReturns() = checkReentrantClear(fromNativeReply = false)

    private fun checkReentrantClear(fromNativeReply: Boolean) =
        runTest {
            withTimerWebView(JsEventLoopPolicies()) { context, loop, view ->
                context.globalThis["nativeCall"] = JsFunction(context) { JsUndefined() }
                val release = view.holdMessage { it.contains("\"drained\"") }
                val forward = view.onMessage
                view.onMessage = { message ->
                    if (message.startsWith("""["q",""")) {
                        view.onMessage = forward
                        if (fromNativeReply) testScheduler.runCurrent() else context.evaluateScript("clearImmediate(id)").close()
                    }
                    forward(message)
                }
                val cancel = if (fromNativeReply) "nativeCall().then(() => clearImmediate(id))" else ""
                context.evaluateScript("globalThis.id = setImmediate(() => {}); $cancel; 42").close()
                testScheduler.runCurrent()
                view.resetTraffic()
                loop.run()
                release()
                assertEquals(0, view.blockingFunctionCalls)
                assertEquals(1, view.functionCalls)
            }
        }

    @Test
    fun earlierNativeReplyDoesNotInvalidateANewImmediate() =
        runTest {
            withTimerWebView(JsEventLoopPolicies()) { context, loop, view ->
                context.globalThis["native"] = JsFunction(context) { JsUndefined() }
                context.evaluateScript("native()").close()
                testScheduler.runCurrent()
                context.evaluateScript("setImmediate(() => {})").close()
                testScheduler.runCurrent()
                view.resetTraffic()
                loop.run()
                assertEquals(1, view.blockingFunctionCalls)
                assertEquals(2, view.functionCalls)
            }
        }

    @Test
    fun invalidatedQueueChecksShareOneDeadlineAndCanBeRetried() =
        runTest {
            withTimerWebView(JsEventLoopPolicies()) { context, loop, view ->
                withDocument(loop, JsEventLoopPolicies()) { _, other ->
                    context.evaluateScript("globalThis.called = false; setImmediate(() => called = true)").close()
                    testScheduler.runCurrent()
                    (context.evaluateScript("() => 42") as JsFunction).use { submit ->
                        context.invokeAfterPendingTasks(submit)
                        val forward = view.onMessage
                        view.onMessage = { message ->
                            if (!message.startsWith("""["r",""")) forward(message)
                        }
                        other.resetTraffic()
                        val running = async { assertFailsWith<JsEventLoopIdleTimeoutException> { loop.run() } }
                        repeat(3) {
                            testScheduler.advanceTimeBy(3_000)
                            context.invokeAfterPendingTasks(submit)
                        }
                        running.await()
                        assertEquals(10_000L, testScheduler.currentTime)
                        assertEquals(0, other.schedulerRequests)
                        view.onMessage = forward
                    }
                    withTimeout(1_000) { loop.runAndComplete() }
                    assertTrue(context.evaluateScript("called").use { it.boolean })
                }
            }
        }

    @Test
    fun otherPagesTurnsDoNotRestartAnOutstandingQueueCheck() =
        runTest {
            withTimerWebView(JsEventLoopPolicies()) { slow, loop, view ->
                withDocument(loop, JsEventLoopPolicies()) { fast, _ ->
                    slow.evaluateScript("setImmediate(() => {})").close()
                    testScheduler.runCurrent()
                    (slow.evaluateScript("() => 42") as JsFunction).use { slow.invokeAfterPendingTasks(it) }
                    fast.evaluateScript("globalThis.n = 0; setImmediate(function f() { if (++n < 10) setImmediate(f); })").close()
                    testScheduler.runCurrent()
                    view.resetTraffic()
                    val release = view.holdReply()
                    val running = async { loop.run() }
                    testScheduler.runCurrent()
                    val requests = view.functionCalls
                    release()
                    withTimeout(1_000) { running.await() }
                    assertEquals(10, fast.evaluateScript("n").use { it.int })
                    assertEquals(1, requests)
                }
            }
        }

    @Test
    fun cancellingChildrenReleasesTimerCallbacksWhileTheLoopIsStillOpen() =
        runTest {
            withTimerWebView(policies = null) { context, loop, view ->
                context.evaluateScript(jsCaptureTimerMaps).close()
                loop.attachTo(context)
                context.evaluateScript("globalThis.Map = __originalMap; for (let i=0; i<100; i++) setInterval(()=>{},1000)").close()
                testScheduler.runCurrent()
                view.resetTraffic()
                loop.coroutineContext.cancelChildren()
                loop.run()
                assertEquals(2, view.functionCalls) // One cleanup and one idle check.
                assertEquals(0, view.callbackReplies)
                assertEquals(emptyList(), view.nativeEvents)
                assertEquals(0, context.evaluateScript("__timerMaps[0].size").use { it.int })
                assertEquals(0, view.blockingFunctionCalls)
                context.evaluateScript("globalThis.calls = 0; setTimeout(() => calls++, 1)").close()
                loop.runAndComplete()
                assertEquals(1, context.evaluateScript("calls").use { it.int })
            }
        }

    @Test
    fun anotherScriptConfirmsOrCancelsAReportedTurnInItsReply() =
        runTest {
            for (cancel in listOf(false, true)) {
                withTimerWebView(JsEventLoopPolicies()) { context, loop, view ->
                    context.evaluateScript("globalThis.called = false; globalThis.id = setImmediate(() => called = true)").close()
                    testScheduler.runCurrent()
                    val release = if (cancel) view.holdMessage { it.contains("\"drained\"") } else null
                    val script = if (cancel) "Promise.resolve().then(() => clearImmediate(id)); 42" else "42"
                    assertEquals(42, context.evaluateScript(script).use { it.int })
                    view.resetTraffic()
                    loop.run()
                    release?.invoke()
                    assertEquals(if (cancel) 0 else 1, view.blockingFunctionCalls)
                    assertEquals(if (cancel) 1 else 2, view.functionCalls)
                    assertEquals(!cancel, context.evaluateScript("called").use { it.boolean })
                }
            }
        }

    @Test
    fun aStaleWebViewTurnDoesNotBlockALocalCallback() =
        runTest {
            withTimerWebView(JsEventLoopPolicies()) { web, loop, view ->
                JsEngineContext().use { plugin ->
                    loop.attachTo(plugin)
                    web.evaluateScript("setImmediate(() => {})").close()
                    testScheduler.runCurrent()
                    (web.evaluateScript("() => 42") as JsFunction).use { web.invokeAfterPendingTasks(it) }
                    plugin.evaluateScript("globalThis.called = false; setImmediate(() => called = true)").close()
                    val release = view.holdReply()
                    val running = async { loop.run() }
                    testScheduler.runCurrent()
                    assertTrue(plugin.evaluateScript("called").use { it.boolean })
                    release()
                    withTimeout(1_000) { running.await() }
                }
            }
        }

    @Test
    fun staleWakeupAfterDrainDoesNotInvalidateAnIdleCheck() =
        runTest {
            withTimerWebView(JsEventLoopPolicies()) { context, loop, view ->
                val release = view.holdMessage { it.contains("\"queued\"") }
                context.evaluateScript("globalThis.id = setImmediate(() => {})").close()
                context.evaluateScript("clearImmediate(id)").close()
                testScheduler.runCurrent()
                view.resetTraffic()
                val running = async(start = CoroutineStart.UNDISPATCHED) { loop.run() }
                release()
                withTimeout(1_000) { running.await() }
                assertEquals(0, view.blockingFunctionCalls)
                assertEquals(1, view.functionCalls)
            }
        }

    @Test
    fun clearBeforeRunDoesNotNeedAnExtraPageTurnEvenWithALateNotification() =
        runTest {
            for (delayClear in listOf(false, true)) {
                withTimerWebView(JsEventLoopPolicies()) { context, loop, view ->
                    context.evaluateScript("globalThis.id = setImmediate(() => {})").close()
                    testScheduler.runCurrent()
                    val release = if (delayClear) view.holdMessage { it.contains("\"drained\"") } else null
                    context.evaluateScript("clearImmediate(id)").close()
                    view.resetTraffic()
                    val releaseCheck = if (delayClear) view.holdReply() else null
                    val running = async(start = CoroutineStart.UNDISPATCHED) { loop.run() }
                    testScheduler.runCurrent()
                    releaseCheck?.invoke()
                    withTimeout(1_000) { running.await() }
                    release?.invoke()
                    assertEquals(0, view.blockingFunctionCalls)
                    assertEquals(1, view.functionCalls)
                }
            }
        }

    @Test
    fun confirmingATurnOnlyChecksTheOtherPageOnceTheQueueIsDrained() =
        runTest {
            withTimerWebView(JsEventLoopPolicies()) { context, loop, _ ->
                withDocument(loop, JsEventLoopPolicies()) { _, other ->
                    context.evaluateScript("globalThis.called = false; setImmediate(() => called = true)").close()
                    testScheduler.runCurrent()
                    (context.evaluateScript("() => 42") as JsFunction).use { context.invokeAfterPendingTasks(it) }
                    other.resetTraffic()
                    withTimeout(1_000) { loop.run() }
                    assertTrue(context.evaluateScript("called").use { it.boolean })
                    assertEquals(1, other.schedulerRequests)
                }
            }
        }

    @Test
    fun aReconfirmedTurnDoesNotWaitForAnUnrelatedPage() =
        runTest {
            withTimerWebView(JsEventLoopPolicies()) { context, loop, _ ->
                withDocument(loop) { _, slow ->
                    context.evaluateScript("globalThis.called = false; setImmediate(() => called = true)").close()
                    testScheduler.runCurrent()
                    (context.evaluateScript("() => 42") as JsFunction).use { context.invokeAfterPendingTasks(it) }
                    val release = slow.holdReply()
                    val running = async { loop.run() }
                    testScheduler.runCurrent()
                    assertTrue(context.evaluateScript("called").use { it.boolean })
                    release()
                    withTimeout(1_000) { running.await() }
                }
            }
        }

    @Test
    fun aSecondPromiseContinuationCanCancelAnImmediateBetweenTurns() =
        runTest {
            withTimerWebView(JsEventLoopPolicies()) { context, loop, view ->
                context
                    .evaluateScript(
                        """
                        globalThis.calls = 0;
                        setImmediate(() => {
                            calls++;
                            const id = setImmediate(() => calls++);
                            Promise.resolve().then(() => {}).then(() => clearImmediate(id));
                        });
                        """.trimIndent(),
                    ).close()
                testScheduler.runCurrent()
                view.resetTraffic()
                loop.run()
                assertEquals(1, context.evaluateScript("calls").use { it.int })
                assertEquals(1, view.blockingFunctionCalls)
            }
        }

    @Test
    fun runWaitsForTheOwnerToStartOrCancelALazyChild() =
        runTest {
            for (start in listOf(true, false)) {
                val loop = JsEventLoop(coroutineContext)
                try {
                    var invoked = false
                    val child = loop.launch(start = CoroutineStart.LAZY) { invoked = true }
                    val running = async { if (start) loop.run() else loop.runAndComplete() }
                    testScheduler.runCurrent()
                    assertFalse(running.isCompleted)
                    assertFalse(child.isActive)
                    assertFalse(invoked)
                    if (start) child.start() else child.cancel()
                    withTimeout(1_000) { running.await() }
                    assertEquals(start, invoked)
                    assertEquals(start, loop.coroutineContext[Job]!!.isActive)
                } finally {
                    loop.cancel()
                }
            }
        }

    @Test
    fun attachingAnUnusedWebViewWhileWaitingDoesNotSpinOrStartThePage() =
        runTest(UnconfinedTestDispatcher()) {
            withTimerWebView(policies = null) { web, loop, view ->
                JsEngineContext().use { context ->
                    context.evaluateScript("globalThis.setImmediate = fn => 5; globalThis.clearImmediate = id => {}").close()
                    loop.attachTo(context, JsEventLoopPolicies(immediate = observe))
                    context.evaluateScript("globalThis.id = setImmediate(() => {})").close()
                    val running = async(start = CoroutineStart.UNDISPATCHED) { loop.runAndComplete() }
                    assertFalse(running.isCompleted)
                    loop.attachTo(web, JsEventLoopPolicies(keep, keep, keep))
                    assertFalse(running.isCompleted)
                    context.evaluateScript("clearImmediate(id)").close()
                    running.await()
                    assertEquals(0, view.schedulerRequests)
                }
            }
        }

    @Test
    fun retryAfterAThrowingImmediateOnlyTicksWhenAnotherCallbackRemains() =
        runTest {
            for (hasMore in listOf(false, true)) {
                withTimerWebView(JsEventLoopPolicies()) { context, loop, view ->
                    context
                        .evaluateScript(
                            """
                            globalThis.calls = 0;
                            setImmediate(() => { throw Error("failed"); });
                            if ($hasMore) setImmediate(() => calls++);
                            """.trimIndent(),
                        ).close()
                    testScheduler.runCurrent()
                    assertFailsWith<JsException> { loop.run() }
                    testScheduler.runCurrent()
                    view.resetTraffic()
                    loop.runAndComplete()
                    val expected = if (hasMore) 1 else 0
                    assertEquals(expected, view.blockingFunctionCalls)
                    assertEquals(expected, context.evaluateScript("calls").use { it.int })
                }
            }
        }

    @Test
    fun rollingBackAnAttachmentWakesANestedRunAndComplete() =
        runTest(UnconfinedTestDispatcher()) {
            val caller = this
            val loop = JsEventLoop(coroutineContext)
            try {
                JsEngineContext().use { context ->
                    lateinit var running: Deferred<Unit>
                    context.globalThis["start"] =
                        JsFunction(context) {
                            running = caller.async(start = CoroutineStart.UNDISPATCHED) { loop.runAndComplete() }
                            JsUndefined()
                        }
                    context
                        .evaluateScript(
                            """
                            Object.defineProperty(globalThis, "process", {
                                configurable: true,
                                get() { start(); throw Error("failed"); }
                            });
                            """.trimIndent(),
                        ).close()
                    assertFailsWith<JsException> { loop.attachTo(context) }
                    assertNull(context.eventLoop)
                    running.await()
                    assertEquals(0L, testScheduler.currentTime)
                }
            } finally {
                loop.cancel()
            }
        }

    @Test
    fun cancellingRunAndCompleteDuringIdleCheckKeepsTheLoopOpen() =
        runTest {
            withTimerWebView { _, loop, view ->
                val release = view.holdReply()
                val caller = async(StandardTestDispatcher(testScheduler)) { loop.runAndComplete() }
                testScheduler.runCurrent()
                assertFalse(caller.isCompleted)
                withTimeout(1_000) { caller.cancelAndJoin() }
                release()

                assertTrue(loop.coroutineContext[Job]!!.isActive)
                withTimeout(1_000) { loop.runAndComplete() }
            }
        }

    @Test
    fun jsExceptionDuringIdleCheckFailsTheRunWithoutWaitingForTimeout() =
        runTest {
            withTimerWebView { context, loop, view ->
                // Force a JS error instead of the usual timer snapshot.
                view.evaluateJavaScript(
                    """
                    const originalApply = Function.prototype.apply;
                    Function.prototype.apply = function(receiver, args) {
                        if (this.name === "readState") throw new Error("test idle check exception");
                        return Reflect.apply(originalApply, this, [receiver, args]);
                    }
                    """.trimIndent(),
                )
                assertFailsWith<JsException> { loop.runAndComplete() }
                assertFalse(context.isClosed)
                assertTrue(loop.coroutineContext[Job]!!.isActive)
                assertEquals(0L, testScheduler.currentTime, "The idle check already received an error")
            }
        }

    @Test
    fun loopWaitsForObservedTimerWhileTheCallersDispatcherIsPaused() =
        runTest {
            withTimerWebView { _, loop, view ->
                // Control the caller's dispatcher independently of the event loop.
                val queue = ArrayDeque<Runnable>()
                val caller =
                    object : CoroutineDispatcher() {
                        override fun dispatch(
                            context: CoroutineContext,
                            block: Runnable,
                        ) {
                            queue.addLast(block)
                        }
                    }

                val release = view.holdReply()
                val running = async(caller, start = CoroutineStart.UNDISPATCHED) { loop.runAndComplete() }
                testScheduler.runCurrent()
                view.evaluateJavaScript("globalThis.timer = setTimeout(() => {}, 4000)")
                release()
                testScheduler.runCurrent()
                val job = loop.coroutineContext[Job]!!
                val waitingForTimer = job.isActive && queue.isEmpty()
                view.evaluateJavaScript("__fireBrowserTimer(timer)")
                testScheduler.runCurrent()
                val completedOnLoop = job.isCompleted
                while (queue.isNotEmpty()) {
                    queue.removeFirst().run()
                    testScheduler.runCurrent()
                }
                running.await()
                assertTrue(waitingForTimer, "The loop should wait for the delivered registration")
                assertTrue(completedOnLoop, "The idle decision must not be delegated to the caller")
            }
        }

    @Test
    fun pageTimerWhileAnotherDocumentIsCheckingKeepsTheLoopAlive() =
        runTest {
            withTimerWebView { context, loop, fast ->
                withDocument(loop) { _, slow ->
                    val release = slow.holdReply()
                    val running = async { loop.runAndComplete() }
                    testScheduler.runCurrent()
                    assertFalse(running.isCompleted)
                    fast.delayTimerNotifications = true
                    fast.evaluateJavaScript("globalThis.timer = setTimeout(() => {}, 50)")
                    assertEquals(1, fast.delayedNotifications.size)
                    release()
                    testScheduler.runCurrent()
                    assertFalse(running.isCompleted, "Disposed observation on the first page with a live timer")
                    fast.flushTimerNotifications()
                    context.evaluateScript("__fireBrowserTimer(timer)").close()
                    withTimeout(1_000) { running.await() }
                }
            }
        }

    @Test
    fun replacementWithoutExplicitCloseIsDetectedWhileAnotherDocumentIsChecking() =
        runTest {
            withTimerWebView { context, loop, fast ->
                withDocument(loop) { _, slow ->
                    val release = slow.holdReply()
                    val running = async { loop.run() }
                    testScheduler.runCurrent()
                    fast.evaluateJavaScript("setInterval(() => {}, 30000)")
                    testScheduler.runCurrent()
                    fast.detachOnNextRequest(context.id)
                    release()
                    withTimeout(1_000) { running.await() }
                    assertTrue(context.isClosed)
                }
            }
        }

    @Test
    fun replacementWithoutExplicitCloseIsDetectedAfterTheIdleCheckReply() =
        runTest {
            withTimerWebView { context, loop, view ->
                val release = view.holdReply()
                val running = async { loop.run() }
                testScheduler.runCurrent()
                assertFalse(running.isCompleted)
                view.delayTimerNotifications = true
                view.evaluateJavaScript("setInterval(() => {}, 30000)")
                // Navigation can discard replies to native callbacks. The next checked
                // request must still discover that the old session no longer exists.
                view.delayCallbackReplies = true
                view.detachOnNextRequest(context.id)
                release()
                withTimeout(1_000) { running.await() }
                assertTrue(context.isClosed)
            }
        }

    @Test
    fun idleCheckFindsQueuedCallbacksBeforeTheirNotificationArrives() =
        runTest {
            for (policies in listOf(JsEventLoopPolicies(), JsEventLoopPolicies(timers = observe))) {
                withTimerWebView(policies) { context, loop, view ->
                    view.delayTimerNotifications = true
                    context.evaluateScript("globalThis.calls = 0; setImmediate(() => calls++)").close()
                    assertEquals(1, view.delayedNotifications.size)
                    withTimeout(1_000) { loop.run() }
                    assertEquals(1, context.evaluateScript("calls").use { it.int })
                    view.flushTimerNotifications()
                    withTimeout(1_000) { loop.runAndComplete() }
                    assertEquals(1, context.evaluateScript("calls").use { it.int })
                }
            }
        }

    @Test
    fun runAndCompleteWaitsForReplacementTimerRegistration() =
        runTest {
            withTimerWebView(JsEventLoopPolicies()) { context, loop, view ->
                view.delayTimerNotifications = true
                context.evaluateScript("globalThis.calls = 0; setTimeout(() => calls++, 1)").close()
                assertEquals(listOf("schedule"), view.nativeEvents)
                assertEquals(1, view.delayedNotifications.size)

                val running = async { loop.runAndComplete() }
                testScheduler.runCurrent()
                assertFalse(running.isCompleted, "The timer exists in JS but its registration is still in transit")
                view.flushTimerNotifications()
                withTimeout(1_000) { running.await() }
                assertEquals(1, context.evaluateScript("calls").use { it.int })
            }
        }

    @Test
    fun repeatingImmediatesLetTheDispatcherDeliverWebViewCallbacks() =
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
                    plugin
                        .evaluateScript(
                            """
                            globalThis.stopped = false;
                            globalThis.iterations = 0;
                            function work() {
                                if (!stopped && ++iterations < 256) setImmediate(work);
                            }
                            setImmediate(work);
                            """.trimIndent(),
                        ).close()

                    loop.runAndComplete()
                    assertTrue(plugin.evaluateScript("stopped && iterations < 256").use { it.boolean })
                }
            }
        }

    @Test
    fun queuedImmediateRunsWhileThePromiseOwnerIsUnresponsive() =
        runTest {
            withTimerWebView { context, loop, view ->
                JsEngineContext().use { plugin ->
                    loop.attachTo(plugin)
                    context.evaluateScript("new Promise(() => {})").use { promise ->
                        val waiting = async(start = CoroutineStart.UNDISPATCHED) { promise.awaitEscaped().close() }
                        view.resetTraffic()
                        val running = async { loop.run() }
                        testScheduler.runCurrent()
                        plugin.evaluateScript("globalThis.fired = false; setImmediate(() => fired = true)").close()
                        testScheduler.runCurrent()
                        assertTrue(plugin.evaluateScript("fired").use { it.boolean })
                        assertEquals(0, view.schedulerRequests)
                        waiting.cancelAndJoin()
                        withTimeout(1_000) { running.await() }
                    }
                }
            }
        }

    @Test
    fun observedTimerScheduledWhileTheIdleCheckReplyIsInTransit() = checkFinalResponse(mixed = false)

    @Test
    fun mixedPoliciesObserveTimersRegisteredDuringTheIdleCheck() = checkFinalResponse(mixed = true)

    private fun checkFinalResponse(mixed: Boolean) =
        runTest {
            val policies = if (mixed) JsEventLoopPolicies(timers = observe) else observeAll
            withTimerWebView(policies) { context, loop, view ->
                val release = view.holdReply()
                val running = async { loop.runAndComplete() }
                testScheduler.runCurrent()
                view.delayTimerNotifications = true
                view.evaluateJavaScript("globalThis.timer = setTimeout(() => {}, 50)")
                assertEquals(1, view.delayedNotifications.size)
                release()
                testScheduler.runCurrent()
                assertFalse(running.isCompleted, "Observed timer lost before the final read, mixed=$mixed")
                view.flushTimerNotifications()
                context.evaluateScript("__fireBrowserTimer(timer)").close()
                withTimeout(1_000) { running.await() }
            }
        }

    @Test
    fun pageAttachedDuringIdleCheckCapturesTimersScheduledDuringInstallation() = checkAttachmentDuringIdle(scheduleInGetter = true)

    @Test
    fun pageAttachedDuringIdleCheckCapturesTimersBeforeNotification() = checkAttachmentDuringIdle()

    @Test
    fun replacementDuringIdleCheckCapturesTimersBeforeNotification() = checkAttachmentDuringIdle(replace = true)

    private fun checkAttachmentDuringIdle(
        replace: Boolean = false,
        scheduleInGetter: Boolean = false,
    ) = runTest {
        withTimerWebView { first, loop, firstView ->
            withDocument(loop, policies = null) { second, secondView ->
                if (scheduleInGetter) {
                    // The timer wrapper is already installed when the next API group is read.
                    // Notifications are enabled only once the whole attachment succeeds.
                    second
                        .evaluateScript(
                            """
                            Object.defineProperty(globalThis, "setImmediate", {
                                configurable: true,
                                get() {
                                    globalThis.timer = setTimeout(() => {}, 50);
                                    return undefined;
                                }
                            });
                            """.trimIndent(),
                        ).close()
                }
                val releaseIdleCheck = firstView.holdReply()
                val running = async { loop.runAndComplete() }
                testScheduler.runCurrent()
                assertFalse(running.isCompleted)
                if (replace) first.close()

                loop.attachTo(second, observeAll)
                if (scheduleInGetter) {
                    assertEquals(1, second.evaluateScript("timer").use { it.int })
                    assertTrue(secondView.nativeEvents.isEmpty())
                } else {
                    secondView.delayTimerNotifications = true
                    second.evaluateScript("globalThis.timer = setTimeout(() => {}, 50)").close()
                    assertEquals(1, secondView.delayedNotifications.size)
                }
                secondView.resetTraffic()
                testScheduler.runCurrent()
                assertTrue(secondView.functionCalls > 0, "The new page must be checked without waiting for the old page")
                if (!replace) releaseIdleCheck()
                testScheduler.runCurrent()
                assertFalse(running.isCompleted, "The new document still owns an observed timer")
                secondView.flushTimerNotifications()
                second.evaluateScript("__fireBrowserTimer(timer)").close()
                withTimeout(1_000) { running.await() }
            }
        }
    }

    @Test
    fun pluginTimerDuringIdleCheckRechecksTheReplacedDocument() =
        runTest {
            withTimerWebView { document, loop, webView ->
                JsEngineContext().use { plugin ->
                    loop.attachTo(plugin)
                    document.evaluateScript("setInterval(() => {}, 60000)").close()
                    testScheduler.runCurrent()
                    val releaseIdleCheck = webView.holdReply()
                    val running = async { loop.run() }
                    testScheduler.runCurrent()
                    assertFalse(running.isCompleted)
                    webView.detachOnNextRequest(document.id)
                    plugin.evaluateScript("globalThis.fired = false; setTimeout(() => fired = true, 1)").close()
                    testScheduler.advanceTimeBy(2)
                    assertTrue(plugin.evaluateScript("fired").use { it.boolean })
                    releaseIdleCheck()
                    withTimeout(1_000) { running.await() }
                    assertTrue(document.isClosed)
                }
            }
        }

    @Test
    fun policyTimerCanResolveWhileThePageHasNotReplied() =
        runTest {
            withTimerWebView(observeAll) { _, loop, page ->
                JsEngineContext().use { plugin ->
                    loop.attachTo(plugin)
                    val release = page.holdReply()
                    val running = async { loop.run() }
                    testScheduler.runCurrent()
                    assertFalse(running.isCompleted)

                    val policy =
                        loop.async {
                            plugin.evaluateScript("new Promise(resolve => setTimeout(() => resolve(42), 5))").use { promise ->
                                promise.awaitEscaped().use { it.int }
                            }
                        }
                    testScheduler.advanceTimeBy(6)
                    assertTrue(policy.isCompleted, "A navigation decision must not wait for the page's idle check")
                    assertEquals(42, policy.await())
                    release()
                    withTimeout(1_000) { running.await() }
                }
            }
        }

    @Test
    fun idleCheckWaitsForChainedNativeCallsAndAnyObservedTimer() =
        runTest {
            for (timers in listOf(keep, observe)) {
                withTimerWebView(JsEventLoopPolicies(timers, keep, keep)) { context, loop, webView ->
                    var calls = 0
                    context.globalThis["nativeCall"] = JsFunction(context) { JsNumber(++calls) }
                    val releaseCall = webView.holdMessage { it.startsWith("""["f",""") }
                    context
                        .evaluateScript(
                            """
                            (async () => {
                                for (let i = 0; i < 4; i++) await nativeCall();
                                globalThis.timer = setTimeout(() => {}, 50);
                            })()
                            """.trimIndent(),
                        ).close()
                    val release = webView.holdReply()
                    val running = async { loop.runAndComplete() }
                    testScheduler.runCurrent()
                    // A reply is queued on the renderer and runs before the next idle check.
                    webView.delayCallbackReplies = true
                    webView.beforeRequest = webView::flushCallbackReplies
                    webView.delayTimerNotifications = true
                    releaseCall()
                    release()
                    testScheduler.runCurrent()
                    assertEquals(4, calls, "Native calls must finish with ${timers.ifPresent}")
                    if (timers == observe) {
                        assertEquals(1, webView.delayedNotifications.size)
                        assertFalse(running.isCompleted, "An older snapshot must not dispose the observer")
                        webView.flushTimerNotifications()
                        context.evaluateScript("__fireBrowserTimer(timer)").close()
                    }
                    withTimeout(1_000) { running.await() }
                }
            }
        }

    @Test
    fun missingStateReadSharesTheIdleCheckTimeoutAndLateRepliesAreIgnored() =
        runTest {
            withTimerWebView { context, loop, webView ->
                val releaseIdleCheck = webView.holdReply()
                val running = async { assertFailsWith<JsEventLoopIdleTimeoutException> { loop.run() } }
                testScheduler.advanceTimeBy(9_000)
                val forward = webView.onMessage
                val delayed = mutableListOf<String>()
                webView.onMessage = { message ->
                    if (message.startsWith("""["r",""")) delayed += message else forward(message)
                }
                releaseIdleCheck()
                running.await()
                assertEquals(10_000L, testScheduler.currentTime)
                assertFalse(context.isClosed)
                webView.onMessage = forward
                val release = webView.holdReply()
                val next = async { loop.run() }
                testScheduler.runCurrent()
                forward(delayed.single())
                testScheduler.runCurrent()
                assertFalse(next.isCompleted, "A previous state read cannot complete the next idle check")
                release()
                withTimeout(1_000) { next.await() }
            }
        }

    @Test
    fun runAndCompleteCanBeRetriedAfterAnIdleTimeout() =
        runTest {
            withTimerWebView { context, loop, view ->
                view.delayTimerNotifications = true
                context.evaluateScript("globalThis.timer = setTimeout(() => {}, 1)").close()
                assertEquals(1, view.delayedNotifications.size)
                val release = view.holdReply()
                assertFailsWith<JsEventLoopIdleTimeoutException> { loop.runAndComplete() }
                assertEquals(10_000L, testScheduler.currentTime)
                assertTrue(loop.coroutineContext[Job]!!.isActive)
                assertFalse(context.isClosed)

                release()
                val retry = async { loop.runAndComplete() }
                testScheduler.runCurrent()
                assertFalse(retry.isCompleted, "The observer should still track the timer after retrying")
                view.flushTimerNotifications()
                context.evaluateScript("__fireBrowserTimer(timer)").close()
                withTimeout(1_000) { retry.await() }
                assertTrue(loop.coroutineContext[Job]!!.isCompleted)
            }
        }

    @Test
    fun initialSnapshotKeepsAnObservedTimerAliveWhenCallbacksAreDelayed() =
        runTest {
            withTimerWebView { context, loop, webView ->
                val forward = webView.onMessage
                val delayed = mutableListOf<String>()
                webView.onMessage = { message ->
                    if (message.startsWith("""["f",""")) delayed += message else forward(message)
                }
                context.evaluateScript("globalThis.timer = setTimeout(() => {}, 30000)").close()
                assertEquals(1, delayed.size)
                val running = async { loop.runAndComplete() }
                testScheduler.advanceTimeBy(10_001)
                webView.onMessage = forward
                assertFalse(running.isCompleted, "runAndComplete() disposed the observer before the existing timer fired")
                delayed.forEach(forward)
                context.evaluateScript("__fireBrowserTimer(timer)").close()
                withTimeout(1_000) { running.await() }
            }
        }

    @Test
    fun finishingOneObserverRechecksTheOtherDocuments() =
        runTest {
            withTimerWebView { first, loop, _ ->
                withDocument(loop) { second, webView ->
                    first.evaluateScript("globalThis.timer = setTimeout(() => {}, 1)").close()
                    testScheduler.runCurrent()
                    second.evaluateScript("setInterval(() => {}, 100)").close()
                    val running = async { loop.run() }
                    testScheduler.runCurrent()
                    assertFalse(running.isCompleted)

                    webView.detachOnNextRequest(second.id)
                    first.evaluateScript("__fireBrowserTimer(timer)").close()
                    withTimeout(1_000) { running.await() }
                    assertTrue(second.isClosed)
                }
            }
        }

    @Test
    fun pluginPromiseSettlementRechecksTheObservedDocument() =
        runTest {
            withTimerWebView { context, loop, webView ->
                JsEngineContext().use { plugin ->
                    loop.attachTo(plugin)
                    context.evaluateScript("setInterval(() => {}, 100)").close()
                    val running = async { loop.run() }
                    testScheduler.runCurrent()
                    assertFalse(running.isCompleted)

                    webView.detachOnNextRequest(context.id)
                    var settled = false
                    jsScoped(plugin) {
                        JsPromise {
                            settled = true
                            JsNumber(42)
                        }
                    }
                    withTimeout(1_000) { running.await() }
                    assertTrue(settled)
                    assertTrue(context.isClosed)
                }
            }
        }

    @Test
    fun timerRegistrationDuringIdleCheckInvalidatesTheEarlierSnapshot() =
        runTest {
            withTimerWebView { context, loop, webView ->
                webView.resetTraffic()
                val release = webView.holdReply()
                val running = async { loop.run() }
                testScheduler.runCurrent()

                webView.delayTimerNotifications = true
                context.evaluateScript("globalThis.timer = setTimeout(() => {}, 100)").close()
                assertEquals(1, webView.delayedNotifications.size)
                testScheduler.runCurrent()
                assertTrue(webView.functionCalls > 1, "The fresh check must not wait for the obsolete reply")
                release()
                testScheduler.runCurrent()
                assertFalse(running.isCompleted, "run() returned before the observed timer finished")
                webView.flushTimerNotifications()
                context.evaluateScript("__fireBrowserTimer(timer)").close()
                withTimeout(1_000) { running.await() }
            }
        }

    @Test
    fun aSlowDocumentDoesNotBlockIdleRechecksInOtherDocuments() = verifyIdleRecheck(rejectFirstCall = false)

    @Test
    fun registeringATimerAfterARejectedIdleCheckTriggersAnotherCheck() = verifyIdleRecheck(rejectFirstCall = true)

    private fun verifyIdleRecheck(rejectFirstCall: Boolean) =
        runTest {
            withTimerWebView { context, loop, webView ->
                withDocument(loop) { _, slow ->
                    webView.resetTraffic()
                    slow.resetTraffic()
                    val releaseSlow = slow.holdReply()
                    if (rejectFirstCall) webView.onNextRequest = { error("Idle check submission failed") }
                    val running = async { loop.runAndComplete() }
                    testScheduler.runCurrent()
                    val initialCalls = webView.functionCalls
                    assertEquals(1, slow.functionCalls)

                    webView.delayTimerNotifications = true
                    context.evaluateScript("globalThis.timer = setTimeout(() => {}, 30000)").close()
                    assertEquals(1, webView.delayedNotifications.size)
                    testScheduler.advanceTimeBy(10_001)
                    assertFalse(running.isCompleted, "The page registered a timer during the shared wait")
                    assertEquals(initialCalls + 1, webView.functionCalls)
                    assertEquals(1, slow.functionCalls)
                    releaseSlow()
                    webView.flushTimerNotifications()
                    context.evaluateScript("__fireBrowserTimer(timer)").close()
                    withTimeout(1_000) { running.await() }
                }
            }
        }

    @Test
    fun detachmentDuringIdleRecheckDoesNotDiscardOtherPendingChecks() =
        runTest {
            withTimerWebView { context, loop, _ ->
                withDocument(loop) { _, webView ->
                    val release = webView.holdReply()
                    val running = async { loop.run() }
                    testScheduler.runCurrent()

                    context.evaluateScript("42").close()
                    async { context.close() }.await()
                    testScheduler.runCurrent()
                    assertFalse(running.isCompleted, "The second document is still checking its microtasks")
                    release()
                    withTimeout(1_000) { running.await() }
                }
            }
        }

    @Test
    fun twoUnresponsiveDocumentsShareTheIdleCheckTimeout() =
        runTest {
            withTimerWebView { _, loop, a ->
                withDocument(loop) { _, b ->
                    for (webView in listOf(a, b)) {
                        webView.resetTraffic()
                        val forward = webView.onMessage
                        webView.onMessage = { message ->
                            if (!message.startsWith("""["r",""")) forward(message)
                        }
                    }
                    assertFailsWith<JsEventLoopIdleTimeoutException> { loop.run() }
                    assertEquals(10_000L, testScheduler.currentTime)
                    assertEquals(1, a.functionCalls)
                    assertEquals(1, b.functionCalls)
                }
            }
        }

    @Test
    fun observerRetriesAFailedIdleCheckWithoutClosingTheContext() =
        runTest {
            withTimerWebView { context, loop, webView ->
                webView.resetTraffic()
                webView.onNextRequest = { error("Idle check submission failed") }
                withTimeout(1_000) { loop.run() }

                assertTrue(webView.functionCalls > 0, "A failed submission cannot establish that the page is idle")
                assertFalse(context.isClosed)
                assertEquals(42, context.evaluateScript("42").use { it.int })
                withTimeout(1_000) { loop.run() }
            }
        }

    @Test
    fun queuedIdleCheckReplyTakesPrecedenceOverALaterNativeFailure() =
        runTest {
            withTimerWebView { context, loop, webView ->
                val forward = webView.onMessage
                webView.onMessage = { message ->
                    forward(message)
                    if (message.startsWith("""["r",""")) {
                        // The reply has reached the bridge but the loop has not run its callback yet.
                        checkNotNull(webView.lastCallFailure)(IllegalStateException("Late evaluation failure"))
                    }
                }
                withTimeout(1_000) { loop.run() }
                assertFalse(context.isClosed)
                assertEquals(42, context.evaluateScript("42").use { it.int })
            }
        }

    @Test
    fun lateRepliesAndFailuresAfterTimeoutOrCompletionAreIgnored() =
        runTest {
            withTimerWebView { context, loop, webView ->
                val replies = mutableListOf<String>()
                val forward = webView.onMessage
                webView.onMessage = { message ->
                    if (message.startsWith("""["r",""")) replies += message else forward(message)
                }

                assertFailsWith<JsEventLoopIdleTimeoutException> { withTimeout(11_000) { loop.run() } }
                assertEquals(10_000L, testScheduler.currentTime)
                assertFalse(context.isClosed)
                val failFirstCall = checkNotNull(webView.lastCallFailure)

                val nextRun = async { loop.run() }
                testScheduler.runCurrent()
                webView.onMessage = forward
                assertEquals(2, replies.size)
                failFirstCall(IllegalStateException("Late evaluation failure"))
                forward(replies[0])
                testScheduler.runCurrent()
                assertFalse(context.isClosed)
                assertFalse(nextRun.isCompleted)
                forward(replies[1])
                withTimeout(1_000) { nextRun.await() }

                checkNotNull(webView.lastCallFailure)(IllegalStateException("Failure after a successful reply"))
                testScheduler.runCurrent()
                assertFalse(context.isClosed)
                assertEquals(42, context.evaluateScript("42").use { it.int })
            }
        }

    @Test
    fun idleCheckTimeoutPreservesObservedTimers() =
        runTest {
            withTimerWebView { context, loop, webView ->
                JsEngineContext().use { plugin ->
                    loop.attachTo(plugin)
                    context.evaluateScript("globalThis.timer = setTimeout(() => {}, 100)").close()
                    testScheduler.runCurrent()
                    webView.onNextRequest = { /* Neither execution failure nor callback. */ }
                    val running = async { loop.run() }
                    testScheduler.advanceTimeBy(10_001)
                    assertFalse(context.isClosed)
                    assertFalse(running.isCompleted)
                    context.evaluateScript("__fireBrowserTimer(timer)").close()
                    withTimeout(1_000) { running.await() }
                    assertFalse(plugin.isClosed)
                    assertTrue(loop.coroutineContext[Job]!!.isActive)
                }
            }
        }

    @Test
    fun neitherThePromiseOwnerNorOtherDocumentsArePolledWhileWaiting() =
        runTest {
            withTimerWebView { owner, loop, ownerView ->
                withDocument(loop) { _, otherView ->
                    owner.evaluateScript("new Promise(() => {})").use { promise ->
                        val first = async(start = CoroutineStart.UNDISPATCHED) { promise.awaitEscaped().close() }
                        val second = async(start = CoroutineStart.UNDISPATCHED) { promise.awaitEscaped().close() }
                        first.cancelAndJoin()
                        ownerView.resetTraffic()
                        otherView.resetTraffic()

                        val running = async { loop.run() }
                        testScheduler.runCurrent()
                        assertFalse(running.isCompleted, "The second Promise waiter is still active")
                        assertEquals(0, ownerView.schedulerRequests)
                        assertEquals(0, otherView.schedulerRequests)

                        second.cancelAndJoin()
                        withTimeout(1_000) { running.await() }
                        assertTrue(ownerView.schedulerRequests in 1..2)
                        assertTrue(otherView.schedulerRequests in 1..2)
                    }
                }
            }
        }

    @Test
    fun pluginTimersDoNotPollTheDocumentWhileWaitingForAnEarlierPromise() =
        runTest {
            withTimerWebView { context, loop, webView ->
                JsEngineContext().use { plugin ->
                    loop.attachTo(plugin)
                    context.evaluateScript("new Promise(() => {})").use { promise ->
                        val waiting = async(start = CoroutineStart.UNDISPATCHED) { runCatching { promise.awaitEscaped() } }
                        plugin.evaluateScript("globalThis.fired = 0; for (let i = 1; i <= 100; i++) setTimeout(() => fired++, i)").close()
                        webView.resetTraffic()
                        val running = async { loop.run() }
                        testScheduler.advanceTimeBy(101)
                        assertEquals(100, plugin.evaluateScript("fired").use { it.int })
                        assertFalse(running.isCompleted)
                        assertEquals(0, webView.schedulerRequests)
                        webView.onDocumentDetached()
                        withTimeout(1_000) { running.await() }
                        assertTrue(context.isClosed)
                        assertTrue(waiting.await().exceptionOrNull() is JsWebViewContextDetachedException)
                    }
                }
            }
        }

    @Test
    fun synchronousNavigationDecisionDoesNotTickThePage() =
        runTest {
            withTimerWebView(JsEventLoopPolicies(timers = observe)) { _, loop, view ->
                JsEngineContext().use { plugin ->
                    loop.attachTo(plugin)
                    plugin.evaluateScript("globalThis.shouldOverrideUrl = url => url.startsWith('app://')").close()
                    val release = view.holdReply()
                    val running = async { loop.run() }
                    testScheduler.runCurrent()
                    assertFalse(running.isCompleted)
                    view.resetTraffic()
                    var requests = 0
                    view.beforeRequest = { requests++ }
                    try {
                        assertTrue(plugin.evaluateScript("shouldOverrideUrl('app://open')").use { it.boolean })
                        assertFalse(plugin.evaluateScript("shouldOverrideUrl('https://example.org')").use { it.boolean })
                        testScheduler.runCurrent()
                        assertEquals(0, requests)
                        assertEquals(0, view.schedulerRequests)
                    } finally {
                        view.beforeRequest = null
                        release()
                    }
                    withTimeout(1_000) { running.await() }
                }
            }
        }

    @Test
    fun pluginTimersDoNotTickAnUnrelatedMixedContext() =
        runTest {
            withTimerWebView(JsEventLoopPolicies(timers = observe)) { _, loop, view ->
                JsEngineContext().use { plugin ->
                    loop.attachTo(plugin)
                    val schedule = "globalThis.calls = 0; for (let i = 1; i <= 100; i++) setTimeout(() => calls++, i)"
                    plugin.evaluateScript(schedule).close()
                    view.resetTraffic()
                    testScheduler.advanceTimeBy(101)
                    assertEquals(100, plugin.evaluateScript("calls").use { it.int })
                    assertEquals(0, view.schedulerRequests)

                    plugin.evaluateScript(schedule).close()
                    withTimeout(1_000) { loop.run() }
                    assertEquals(100, plugin.evaluateScript("calls").use { it.int })
                    assertEquals(2, view.schedulerRequests, "Only the two asynchronous state reads should touch this page")
                }
            }
        }

    @Test
    fun pluginCallbacksDoNotPollAnObservedPageOnEachTurn() =
        runTest {
            withTimerWebView { _, loop, webView ->
                JsEngineContext().use { plugin ->
                    loop.attachTo(plugin)
                    // A plugin timer can fire before run() starts.
                    webView.resetTraffic()
                    plugin.evaluateScript("globalThis.done = false; setTimeout(() => { done = true; }, 1)").close()
                    testScheduler.advanceTimeBy(2)
                    assertTrue(plugin.evaluateScript("done").use { it.boolean })
                    assertEquals(0, webView.schedulerRequests)

                    val schedules =
                        listOf(
                            "for (let i = 1; i <= 100; i++) setTimeout(() => calls++, i)",
                            "for (let i = 1; i <= 100; i++) setImmediate(() => calls++)",
                            "globalThis.interval = setInterval(() => { if (++calls === 100) clearInterval(interval); }, 1)",
                        )
                    for (schedule in schedules) {
                        webView.resetTraffic()
                        plugin.evaluateScript("globalThis.calls = 0; $schedule").close()
                        withTimeout(1_000) { loop.run() }
                        assertEquals(100, plugin.evaluateScript("calls").use { it.int }, schedule)
                        assertTrue(webView.schedulerRequests in 1..2, schedule)
                    }
                }
            }
        }

    @Test
    fun idleCheckFindsATimerRegisteredWhileWaitingForThePlugin() =
        runTest {
            withTimerWebView { context, loop, webView ->
                JsEngineContext().use { plugin ->
                    loop.attachTo(plugin)
                    plugin.evaluateScript("setTimeout(() => {}, 1)").close()
                    val running = async { loop.run() }
                    testScheduler.runCurrent()

                    webView.delayTimerNotifications = true
                    context.evaluateScript("globalThis.timer = setTimeout(() => {}, 100)").close()
                    testScheduler.advanceTimeBy(2)
                    assertTrue(webView.delayedNotifications.isNotEmpty())
                    assertFalse(running.isCompleted, "The browser timer is still pending")

                    context.evaluateScript("__fireBrowserTimer(timer)").close()
                    webView.flushTimerNotifications()
                    withTimeout(1_000) { running.await() }
                }
            }
        }

    @Test
    fun browserCompletionDuringPluginWorkDoesNotStrandTheObserver() =
        runTest {
            withTimerWebView { context, loop, webView ->
                JsEngineContext().use { plugin ->
                    loop.attachTo(plugin)
                    plugin.evaluateScript("for (let i = 1; i <= 100; i++) setTimeout(() => {}, i)").close()
                    webView.delayTimerNotifications = true
                    context.evaluateScript("globalThis.timer = setTimeout(() => {}, 100)").close()
                    webView.resetTraffic()
                    val running = async { loop.run() }
                    testScheduler.runCurrent()
                    context.evaluateScript("__fireBrowserTimer(timer)").close()
                    assertEquals(2, webView.delayedNotifications.size)
                    withTimeout(1_000) { running.await() }
                    assertTrue(webView.schedulerRequests <= 2)
                    webView.flushTimerNotifications()
                }
            }
        }
}
