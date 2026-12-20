package app.zenmoney.jsbridge

import app.zenmoney.jsbridge.JsEventLoopPolicy.ExistingApiAction.KEEP
import app.zenmoney.jsbridge.JsEventLoopPolicy.ExistingApiAction.OBSERVE
import app.zenmoney.jsbridge.JsEventLoopPolicy.ExistingApiAction.REPLACE
import app.zenmoney.jsbridge.JsEventLoopPolicy.MissingApiAction.INSTALL
import app.zenmoney.jsbridge.JsEventLoopPolicy.MissingApiAction.SKIP
import app.zenmoney.jsbridge.TimerProtocol.observe
import app.zenmoney.jsbridge.TimerProtocol.observeAll
import app.zenmoney.jsbridge.TimerProtocol.observeTimers
import app.zenmoney.jsbridge.TimerProtocol.withTimerWebView
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JsWebViewTimerObservationProtocolTest {
    @Test
    fun failedReplacementRestoresTheOriginalApi() =
        runTest {
            withTimerWebView(policies = null) { context, loop, view ->
                context.evaluateScript("globalThis.original = setTimeout").close()
                view.delayTimerNotifications = true
                view.failTickExtraction = true
                assertFailsWith<IllegalStateException> { loop.attachTo(context) }
                assertTrue(context.evaluateScript("setTimeout === original").use { it.boolean })
            }
        }

    @Test
    fun notificationFromFailedAttachmentDoesNotRegisterWorkAfterReattachment() =
        runTest {
            withTimerWebView(policies = null) { context, eventLoop, webView ->
                webView.delayTimerNotifications = true
                webView.failTickExtraction = true
                val error = assertFailsWith<IllegalStateException> { eventLoop.attachTo(context, JsEventLoopPolicies(timers = observe)) }
                assertEquals("Attachment tick extraction failed", error.message)
                assertEquals(1, webView.delayedNotifications.size)

                eventLoop.attachTo(context, observeTimers)
                webView.onMessage(webView.delayedNotifications.removeLast())
                testScheduler.runCurrent()

                // A registration from the failed attachment would outrank the new page's idle revision.
                withTimeout(1_000) { eventLoop.run() }
            }
        }

    @Test
    fun idleCheckReconcilesAnAlreadyDeliveredRegistrationBeforeWaiting() =
        runTest {
            withTimerWebView { context, loop, webView ->
                context.evaluateScript("globalThis.timer = setTimeout(() => {}, 100)").close()
                testScheduler.runCurrent()
                webView.delayTimerNotifications = true
                context.evaluateScript("__fireBrowserTimer(timer)").close()
                assertEquals(1, webView.delayedNotifications.size)
                withTimeout(1_000) { loop.run() }
                webView.flushTimerNotifications()
                withTimeout(1_000) { loop.run() }
            }
        }

    @Test
    fun nextRunRechecksThePageAfterCancellationWhileWaitingForAnObserver() =
        runTest {
            withTimerWebView { context, loop, webView ->
                context.evaluateScript("globalThis.timer = setTimeout(() => {}, 100)").close()
                val running = async { loop.run() }
                testScheduler.runCurrent()
                assertFalse(running.isCompleted)
                running.cancelAndJoin()

                webView.delayTimerNotifications = true
                context.evaluateScript("clearTimeout(timer)").close()
                assertEquals(1, webView.delayedNotifications.size)
                withTimeout(1_000) { loop.run() }
            }
        }

    @Test
    fun snapshotTracksDelayedRegistrationAndIgnoresNotificationsOlderThanCompletion() =
        runTest {
            withTimerWebView { context, eventLoop, webView ->
                webView.delayTimerNotifications = true
                context.evaluateScript("globalThis.timer = setTimeout(() => {}, 100)").close()
                assertEquals(1, webView.delayedNotifications.size)

                webView.resetTraffic()
                val running = async { eventLoop.run() }
                testScheduler.runCurrent()
                // Only observer messages are delayed; idle checks can complete normally.
                // Without the timer snapshot, run() would already return here.
                assertFalse(running.isCompleted)
                assertTrue(webView.schedulerRequests <= 2, "Waiting for a timer must not poll the page")
                assertEquals(1, webView.delayedNotifications.size)

                context.evaluateScript("__fireBrowserTimer(timer)").close()
                assertEquals(2, webView.delayedNotifications.size)
                webView.onMessage(webView.delayedNotifications.removeLast())
                withTimeout(1_000) { running.await() }

                // A stale registration would make the loop keep waiting past the timeout.
                webView.flushTimerNotifications()
                testScheduler.runCurrent()
                webView.onNextRequest = { }
                assertFailsWith<JsEventLoopIdleTimeoutException> { withTimeout(11_000) { eventLoop.run() } }
            }
        }

    @Test
    fun intervalTicksAndOverlappingTimersNotifyOnlyWhenWorkBecomesPendingAndIdle() =
        runTest {
            withTimerWebView { context, eventLoop, webView ->
                webView.delayTimerNotifications = true
                context
                    .evaluateScript(
                        """
                        globalThis.intervalCalls = 0;
                        globalThis.timeoutCalls = 0;
                        globalThis.interval = setInterval(() => {
                            intervalCalls++;
                            if (intervalCalls === 100) {
                                clearInterval(interval);
                                globalThis.last = setTimeout(() => timeoutCalls++, 100);
                            }
                        }, 100);
                        globalThis.overlap = setTimeout(() => {
                            timeoutCalls++;
                            globalThis.nested = setTimeout(() => timeoutCalls++, 100);
                        }, 100);
                        """.trimIndent(),
                    ).close()
                assertEquals(1, webView.delayedNotifications.size)
                val running = async { eventLoop.run() }
                testScheduler.runCurrent()
                assertFalse(running.isCompleted)

                context
                    .evaluateScript(
                        """
                        for (let index = 0; index < 99; index++) __fireBrowserTimer(interval);
                        __fireBrowserTimer(overlap);
                        __fireBrowserTimer(nested);
                        """.trimIndent(),
                    ).close()
                assertEquals(
                    1,
                    webView.delayedNotifications.size,
                    "Repeated ticks and overlapping timers must not repeat the pending notification",
                )

                // The last interval tick clears itself and schedules a timeout. Its running callback
                // keeps the observer busy throughout, including between clearInterval and setTimeout.
                context.evaluateScript("__fireBrowserTimer(interval)").close()
                testScheduler.runCurrent()
                assertEquals(100, context.evaluateScript("intervalCalls").use { it.int })
                assertEquals(1, webView.delayedNotifications.size)
                assertFalse(running.isCompleted)

                context.evaluateScript("__fireBrowserTimer(last)").close()
                assertEquals(3, context.evaluateScript("timeoutCalls").use { it.int })
                assertEquals(2, webView.delayedNotifications.size, "Only the final callback should notify that work is idle")
                webView.delayedNotifications.forEach(webView.onMessage)
                webView.delayedNotifications.clear()
                withTimeout(1_000) { running.await() }
            }
        }

    @Test
    fun failedObserverDisposalDoesNotStrandTheLoopCompletionWaiter() =
        runTest {
            withTimerWebView { context, eventLoop, webView ->
                context.evaluateScript("setTimeout(() => {}, 100)").close()
                val running = async { eventLoop.run() }
                testScheduler.runCurrent()
                assertFalse(running.isCompleted)

                var completionCalled = false
                eventLoop.onCompletion = { _, _ -> completionCalled = true }
                webView.failNextEvaluation = true
                eventLoop.cancel()

                withTimeout(1_000) { running.await() }
                assertEquals(1, webView.failedEvaluations)
                assertTrue(completionCalled, "A failed disposal RPC must still publish loop completion")
            }
        }

    @Test
    fun keepingAllApisDoesNotStartAnUnusedWebView() =
        runTest {
            withTimerWebView(policies = null) { context, loop, view ->
                val keep = JsEventLoopPolicy(KEEP, SKIP)
                var requests = 0
                view.beforeRequest = { requests++ }
                loop.attachTo(context, JsEventLoopPolicies(keep, keep, keep))
                withTimeout(1_000) { loop.runAndComplete() }
                assertEquals(0, requests)
                assertEquals(0, view.schedulerRequests)
            }
        }

    @Test
    fun attachmentSkipsPropertyReadsRuledOutByThePolicies() =
        runTest {
            withTimerWebView(JsEventLoopPolicies()) { _, _, view ->
                assertEquals(listOf("tick", "readState"), view.propertyReads)
            }
            withTimerWebView(observeTimers) { _, _, view ->
                assertEquals(listOf("dispose", "readState"), view.propertyReads)
            }
        }

    @Test
    fun initializedContextsWithoutObserversNeedOneAsynchronousCheck() =
        runTest {
            for (policy in listOf(JsEventLoopPolicy(KEEP, SKIP), JsEventLoopPolicy(REPLACE, INSTALL))) {
                withTimerWebView(JsEventLoopPolicies(policy, policy, policy)) { context, eventLoop, webView ->
                    context.evaluateScript("42").close()
                    webView.resetTraffic()

                    withTimeout(1_000) { eventLoop.runAndComplete() }

                    assertEquals(1, webView.schedulerRequests, "Idle run: $policy")
                    assertEquals(if (policy.ifPresent == KEEP) 1 else 0, webView.barriers)
                    assertEquals(0, webView.callbackReplies)
                    assertEquals(
                        0,
                        webView.functionResults.count { it.startsWith("[\"h\",") },
                        "Idle checks must not export a Promise handle",
                    )
                    assertEquals(emptyList(), webView.nativeEvents)
                }
            }
        }

    @Test
    fun unavailableObserversDoNotAddDisposalRpc() =
        runTest {
            for (removeTimers in listOf(false, true)) {
                for (ifMissing in listOf(SKIP, INSTALL)) {
                    withTimerWebView(policies = null) { context, eventLoop, webView ->
                        context
                            .evaluateScript(
                                """
                                delete globalThis.setImmediate;
                                delete globalThis.clearImmediate;
                                delete globalThis.process;
                                if ($removeTimers) {
                                    for (const name of ['setTimeout', 'setInterval', 'clearTimeout', 'clearInterval']) {
                                        delete globalThis[name];
                                    }
                                }
                                """.trimIndent(),
                            ).close()
                        val policy = JsEventLoopPolicy(OBSERVE, ifMissing)
                        webView.resetTraffic()
                        eventLoop.attachTo(
                            context,
                            policies =
                                JsEventLoopPolicies(
                                    timers = if (removeTimers) policy else JsEventLoopPolicy(KEEP, SKIP),
                                    immediate = policy,
                                    nextTick = policy,
                                ),
                        )
                        assertEquals(
                            if (ifMissing == SKIP) listOf("dispose") else listOf("dispose", "tick", "readState"),
                            webView.propertyReads,
                            "Resolved policies must not require a separate availability RPC",
                        )
                        webView.resetTraffic()

                        withTimeout(1_000) { eventLoop.runAndComplete() }

                        assertEquals(1, webView.schedulerRequests, "No observer was installed: $policy")
                        assertEquals(if (ifMissing == SKIP) 1 else 0, webView.barriers)
                        assertEquals(emptyList(), webView.nativeEvents)
                        assertEquals(0, webView.functionResults.count { it.startsWith("[\"h\",") })
                    }
                }
            }
        }

    @Test
    fun oneQueuedCallbackNeedsOneTickAndOneIdleCheck() =
        runTest {
            for (scheduler in listOf("setImmediate", "process.nextTick")) {
                withTimerWebView(JsEventLoopPolicies()) { context, loop, view ->
                    context.evaluateScript("globalThis.calls = 0; $scheduler(() => calls++)").close()
                    testScheduler.runCurrent()
                    view.resetTraffic()
                    withTimeout(1_000) { loop.run() }
                    assertEquals(2, view.functionCalls, "One callback tick and one idle check for $scheduler")
                    assertEquals(1, view.blockingFunctionCalls)
                    assertEquals(1, context.evaluateScript("calls").use { it.int })
                }
            }
        }

    @Test
    fun cancelledImmediateNeedsOnlyTheIdleCheck() =
        runTest {
            withTimerWebView(JsEventLoopPolicies()) { context, loop, view ->
                view.resetTraffic()
                context.evaluateScript("clearImmediate(setImmediate(() => {}))").close()
                testScheduler.runCurrent()
                assertEquals(emptyList(), view.nativeEvents)
                withTimeout(1_000) { loop.run() }
                assertEquals(1, view.functionCalls)
            }
        }

    @Test
    fun clearingAnAlreadyReportedImmediateRetractsItsTurn() =
        runTest {
            withTimerWebView(JsEventLoopPolicies()) { context, loop, view ->
                context.evaluateScript("globalThis.id = setImmediate(() => {})").close()
                testScheduler.runCurrent()
                assertEquals(listOf("queued"), view.nativeEvents)
                context.evaluateScript("clearImmediate(id)").close()
                testScheduler.runCurrent()
                view.resetTraffic()
                loop.run()
                assertEquals(0, view.blockingFunctionCalls)
                assertEquals(1, view.functionCalls)
            }
        }

    @Test
    fun anOldIdleReplyCannotRestoreACancelledTurn() =
        runTest {
            withTimerWebView(JsEventLoopPolicies()) { context, loop, view ->
                val releaseWakeup = view.holdMessage { it.contains("\"queued\"") }
                context.evaluateScript("globalThis.id = setImmediate(() => {})").close()
                view.resetTraffic()
                val releaseCheck = view.holdReply()
                val running = async { loop.run() }
                testScheduler.runCurrent()
                assertFalse(running.isCompleted)
                // The page clears its own callback before the dispatcher receives the old snapshot.
                view.evaluateJavaScript("clearImmediate(id)")
                releaseCheck()
                releaseWakeup()
                withTimeout(1_000) { running.await() }
                assertEquals(0, view.blockingFunctionCalls)
            }
        }

    @Test
    fun aDelayedClearCannotRemoveANewerTurn() =
        runTest {
            withTimerWebView(JsEventLoopPolicies()) { context, loop, view ->
                context.evaluateScript("globalThis.id = setImmediate(() => {})").close()
                testScheduler.runCurrent()
                val release = view.holdMessage { it.contains("\"drained\"") }
                context.evaluateScript("clearImmediate(id)").close()
                context.evaluateScript("globalThis.calls = 0; setImmediate(() => calls++)").close()
                testScheduler.runCurrent()
                release()
                testScheduler.runCurrent()
                view.resetTraffic()
                loop.run()
                assertEquals(1, context.evaluateScript("calls").use { it.int })
                assertEquals(2, view.functionCalls, "The new turn must be ready before the idle check")
            }
        }

    @Test
    fun directPromiseCanCancelTheInitialImmediateBeforeItsWakeup() =
        runTest {
            withTimerWebView(JsEventLoopPolicies()) { context, loop, view ->
                view.resetTraffic()
                context.evaluateScript("const id = setImmediate(() => {}); Promise.resolve().then(() => clearImmediate(id))").close()
                withTimeout(1_000) { loop.run() }
                assertEquals(emptyList(), view.nativeEvents)
                assertEquals(0, view.blockingFunctionCalls)
                assertEquals(1, view.functionCalls)
            }
        }

    @Test
    fun drainingNextTicksFromTimerDoesNotLeaveAnEmptyPageTurn() =
        runTest {
            for (delayWakeup in listOf(false, true)) {
                withTimerWebView(JsEventLoopPolicies()) { context, loop, view ->
                    val release = if (delayWakeup) view.holdMessage { it.contains("\"queued\"") } else null
                    context.evaluateScript("globalThis.calls = 0; process.nextTick(() => calls++); setTimeout(() => calls++, 1)").close()
                    testScheduler.advanceTimeBy(2)
                    assertEquals(2, context.evaluateScript("calls").use { it.int })
                    release?.invoke()
                    testScheduler.runCurrent()

                    view.resetTraffic()
                    withTimeout(1_000) { loop.run() }
                    assertEquals(0, view.blockingFunctionCalls, "The timer already ran the nextTick, delayed=$delayWakeup")
                    assertEquals(1, view.functionCalls)
                }
            }
        }

    @Test
    fun lateCancelMessageDoesNotRetryAnAlreadyClearedTimer() =
        runTest {
            for (cancelFromNextTick in listOf(true, false)) {
                withTimerWebView(JsEventLoopPolicies()) { context, loop, view ->
                    val release = view.holdMessage { it.contains("\"cancel\"") }
                    view.resetTraffic()
                    val script =
                        if (cancelFromNextTick) {
                            "const id = setTimeout(() => calls++, 1); process.nextTick(() => clearTimeout(id))"
                        } else {
                            "const id = setInterval(() => { calls++; Promise.resolve().then(() => clearInterval(id)); }, 1)"
                        }
                    context.evaluateScript("globalThis.calls = 0; $script").close()
                    testScheduler.advanceTimeBy(6)
                    release()
                    withTimeout(1_000) { loop.run() }
                    assertEquals(if (cancelFromNextTick) 0 else 1, context.evaluateScript("calls").use { it.int })
                    assertEquals(1, view.blockingFunctionCalls, "Only the turn that cancelled the timer should run")
                }
            }
        }

    @Test
    fun cancellingATimerFromItsPrecedingNextTickDoesNotLeaveAnEmptyTurn() =
        runTest {
            for (cancel in listOf("clearTimeout(timer)", "Promise.resolve().then(() => clearTimeout(timer))")) {
                withTimerWebView(JsEventLoopPolicies()) { context, loop, view ->
                    view.resetTraffic()
                    context
                        .evaluateScript(
                            """
                            globalThis.calls = 0;
                            const timer = setTimeout(() => calls++, 1);
                            process.nextTick(() => { calls++; $cancel; });
                            """.trimIndent(),
                        ).close()
                    testScheduler.advanceTimeBy(2)
                    assertEquals(1, context.evaluateScript("calls").use { it.int })
                    assertEquals(1, view.blockingFunctionCalls, "Only the nextTick needs to run: $cancel")

                    view.resetTraffic()
                    withTimeout(1_000) { loop.run() }
                    assertEquals(0, view.blockingFunctionCalls, "The timer already ran the nextTick: $cancel")
                    assertEquals(1, view.functionCalls)
                }
            }
        }

    @Test
    fun directPromiseCanCancelTheNextImmediate() =
        runTest {
            withTimerWebView(JsEventLoopPolicies()) { context, loop, view ->
                context
                    .evaluateScript(
                        """
                        globalThis.calls = 0;
                        setImmediate(() => {
                            calls++;
                            const id = setImmediate(() => calls++);
                            Promise.resolve().then(() => clearImmediate(id));
                        });
                        """.trimIndent(),
                    ).close()
                testScheduler.runCurrent()

                view.resetTraffic()
                withTimeout(1_000) { loop.run() }
                assertEquals(1, view.blockingFunctionCalls)
                assertEquals(2, view.functionCalls)
                assertEquals(1, context.evaluateScript("calls").use { it.int })
            }
        }

    @Test
    fun lateQueuedEventAfterClearDoesNotForceEmptyTick() =
        runTest {
            for (policies in listOf(JsEventLoopPolicies(), JsEventLoopPolicies(timers = observe))) {
                withTimerWebView(policies) { context, loop, view ->
                    view.delayTimerNotifications = true
                    context.evaluateScript("globalThis.token = setImmediate(() => {})").close()
                    assertEquals(1, view.delayedNotifications.size)
                    context.evaluateScript("clearImmediate(token)").close()
                    withTimeout(1_000) { loop.run() }

                    view.flushTimerNotifications()
                    testScheduler.runCurrent()
                    view.resetTraffic()
                    withTimeout(1_000) { loop.run() }
                    assertEquals(0, view.blockingFunctionCalls)
                    assertEquals(if (policies.timers == observe) 2 else 1, view.functionCalls)

                    context.evaluateScript("setImmediate(() => {})").close()
                    assertEquals(listOf("queued"), view.nativeEvents, "The next registration still needs a wakeup")
                    withTimeout(1_000) { loop.run() }
                }
            }
        }

    @Test
    fun delayedQueuedNotificationDoesNotTickAnAlreadyDrainedQueue() =
        runTest {
            withTimerWebView(JsEventLoopPolicies()) { context, loop, view ->
                view.delayTimerNotifications = true
                context.evaluateScript("setImmediate(() => {})").close()
                assertEquals(1, view.delayedNotifications.size)
                withTimeout(1_000) { loop.run() }

                view.flushTimerNotifications()
                testScheduler.runCurrent()
                view.resetTraffic()
                withTimeout(1_000) { loop.run() }
                assertEquals(1, view.functionCalls, "Only the idle check should reach the page")
            }
        }

    @Test
    fun queuedWakeupsAreCoalescedAndDoNotAwaitNativeReplies() =
        runTest {
            withTimerWebView(JsEventLoopPolicies()) { context, eventLoop, webView ->
                webView.delayCallbackReplies = true
                webView.resetTraffic()
                repeat(2) { iteration ->
                    context
                        .evaluateScript(
                            """
                            globalThis.calls = 0;
                            for (let i = 0; i < 100; i++) {
                                process.nextTick(() => {
                                    calls++;
                                    setImmediate(() => { calls++; process.nextTick(() => calls++); });
                                });
                            }
                            """.trimIndent(),
                        ).close()
                    assertEquals(iteration + 1, webView.nativeEvents.count { it == "queued" })
                    withTimeout(1_000) { eventLoop.run() }
                    assertEquals(300, context.evaluateScript("calls").use { it.int })
                    assertEquals(
                        iteration + 1,
                        webView.nativeEvents.count { it == "queued" },
                        "Callbacks queued inside tick need no notification",
                    )
                    assertTrue(
                        webView.functionCalls <= 105 * (iteration + 1),
                        "Only callback ticks, the idle check and one native wakeup should require RPCs",
                    )
                    assertTrue(webView.delayedCallbackReplies.isNotEmpty(), "Native callback Promises are still unresolved")
                }
                webView.delayCallbackReplies = false
                webView.flushCallbackReplies()
            }
        }

    @Test
    fun microtaskChainsDoNotWakeAnAlreadyDrainingQueue() =
        runTest {
            for (scheduler in listOf("setImmediate", "process.nextTick")) {
                withTimerWebView(JsEventLoopPolicies()) { context, eventLoop, webView ->
                    webView.delayCallbackReplies = true
                    repeat(2) {
                        webView.resetTraffic()
                        context
                            .evaluateScript(
                                """
                                globalThis.calls = 0;
                                function work() {
                                    if (++calls < 100) Promise.resolve().then(() => $scheduler(work));
                                }
                                $scheduler(work);
                                """.trimIndent(),
                            ).close()

                        withTimeout(1_000) { eventLoop.run() }

                        assertEquals(100, context.evaluateScript("calls").use { it.int }, scheduler)
                        assertEquals(listOf("queued"), webView.nativeEvents, "Only the initial registration needs a wakeup: $scheduler")
                        assertTrue(
                            webView.functionCalls <= 104,
                            "100 callbacks need at most 104 RPCs, including the initial wakeup job and idle check: $scheduler",
                        )
                        assertTrue(webView.delayedCallbackReplies.isNotEmpty(), "Queue progress must not await native replies")
                    }
                    webView.delayCallbackReplies = false
                    webView.flushCallbackReplies()
                }
            }
        }

    @Test
    fun microtaskChainCompletesWithoutOptionalBridgeMethods() =
        runTest {
            withTimerWebView(policies = null) { context, loop, view ->
                context.evaluateScript("delete $JS_RUNTIME_BRIDGE.asNotification; delete $JS_RUNTIME_BRIDGE.deferResult").close()
                loop.attachTo(context)
                view.delayCallbackReplies = true
                context
                    .evaluateScript(
                        """
                        globalThis.calls = 0;
                        function work() {
                            if (++calls < 100) Promise.resolve().then(() => setImmediate(work));
                        }
                        setImmediate(work);
                        """.trimIndent(),
                    ).close()

                withTimeout(1_000) { loop.run() }
                assertEquals(100, context.evaluateScript("calls").use { it.int })
                view.delayCallbackReplies = false
                view.flushCallbackReplies()
            }
        }

    @Test
    fun nativeCallbackRepliesDoNotRequestRendererAcknowledgements() =
        runTest {
            withTimerWebView(JsEventLoopPolicies()) { context, eventLoop, webView ->
                context.globalThis["nativeCall"] =
                    JsFunction(context) { args ->
                        if (args[0].boolean) error("native failure")
                        JsNumber(42)
                    }
                webView.resetTraffic()
                context
                    .evaluateScript(
                        """
                        nativeCall(false).then(value => { globalThis.nativeResult = value; });
                        nativeCall(true).catch(error => { globalThis.nativeError = error.message; });
                        """.trimIndent(),
                    ).close()

                withTimeout(1_000) { eventLoop.run() }

                assertEquals(42, context.evaluateScript("nativeResult").use { it.int })
                assertEquals("native failure", context.evaluateScript("nativeError").use { it.string })
                assertTrue(webView.callbackReplies >= 2, "Both success and failure must reach JavaScript")
                assertEquals(
                    0,
                    webView.callbackReplyAcknowledgements,
                    "Native callback replies have no request awaiting an acknowledgement",
                )
            }
        }

    @Test
    fun cancellingTimerJobDoesNotLeaveAPendingRegistration() =
        runTest {
            withTimerWebView(JsEventLoopPolicies()) { context, loop, view ->
                view.delayCallbackReplies = true
                context.evaluateScript("setInterval(() => {}, 100)").close()
                testScheduler.runCurrent()
                loop.coroutineContext[Job]!!
                    .children
                    .single()
                    .cancelAndJoin()
                withTimeout(1_000) { loop.runAndComplete() }
                view.flushCallbackReplies()
            }
        }

    @Test
    fun cancelDeliveredBeforeScheduleDoesNotStartAnInterval() =
        runTest {
            withTimerWebView(JsEventLoopPolicies()) { context, loop, view ->
                view.delayTimerNotifications = true
                context.evaluateScript("clearInterval(setInterval(() => {}, 10))").close()
                assertEquals(listOf("schedule", "cancel"), view.nativeEvents)
                view.onMessage(view.delayedNotifications.removeLast())
                view.flushTimerNotifications()
                testScheduler.runCurrent()
                view.resetTraffic()

                withTimeout(100) { loop.runAndComplete() }
                assertEquals(1, view.functionCalls, "A cancelled interval needs no ticks")
            }
        }

    @Test
    fun nativeTimerIdsAndCancellationDoNotDependOnAcknowledgements() =
        runTest {
            withTimerWebView(JsEventLoopPolicies()) { context, eventLoop, webView ->
                webView.delayCallbackReplies = true
                webView.resetTraffic()
                context
                    .evaluateScript(
                        """
                        globalThis.calls = 0;
                        globalThis.timer = setTimeout(() => calls++, 1);
                        globalThis.cancelled = setInterval(() => calls++, 1);
                        globalThis.idsAreNumbers = typeof timer === 'number' && typeof cancelled === 'number';
                        clearTimeout(cancelled);
                        for (let i = 0; i < 100; i++) { clearInterval(cancelled); clearTimeout(-1); }
                        """.trimIndent(),
                    ).close()
                assertTrue(context.evaluateScript("idsAreNumbers").use { it.boolean })
                withTimeout(1_000) { eventLoop.run() }
                assertEquals(1, context.evaluateScript("calls").use { it.int })
                context.evaluateScript("clearTimeout(timer)").close()
                assertEquals(2, webView.nativeEvents.count { it == "schedule" })
                assertEquals(1, webView.nativeEvents.count { it == "cancel" }, "Only cancelling a live native timer needs a native call")
                assertTrue(webView.delayedCallbackReplies.isNotEmpty())
                webView.delayCallbackReplies = false
                webView.flushCallbackReplies()
            }
        }

    @Test
    fun rejectedNativeTimerPromisesReleaseRegistrationsAndAreHandled() =
        runTest {
            withTimerWebView(policies = null) { context, eventLoop, webView ->
                context.evaluateScript(jsCaptureTimerMaps).close()
                eventLoop.attachTo(context)
                context.evaluateScript(jsBoundTimerScheduling).close()
                webView.delayTimerNotifications = true
                context.evaluateScript("globalThis.timer = setTimeout(() => {}, 100)").close()
                context
                    .evaluateScript(
                        "globalThis.registry = __timerMaps.find(map => { const item = map.get(timer); return item && typeof item.callback === 'function'; })",
                    ).close()
                assertEquals(1, context.evaluateScript("registry.size").use { it.int })
                webView.rejectNotification(webView.delayedNotifications.removeLast())
                // The backing engine's rejection tracker also schedules host turns, even for handled
                // rejections. Deliver those registrations; they are distinct from the rejected timer.
                webView.flushTimerNotifications()
                withTimeout(1_000) { eventLoop.run() }
                assertEquals(0, context.evaluateScript("registry.size").use { it.int })
                assertEquals("", context.evaluateScript("__unhandledReasons.join(';')").use { it.string })

                webView.delayTimerNotifications = true
                context.evaluateScript("clearTimeout(setTimeout(() => {}, 100))").close()
                assertEquals(2, webView.delayedNotifications.size)
                webView.delayedNotifications
                    .toList()
                    .also { webView.delayedNotifications.clear() }
                    .forEach(webView::rejectNotification)
                webView.flushTimerNotifications()
                withTimeout(1_000) { eventLoop.run() }
                assertEquals("", context.evaluateScript("__unhandledReasons.join(';')").use { it.string })
            }
        }

    @Test
    fun mixedObserversShareOnePendingBoundaryAndKeepIntervalTicksLocal() =
        runTest {
            withTimerWebView(policies = null) { context, eventLoop, webView ->
                context
                    .evaluateScript(
                        """
                        (() => {
                            const schedule = setTimeout;
                            globalThis.setImmediate = (callback, ...args) => schedule(callback, 0, ...args);
                            globalThis.clearImmediate = clearTimeout;
                            globalThis.process = { nextTick(callback, ...args) {
                                globalThis.nextTickId = schedule(callback, 0, ...args);
                            } };
                        })();
                        """.trimIndent(),
                    ).close()
                eventLoop.attachTo(context, observeAll)
                webView.delayCallbackReplies = true
                webView.resetTraffic()
                context
                    .evaluateScript(
                        """
                        globalThis.calls = 0;
                        globalThis.interval = setInterval(() => calls++, 100);
                        globalThis.immediate = setImmediate(() => calls++);
                        process.nextTick(() => calls++);
                        """.trimIndent(),
                    ).close()
                assertEquals(listOf("observe"), webView.nativeEvents)
                val running = async { eventLoop.run() }
                testScheduler.runCurrent()
                assertFalse(running.isCompleted)
                context
                    .evaluateScript(
                        """
                        for (let i = 0; i < 100; i++) __fireBrowserTimer(interval);
                        clearTimeout(interval);
                        __fireBrowserTimer(immediate);
                        """.trimIndent(),
                    ).close()
                testScheduler.runCurrent()
                assertFalse(running.isCompleted)
                assertEquals(
                    listOf("observe"),
                    webView.nativeEvents,
                    "Repeating callbacks and other groups finishing do not cross the idle boundary",
                )
                context.evaluateScript("__fireBrowserTimer(nextTickId)").close()
                withTimeout(1_000) { running.await() }
                assertEquals(102, context.evaluateScript("calls").use { it.int })
                assertEquals(listOf("observe", "observe"), webView.nativeEvents)
                assertTrue(webView.delayedCallbackReplies.size >= 2)
                webView.delayCallbackReplies = false
                webView.flushCallbackReplies()
            }
        }

    @Test
    fun tickReportsObservedRegistrationsWithoutNotificationRoundTrips() =
        runTest {
            withTimerWebView(JsEventLoopPolicies(timers = observe)) { context, eventLoop, webView ->
                context
                    .evaluateScript(
                        """
                        globalThis.calls = 0;
                        setImmediate(() => {
                            for (let i = 0; i < 100; i++) clearTimeout(setTimeout(() => {}, 100));
                            globalThis.timer = setTimeout(() => calls++, 100);
                        });
                        """.trimIndent(),
                    ).close()
                webView.resetTraffic()
                val running = async { eventLoop.run() }
                testScheduler.runCurrent()
                assertFalse(running.isCompleted, "The loop must wait for the remaining observed callback")
                assertEquals(emptyList(), webView.nativeEvents, "The tick result replaces all observe notifications inside tick")

                context.evaluateScript("__fireBrowserTimer(timer)").close()
                withTimeout(1_000) { running.await() }
                assertEquals(1, context.evaluateScript("calls").use { it.int })
                assertEquals(listOf("observe"), webView.nativeEvents, "External completion still needs a notification")
            }
        }

    @Test
    fun callbackCanClearAnObservedTimerWhileTheLoopIsWaitingForIt() =
        runTest {
            withTimerWebView(JsEventLoopPolicies(timers = observe)) { context, loop, webView ->
                context.evaluateScript("globalThis.timer = setTimeout(() => {}, 100)").close()
                val running = async { loop.run() }
                testScheduler.runCurrent()
                assertFalse(running.isCompleted)

                webView.resetTraffic()
                context.evaluateScript("setImmediate(() => clearTimeout(timer))").close()
                withTimeout(1_000) { running.await() }
                assertEquals(listOf("queued"), webView.nativeEvents)
            }
        }

    @Test
    fun failedTickReportsTheCancellationOfTheLastObservedTimer() =
        runTest {
            withTimerWebView(JsEventLoopPolicies(timers = observe)) { context, loop, view ->
                context
                    .evaluateScript(
                        """
                        const timer = setInterval(() => {}, 100);
                        setImmediate(() => { clearInterval(timer); throw Error('boom'); });
                        """.trimIndent(),
                    ).close()
                testScheduler.runCurrent()
                view.resetTraffic()
                assertEquals("boom", assertFailsWith<JsException> { loop.run() }.message)
                testScheduler.runCurrent()
                assertEquals(listOf("observe"), view.nativeEvents)

                // A missing snapshot must time out instead of waiting for the cancelled interval.
                val release = view.holdReply()
                assertFailsWith<JsEventLoopIdleTimeoutException> { withTimeout(11_000) { loop.run() } }
                release()
                withTimeout(1_000) { loop.run() }
            }
        }

    @Test
    fun failedTickReportsANewObservedTimer() =
        runTest {
            withTimerWebView(JsEventLoopPolicies(timers = observe)) { context, loop, view ->
                context
                    .evaluateScript(
                        """
                        setImmediate(() => {
                            globalThis.timer = setTimeout(() => {}, 100);
                            throw Error('boom');
                        });
                        """.trimIndent(),
                    ).close()
                testScheduler.runCurrent()
                view.resetTraffic()
                assertEquals("boom", assertFailsWith<JsException> { loop.run() }.message)
                testScheduler.runCurrent()
                assertEquals(listOf("observe"), view.nativeEvents)

                val release = view.holdReply()
                val retry = async { loop.run() }
                testScheduler.advanceTimeBy(10_001)
                assertFalse(retry.isCompleted)
                release()
                context.evaluateScript("__fireBrowserTimer(timer)").close()
                withTimeout(1_000) { retry.await() }
            }
        }

    @Test
    fun idleCheckTimeoutPreservesObservedTimerCancellationInsideTick() = checkMixedTickTimeout(clear = true)

    @Test
    fun idleCheckTimeoutPreservesObservedTimerRegistrationInsideTick() = checkMixedTickTimeout(clear = false)

    private fun checkMixedTickTimeout(clear: Boolean) =
        runTest {
            withTimerWebView(JsEventLoopPolicies(timers = observe)) { context, loop, webView ->
                val register = "globalThis.timer = setTimeout(() => {}, 30000)"
                if (clear) context.evaluateScript(register).close()
                val action = if (clear) "clearTimeout(timer)" else register
                context.evaluateScript("setImmediate(() => { $action; globalThis.done = true })").close()
                testScheduler.runCurrent()

                // Hold the idle check immediately following the callback tick.
                val release = webView.holdReply(skip = 1)
                val running =
                    async {
                        if (clear) {
                            assertFailsWith<JsEventLoopIdleTimeoutException> { loop.run() }
                        } else {
                            loop.run()
                        }
                    }
                testScheduler.advanceTimeBy(10_001)

                assertTrue(context.evaluateScript("done").use { it.boolean })
                if (clear) {
                    assertTrue(running.isCompleted, "Still waiting after the only timer was cleared")
                } else {
                    assertFalse(running.isCompleted, "Returned before the browser timer fired")
                    context.evaluateScript("__fireBrowserTimer(timer)").close()
                }
                release()
                withTimeout(1_000) { running.await() }
            }
        }

    @Test
    fun disposingAnObserverDoesNotNotifyAnAlreadyCancelledNativeLoop() =
        runTest {
            withTimerWebView { context, eventLoop, webView ->
                context.evaluateScript("setTimeout(() => {}, 100)").close()
                val running = async { eventLoop.run() }
                testScheduler.runCurrent()
                assertFalse(running.isCompleted)
                webView.resetTraffic()

                eventLoop.cancel()
                withTimeout(1_000) { running.await() }

                assertEquals(emptyList(), webView.nativeEvents)
                assertEquals(1, webView.functionCalls, "One disposal RPC restores all observed functions")
            }
        }
}
