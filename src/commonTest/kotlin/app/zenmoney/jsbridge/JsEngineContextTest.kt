package app.zenmoney.jsbridge

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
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
                core.close { core.afterNativeCalls { throw failure } }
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
                    core.close { core.afterNativeCalls { throw cleanupFailure } }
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
    fun runsZeroDelayTimeoutWithEagerDispatcher() =
        runTest(UnconfinedTestDispatcher()) {
            val eventLoop =
                JsEventLoop(coroutineContext).apply {
                    attachTo(context)
                }
            context.evaluateScript(
                """
                globalThis.zeroDelayTimeoutCalled = false;
                setTimeout(() => {
                    globalThis.zeroDelayTimeoutCalled = true;
                }, 0);
                """.trimIndent(),
            )

            eventLoop.runAndComplete()

            assertEquals(JsBoolean(context, true), context.evaluateScript("zeroDelayTimeoutCalled"))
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
