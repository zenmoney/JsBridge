package app.zenmoney.jsbridge

import app.zenmoney.jsbridge.eventloop.eventLoopScript
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class JsEngineContextTest : JsContextTest() {
    override fun createContext(): JsContext = JsContext()

    @Test
    fun scopePoolReusesSmallListsAndLimitsBursts() {
        val pool = checkNotNull(context.core.scopeValuesPool)
        val scopes = List(1_000) { JsScope(context) }
        scopes.forEach { it.close() }
        assertTrue(pool.size in 1 until scopes.size)
        val last = pool.last()
        jsScoped(context) { JsNumber(1) }
        assertSame(last, pool.last())
        assertTrue(last.isEmpty())
    }

    @Test
    fun readingManyKeysReleasesTheirWrappersDuringTraversal() {
        val obj = context.evaluateScript("Array(1000).fill(1)") as JsObject
        val pool = checkNotNull(context.core.scopeValuesPool)
        pool.clear()
        val scopes = List(2) { JsScope(context) }
        scopes.forEach { it.close() }
        val lists = pool.toList()
        assertEquals(List(1000) { it.toString() }, obj.keys.toList())
        assertTrue(lists.all { list -> pool.any { it === list } })
    }

    @Test
    fun convertingManyScalarsKeepsTheConversionScopeSmall() {
        val array = context.evaluateScript("Array(1000).fill(1)") as JsArray
        val pool = checkNotNull(context.core.scopeValuesPool)
        pool.clear()
        JsScope(context).close()
        val values = pool.last()
        assertEquals(List(1000) { 1.0 }, array.toPlainList())
        assertSame(values, pool.last())
    }

    @Test
    fun largeScopeIsNotPooledEvenAfterItsValuesEscape() {
        val pool = checkNotNull(context.core.scopeValuesPool)
        pool.clear()
        jsScoped(context) {
            val numbers = List(1_000) { JsNumber(it) }
            numbers.forEach { it.escape().close() }
        }
        assertTrue(pool.isEmpty())
    }

    @Test
    fun deferredCallKeepsArgumentsAliveAfterTheNativeCallbackReturns() {
        var result: String? = null
        jsScoped(context) {
            context.globalThis["defer"] =
                JsFunction { args ->
                    context.invokeAfterPendingTasks(args.first() as JsFunction, args.drop(1)) {
                        result = it.getOrThrow()!!.string
                    }
                    assertEquals(null, result)
                    JsUndefined()
                }
            eval("defer((o, n, s, d) => (o.value + n + d.getTime()) + s, {value: 20}, 20, '!', new Date(2))")
        }
        assertEquals("42!", result)
    }

    @Test
    fun retainingDeferredArgumentsDoesNotReadThenAgain() {
        var result: Int? = null
        jsScoped(context) {
            val read = eval("o => o.value") as JsFunction
            val argument =
                eval(
                    """
                    globalThis.reads = 0;
                    ({ value: 42, get then() { if (++reads > 1) throw Error('repeated then read'); } })
                    """.trimIndent(),
                )
            context.withNativeCall {
                context.invokeAfterPendingTasks(read, listOf(argument)) { result = it.getOrThrow()!!.int }
                argument.close()
                assertEquals(null, result)
            }
            assertEquals(42, result)
            assertEquals(1, eval("reads").int)
        }
    }

    @Test
    fun cancellingATimerBeforeItsFirstDispatchOnlyRemovesThatTimer() =
        runTest {
            val loop = JsEventLoop(coroutineContext)
            try {
                context.evaluateScript(jsCaptureTimerMaps).close()
                loop.attachTo(context)
                context.evaluateScript("globalThis.Map = __originalMap; setInterval(() => {}, 1)").close()
                val first =
                    loop.coroutineContext.job.children
                        .single()
                context.evaluateScript("setInterval(() => {}, 1)").close()
                first.cancel()
                testScheduler.runCurrent()
                assertEquals(1, context.evaluateScript("__timerMaps[0].size").use { it.int })
                loop.coroutineContext.cancelChildren()
                loop.run()
                assertEquals(0, context.evaluateScript("__timerMaps[0].size").use { it.int })
                loop.runAndComplete()
            } finally {
                loop.cancel()
            }
        }

    @Test
    fun asyncNotificationsCanBePostedWithoutReturningAPromise() {
        val events = mutableListOf<String>()
        jsScoped(context) {
            val api =
                evalBlockScoped(
                    eventLoopScript(JsEventLoopPolicies(), asyncNotifications = true),
                    "nativeTimerEvent" to
                        JsFunction {
                            events.add(it[0].string)
                            JsUndefined()
                        },
                ) as JsFunction
            val id = eval("globalThis.called = false; setTimeout(() => called = true, 1)")
            eval("setImmediate(() => {})")
            assertEquals(listOf("schedule", "queued"), events)
            (api["tick"] as JsFunction)(id)
            assertTrue(eval("called").boolean)
        }
    }

    @Test
    fun scriptAndFunctionDrainPromiseJobsBeforeReturning() {
        var completed = 0
        context.globalThis["reachedEnd"] =
            JsFunction(context) {
                completed++
                JsUndefined()
            }
        val script =
            """
            () => {
                let chain = Promise.resolve();
                for (let i = 0; i < 4096; ++i) chain = chain.then(() => {});
                chain.then(() => reachedEnd());
            }
            """.trimIndent()
        context.evaluateScript("($script)()").use { assertEquals(1, completed) }
        jsScoped(context) {
            val function = eval("($script)") as JsFunction
            function()
            assertEquals(2, completed)
        }
    }

    @Test
    fun scriptsCanDeclareAndReturnTheirOwnExceptionMarkerName() {
        jsScoped(context) {
            val declared = assertIs<JsFunction>(eval("var __appZenmoneyThrown = x => x + 1; __appZenmoneyThrown"))
            assertEquals(42, declared(JsNumber(41)).int)
            val read = assertIs<JsFunction>(eval("() => __appZenmoneyThrown"))
            assertEquals(declared, read())
            assertEquals("outer", assertFailsWith<JsException> { eval("throw new Error('outer')") }.message)
            assertFailsWith<JsException> { eval("throw undefined") }
        }
    }

    @Test
    fun microtaskEvaluationsPreserveTheOuterScriptException() {
        var nestedError: Throwable? = null
        context.globalThis["nested"] =
            JsFunction(context) {
                nestedError = runCatching { eval("throw new Error('inner')") }.exceptionOrNull()
                eval("42")
            }
        val outer =
            assertFailsWith<JsException> {
                context.evaluateScript("Promise.resolve().then(() => nested()); throw new Error('outer')").close()
            }
        assertEquals("inner", assertIs<JsException>(nestedError).message)
        assertEquals("outer", outer.message)
        assertEquals(42, context.evaluateScript("42").use { it.int })
    }

    @Test
    fun aCaughtNativeFailureInAMicrotaskDoesNotReplaceTheScriptFailure() {
        val outer = IllegalStateException("same message")
        val inner = IllegalStateException("same message")
        context.globalThis["outer"] = JsFunction(context) { throw outer }
        context.globalThis["inner"] = JsFunction(context) { throw inner }
        val microtask = "Promise.resolve().then(() => { try { inner() } catch (_) {} });"
        val error =
            assertFailsWith<JsException> {
                context.evaluateScript("$microtask outer()").close()
            }
        assertSame(outer, error.cause)
        val scriptError =
            assertFailsWith<JsException> {
                context.evaluateScript("$microtask throw new Error('same message')").close()
            }
        assertEquals(null, scriptError.cause)
    }

    @Test
    fun rejectionTrackingPreservesPromiseSubclasses() =
        runTest {
            val loop = JsEventLoop(coroutineContext).apply { attachTo(context) }
            try {
                context
                    .evaluateScript(
                        """
                        globalThis.events = [];
                        globalThis.onunhandledrejection = event => events.push(event.reason);
                        class Derived extends Promise {}
                        const p = new Derived(resolve => resolve(42));
                        globalThis.preserved = p.constructor === Derived && p.then(x => x) instanceof Derived;
                        Derived.reject("chained").then();
                        Derived.reject("handled").catch(() => {});
                        new Derived((_, reject) => reject("unhandled"));
                        """.trimIndent(),
                    ).close()
                loop.runAndComplete()
                assertTrue(context.evaluateScript("preserved").use { it.boolean })
                assertEquals("chained,unhandled", context.evaluateScript("events.sort().join(',')").use { it.string })
            } finally {
                loop.cancel()
            }
        }

    @Test
    fun nativePromiseRejectionKeepsItsCauseAfterTheScriptThrows() =
        runTest {
            val loop = JsEventLoop(coroutineContext).apply { attachTo(context) }
            try {
                val outer = IllegalStateException("async")
                val inner = IllegalStateException("async")
                context.globalThis["outer"] = JsFunction(context) { throw outer }
                context.globalThis["inner"] = JsFunction(context) { throw inner }
                jsScoped(context) {
                    val script = "globalThis.pending = Promise.resolve().then(() => inner());"
                    val scriptError = assertFailsWith<JsException> { eval("$script throw new Error('outer')") }
                    assertEquals(null, scriptError.cause)
                    assertSame(inner, assertFailsWith<JsException> { eval("pending").await() }.cause)
                    val nativeError = assertFailsWith<JsException> { eval("$script outer()") }
                    assertSame(outer, nativeError.cause)
                    assertSame(inner, assertFailsWith<JsException> { eval("pending").await() }.cause)
                    var caught: JsException? = null
                    context.globalThis["onFailure"] =
                        JsFunction { args ->
                            caught = JsException(args.first())
                            JsUndefined()
                        }
                    val rethrown = assertFailsWith<JsException> { eval("$script pending.catch(onFailure); outer()") }
                    assertSame(outer, rethrown.cause)
                    assertSame(inner, caught?.cause)
                }
            } finally {
                loop.cancel()
            }
        }

    @Test
    fun microtaskEvaluationsKeepEachNativeExceptionCause() {
        val outer = IllegalStateException("outer failure")
        val inner = IllegalStateException("inner failure")
        var nestedFailure: Throwable? = null
        context.globalThis["outer"] = JsFunction(context) { throw outer }
        context.globalThis["inner"] = JsFunction(context) { throw inner }
        context.globalThis["nested"] =
            JsFunction(context) {
                nestedFailure = runCatching { eval("inner()") }.exceptionOrNull()
                JsUndefined()
            }
        val script = "Promise.resolve().then(() => nested()); outer()"
        jsScoped(context) {
            val function = eval("() => { $script }") as JsFunction
            for (invoke in listOf<() -> Unit>({ eval(script) }, { function() })) {
                nestedFailure = null
                val error = assertFailsWith<JsException> { invoke() }
                assertSame(inner, assertIs<JsException>(nestedFailure).cause)
                assertSame(outer, error.cause)
            }
        }
    }

    @Test
    fun nestedScriptCanThrowANativeErrorCreatedInItsCaller() {
        val failure = IllegalStateException("native cause")
        var nestedFailure: Throwable? = null
        context.globalThis["nested"] =
            JsFunction(context) {
                context.globalThis["savedError"] = JsObject(failure)
                nestedFailure = runCatching { eval("throw savedError") }.exceptionOrNull()
                JsUndefined()
            }
        context.evaluateScript("nested()").close()
        assertSame(failure, assertIs<JsException>(nestedFailure).cause)
        val unrelated = assertFailsWith<JsException> { context.evaluateScript("throw new Error('native cause')").close() }
        assertEquals(null, unrelated.cause)
    }

    @Test
    fun nestedFunctionCanRethrowAnErrorFromANativeCallback() {
        val failure = IllegalStateException("native cause")
        var nestedFailure: Throwable? = null
        jsScoped(context) {
            val rethrow = eval("error => { throw error }") as JsFunction
            context.globalThis["fail"] = JsFunction { throw failure }
            context.globalThis["forward"] =
                JsFunction { args ->
                    nestedFailure = runCatching { rethrow(args.first()) }.exceptionOrNull()
                    JsUndefined()
                }
            eval("try { fail() } catch (error) { forward(error) }")
        }
        assertSame(failure, assertIs<JsException>(nestedFailure).cause)
    }

    @Test
    fun nestedJsErrorWithSameMessageDoesNotConsumeTheOuterNativeCause() {
        val failure = IllegalStateException("same message")
        var nestedFailure: Throwable? = null
        context.globalThis["outer"] = JsFunction(context) { throw failure }
        context.globalThis["nested"] =
            JsFunction(context) {
                nestedFailure = runCatching { eval("throw new Error('same message')") }.exceptionOrNull()
                JsUndefined()
            }
        val error =
            assertFailsWith<JsException> {
                context.evaluateScript("Promise.resolve().then(() => nested()); outer()").close()
            }
        assertEquals(null, assertIs<JsException>(nestedFailure).cause)
        assertSame(failure, error.cause)
    }

    @Test
    fun microtaskEvaluationPreservesTickFailureAndTheRemainingCallbacks() =
        runTest {
            val loop = JsEventLoop(coroutineContext).apply { attachTo(context) }
            try {
                context.globalThis["nested"] = JsFunction(context) { eval("globalThis.value = 41") }
                context
                    .evaluateScript(
                        """
                        setImmediate(() => {
                            Promise.resolve().then(() => nested());
                            throw new Error("boom");
                        });
                        setImmediate(() => value++);
                        """.trimIndent(),
                    ).close()
                assertEquals("boom", assertFailsWith<JsException> { loop.run() }.message)
                assertEquals(41, context.evaluateScript("value").use { it.int })
                loop.runAndComplete()
                assertEquals(42, context.evaluateScript("value").use { it.int })
            } finally {
                loop.cancel()
            }
        }

    @Test
    fun nestedRunAndCompleteWaitsForWorkAddedByDeferredCalls() =
        runTest(UnconfinedTestDispatcher()) {
            val loop = JsEventLoop(coroutineContext).apply { attachTo(context) }
            val caller = this
            lateinit var running: Deferred<Unit>
            try {
                context.globalThis["startLoop"] =
                    JsFunction(context) {
                        running = caller.async(start = CoroutineStart.UNDISPATCHED) { loop.runAndComplete() }
                        JsUndefined()
                    }
                context.globalThis["defer"] =
                    JsFunction(context) {
                        context.invokeAfterPendingTasks(it.first() as JsFunction)
                        JsUndefined()
                    }
                context
                    .evaluateScript(
                        """
                        globalThis.called = false;
                        defer(() => defer(() => setImmediate(() => called = true)));
                        startLoop();
                        """.trimIndent(),
                    ).close()
                running.await()
                assertTrue(context.evaluateScript("called").use { it.boolean })
            } finally {
                loop.cancel()
            }
        }

    @Test
    fun closingOneContextWaitsForTheOtherContextsCurrentScript() =
        runTest(UnconfinedTestDispatcher()) {
            val first = context
            JsEngineContext().use { second ->
                val loop = JsEventLoop(coroutineContext)
                try {
                    loop.attachTo(first)
                    loop.attachTo(second)
                    second.globalThis["closeFirst"] =
                        JsFunction(second) {
                            first.close()
                            JsUndefined()
                        }
                    lateinit var running: Deferred<Unit>
                    assertFailsWith<JsContextClosedException> {
                        first.withNativeCall {
                            running = async(start = CoroutineStart.UNDISPATCHED) { loop.runAndComplete() }
                            // The second context had already reported idle when the first one detached.
                            second.evaluateScript("globalThis.called = false; closeFirst(); setImmediate(() => called = true)").close()
                        }
                    }
                    running.await()
                    assertTrue(second.evaluateScript("called").use { it.boolean })
                } finally {
                    loop.cancel()
                }
            }
        }

    @Test
    fun nestedRunAndCompleteWaitsForMicrotasksAndTheirTimers() =
        runTest(UnconfinedTestDispatcher()) {
            val loop = JsEventLoop(coroutineContext).apply { attachTo(context) }
            val events = mutableListOf<String>()
            val caller = this
            try {
                context.globalThis["mark"] =
                    JsFunction(context) {
                        events.add(it[0].string)
                        JsUndefined()
                    }
                context.globalThis["startLoop"] =
                    JsFunction(context) {
                        caller.launch(start = CoroutineStart.UNDISPATCHED) {
                            loop.runAndComplete()
                            events.add("completed")
                        }
                        JsUndefined()
                    }
                context
                    .evaluateScript(
                        """
                        const cancelled = setImmediate(() => mark("cancelled"));
                        setImmediate(() => mark("immediate"));
                        Promise.resolve().then(() => {
                            mark("microtask");
                            setTimeout(() => mark("timer"), 4);
                        });
                        startLoop();
                        clearImmediate(cancelled);
                        clearTimeout(setTimeout(() => mark("cancelled"), 0));
                        mark("sync");
                        """.trimIndent(),
                    ).close()
                testScheduler.advanceUntilIdle()
                assertEquals(listOf("sync", "microtask", "immediate", "timer", "completed"), events)
            } finally {
                loop.cancel()
            }
        }

    @Test
    fun readyContextsTakeTurnsInOrderOfReadiness() =
        runTest {
            JsEngineContext().use { other ->
                val loop = JsEventLoop(coroutineContext)
                val events = mutableListOf<String>()
                try {
                    for (owner in listOf(context, other)) {
                        loop.attachTo(owner)
                        owner.globalThis["mark"] =
                            JsFunction(owner) {
                                events.add(it[0].string)
                                JsUndefined()
                            }
                    }
                    other.evaluateScript("setImmediate(mark, 'b1'); setImmediate(mark, 'b2'); setImmediate(mark, 'b3')").close()
                    context.evaluateScript("setImmediate(mark, 'a1'); setImmediate(mark, 'a2')").close()
                    loop.runAndComplete()
                    assertEquals(listOf("b1", "a1", "b2", "a2", "b3"), events)
                } finally {
                    loop.cancel()
                }
            }
        }

    @Test
    fun runResumesQueuedCallbacksAfterAnException() =
        runTest {
            val loop = JsEventLoop(coroutineContext).apply { attachTo(context) }
            try {
                for (schedule in listOf("setImmediate", "process.nextTick")) {
                    val callbacks =
                        """
                        $schedule(() => { throw new Error("boom"); });
                        $schedule(() => resolve(42));
                        """.trimIndent()
                    val timer = "setTimeout(() => { $callbacks }, 0)"
                    for (script in listOf(callbacks, timer)) {
                        for (beforeRun in listOf(false, true)) {
                            context.evaluateScript("new Promise(resolve => { $script })").use { promise ->
                                val result = async(start = CoroutineStart.UNDISPATCHED) { promise.awaitEscaped().use { it.int } }
                                if (beforeRun) testScheduler.runCurrent()
                                assertEquals("boom", assertFailsWith<JsException> { loop.run() }.message)
                                withTimeout(1_000) { loop.run() }
                                assertEquals(42, result.await())
                            }
                        }
                    }
                }
                loop.runAndComplete()
            } finally {
                loop.cancel()
            }
        }

    @Test
    fun timersAndQueuedCallbacksWaitForInstallationWithEagerDispatcher() =
        runTest(UnconfinedTestDispatcher()) {
            val loop = JsEventLoop(coroutineContext)
            val caller = this
            try {
                context.globalThis["start"] =
                    JsFunction(context) {
                        caller.launch(start = CoroutineStart.UNDISPATCHED) { loop.runAndComplete() }
                        JsUndefined()
                    }
                context
                    .evaluateScript(
                        """
                        globalThis.calls = [];
                        let failOnce = true;
                        Object.defineProperty(globalThis, "process", { configurable: true, get() {
                            setTimeout(() => calls.push("timer"), 0);
                            if (failOnce) {
                                failOnce = false;
                                throw new Error("failed");
                            }
                            setImmediate(() => calls.push("immediate"));
                            start();
                            return {};
                        }});
                        """.trimIndent(),
                    ).close()
                assertFailsWith<JsException> { loop.attachTo(context) }
                loop.attachTo(context)
                testScheduler.advanceUntilIdle()
                assertEquals("immediate,timer", context.evaluateScript("calls.sort().join(',')").use { it.string })
            } finally {
                loop.cancel()
            }
        }

    @Test
    fun timerYieldsToAnotherReadyContextBeforeRepeatingItsOwnCallbacks() =
        runTest {
            val first = context
            JsEngineContext().use { other ->
                val loop =
                    JsEventLoop(coroutineContext).apply {
                        attachTo(first)
                        attachTo(other)
                    }
                try {
                    other.globalThis["stop"] =
                        JsFunction(other) {
                            first.evaluateScript("stopped = true").close()
                            JsUndefined()
                        }
                    first.globalThis["queueStop"] =
                        JsFunction(first) {
                            other.evaluateScript("setImmediate(stop)").close()
                            JsUndefined()
                        }
                    first
                        .evaluateScript(
                            """
                            globalThis.stopped = false;
                            globalThis.iterations = 0;
                            function work() {
                                if (!stopped && ++iterations < 100) setImmediate(work);
                            }
                            setTimeout(() => { queueStop(); setImmediate(work); }, 1);
                            """.trimIndent(),
                        ).close()
                    loop.runAndComplete()
                    assertEquals(0, first.evaluateScript("iterations").use { it.int })
                    assertTrue(first.evaluateScript("stopped").use { it.boolean })
                } finally {
                    loop.cancel()
                }
            }
        }

    @Test
    fun failedDeferredCallbackReportsItsErrorAfterDrainingTheQueue() {
        var completed = false
        val failure = IllegalStateException("callback failed")
        context.globalThis["queue"] =
            JsFunction(context) {
                context.invokeAfterPendingTasks { throw failure }
                context.invokeAfterPendingTasks { completed = true }
                JsUndefined()
            }
        val error = assertFailsWith<IllegalStateException> { context.evaluateScript("queue()").close() }
        assertSame(failure, error)
        assertTrue(completed)
        assertEquals(42, context.evaluateScript("42").use { it.int })
    }

    @Test
    fun pendingCallsKeepTheirFunctionsAndRunInOrderAfterTheOutermostCall() {
        val events = mutableListOf<String>()
        context.globalThis["enqueue"] =
            JsFunction(context) {
                val read = eval("() => globalThis.value") as JsFunction
                context.invokeAfterPendingTasks(read) { events.add(it.getOrThrow()!!.string) }
                checkNotNull(context.invokeAfterPendingTasks { events.add("cancelled") }).dispose()
                lateinit var running: DisposableHandle
                val cancelDuringCall =
                    JsFunction {
                        running.dispose()
                        context.invokeAfterPendingTasks { events.add("reentrant") }
                        JsUndefined()
                    }
                running = checkNotNull(context.invokeAfterPendingTasks(cancelDuringCall) { events.add("late") })
                context.invokeAfterPendingTasks { events.add("last") }
                JsUndefined()
            }
        context.globalThis["nested"] =
            JsFunction(context) {
                eval("enqueue()")
                events.add("inner")
                JsUndefined()
            }
        context.evaluateScript("nested(); Promise.resolve().then(() => globalThis.value = 'ready')").close()
        assertEquals(listOf("inner", "ready", "last", "reentrant"), events)
    }

    @Test
    fun immediateAndDeferredCallsReportTheSameResults() {
        val fail = context.evaluateScript("() => { throw new Error('boom') }") as JsFunction
        val badGetter = context.evaluateScript("() => { throw { get message() { throw 1 } } }") as JsFunction
        val readNull = context.evaluateScript("() => null") as JsFunction
        val results = mutableListOf<String>()

        fun checkCalls() {
            context.invokeAfterPendingTasks {
                assertEquals(null, it.getOrThrow())
                results.add("barrier")
            }
            context.invokeAfterPendingTasks(readNull) {
                assertIs<JsNull>(it.getOrThrow())
                results.add("null")
            }
            context.invokeAfterPendingTasks(fail) { results.add(assertIs<JsException>(it.exceptionOrNull()).message.orEmpty()) }
            context.invokeAfterPendingTasks(fail)
            context.invokeAfterPendingTasks(badGetter) {
                assertIs<JsException>(it.exceptionOrNull())
                results.add("bad getter")
            }
            context.invokeAfterPendingTasks(badGetter)
        }
        checkCalls()
        context.globalThis["enqueue"] =
            JsFunction(context) {
                checkCalls()
                JsUndefined()
            }
        context.evaluateScript("enqueue()").close()
        val expected = listOf("barrier", "null", "boom", "bad getter")
        assertEquals(expected + expected, results)
    }

    @Test
    fun closingAnEngineInACallbackDoesNotReadTheReleasedResult() {
        JsEngineContext().use { engine ->
            engine.globalThis["closeEngine"] =
                JsFunction(engine) {
                    val result = JsNumber(42)
                    engine.close()
                    result
                }
            val failure = assertFailsWith<JsContextClosedException> { engine.evaluateScript("closeEngine()").close() }
            assertEquals(engine.id, failure.contextId)
        }
    }

    @Test
    fun closingDuringNativeCallSuppressesPendingCallsAndCompletesCleanup() {
        var called = false
        assertFailsWith<JsContextClosedException> {
            context.withNativeCall {
                context.invokeAfterPendingTasks { called = true }
                context.close()
            }
        }
        assertTrue(context.closeAsync().isCompleted)
        assertFalse(called)
    }

    @Test
    fun closingOneContextPreservesTheOtherContextsTimerWithTheSameId() =
        runTest {
            val loop = JsEventLoop(coroutineContext).apply { attachTo(context) }
            try {
                val timer = context.evaluateScript("globalThis.done = false; setTimeout(() => { done = true }, 15)").use { it.int }
                JsContext().use { other ->
                    loop.attachTo(other)
                    assertEquals(timer, other.evaluateScript("setInterval(() => {}, 100)").use { it.int })
                }
                withTimeout(1_000) { loop.runAndComplete() }
                assertTrue(context.evaluateScript("done").use { it.boolean })
                assertEquals(15L, testScheduler.currentTime)
            } finally {
                loop.cancel()
            }
        }

    @Test
    fun closingAfterResolveDoesNotReturnAClosedValue() = assertCloseAfterResolve("42", null)

    @Test
    fun closingAfterResolvePreservesFailureBeforeReadingThen() = assertCloseAfterResolve("{}", IllegalStateException("Engine failed"))

    @Test
    fun closingAfterWaiterCompletesPreservesFailure() = assertCloseAfterResolve("42", IllegalStateException("Engine failed"), queued = true)

    private fun assertCloseAfterResolve(
        value: String,
        failure: Throwable?,
        queued: Boolean = false,
    ) = runTest {
        val loop = JsEventLoop(coroutineContext).apply { attachTo(context) }
        try {
            val promise = context.evaluateScript("new Promise(resolve => { globalThis.finish = resolve })")
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { runCatching { promise.awaitEscaped() } }
            context.evaluateScript("finish($value)").close()

            fun closeContext() {
                if (failure == null) context.close() else context.core.closeWithCause(failure)
            }

            // Close either before the waiter resumes or between its completion and the caller's resumption.
            if (queued) launch { closeContext() } else closeContext()
            val error = waiting.await().exceptionOrNull()
            if (failure == null) {
                assertEquals(context.id, assertIs<JsContextClosedException>(error).contextId)
            } else {
                assertSame(failure, error)
            }
        } finally {
            loop.cancel()
        }
    }

    @Test
    fun runtimeCloseFailureReachesTheCallerWhenThereAreNoNativeCalls() {
        // Use a separate core to simulate a failed runtime disposal without leaking the real engine.
        val core = JsContextCore(context)
        val failure = IllegalStateException("Runtime disposal failed")
        val thrown =
            assertFailsWith<IllegalStateException> {
                core.close { core.closeRuntimeAfterNativeCalls { throw failure } }
            }
        assertSame(failure, thrown)
    }

    @Test
    fun deferredRuntimeCloseFailureReachesTheCloseJobWithoutReplacingTheNativeCallFailure() {
        val core = JsContextCore(context)
        val cleanupFailure = IllegalStateException("Runtime disposal failed")
        val callFailure = IllegalArgumentException("Native call failed")
        var reported: Throwable? = null
        val thrown =
            assertFailsWith<IllegalArgumentException> {
                core.withNativeCall {
                    core.close { core.closeRuntimeAfterNativeCalls { throw cleanupFailure } }
                    val cleanup = core.closeAsync()
                    assertFalse(cleanup.isCompleted)
                    cleanup.invokeOnCompletion { reported = it }
                    throw callFailure
                }
            }
        assertSame(callFailure, thrown)
        assertSame(cleanupFailure, reported)
    }

    @Test
    fun internalArraysAndFunctionsDoNotReadThenDuringConversion() {
        jsScoped(context) {
            eval(
                """
                for (const prototype of [Array.prototype, Function.prototype]) {
                    Object.defineProperty(prototype, 'then', { get() { throw new Error('unexpected then read'); } });
                }
                """.trimIndent(),
            )
            assertEquals(42, (eval("() => 42") as JsFunction)().int)
            assertIs<JsArray>(eval("[]"))
        }
    }

    @Test
    fun delayedExecutorStartsTheProducerOnlyOnce() =
        runTestWithEventLoop {
            jsScoped(context) {
                eval(
                    """
                    (() => {
                        const construct = Reflect.construct;
                        Reflect.construct = function (target, [executor], newTarget) {
                            Reflect.construct = construct;
                            return construct(target, [(resolve, reject) => {
                                globalThis.deliverExecutor = () => executor(resolve, reject);
                            }], newTarget);
                        };
                    })();
                    """.trimIndent(),
                )
                var starts = 0
                val promise =
                    JsPromise(start = CoroutineStart.UNDISPATCHED) {
                        starts++
                        JsNumber(42)
                    }
                assertEquals(0, starts)
                eval("deliverExecutor(); deliverExecutor()")
                assertEquals(1, starts)
                assertEquals(42, promise.await().int)
            }
        }

    @OptIn(DelicateCoroutinesApi::class)
    @Test
    fun constructorFailureAfterExecutorEntryCancelsTheProducer() =
        runTestWithEventLoop {
            jsScoped(context) {
                for (start in listOf(CoroutineStart.DEFAULT, CoroutineStart.ATOMIC)) {
                    eval(
                        """
                        (() => {
                            const construct = Reflect.construct;
                            Reflect.construct = function (target, args, newTarget) {
                                Reflect.construct = construct;
                                construct(target, args, newTarget);
                                throw new Error("constructor failed");
                            };
                        })();
                        """.trimIndent(),
                    )
                    var started = false
                    val failure =
                        assertFailsWith<JsException> {
                            JsPromise(start) {
                                started = true
                                JsNumber(1)
                            }
                        }
                    assertEquals("constructor failed", failure.message)
                    assertEquals(42, JsPromise { JsNumber(42) }.await().int)
                    assertFalse(started, "Unexpected start with $start")
                }
            }
        }

    @Test
    fun rejectionBeforeExecutorEntryDoesNotLeaveTheLoopWaiting() =
        runTest {
            val loop = JsEventLoop(coroutineContext).apply { attachTo(context) }
            try {
                withTimeout(1_000) {
                    jsScoped(context) {
                        var started = false
                        for (start in CoroutineStart.entries - CoroutineStart.LAZY) {
                            eval(
                                """
                                (() => {
                                    const construct = Reflect.construct;
                                    Reflect.construct = function (target, args, newTarget) {
                                        Reflect.construct = construct;
                                        const executor = new Proxy(args[0], {
                                            apply() { throw new Error("executor hook failed"); }
                                        });
                                        return construct(target, [executor], newTarget);
                                    };
                                })();
                                """.trimIndent(),
                            )
                            val promise =
                                JsPromise(start) {
                                    started = true
                                    JsNumber(1)
                                }
                            assertEquals("executor hook failed", assertFailsWith<JsException> { promise.await() }.message)
                        }
                        assertFalse(started)
                        assertEquals(42, JsPromise { JsNumber(42) }.await().int)
                    }
                    loop.runAndComplete()
                }
            } finally {
                loop.cancel()
            }
        }

    @Test
    fun queuedCallbacksDoNotReenterRegistrationWithEagerDispatcher() =
        runTest(UnconfinedTestDispatcher()) {
            val eventLoop = JsEventLoop(coroutineContext).apply { attachTo(context) }
            try {
                jsScoped(context) {
                    val start = CompletableDeferred<Unit>()
                    val result =
                        JsPromise {
                            start.await()
                            eval("new Promise(resolve => setImmediate(() => process.nextTick(() => resolve(42))))").await()
                        }
                    val running = async { eventLoop.run() }
                    try {
                        eval("globalThis.registering = true; globalThis.reentered = false")
                        start.complete(Unit)
                        eval("setImmediate(() => { reentered = registering; }); registering = false")
                        withTimeout(1_000) { running.await() }
                        assertEquals(42, withTimeout(1_000) { result.await().int })
                        assertEquals(false, eval("reentered").boolean)
                    } finally {
                        running.cancelAndJoin()
                    }
                }
            } finally {
                eventLoop.cancel()
                withTimeout(1_000) { eventLoop.run() }
            }
        }

    @Test
    fun zeroDelayTimersKeepTheirOrderAndCancellationWithEagerDispatcher() =
        runTest(UnconfinedTestDispatcher()) {
            val eventLoop =
                JsEventLoop(coroutineContext).apply {
                    attachTo(context)
                }
            context.evaluateScript(
                """
                globalThis.calls = [];
                setImmediate(() => {
                    for (let i = 0; i < 8; ++i) {
                        const id = setTimeout(() => calls.push(i), 0);
                        if (i % 2 === 0) clearTimeout(id);
                    }
                    Promise.resolve().then(() => calls.push("microtask"));
                });
                """.trimIndent(),
            )

            eventLoop.runAndComplete()

            assertEquals("microtask,1,3,5,7", context.evaluateScript("calls.join(',')").use { it.string })
        }

    @Test
    fun completedAttachedEventLoopRejectsNativeTimers() =
        runTest {
            val eventLoop =
                JsEventLoop(coroutineContext).apply {
                    attachTo(context)
                }
            eventLoop.runAndComplete()

            assertClosedEventLoopRejectsNativeTimers()
        }

    @Test
    fun lateWakeupSynchronouslyDisablesClosedQueuesAndPreservesNativeTimerErrors() =
        runTest {
            val loop = JsEventLoop(coroutineContext)
            loop.attachTo(context)
            loop.runAndComplete()
            context.evaluateScript("setImmediate(() => {})").close()
            val failure = assertFailsWith<JsException> { context.evaluateScript("process.nextTick(() => {})") }
            assertEquals("JsEventLoop is closed", failure.message)
            assertClosedEventLoopRejectsNativeTimers()
        }

    @Test
    fun attachingCompletedEventLoopRejectsNativeTimers() =
        runTest {
            val eventLoop = JsEventLoop(coroutineContext)
            eventLoop.runAndComplete()

            eventLoop.attachTo(context)

            assertClosedEventLoopRejectsNativeTimers()
        }

    private fun assertClosedEventLoopRejectsNativeTimers() {
        listOf(
            "setTimeout(() => {}, 0)",
            "setInterval(() => {}, 0)",
        ).forEach { script ->
            val exception =
                assertFailsWith<JsException> {
                    context.evaluateScript(script)
                }
            assertEquals("JsEventLoop is closed", exception.message)
            assertIs<IllegalStateException>(exception.cause)
        }
    }

    @Test
    fun callsNativeFunctionWithoutArguments() {
        var callCount = 0
        val value =
            JsFunction(context) {
                callCount++
                assertEquals(emptyList(), it)
                JsNumber(context, 3)
            }
        context.globalThis["f"] = value
        val result = context.evaluateScript("f()")
        assertEquals(1, callCount)
        assertEquals(JsNumber(context, 3), result)
        assertEquals(value, context.createValueAlias(value))
    }

    @Test
    fun callsNativeFunction() {
        var callCount = 0
        context.globalThis["f"] =
            JsFunction(context) {
                callCount++
                assertEquals(4, it.size)
                assertEquals(
                    listOf(
                        JsNumber(context, 1),
                        context.NULL,
                        context.UNDEFINED,
                        JsNumber(context, 2),
                    ),
                    it,
                )
                JsNumber(context, 5)
            }
        val result = context.evaluateScript("f(1, null, undefined, 2)")
        assertEquals(1, callCount)
        assertEquals(JsNumber(context, 5), result)
    }

    @Test
    fun callsNativeFunctionWithGivenThis() {
        var callCount = 0
        var thiz: JsValue? = null
        var args: List<JsValue>? = null
        val obj = JsObject(context)
        context.globalThis["obj"] = obj
        val a = context.evaluateScript("var a = {}; a")
        val b = JsArray(context, listOf(a, JsNumber(context, 7.1)))
        context.globalThis["b"] = b
        obj["f"] =
            JsFunction(context) {
                callCount++
                thiz = this.thiz.escape()
                args = it.escape()
                JsNumber(context, 5)
            }
        val result = context.evaluateScript("obj.f(1, 2, a, b)")
        assertEquals(1, callCount)
        assertEquals(4, args?.size)
        assertEquals(
            listOf(
                JsNumber(context, 1),
                JsNumber(context, 2),
                a,
                b,
            ),
            args,
        )
        assertEquals(obj, thiz)
        assertEquals(JsNumber(context, 5), result)
    }

    @Test
    fun callsNativeFunctionReturningArrayOfObjects() {
        var callCount = 0
        context.globalThis["f"] =
            JsFunction(context) {
                callCount++
                JsArray(
                    context,
                    ('a'..'z').map { context.evaluateScript("var obj = {$it: '$it'}; obj") },
                )
            }
        val result = context.evaluateScript("f()")
        assertEquals(1, callCount)
        assertIs<JsArray>(result)
        assertEquals(26, result.size)
        assertEquals(
            ('a'..'z').map {
                mapOf(it.toString() to it.toString())
            },
            result.toPlainList(),
        )
    }

    @Test
    fun callsNativeFunctionAsConstructor() {
        var callCount = 0
        var thiz: JsValue? = null
        context.globalThis["f"] =
            JsFunction(context) {
                callCount++
                assertEquals(4, it.size)
                assertEquals(
                    listOf(
                        JsNumber(context, 1),
                        context.NULL,
                        context.UNDEFINED,
                        JsNumber(context, 2),
                    ),
                    it,
                )
                thiz = this.thiz.escape()
                context.UNDEFINED
            }
        val result = context.evaluateScript("new f(1, null, undefined, 2)")
        assertEquals(1, callCount)
        assertEquals(thiz, result)
        assertIs<JsObject>(result)
        assertNotEquals(context.globalThis, result)
    }

    @Test
    fun throwsJsExceptionWithNativeExceptionCause() {
        var exception: Exception? = null
        val f =
            JsFunction(context) {
                exception = RuntimeException("my error message")
                throw exception
            }
        context.globalThis["f"] = f
        try {
            context.evaluateScript("f(1, 2)")
            assertTrue(false)
        } catch (e: JsException) {
            assertEquals("Error", e.name)
            assertEquals("my error message", e.message)
            assertEquals(exception, e.cause)
            assertEquals(
                emptyMap(),
                e.data,
            )
        }
        try {
            f.call(
                listOf(
                    JsNumber(context, 1),
                    JsNumber(context, 2),
                ),
            )
            assertTrue(false)
        } catch (e: JsException) {
            assertEquals("Error", e.name)
            assertEquals("my error message", e.message)
            assertEquals(exception, e.cause)
            assertEquals(
                emptyMap(),
                e.data,
            )
        }
    }

    @Test
    fun throwsJsExceptionWithNativeExceptionCauseWithEmptyMessage() {
        var exception: Exception? = null
        val f =
            JsFunction(context) {
                exception = NullPointerException()
                throw exception
            }

        context.globalThis["f"] = f
        try {
            context.evaluateScript("f(1, 2)")
            assertTrue(false)
        } catch (e: JsException) {
            assertEquals("Error", e.name)
            assertEquals(exception, e.cause)
            assertEquals(
                emptyMap(),
                e.data,
            )
        }
    }

    @Test
    fun catchesNativeException() {
        var exception: Exception? = null
        val f =
            JsFunction(context) {
                exception = RuntimeException("my error message")
                throw exception
            }
        context.globalThis["f"] = f
        val error = context.evaluateScript("try { f(1, 2) } catch (e) { e }")
        val e = JsException(error)
        assertEquals("Error", e.name)
        assertEquals("my error message", e.message)
        assertEquals(exception, e.cause)
        assertEquals(
            emptyMap(),
            e.data,
        )
    }

    @Test
    fun objectReturnedFromNativeFunctionIsNotClosedAutomatically() {
        var callCount = 0
        val a = JsObject(context)
        val b = JsObject(context)
        a["b"] = b
        context.globalThis["f"] =
            JsFunction(context) {
                callCount++
                a
            }
        val result = context.evaluateScript("var obj = f()")
        assertEquals(context.UNDEFINED, result)
        assertEquals(1, callCount)
        a["c"] = JsNumber(context, 1)
        a["d"] = JsNumber(context, 2)
    }

    @Test
    fun returnsJsErrorObjectAndConvertsItToJsExceptionWithNativeExceptionCause() {
        var exception: Exception? = null
        val f =
            JsFunction(context) {
                exception = RuntimeException("my error message")
                JsObject(exception)
            }
        context.globalThis["f"] = f
        val error = context.evaluateScript("var error = f(1, 2); error")
        assertIs<JsObject>(error)
        assertEquals(JsBoolean(context, true), context.evaluateScript("error instanceof Error"))
        val e = JsException(error)
        assertEquals("Error", e.name)
        assertEquals("my error message", e.message)
        assertEquals(exception, e.cause)
        assertEquals(
            emptyMap(),
            e.data,
        )
    }
}
