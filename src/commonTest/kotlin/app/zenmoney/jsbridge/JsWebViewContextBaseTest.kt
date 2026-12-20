package app.zenmoney.jsbridge

import app.zenmoney.jsbridge.JsEventLoopPolicy.ExistingApiAction.KEEP
import app.zenmoney.jsbridge.JsEventLoopPolicy.ExistingApiAction.OBSERVE
import app.zenmoney.jsbridge.JsEventLoopPolicy.MissingApiAction.SKIP
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

abstract class JsWebViewContextBaseTest : JsContextTest() {
    protected open fun runBrowserTimerTest(block: suspend TestScope.() -> Unit) = runTest { block() }

    @Test
    fun createObjectReturnsDistinctPlainObjects() {
        jsScoped(context) {
            val first = JsObject()
            val second = JsObject()
            val isPlain = eval("value => Object.getPrototypeOf(value) === Object.prototype && !Reflect.ownKeys(value).length") as JsFunction
            assertTrue(isPlain(first).boolean)
            first["value"] = JsNumber(42)
            assertEquals(42, first["value"].int)
            assertTrue(isPlain(second).boolean)
        }
    }

    @Test
    fun executesALargeScriptInTheSameSessionTwice() {
        val script = "/*" + "x".repeat(2_000_000) + "*/\nglobalThis.count = (globalThis.count || 0) + 1; count"
        assertEquals(1, context.evaluateScript(script).use { it.int })
        assertEquals(2, context.evaluateScript(script).use { it.int })
    }

    @Test
    fun nativeCallbackReadsStateAndCallsJsOnTheSameContext() =
        runTestWithEventLoop {
            context.globalThis["readAndCall"] =
                JsFunction(context) { args ->
                    val increment = args.single() as JsFunction
                    increment(context.globalThis["b"])
                }

            val result = context.evaluateScript("globalThis.b = 41; readAndCall(x => x + 1)")
            assertEquals(42, result.use { it.awaitEscaped().use { value -> value.int } })
        }

    @Test
    fun closeObserverIgnoresJavaScriptErrorsCallbacksAndConversions() =
        runTestWithEventLoop {
            val observed = mutableListOf<Throwable?>()
            val registration = context.invokeOnClose { error -> observed += error }
            try {
                assertFailsWith<JsException> { context.evaluateScript("throw new Error('JavaScript only')") }
                context.createError(IllegalArgumentException("native value")).close()
                context.globalThis["failCallback"] = JsFunction(context) { error("callback") }
                context.globalThis["failPromise"] = JsFunction(context) { JsPromise { error("promise") } }
                context.globalThis["failExecutor"] = JsFunction(context) { JsPromise(context) { _, _ -> error("executor") } }
                val result =
                    context.evaluateScript(
                        """
                        (async () => {
                            let caught = 0;
                            for (const fail of [failCallback, failPromise, failExecutor]) {
                                try { await fail(); } catch (error) { caught++; }
                            }
                            return caught;
                        })()
                        """.trimIndent(),
                    )

                assertEquals(3, withTimeout(5_000) { result.awaitEscaped().int })
                assertTrue(observed.isEmpty())
                assertFalse(context.isClosed)
            } finally {
                registration.dispose()
            }
        }

    @Test
    fun evaluatesScriptsWithAValueTransformInTheProvidedScope() {
        val webViewContext = assertIs<JsWebViewContext>(context)
        val result =
            jsScoped(webViewContext) {
                val transform = eval("value => ({ answer: value + 1 })") as JsFunction
                val result = webViewContext.eval("let value = 40; if (true) value + 1;", transform) as JsObject
                assertEquals(42, result["answer"].int)
                assertTrue(result in this)
                val fail = eval("() => { throw new RangeError('transform failed'); }") as JsFunction
                assertEquals("RangeError", assertFailsWith<JsException> { webViewContext.eval("42", fail) }.name)
                val syntaxFailure = assertFailsWith<JsException> { webViewContext.eval("let = ;", fail) }
                assertFalse(syntaxFailure.message.orEmpty().contains("transform failed"))
                assertEquals(
                    "TypeError",
                    assertFailsWith<JsException> { webViewContext.eval("throw new TypeError('script failed')", fail) }.name,
                )
                assertEquals(43, eval("43").int)
                result
            }
        assertTrue(result.isClosed)
    }

    @Test
    fun doesNotAwaitScriptOrTransformPromises() {
        jsScoped(context) {
            val webViewContext = assertIs<JsWebViewContext>(context)
            val inspect = eval("value => value instanceof Promise ? 42 : 0") as JsFunction
            assertEquals(42, webViewContext.eval("new Promise(() => {})", inspect).int)
            val createPromise = eval("() => new Promise(() => {})") as JsFunction
            assertIs<JsPromise>(webViewContext.eval("42", createPromise))
        }
    }

    @Test
    fun rejectsTransformsAndScopesFromAnotherContextBeforeExecutingScript() {
        val webViewContext = assertIs<JsWebViewContext>(context)
        JsEngineContext().use { otherContext ->
            jsScoped(webViewContext) {
                val transform = eval("value => value") as JsFunction
                eval("globalThis.transformScriptExecuted = false")
                jsScoped(otherContext) {
                    assertFailsWith<IllegalArgumentException> {
                        webViewContext.eval("globalThis.transformScriptExecuted = true", transform)
                    }
                    val foreignTransform = eval("value => value") as JsFunction
                    jsScoped(webViewContext) {
                        assertFailsWith<IllegalArgumentException> {
                            webViewContext.eval("globalThis.transformScriptExecuted = true", foreignTransform)
                        }
                    }
                }
                assertFalse(eval("transformScriptExecuted").boolean)
            }
        }
    }

    @Test
    fun executesWhenPageDisablesEval() {
        context.evaluateScript("globalThis.eval = () => { throw new EvalError('Page disabled eval'); }").close()

        assertEquals(42, context.evaluateScript("42").use { it.int })
        val exception = assertFailsWith<JsException> { context.evaluateScript("throw new Error('original failure')") }
        assertEquals("original failure", exception.message)
        assertEquals("Error", exception.name)
        assertFalse(context.isClosed)
    }

    @Test
    fun reportsOriginalErrorWhenItsPropertiesThrow() {
        val exception =
            assertFailsWith<JsException> {
                context.evaluateScript(
                    """
                    throw Object.defineProperties(new Error('original failure'), {
                        name: { get() { throw new Error('name getter failed'); } },
                        detail: { enumerable: true, get() { throw new Error('detail getter failed'); } }
                    });
                    """.trimIndent(),
                )
            }

        assertEquals("original failure", exception.message)
        assertEquals("", exception.name)
        assertTrue(exception.data.isEmpty())
        assertEquals(42, context.evaluateScript("42").use { it.int })
    }

    @Test
    fun rejectsDetachedUint8ArrayDuringByteCopy() {
        val value =
            assertIs<JsUint8Array>(
                context.evaluateScript(
                    """
                    (() => {
                        const memory = new WebAssembly.Memory({ initial: 1, maximum: 2 });
                        const bytes = new Uint8Array(memory.buffer);
                        memory.grow(1);
                        return bytes;
                    })()
                    """.trimIndent(),
                ),
            )

        val exception = assertFailsWith<JsException> { value.toByteArray() }

        assertEquals("Cannot encode a detached Uint8Array", exception.message)
    }

    @Test
    fun runWaitsForChildLaunchedDuringMicrotaskCheckpoint() =
        runTest {
            val eventLoop =
                JsEventLoop(coroutineContext).apply {
                    attachTo(context)
                }
            val runCall =
                async(start = CoroutineStart.UNDISPATCHED) {
                    eventLoop.run()
                }
            assertFalse(runCall.isCompleted)
            val childCanComplete = CompletableDeferred<Unit>()
            val child =
                eventLoop.launch {
                    childCanComplete.await()
                }

            testScheduler.runCurrent()

            assertFalse(runCall.isCompleted)
            childCanComplete.complete(Unit)
            child.join()
            runCall.await()
            eventLoop.runAndComplete()
        }

    @Test
    fun observedTimersPreserveExistingIntervalsAndTheirCancellation() =
        runBrowserTimerTest {
            context
                .evaluateScript(
                    """
                    globalThis.existingTimerCanFinish = false;
                    globalThis.existingTimerFinished = false;
                    globalThis.existingTimerTicksAfterAttachment = 0;
                    globalThis.cancelledTimerTicks = 0;
                    globalThis.existingTimerDone = new Promise(resolve => {
                        globalThis.existingTimer = setInterval(() => {
                            if (!existingTimerCanFinish) return;
                            if (++existingTimerTicksAfterAttachment < 3) return;
                            clearInterval(existingTimer);
                            existingTimerFinished = true;
                            resolve();
                        }, 10);
                    });
                    globalThis.cancelledTimer = setInterval(() => cancelledTimerTicks++, 10);
                    """.trimIndent(),
                ).close()
            val eventLoop = JsEventLoop(coroutineContext)
            try {
                eventLoop.attachTo(
                    context,
                    policies =
                        JsEventLoopPolicies(
                            timers = JsEventLoopPolicy(OBSERVE, SKIP),
                            immediate = JsEventLoopPolicy(KEEP, SKIP),
                            nextTick = JsEventLoopPolicy(KEEP, SKIP),
                        ),
                )
                context
                    .evaluateScript(
                        """
                        clearTimeout(cancelledTimer);
                        globalThis.ticksAtCancellation = cancelledTimerTicks;
                        existingTimerCanFinish = true;
                        """.trimIndent(),
                    ).close()
                val existingTimer =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        jsScoped(context) { eval("existingTimerDone").await() }
                    }

                async(start = CoroutineStart.UNDISPATCHED) { eventLoop.runAndComplete() }.awaitBrowserResult()
                existingTimer.awaitBrowserResult()

                jsScoped(context) {
                    assertTrue(eval("existingTimerFinished").boolean)
                    assertEquals(eval("ticksAtCancellation").int, eval("cancelledTimerTicks").int)
                }
            } finally {
                eventLoop.cancel()
                context.evaluateScript("clearInterval(existingTimer); clearInterval(cancelledTimer)").close()
            }
        }

    @Test
    fun runWaitsForObservedTimeoutAndTimeoutScheduledByItsCallback() =
        runBrowserTimerTest {
            val eventLoop = JsEventLoop(coroutineContext)
            try {
                eventLoop.attachTo(
                    context,
                    policies =
                        JsEventLoopPolicies(
                            timers = JsEventLoopPolicy(OBSERVE, SKIP),
                            immediate = JsEventLoopPolicy(KEEP, SKIP),
                            nextTick = JsEventLoopPolicy(KEEP, SKIP),
                        ),
                )
                context
                    .evaluateScript(
                        """
                        globalThis.timerEvents = [];
                        setTimeout(function (value) {
                            timerEvents.push(value + ':' + (this === globalThis));
                            setTimeout(() => timerEvents.push('second'), 10);
                        }, 10, 'first');
                        """.trimIndent(),
                    ).close()

                async(start = CoroutineStart.UNDISPATCHED) { eventLoop.runAndComplete() }.awaitBrowserResult()

                assertEquals("first:true,second", context.evaluateScript("timerEvents.join(',')").use { it.string })
            } finally {
                eventLoop.cancel()
            }
        }

    @Test
    fun runWaitsForObservedIntervalUntilItIsCleared() =
        runBrowserTimerTest {
            val eventLoop = JsEventLoop(coroutineContext)
            try {
                eventLoop.attachTo(
                    context,
                    policies =
                        JsEventLoopPolicies(
                            timers = JsEventLoopPolicy(OBSERVE, SKIP),
                            immediate = JsEventLoopPolicy(KEEP, SKIP),
                            nextTick = JsEventLoopPolicy(KEEP, SKIP),
                        ),
                )
                context
                    .evaluateScript(
                        """
                        globalThis.observedIntervalTicks = 0;
                        globalThis.observedInterval = setInterval(() => {
                            if (++observedIntervalTicks === 3) clearTimeout(observedInterval);
                        }, 10);
                        """.trimIndent(),
                    ).close()

                async(start = CoroutineStart.UNDISPATCHED) { eventLoop.runAndComplete() }.awaitBrowserResult()

                assertEquals(3, context.evaluateScript("observedIntervalTicks").use { it.int })
            } finally {
                eventLoop.cancel()
                context.evaluateScript("clearInterval(globalThis.observedInterval)").close()
            }
        }

    @Test
    fun navigationInOwnedWebViewReleasesPendingPromiseAndObservedInterval() =
        runBrowserTimerTest {
            val loop = JsEventLoop(coroutineContext)
            try {
                val observe = JsEventLoopPolicy(OBSERVE, SKIP)
                loop.attachTo(context, JsEventLoopPolicies(observe, observe, observe))
                context.evaluateScript("setInterval(() => {}, 60000)").close()
                context.evaluateScript("new Promise(() => {})").use { promise ->
                    val waiting =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            runCatching { promise.awaitEscaped().close() }.exceptionOrNull()
                        }
                    val running = async(start = CoroutineStart.UNDISPATCHED) { loop.run() }
                    assertFalse(running.isCompleted)
                    context.evaluateScript("setTimeout(() => location.replace('about:blank'), 0)").close()
                    // While the promise is pending, the loop cannot discover navigation via an idle check.
                    val failure = assertIs<JsWebViewContextDetachedException>(waiting.awaitBrowserResult())
                    assertEquals(context.id, failure.contextId)
                    running.awaitBrowserResult()
                    assertTrue(context.isClosed)
                }
            } finally {
                context.closeAsync().join()
                loop.cancel()
                loop.run()
            }
        }

    @Test
    fun iframeNavigationKeepsTheOwnedWebViewSession() =
        runBrowserTimerTest {
            val loop = JsEventLoop(coroutineContext)
            try {
                val observe = JsEventLoopPolicy(OBSERVE, SKIP)
                loop.attachTo(context, JsEventLoopPolicies(observe, observe, observe))
                val script =
                    """
                    new Promise(resolve => {
                        const frame = document.createElement('iframe');
                        frame.srcdoc = '<body>child</body>';
                        frame.onload = () => resolve(frame.isConnected);
                        document.body.appendChild(frame);
                    })
                    """.trimIndent()
                context.evaluateScript(script).use { promise ->
                    val result = async(start = CoroutineStart.UNDISPATCHED) { promise.awaitEscaped().use { it.boolean } }
                    assertTrue(result.awaitBrowserResult())
                }
                assertFalse(context.isClosed)
            } finally {
                loop.cancel()
                loop.run()
            }
        }

    @Test
    fun runSynchronizesObservedTimerRegistrationsQueuedByBrowserMicrotasks() =
        runBrowserTimerTest {
            val eventLoop = JsEventLoop(coroutineContext)
            try {
                eventLoop.attachTo(
                    context,
                    policies =
                        JsEventLoopPolicies(
                            timers = JsEventLoopPolicy(OBSERVE, SKIP),
                            immediate = JsEventLoopPolicy(KEEP, SKIP),
                            nextTick = JsEventLoopPolicy(KEEP, SKIP),
                        ),
                )
                context
                    .evaluateScript(
                        """
                        globalThis.microtaskTimerFinished = false;
                        Promise.resolve().then(() => {
                            setTimeout(() => { microtaskTimerFinished = true; }, 20);
                        });
                        """.trimIndent(),
                    ).close()

                // Enter run before the test dispatcher delivers any browser registration callbacks.
                async(start = CoroutineStart.UNDISPATCHED) { eventLoop.runAndComplete() }.awaitBrowserResult()

                assertTrue(context.evaluateScript("microtaskTimerFinished").use { it.boolean })
            } finally {
                eventLoop.cancel()
            }
        }

    @Test
    fun cancellingObserverRestoresBrowserFunctionsAndPreservesPendingCallbacks() =
        runBrowserTimerTest {
            context
                .evaluateScript(
                    """
                    globalThis.originalTimerFunctions = [setTimeout, clearTimeout, setInterval, clearInterval];
                    """.trimIndent(),
                ).close()
            val eventLoop = JsEventLoop(coroutineContext)
            try {
                eventLoop.attachTo(
                    context,
                    policies =
                        JsEventLoopPolicies(
                            timers = JsEventLoopPolicy(OBSERVE, SKIP),
                            immediate = JsEventLoopPolicy(KEEP, SKIP),
                            nextTick = JsEventLoopPolicy(KEEP, SKIP),
                        ),
                )
                context
                    .evaluateScript(
                        """
                        globalThis.detachedTimerCanFinish = false;
                        globalThis.detachedTimerFinished = false;
                        globalThis.detachedTimer = setInterval(() => {
                            if (!detachedTimerCanFinish) return;
                            clearInterval(detachedTimer);
                            detachedTimerFinished = true;
                        }, 10);
                        """.trimIndent(),
                    ).close()

                eventLoop.cancel()
                async(start = CoroutineStart.UNDISPATCHED) { eventLoop.run() }.awaitBrowserResult()

                jsScoped(context) {
                    assertTrue(
                        eval(
                            "[setTimeout, clearTimeout, setInterval, clearInterval].every((fn, i) => fn === originalTimerFunctions[i])",
                        ).boolean,
                    )
                    eval("detachedTimerCanFinish = true")
                }
                async(start = CoroutineStart.UNDISPATCHED) {
                    while (!context.evaluateScript("detachedTimerFinished").use { it.boolean }) {
                        withContext(Dispatchers.Default) { delay(10) }
                    }
                }.awaitBrowserResult()
            } finally {
                eventLoop.cancel()
                context.evaluateScript("clearInterval(globalThis.detachedTimer)").close()
            }
        }

    @Test
    fun closesWebViewHandleAliasesIndependently() {
        jsScoped(context) {
            val arr = eval("[{value: 1}]") as JsArray
            val a1 = arr[0] as JsObject
            val a2 = arr[0] as JsObject

            assertEquals((a1 as JsWebViewObject).handle, (a2 as JsWebViewObject).handle)

            a1.close()

            assertTrue(a1.isClosed)
            assertFalse(a2.isClosed)
            assertEquals(JsNumber(context, 1), a2.getValue("value"))
        }
    }

    @Test
    fun closesCreatedWebViewValueAliasesIndependently() {
        jsScoped(context) {
            val a1 = eval("({value: 1})") as JsObject
            val a2 = JsValueAlias(a1)

            assertEquals((a1 as JsWebViewObject).handle, (a2 as JsWebViewObject).handle)

            a1.close()

            assertTrue(a1.isClosed)
            assertFalse(a2.isClosed)
            assertEquals(JsNumber(context, 1), a2.getValue("value"))
        }
    }

    @Test
    fun keepsTagsAfterNativeWrapperIsClosedWhileJsRetainsObject() {
        val nativeObject = Any()
        val a1 =
            assertIs<JsObject>(
                context.evaluateScript("globalThis.__taggedObject = {value: 1}; __taggedObject"),
            )
        val handle = (a1 as JsWebViewObject).handle
        a1.setTag("nativeObject", nativeObject)

        a1.close()
        val a2 = assertIs<JsObject>(context.evaluateScript("__taggedObject"))

        assertEquals(handle, (a2 as JsWebViewObject).handle)
        assertEquals(nativeObject, a2.getTag("nativeObject"))
    }
}

// Browser timers and bridge delivery use real host queues, independent of runTest's virtual clock.
private suspend fun <T> Deferred<T>.awaitBrowserResult(): T =
    withContext(Dispatchers.Default) {
        withTimeout(5_000) { await() }
    }
