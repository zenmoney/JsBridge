package app.zenmoney.jsbridge

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

suspend fun JsValue.awaitEscaped(checkType: Boolean = true): JsValue {
    if (checkType) {
        assertIs<JsPromise>(this)
    }
    return jsScoped(context) { await().escape() }
}

abstract class JsContextTest {
    protected lateinit var context: JsContext

    protected open val expectedUnhandledRejectionCallbackEvents: List<String> =
        listOf("globalThis.onunhandledrejection:callback probe")
    protected open val expectPromiseOverride: Boolean = true

    @BeforeTest
    fun onBeforeTest() {
        context = createContext()
    }

    @AfterTest
    fun onAfterTest() {
        if (::context.isInitialized) {
            context.close()
        }
    }

    abstract fun createContext(): JsContext

    protected open fun runAsyncRuntimeTest(block: suspend CoroutineScope.() -> Unit): TestResult = runTest { block() }

    @Test
    fun invokesCloseHandlersOnceAndSupportsDisposal() {
        var invoked = 0
        var disposedInvoked = 0
        val causes = mutableListOf<Throwable?>()
        val handler: (Throwable?) -> Unit = {
            invoked++
            causes += it
        }
        context.invokeOnClose(handler)
        context.invokeOnClose(handler).dispose()
        context.invokeOnClose { disposedInvoked++ }.dispose()

        context.close()
        context.close()

        assertEquals(1, invoked)
        assertEquals(0, disposedInvoked)
        assertEquals(listOf<Throwable?>(null), causes)

        var lateInvoked = 0
        context
            .invokeOnClose {
                lateInvoked++
                causes += it
            }.dispose()
        assertEquals(1, lateInvoked)
        assertEquals(listOf<Throwable?>(null, null), causes)
    }

    @Test
    fun closeCauseIsAvailableToReentrantAndLateSubscriptions() {
        val original = IllegalArgumentException("Context failed")
        val causes = mutableListOf<Throwable?>()
        var closedAtNotification = false
        context.invokeOnClose { cause ->
            causes += cause
            closedAtNotification = context.isClosed
            context.invokeOnClose { causes += it }
            context.core.closeWithCause(IllegalStateException("Reentrant failure"))
        }

        context.core.closeWithCause(original)
        context.close()
        context.invokeOnClose { causes += it }

        assertTrue(closedAtNotification)
        assertEquals(listOf<Throwable?>(original, original, original), causes)
    }

    @Test
    fun ordinaryCloseCauseCannotBeReplacedByLaterFailure() {
        val causes = mutableListOf<Throwable?>()
        context.invokeOnClose { causes += it }
        context.close()
        context.core.closeWithCause(IllegalStateException("Too late"))
        context.invokeOnClose { causes += it }

        assertEquals(listOf<Throwable?>(null, null), causes)
    }

    @Test
    fun closeAsyncNotifiesImmediatelyAndCompletesJobAfterCleanup() =
        runTest {
            val eventLoop =
                JsEventLoop(coroutineContext).apply {
                    attachTo(context)
                }
            var closeNotified = false
            context.invokeOnClose { closeNotified = true }

            val closeJob = context.closeAsync()

            assertTrue(closeNotified)
            assertTrue(context.isClosed)
            assertFalse(closeJob.isCompleted)
            closeJob.join()
            assertTrue(closeJob.isCompleted)

            eventLoop.cancel()
            eventLoop.run()
        }

    @Test
    fun valuesAreClosedWhileAsyncCleanupIsQueued() =
        runTest {
            val eventLoop = JsEventLoop(coroutineContext).apply { attachTo(context) }
            val value = JsObject(context)
            val scope = JsScope(context)
            val scopedValue = scope.run { JsObject() }
            val escapedValue = jsScoped(context) { JsObject().escape() }
            val explicitlyClosed = JsObject(context).also { it.close() }
            val values = listOf(value, scopedValue, escapedValue, context.globalThis, context.NULL, context.UNDEFINED)
            assertFalse(scope.isClosed)
            values.forEach { assertFalse(it.isClosed) }
            assertTrue(explicitlyClosed.isClosed)

            val closeJob = context.closeAsync()

            assertFalse(closeJob.isCompleted)
            assertTrue(scope.isClosed)
            values.forEach {
                assertTrue(it.isClosed)
                assertTrue(it.core.scope != null)
            }
            closeJob.join()
            assertTrue(scope.isClosed)
            values.forEach { assertNull(it.core.scope) }
            eventLoop.runAndComplete()
        }

    @Test
    fun eventLoopSkipsContextWhileAsyncCleanupIsQueued() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val eventLoop = JsEventLoop(coroutineContext + dispatcher).apply { attachTo(context) }
            // Queue the first tick before closeAsync() queues cleanup on the event-loop dispatcher.
            val running = async(start = CoroutineStart.UNDISPATCHED) { eventLoop.runAndComplete() }

            val closeJob = context.closeAsync()

            assertTrue(context.isClosed)
            assertFalse(closeJob.isCompleted)
            // Native WebView cleanup runs on a real platform queue, outside the virtual scheduler.
            withContext(Dispatchers.Default) {
                withTimeout(5_000) {
                    running.await()
                    closeJob.join()
                }
            }
        }

    @Test
    fun cancellingCloseJobDoesNotCancelContextCleanup() =
        runTest {
            val eventLoop =
                JsEventLoop(coroutineContext).apply {
                    attachTo(context)
                }

            context.closeAsync().cancel()
            val closeJob = context.closeAsync()

            assertFalse(closeJob.isCompleted)
            closeJob.join()
            assertTrue(context.isClosed)

            eventLoop.cancel()
            eventLoop.run()
        }

    @Test
    fun closingContextFailsPendingPromiseAwait() =
        runTest {
            val eventLoop =
                JsEventLoop(coroutineContext).apply {
                    attachTo(context)
                }
            val promise = context.evaluateScript("new Promise(() => {})")
            val result =
                async(start = CoroutineStart.UNDISPATCHED) {
                    runCatching { promise.awaitEscaped() }
                }

            val closeJob = context.closeAsync()

            val failure = assertIs<JsContextClosedException>(result.await().exceptionOrNull())
            assertEquals(context.id, failure.contextId)
            assertEquals("JsContext is closed", failure.message)
            closeJob.join()
            eventLoop.cancel()
            eventLoop.run()
        }

    @Test
    fun abnormalCloseFailsPendingPromiseAwaitWithOriginalCause() =
        runTest {
            val eventLoop = JsEventLoop(coroutineContext).apply { attachTo(context) }
            try {
                val promise = context.evaluateScript("new Promise(() => {})")
                val result =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        runCatching { promise.awaitEscaped() }
                    }
                val failure = IllegalArgumentException("Context failed")

                context.core.closeWithCause(failure)

                val received = assertIs<IllegalArgumentException>(result.await().exceptionOrNull())
                assertEquals(failure.message, received.message)
                // Coroutine stack-trace recovery on JVM may copy the exception, retaining the original as its cause.
                assertSame(failure, generateSequence<Throwable>(received) { it.cause }.last())
                val cleanup = context.closeAsync()
                cleanup.join()
                assertFalse(cleanup.isCancelled)
            } finally {
                eventLoop.cancel()
                eventLoop.run()
            }
        }

    @Test
    fun promiseCleanupSeesClosedScopeAfterClose() = assertPromiseCleanup(asyncClose = false)

    @Test
    fun promiseCleanupSeesClosedScopeAfterAsyncClose() = assertPromiseCleanup(asyncClose = true)

    private fun assertPromiseCleanup(asyncClose: Boolean) =
        runTest {
            val loop = JsEventLoop(coroutineContext).apply { attachTo(context) }
            val cleanup = CompletableDeferred<Unit>()
            lateinit var producerScope: JsPromiseScope
            lateinit var owned: JsValue
            var closedInFinally = false
            try {
                jsScoped(context) {
                    JsPromise {
                        producerScope = this
                        owned = JsObject()
                        try {
                            awaitCancellation()
                        } finally {
                            if (asyncClose) withContext(NonCancellable) { cleanup.await() }
                            closedInFinally = isClosed
                        }
                    }
                }
                testScheduler.runCurrent()
                if (asyncClose) context.closeAsync().join() else context.close()
                assertNull(producerScope._context)
                assertNull(owned.core.scope)
                cleanup.complete(Unit)
                withTimeout(1_000) { loop.runAndComplete() }
                assertTrue(closedInFinally)
            } finally {
                cleanup.complete(Unit)
                loop.cancel()
            }
        }

    @Test
    fun closingContextAfterLoopCancellationPreservesAwaitFailure() = assertAwaitKeepsLoopFailure(null)

    @Test
    fun unrelatedContextFailureAfterLoopCancellationPreservesAwaitFailure() =
        assertAwaitKeepsLoopFailure(IllegalStateException("Later context failure"))

    private fun assertAwaitKeepsLoopFailure(closeCause: Throwable?) =
        runTest {
            val eventLoop = JsEventLoop(coroutineContext).apply { attachTo(context) }
            val promise = context.evaluateScript("new Promise(() => {})")
            val waiting =
                async(start = CoroutineStart.UNDISPATCHED) {
                    runCatching { promise.awaitEscaped() }
                }
            val failure = IllegalArgumentException("Loop failed")
            eventLoop.cancel(failure)
            // Close before the cancelled waiter gets a chance to resume.
            if (closeCause == null) context.close() else context.core.closeWithCause(closeCause)

            val cancellation = assertIs<CancellationException>(waiting.await().exceptionOrNull())
            assertSame(failure, generateSequence<Throwable>(cancellation) { it.cause }.last())
            assertSame(failure, assertFailsWith<IllegalArgumentException> { eventLoop.runAndComplete() })
        }

    @Test
    fun cancelledWaitersLeaveTheLastAwaiterAndLatePromiseCompletionIntact() =
        runAsyncRuntimeTest {
            val eventLoop = JsEventLoop(coroutineContext).apply { attachTo(context) }
            try {
                for (reject in listOf(false, true)) {
                    jsScoped(context) {
                        val promise =
                            eval(
                                "new Promise((resolve, reject) => { globalThis.completeAwaitProbe = ${if (reject) "reject" else "resolve"}; })",
                            )
                        val waiters =
                            List(16) {
                                async(start = CoroutineStart.UNDISPATCHED) {
                                    runCatching {
                                        jsScoped(context) { promise.await().int }
                                    }
                                }
                            }
                        waiters.dropLast(1).forEach { it.cancelAndJoin() }
                        yield()
                        assertTrue(waiters.last().isActive)

                        eval(if (reject) "completeAwaitProbe(new Error('late rejection'))" else "completeAwaitProbe(42)")
                        val running = async(start = CoroutineStart.UNDISPATCHED) { eventLoop.run() }
                        val result = withTimeout(5_000) { waiters.last().await() }
                        if (reject) {
                            assertEquals("late rejection", assertIs<JsException>(result.exceptionOrNull()).message)
                        } else {
                            assertEquals(42, result.getOrThrow())
                        }
                        running.await()
                    }
                    eventLoop.run()
                    assertTrue(eventLoop.coroutineContext[Job]!!.children.none())
                }
                eventLoop.runAndComplete()
            } finally {
                eventLoop.cancel()
                eventLoop.run()
            }
        }

    private fun isBigIntSupported(): Boolean =
        assertIs<JsBoolean>(
            context.evaluateScript("typeof BigInt === 'function'"),
        ).toBoolean()

    private fun unhandledRejectionReasonMessage(reason: JsValue?): String {
        val message =
            (reason as? JsObject)
                ?.getValue("message")
                ?.use { it.takeIf { it !is JsUndefined }?.toString() }
        return message ?: reason?.toString() ?: "undefined"
    }

    private fun setNativePromiseRejectionHandler(
        eventName: String,
        onEvent: (JsValue?) -> Unit,
    ) {
        context.globalThis["on$eventName"] =
            JsFunction(context) { args ->
                val event = args.firstOrNull() as? JsObject
                onEvent(event?.let { it["reason"] })
                context.UNDEFINED
            }
    }

    private fun setNativeUnhandledRejectionHandler(onUnhandledRejection: (JsValue?) -> Unit) =
        setNativePromiseRejectionHandler("unhandledrejection", onUnhandledRejection)

    private fun setNativeRejectionHandledHandler(onRejectionHandled: (JsValue?) -> Unit) =
        setNativePromiseRejectionHandler("rejectionhandled", onRejectionHandled)

    fun runTestWithEventLoop(testBody: suspend CoroutineScope.(eventLoop: JsEventLoop) -> Unit): TestResult =
        runAsyncRuntimeTest {
            val eventLoop =
                JsEventLoop(coroutineContext).apply {
                    attachTo(this@JsContextTest.context)
                }
            val testJob =
                launch {
                    testBody(eventLoop)
                }
            val eventLoopJob =
                launch {
                    eventLoop.runAndComplete()
                }
            testJob.join()
            eventLoopJob.join()
        }

    @Test
    fun preservesWhitespaceInsideMultilineStringsAndTrailingComments() {
        assertEquals("a\n  b", context.evaluateScript("`a\n  b` // trailing comment").use { it.string })
    }

    @Test
    fun intConversionReadsBoxedNumberAtMostOnce() {
        val number = context.evaluateScript("globalThis.reads = 0; Object.assign(new Number(1), {valueOf() { return ++reads }})")
        assertEquals(1, number.use { it.int })
        assertTrue(context.evaluateScript("reads").use { it.int } <= 1)
    }

    @Test
    fun intConversionRejectsFractionsAndOverflow() {
        jsScoped(context) {
            assertEquals(Int.MIN_VALUE, JsNumber(Int.MIN_VALUE.toDouble()).intOrNull)
            assertEquals(Int.MAX_VALUE, JsNumber(Int.MAX_VALUE.toDouble()).intOrNull)
            for (value in listOf(Int.MIN_VALUE - 1.0, Int.MAX_VALUE + 1.0, 0.5, Double.NaN, Double.POSITIVE_INFINITY)) {
                assertNull(JsNumber(value).intOrNull)
            }
        }
    }

    @Test
    fun globalObjectEqualsGlobalThis() {
        val thiz = context.evaluateScript("this")
        val globalThis = context.evaluateScript("globalThis")
        assertEquals(context.globalThis, thiz)
        assertEquals(context.globalThis, globalThis)
    }

    @Test
    fun throwsJsException() {
        assertFailsWith(JsException::class) {
            context.evaluateScript("f()")
        }
    }

    @Test
    fun throwsJsExceptionWithData() {
        try {
            context.evaluateScript(
                """
                const e = new Error("my error message");
                e.a = 1.4;
                e.b = "2";
                e.c = {c: ["ccc"]};
                throw e;
                """.trimIndent(),
            )
            assertTrue(false)
        } catch (e: JsException) {
            assertEquals("Error", e.name)
            assertEquals("my error message", e.message)
            assertEquals(
                mapOf("a" to 1.4, "b" to "2", "c" to mapOf("c" to listOf("ccc"))),
                e.data,
            )
        }
    }

    @Test
    fun customPlainValueConverterKeepsScalarsInScopeUntilTraversalEnds() {
        val convert = context.getPlainValueOf
        val numbers = mutableListOf<JsNumber>()
        context.getPlainValueOf = { value, state ->
            if (value is JsNumber) {
                assertTrue(value in this)
                assertTrue(numbers.none { it.isClosed })
                numbers.add(value)
            }
            convert(value, state)
        }

        val value = context.evaluateScript("[1, {x: 2}]")
        assertEquals(listOf(1.0, mapOf("x" to 2.0)), value.toPlainValue())
        assertEquals(2, numbers.size)
        assertTrue(numbers.all { it.isClosed })
    }

    @Test
    fun toPlainValueReusesRepeatedObjectReferences() {
        val value =
            context.evaluateScript(
                """
                const child = {x: 1};
                ({a: child, b: child});
                """.trimIndent(),
            )

        val map = assertIs<Map<*, *>>(value.toPlainValue())
        val a = map["a"]
        val b = map["b"]

        assertSame(a, b)
        assertEquals(mapOf("x" to 1.0), a)
    }

    @Test
    fun toPlainValueHandlesCircularObjectReferences() {
        val value =
            context.evaluateScript(
                """
                const value = {name: "root"};
                value.self = value;
                value;
                """.trimIndent(),
            )

        val map = assertIs<Map<*, *>>(value.toPlainValue())

        assertEquals("root", map["name"])
        assertSame(map, map["self"])
    }

    @Test
    fun returnsBoolean() {
        val value = context.evaluateScript("true")
        val expected = JsBoolean(context, true)
        assertIs<JsBoolean>(value)
        assertEquals(true, value.toBoolean())
        assertEquals(expected, value)
        assertEquals(expected.hashCode(), value.hashCode())
        assertEquals(value, context.createValueAlias(value))
    }

    @Test
    fun returnsBooleanObject() {
        val value = context.evaluateScript("new Boolean(true)")
        assertIs<JsBoolean>(value)
        assertIs<JsBooleanObject>(value)
        assertEquals(true, value.toBoolean())
        assertNotEquals(JsBooleanObject(context, true), value)
        assertNotEquals(JsBoolean(context, true), value)
        assertEquals(value, context.createValueAlias(value))
    }

    @Test
    fun returnsNumber() {
        val value = context.evaluateScript("1 + 2")
        assertIs<JsNumber>(value)
        assertEquals(3.0, value.toNumber().toDouble())
        assertEquals(JsNumber(context, 3), value)
        assertEquals(JsNumber(context, 3).hashCode(), value.hashCode())
        assertEquals(value, context.createValueAlias(value))
    }

    @Test
    fun returnsBigIntAsNumber() {
        if (!isBigIntSupported()) return

        val value = context.evaluateScript("9007199254740993n")

        assertEquals(JsNumber(context, 9007199254740992.0), value)
    }

    @Test
    fun returnsBigIntFromArrayAsNumber() {
        if (!isBigIntSupported()) return

        val value = assertIs<JsArray>(context.evaluateScript("[9007199254740993n]")).getValue(0)

        assertEquals(JsNumber(context, 9007199254740992.0), value)
    }

    private fun primitiveBigIntCases(): List<Pair<String, Double>> =
        listOf(
            "1n" to 1.0,
            "9007199254740993n" to 9007199254740992.0,
            // The separate 2^64 wire diagnostic covers Kotlin/Native decimal formatting loss.
            // These values exercise large BigInt conversion without that unrelated roundtrip loss.
            "100000000000000000000n" to 1.0e20,
            "-100000000000000000000n" to -1.0e20,
            "(10n ** 1000n)" to Double.POSITIVE_INFINITY,
            "-(10n ** 1000n)" to Double.NEGATIVE_INFINITY,
        )

    private fun assertPrimitiveBigIntNumber(
        value: JsValue,
        expected: Double,
    ) {
        assertFalse(value is JsObject)
        assertEquals(expected, assertIs<Double>(assertIs<JsNumber>(value).toNumber()))
    }

    @Test
    fun convertsPrimitiveBigIntsToNumbersAcrossValueOperations() =
        runTestWithEventLoop {
            jsScoped(context) {
                if (!eval("typeof BigInt === 'function'").boolean) return@jsScoped
                val checkRoundTrip =
                    assertIs<JsFunction>(
                        eval(
                            """
                            (value, holder, expectedLiteral) => {
                                const expected = Number(expectedLiteral);
                                return typeof value === 'number' && typeof holder.returned === 'number' &&
                                    Object.is(value, expected) && Object.is(holder.returned, expected);
                            }
                            """.trimIndent(),
                        ),
                    )
                val holder = JsObject()
                for ((literal, expected) in primitiveBigIntCases()) {
                    assertEquals(expected, eval("Number($literal)").double, literal)
                    val expectedLiteral = assertIs<JsString>(eval("String($literal)"))
                    val value = eval(literal)
                    for (candidate in listOf(value, JsValueAlias(value))) {
                        assertPrimitiveBigIntNumber(candidate, expected)
                        holder["returned"] = candidate
                        assertTrue(checkRoundTrip(candidate, holder, expectedLiteral).boolean, literal)
                    }
                }

                assertPrimitiveBigIntNumber(eval("18446744073709551616n"), 18446744073709551616.0)
                assertPrimitiveBigIntNumber(eval("-18446744073709551616n"), -18446744073709551616.0)

                val literal = "100000000000000000000n"
                val source = assertIs<JsObject>(eval("({value: $literal, array: [$literal], read: () => $literal})"))
                val expected = eval("Number($literal)")
                val expectedLiteral = assertIs<JsString>(eval("String($literal)"))
                val read = assertIs<JsFunction>(source["read"])
                for (value in listOf(source["value"], assertIs<JsArray>(source["array"])[0], read())) {
                    assertPrimitiveBigIntNumber(value, expected.double)
                    holder["returned"] = value
                    assertTrue(checkRoundTrip(value, holder, expectedLiteral).boolean)
                }
            }
        }

    @Test
    fun preservesBoxedBigIntIdentityAcrossValueOperations() =
        runTestWithEventLoop {
            jsScoped(context) {
                if (!eval("typeof BigInt === 'function'").boolean) return@jsScoped
                val identity = assertIs<JsFunction>(eval("value => value"))
                for (literal in listOf("9223372036854775808n", "-9223372036854775809n", "(10n ** 1000n)", "-(10n ** 1000n)")) {
                    val original = eval("Object($literal)")
                    val holder = JsObject().apply { this["value"] = original }
                    val array = JsArray(listOf(original))
                    val checkOriginal =
                        assertIs<JsFunction>(
                            eval(
                                """
                                (value, original) => value === original && typeof value === 'object' &&
                                    typeof value.valueOf() === 'bigint' && value.valueOf() === $literal
                                """.trimIndent(),
                            ),
                        )
                    for (value in listOf(original, JsValueAlias(original), holder["value"], array[0], identity(original))) {
                        assertIs<JsObject>(value)
                        assertFalse(value is JsNumber, literal)
                        assertTrue(checkOriginal(value, original).boolean, literal)
                    }
                }
            }
        }

    @Test
    fun passesPrimitiveAndBoxedBigIntsThroughNativeCallbacks() =
        runTestWithEventLoop { eventLoop ->
            jsScoped(context) {
                if (!eval("typeof BigInt === 'function'").boolean) return@jsScoped
                val cases = primitiveBigIntCases()
                var callCount = 0
                context.globalThis["__bigIntEcho"] =
                    JsFunction { args ->
                        callCount++
                        assertEquals(cases.size + 2, args.size)
                        cases.forEachIndexed { index, (_, expected) ->
                            assertPrimitiveBigIntNumber(args[index], expected)
                        }
                        args.drop(cases.size).forEach {
                            assertIs<JsObject>(it)
                            assertFalse(it is JsNumber)
                        }
                        JsArray(args.map { JsValueAlias(it) })
                    }
                try {
                    val result =
                        eval(
                            """
                            (async () => {
                                const primitives = [${cases.joinToString { it.first }}];
                                const boxed = [Object(9223372036854775808n), Object(-9223372036854775809n)];
                                const result = await __bigIntEcho(...primitives, ...boxed);
                                const failures = [];
                                primitives.forEach((value, index) => {
                                    const actual = result[index], expected = Number(value);
                                    if (typeof actual !== 'number' || !Object.is(actual, expected)) {
                                        failures.push({kind: 'primitive', index, actual: String(actual),
                                            expected: String(expected), actualType: typeof actual,
                                            expectedType: typeof expected, original: String(value)});
                                    }
                                });
                                boxed.forEach((value, i) => {
                                    const index = primitives.length + i, actual = result[index];
                                    let unboxed, unboxError;
                                    try { unboxed = actual.valueOf(); } catch (error) { unboxError = String(error); }
                                    if (actual !== value || unboxed !== value.valueOf()) {
                                        failures.push({kind: 'boxed', index, sameObject: actual === value,
                                            actualType: typeof actual, unboxed: String(unboxed),
                                            unboxedType: typeof unboxed, expected: String(value.valueOf()), unboxError});
                                    }
                                });
                                return JSON.stringify(failures);
                            })()
                            """.trimIndent(),
                        )
                    eventLoop.run()
                    assertEquals("[]", assertIs<JsString>(result.await()).toString())
                    assertEquals(1, callCount)
                } finally {
                    eval("delete globalThis.__bigIntEcho")
                }
            }
        }

    @Test
    fun reportsThrownBigIntAsJsException() {
        if (!isBigIntSupported()) return

        assertFailsWith<JsException> {
            context.evaluateScript("throw 1n")
        }
    }

    @Test
    fun returnsNumberObject() {
        val value = context.evaluateScript("new Number(1 + 2)")
        assertIs<JsNumber>(value)
        assertIs<JsNumberObject>(value)
        assertEquals(3.0, value.toNumber().toDouble())
        assertNotEquals(JsNumberObject(context, 3), value)
        assertNotEquals(JsNumber(context, 3), value)
        assertEquals(value, context.createValueAlias(value))
    }

    @Test
    fun returnsString() {
        val value = context.evaluateScript("\"abc\"")
        val expected = JsString(context, "abc")
        assertIs<JsString>(value)
        assertEquals("abc", value.toString())
        assertEquals(expected, value)
        assertEquals(expected.hashCode(), value.hashCode())
        assertEquals(value, context.createValueAlias(value))
    }

    @Test
    fun valueHashCodesAreConsistentAcrossImplementations() {
        val millis = 0x1_0000_0001L

        assertEquals(0, context.NULL.hashCode())
        assertEquals(1, context.UNDEFINED.hashCode())
        assertEquals(true.hashCode(), JsBoolean(context, true).hashCode())
        assertEquals(42.5.hashCode(), JsNumber(context, 42.5).hashCode())
        assertEquals("value".hashCode(), JsString(context, "value").hashCode())
        assertEquals(millis.toInt(), JsDate(context, millis).hashCode())
    }

    @Test
    fun numberEqualityHandlesNaNAndSignedZeroConsistently() {
        val nan = JsNumber(context, Double.NaN)
        val evaluatedNan = context.evaluateScript("NaN")
        assertEquals(nan, evaluatedNan)
        assertEquals(evaluatedNan, nan)
        assertEquals(nan.hashCode(), evaluatedNan.hashCode())

        val zero = JsNumber(context, 0.0)
        val negativeZero = context.evaluateScript("-0")
        assertNotEquals(zero, negativeZero)
        assertNotEquals(negativeZero, zero)
    }

    @Test
    fun aliasesAreEqualAndHaveSameHashCode() {
        val values =
            listOf(
                context.NULL,
                context.UNDEFINED,
                JsBoolean(context, true),
                JsNumber(context, 42.5),
                JsString(context, "value"),
                JsBooleanObject(context, true),
                JsNumberObject(context, 42.5),
                JsStringObject(context, "value"),
                JsDate(context, 0x1_0000_0001L),
                context.createObject(),
                context.evaluateScript("[1]"),
                context.evaluateScript("(function () { return 1; })"),
                context.evaluateScript("Promise.resolve(1)"),
                JsUint8Array(context, byteArrayOf(1, 2, 3)),
            )

        values.forEach { value ->
            val alias = context.createValueAlias(value)
            assertEquals(value::class, alias::class)
            assertEquals(value, alias)
            assertEquals(alias, value)
            assertEquals(value.hashCode(), alias.hashCode())
        }
    }

    @Test
    fun valuesFromDifferentContextsAreNotEqual() {
        createContext().use { otherContext ->
            val values =
                listOf(
                    context.NULL to otherContext.NULL,
                    context.UNDEFINED to otherContext.UNDEFINED,
                    JsBoolean(context, true) to JsBoolean(otherContext, true),
                    JsNumber(context, 42.5) to JsNumber(otherContext, 42.5),
                    JsString(context, "value") to JsString(otherContext, "value"),
                    JsDate(context, 123) to JsDate(otherContext, 123),
                    context.createObject() to otherContext.createObject(),
                )

            values.forEach { (value, otherValue) ->
                assertNotEquals(value, otherValue)
                assertNotEquals(otherValue, value)
            }
        }
    }

    @Test
    fun returnsStringObject() {
        val value = context.evaluateScript("new String(\"abc\")")
        assertIs<JsString>(value)
        assertIs<JsStringObject>(value)
        assertEquals("abc", value.toString())
        assertNotEquals(JsStringObject(context, "abc"), value)
        assertNotEquals(JsString(context, "abc"), value)
        assertEquals(value, context.createValueAlias(value))
    }

    @Test
    fun returnsArray() {
        val value = context.evaluateScript("[\"abc\", 3.5, true, {a: 2.4}]")
        assertIs<JsArray>(value)
        assertEquals(listOf("abc", 3.5, true, mapOf("a" to 2.4)), value.toPlainList())
        assertEquals(value, context.createValueAlias(value))
    }

    @Test
    fun returnsUint8Array() {
        val value = context.evaluateScript("Uint8Array.from([1, 2, 3, 127, 128, 255])")
        assertIs<JsUint8Array>(value)
        assertEquals(6, value.size)
        assertContentEquals(byteArrayOf(1, 2, 3, 127, 128.toByte(), 255.toByte()), value.toByteArray())
        assertEquals(value, context.createValueAlias(value))
    }

    @Test
    fun uint8ArraySubclassUsesTheSameValueMethods() {
        val value =
            context.evaluateScript(
                """
                (() => {
                    class Bytes extends Uint8Array {}
                    const value = Bytes.from([1, 2, 255]);
                    value.extra = "ignored";
                    Object.preventExtensions(value);
                    return value;
                })()
                """.trimIndent(),
            )

        assertIs<JsUint8Array>(value)
        assertEquals(3, value.size)
        assertContentEquals(byteArrayOf(1, 2, 255.toByte()), value.toByteArray())
    }

    @Test
    fun passesUint8ArrayToJs() {
        val arr1 = JsUint8Array(context, byteArrayOf(1, 2, 3, 127, 128.toByte(), 255.toByte()))
        context.globalThis["arr"] = arr1
        val arr2 = context.globalThis.getValue("arr")
        assertIs<JsUint8Array>(arr2)
        assertEquals(arr1, arr2)
        assertEquals(arr1.hashCode(), arr2.hashCode())
        val arr3 = context.evaluateScript("Uint8Array.from([1, 2, 3, 127, 128, 255])")
        assertIs<JsUint8Array>(arr3)
        assertNotEquals(arr1, arr3)
        assertNotEquals(arr2, arr3)
        val isEqual =
            context.evaluateScript(
                """
                (function (arr1, arr2) {
                    if (arr1 instanceof Uint8Array !== arr2 instanceof Uint8Array) {
                        return false;
                    }
                    if (arr1.length !== arr2.length) {
                        return false;
                    }
                    return arr1.every((value, index) => value === arr2[index]);
                })(arr, Uint8Array.from([1, 2, 3, 127, 128, 255]))
                """.trimIndent(),
            )
        assertIs<JsBoolean>(isEqual)
        assertTrue(isEqual.toBoolean())
        assertEquals(arr1, context.createValueAlias(arr1))
        assertEquals(arr1, context.createValueAlias(arr2))
    }

    @Test
    fun returnsDate() {
        val value = context.evaluateScript("new Date(45678)")
        assertIs<JsDate>(value)
        assertEquals(45678, value.toMillis())
        val date = JsDate(context, 45678)
        assertEquals(date, value)
        assertEquals(date.hashCode(), value.hashCode())
        assertEquals(value, context.createValueAlias(value))
    }

    @Test
    fun dateEqualityAndHashCodeRemainStableAfterFirstAccess() {
        val first = assertIs<JsDate>(context.evaluateScript("globalThis.date = new Date(123); date"))
        val initialMillis = first.toMillis()
        val initialHashCode = first.hashCode()

        context.evaluateScript("date.setTime(456)")
        val second = assertIs<JsDate>(context.evaluateScript("date"))

        assertEquals(initialMillis, first.toMillis())
        assertEquals(initialHashCode, first.hashCode())
        assertEquals(456, second.toMillis())
        assertNotEquals(first, second)
    }

    @Test
    fun objectEqualsTheSameObject() {
        val a1 = context.evaluateScript("var a = {a: 1}; a")
        assertIs<JsObject>(a1)
        assertEquals(JsNumber(context, 1), a1.getValue("a"))
        val a2 = context.evaluateScript("a")
        assertIs<JsObject>(a2)
        assertEquals(JsNumber(context, 1), a2.getValue("a"))
        assertEquals(a1, a2)
        assertEquals(a1.hashCode(), a2.hashCode())
        val b1 = context.evaluateScript("var b = {a: 1}; b")
        assertNotEquals(a1, b1)
        assertNotEquals(a2, b1)
        assertEquals(a1, context.createValueAlias(a1))
    }

    @Test
    fun arrayEqualsTheSameArray() {
        val a1 = context.evaluateScript("var a = [1]; a")
        assertIs<JsArray>(a1)
        assertEquals(JsNumber(context, 1), a1.getValue(0))
        val a2 = context.evaluateScript("a")
        assertIs<JsArray>(a2)
        assertEquals(JsNumber(context, 1), a2.getValue(0))
        assertEquals(a1, a2)
        assertEquals(a1.hashCode(), a2.hashCode())
        val b1 = context.evaluateScript("var b = [1]; b")
        assertNotEquals(a1, b1)
        assertNotEquals(a2, b1)
    }

    @Test
    fun callsJsFunction() {
        context.evaluateScript("var callCount = 0;")
        val f =
            context.evaluateScript(
                """
                function f(a, b) {
                    callCount++;
                    return a + b;
                };
                f
                """.trimIndent(),
            )
        assertIs<JsFunction>(f)
        assertEquals(
            JsNumber(context, 5),
            f.call(
                listOf(
                    JsNumber(context, 2),
                    JsNumber(context, 3),
                ),
            ),
        )
        assertEquals(JsNumber(context, 1), context.globalThis.getValue("callCount"))
    }

    @Test
    fun callsJsFunctionWithGivenThis() {
        val foo =
            context.evaluateScript(
                """
                var callCount = 0;
                var foo = {};
                foo;
                """.trimIndent(),
            )
        val f =
            context.evaluateScript(
                """
                function f(a, b) {
                    callCount++;
                    if (a !== 1 || b !== 2) {
                        throw new Error("Wrong arguments");
                    }
                    if (this !== foo) {
                        throw new Error("Wrong this");
                    }
                };
                f
                """.trimIndent(),
            ) as JsFunction
        try {
            f.call(
                listOf(
                    JsNumber(context, 1),
                    JsNumber(context, 2),
                ),
            )
            assertTrue(false)
        } catch (e: JsException) {
            assertEquals(JsNumber(context, 1), context.evaluateScript("callCount"))
            assertEquals("Error", e.name)
            assertEquals("Wrong this", e.message)
        }
        f.call(
            listOf(
                JsNumber(context, 1),
                JsNumber(context, 2),
            ),
            foo,
        )
        assertEquals(JsNumber(context, 2), context.evaluateScript("callCount"))
    }

    @Test
    fun changesAreVisibleToBothJsAndNativeCode() {
        val a = JsObject(context)
        context.globalThis["a"] = a
        val b = JsObject(context)
        a["b"] = b
        b["c"] = JsNumber(context, 5)
        assertEquals(JsNumber(context, 5), context.evaluateScript("a.b.c"))
        context.evaluateScript("a.b.c = '6';")
        assertEquals(JsString(context, "6"), context.evaluateScript("a.b.c"))
        b["c"] = JsNumber(context, 8)
        assertEquals(JsBoolean(context, true), context.evaluateScript("a.b.c == 8"))
    }

    @Test
    fun resolvesPromiseValue() =
        runTestWithEventLoop {
            val result =
                context.evaluateScript(
                    """
                    new Promise((resolve) => {
                        setTimeout(() => resolve(Promise.resolve(5)), 50);
                    })
                    """.trimIndent(),
                )
            assertIs<JsObject>(result)
            assertEquals(JsNumber(context, 5), result.awaitEscaped())
        }

    @Test
    fun specializedThenablesKeepTheirTypeAndRemainAwaitable() =
        runTestWithEventLoop {
            jsScoped(context) {
                fun thenable(expression: String) = eval("Object.assign($expression, { then(resolve) { resolve(42); } })")

                assertEquals(42, assertIs<JsFunction>(thenable("() => 0")).await().int)
                assertEquals(42, assertIs<JsArray>(thenable("[]")).await().int)
                assertEquals(42, assertIs<JsUint8Array>(thenable("new Uint8Array(1)")).await().int)
                assertEquals(42, assertIs<JsBooleanObject>(thenable("new Boolean(true)")).await().int)
                assertEquals(42, assertIs<JsNumberObject>(thenable("new Number(1)")).await().int)
                assertEquals(42, assertIs<JsStringObject>(thenable("new String('a')")).await().int)
                assertIs<JsDate>(thenable("new Date()"))
                assertEquals(42, assertIs<JsPromise>(thenable("{}")).await().int)
                assertIs<JsPromise>(eval("Object.assign(Promise.resolve(42), { then: null })"))
            }
        }

    @Test
    fun callableThenKeepsItsTypeWhenItIsItselfThenable() =
        runTestWithEventLoop {
            jsScoped(context) {
                val then = eval("resolve => resolve(42)") as JsFunction
                then["then"] = eval("resolve => resolve(1)")
                val alias: JsFunction = JsValueAlias(then)
                val value = JsObject().apply { this["then"] = alias }
                assertEquals(42, value.await().int)
            }
        }

    @Test
    fun awaitingNestedThenablesTransfersOnlyTheResultToTheCaller() =
        runTestWithEventLoop {
            val source = context.evaluateScript("({ then(resolve) { resolve({ then(next) { next({ answer: 42 }); } }); } })")
            val result =
                jsScoped(context) {
                    val value = assertIs<JsObject>(source.await())
                    assertTrue(value in this)
                    assertEquals(42, value["answer"].int)
                    value
                }
            assertTrue(result.isClosed)
            assertFalse(source.isClosed)
        }

    @Test
    fun ignoresSubsequentThenableCompletions() =
        runTestWithEventLoop {
            val thenable =
                context.evaluateScript(
                    """
                    ({
                        then(resolve, reject) {
                            resolve(5);
                            reject(new Error("late rejection"));
                            resolve(6);
                        },
                    })
                    """.trimIndent(),
                )

            assertEquals(JsNumber(context, 5), thenable.awaitEscaped(checkType = false))
        }

    @Test
    fun throwsJsExceptionOnPromiseError() =
        runTestWithEventLoop {
            val result =
                context.evaluateScript(
                    """
                    new Promise((resolve, reject) => {
                        setTimeout(() => {
                            const e = new Error("my error message");
                            e.a = 1.4;
                            e.b = "2";
                            e.c = {c: ["ccc"]};
                            reject(e);
                        }, 50);
                    })
                    """.trimIndent(),
                )
            assertIs<JsObject>(result)
            try {
                result.awaitEscaped()
                assertTrue(false)
            } catch (e: JsException) {
                assertEquals("Error", e.name)
                assertEquals("my error message", e.message)
                assertEquals(
                    mapOf("a" to 1.4, "b" to "2", "c" to mapOf("c" to listOf("ccc"))),
                    e.data,
                )
            }
        }

    @Test
    fun configuresPromiseOverrideWhenRuntimeRequiresIt() {
        if (!expectPromiseOverride) {
            assertEquals(
                JsBoolean(context, true),
                context.evaluateScript("""typeof globalThis.$JS_NATIVE_PROMISE_GLOBAL_PROPERTY === "undefined""""),
            )
            return
        }

        val failures =
            context.evaluateScript(
                """
                (() => {
                    const NativePromise = globalThis.$JS_NATIVE_PROMISE_GLOBAL_PROPERTY;
                    const promise = new Promise((resolve) => resolve(1));
                    const resolvedPromise = Promise.resolve(1);
                    return [
                        ["native Promise is stored", typeof NativePromise === "function"],
                        ["global Promise is overridden", Promise !== NativePromise],
                        ["global Promise inherits native constructor", Object.getPrototypeOf(Promise) === NativePromise],
                        ["global Promise keeps native prototype", Promise.prototype === NativePromise.prototype],
                        ["constructed promise constructor points to wrapper", promise.constructor === Promise],
                        ["constructed promise is instanceof global Promise", promise instanceof Promise],
                        ["constructed promise is instanceof native Promise", promise instanceof NativePromise],
                        ["resolved promise is instanceof global Promise", resolvedPromise instanceof Promise],
                        ["resolved promise is instanceof native Promise", resolvedPromise instanceof NativePromise],
                    ].filter((check) => !check[1]).map((check) => check[0]);
                })()
                """.trimIndent(),
            ) as JsArray

        assertEquals(emptyList(), failures.toPlainList())
    }

    @Test
    fun reportsUnhandledPromiseRejectionToWebCallbacksWhenHostSupportsThem() =
        runTestWithEventLoop { eventLoop ->
            val callbackEvents = mutableListOf<String>()
            setNativeUnhandledRejectionHandler { reason ->
                callbackEvents += "globalThis.onunhandledrejection:${unhandledRejectionReasonMessage(reason)}"
            }
            context.evaluateScript(
                """
                globalThis.__unhandledRejectionCallbackEvents = [];
                function recordUnhandledRejectionCallback(name, reason) {
                    const message = reason && reason.message ? reason.message : String(reason);
                    globalThis.__unhandledRejectionCallbackEvents.push(name + ":" + message);
                }
                function recordBrowserUnhandledRejection(name, event) {
                    recordUnhandledRejectionCallback(
                        name,
                        event && "reason" in event ? event.reason : undefined
                    );
                }
                if (typeof globalThis.addEventListener === "function") {
                    globalThis.addEventListener("unhandledrejection", (event) => {
                        recordBrowserUnhandledRejection("globalThis.addEventListener", event);
                    });
                }

                Promise.reject(new Error("callback probe"));
                setTimeout(() => setTimeout(() => {
                    globalThis.__unhandledRejectionCallbackProbeDone = true;
                }, 0), 0);
                """.trimIndent(),
            )

            eventLoop.run()

            assertEquals(
                JsBoolean(context, true),
                context.evaluateScript("Boolean(globalThis.__unhandledRejectionCallbackProbeDone)"),
            )
            val observedCallbackEvents =
                callbackEvents +
                    (context.evaluateScript("globalThis.__unhandledRejectionCallbackEvents") as JsArray)
                        .toPlainList()
                        .map { it as String }

            assertEquals(
                expectedUnhandledRejectionCallbackEvents,
                observedCallbackEvents,
            )
        }

    @Test
    fun reportsUnhandledPromiseRejectionsBeforeEventLoopCompletion() =
        runTestWithEventLoop { eventLoop ->
            val unhandledRejections = mutableListOf<String>()
            setNativeUnhandledRejectionHandler { reason ->
                unhandledRejections += unhandledRejectionReasonMessage(reason)
            }
            context.evaluateScript(
                """
                Promise.reject(new Error("immediate"));
                setTimeout(() => {
                    Promise.reject(new Error("timer"));
                }, 0);
                """.trimIndent(),
            )

            eventLoop.runAndComplete()

            assertEquals(
                listOf("immediate", "timer"),
                unhandledRejections,
            )
        }

    @Test
    fun handledRejectionsSkipRemainingNotificationTimers() =
        runTestWithEventLoop { eventLoop ->
            context
                .evaluateScript(
                    """
                    globalThis.rejectionTimers = 0;
                    const schedule = globalThis.setTimeout;
                    globalThis.setTimeout = (...args) => {
                        ++globalThis.rejectionTimers;
                        return schedule(...args);
                    };
                    Promise.reject("caught").catch(() => {});
                    Promise.reject("forwarded").then().catch(() => {});
                    const deferred = Promise.reject("caught in a microtask");
                    Promise.resolve().then(() => deferred.catch(() => {}));
                    """.trimIndent(),
                ).close()

            eventLoop.runAndComplete()

            // Only the rejection handled in a later microtask can have scheduled a timer.
            val timers = context.evaluateScript("globalThis.rejectionTimers").use { it.int }
            assertTrue(timers <= 1, "Scheduled $timers rejection timers")
        }

    @Test
    fun doesNotReportUnhandledPromiseRejectionWhenRejectedPromiseIsAwaitedFromNativeCode() =
        runTestWithEventLoop { eventLoop ->
            val unhandledRejections = mutableListOf<String>()
            setNativeUnhandledRejectionHandler { reason ->
                unhandledRejections += unhandledRejectionReasonMessage(reason)
            }
            val rejectedPromise =
                context.evaluateScript(
                    """
                    new Promise((resolve, reject) => {
                        setTimeout(() => reject(new Error("awaited from native")), 0);
                    })
                    """.trimIndent(),
                )
            val awaitException: Throwable? = runCatching { rejectedPromise.awaitEscaped() }.exceptionOrNull()

            eventLoop.runAndComplete()

            val exception = assertIs<JsException>(awaitException)
            assertEquals("awaited from native", exception.message)
            assertEquals(emptyList(), unhandledRejections)
        }

    @Test
    fun reportsRejectionHandledWhenRejectedPromiseGetsLateHandler() =
        runTestWithEventLoop { eventLoop ->
            val rejectionEvents = mutableListOf<String>()
            setNativeUnhandledRejectionHandler { reason ->
                rejectionEvents += "unhandledrejection:${unhandledRejectionReasonMessage(reason)}"
            }
            setNativeRejectionHandledHandler { reason ->
                rejectionEvents += "rejectionhandled:${unhandledRejectionReasonMessage(reason)}"
            }
            context.evaluateScript(
                """
                globalThis.__lateHandledPromise = Promise.reject(new Error("late handled"));
                """.trimIndent(),
            )

            eventLoop.run()

            assertEquals(
                listOf("unhandledrejection:late handled"),
                rejectionEvents,
            )

            context.evaluateScript(
                """
                globalThis.__lateHandledPromise.catch(() => {});
                """.trimIndent(),
            )

            eventLoop.runAndComplete()

            assertEquals(
                listOf(
                    "unhandledrejection:late handled",
                    "rejectionhandled:late handled",
                ),
                rejectionEvents,
            )
        }

    @Test
    fun reportsUnhandledRejectionFromNativePromiseBeforeEventLoopCompletion() =
        runTestWithEventLoop { eventLoop ->
            val unhandledRejections = mutableListOf<JsException>()
            setNativeUnhandledRejectionHandler { reason ->
                unhandledRejections += JsException(checkNotNull(reason))
            }
            val exception = RuntimeException("native promise failed")

            JsPromise(context) { _, _ ->
                throw exception
            }

            eventLoop.runAndComplete()

            assertEquals(1, unhandledRejections.size)
            val unhandledRejection = unhandledRejections.single()
            assertEquals("Error", unhandledRejection.name)
            assertEquals("native promise failed", unhandledRejection.message)
            assertSame(exception, unhandledRejection.cause)
        }

    @Test
    fun clearsTimeoutByReturnedId() =
        runTestWithEventLoop { eventLoop ->
            context.evaluateScript(
                """
                var timeoutCallCount = 0;
                const cancelledTimeoutId = setTimeout(() => {
                    timeoutCallCount += 1;
                }, 50);
                if (typeof cancelledTimeoutId !== "number") {
                    throw new Error("setTimeout must return a number");
                }
                clearTimeout(cancelledTimeoutId);
                setTimeout(() => {
                    timeoutCallCount += 2;
                }, 50);
                """.trimIndent(),
            )
            eventLoop.run()
            assertEquals(JsNumber(context, 2), context.evaluateScript("timeoutCallCount"))
        }

    @Test
    fun clearsTimeoutsAndIntervalsWithEitherClearFunction() =
        runTestWithEventLoop { eventLoop ->
            context.evaluateScript(
                """
                var timerCallOrder = [];
                const cancelledIntervalId = setInterval(() => {
                    timerCallOrder.push("interval");
                }, 50);
                clearTimeout(cancelledIntervalId);
                const cancelledTimeoutId = setTimeout(() => {
                    timerCallOrder.push("timeout");
                }, 50);
                clearInterval(cancelledTimeoutId);
                setTimeout(() => {
                    timerCallOrder.push("kept");
                }, 50);
                """.trimIndent(),
            )
            eventLoop.run()
            assertEquals(JsString(context, "kept"), context.evaluateScript("timerCallOrder.join(',')"))
        }

    @Test
    fun callsNativeAsyncFunction() =
        runTestWithEventLoop { eventLoop ->
            context.globalThis["f"] =
                JsFunction(context) {
                    JsPromise {
                        JsNumber(context, 5)
                    }
                }
            val a = context.evaluateScript("var a = [1]; a;")
            context.evaluateScript("f().then((result) => { a.push(result); });")
            assertIs<JsArray>(a)
            assertEquals(1, a.size)
            assertEquals(JsNumber(context, 1), a.getValue(0))
            eventLoop.run()
            assertEquals(2, a.size)
            assertEquals(JsNumber(context, 5), a.getValue(1))
        }

    @Test
    fun runsPromiseAllThenChainBeforeEventLoopCompletion() =
        runTestWithEventLoop { eventLoop ->
            val callArgs = arrayListOf<Int>()
            var isPromiseAllCompleted = false
            var isEventLoopCompleted = false
            eventLoop.onCompletion = { isCancelled, exception ->
                assertFalse(isCancelled)
                assertNull(exception)
                assertEquals(listOf(1, 2, 3), callArgs)
                assertTrue(isPromiseAllCompleted)
                isEventLoopCompleted = true
            }
            context.globalThis["f"] =
                JsFunction(context) { args ->
                    callArgs.add(assertIs<JsNumber>(args.single()).toNumber().toInt())
                    JsUndefined()
                }
            context.globalThis["complete"] =
                JsFunction(context) {
                    isPromiseAllCompleted = true
                    JsUndefined()
                }
            context.evaluateScript(
                """
                Promise.all([f(1), f(2), f(3)])
                    .then(() => {})
                    .then(() => { globalThis.complete() });
                """.trimIndent(),
            )
            eventLoop.runAndComplete()
            assertTrue(isEventLoopCompleted)
        }

    @Test
    fun drainsImmediateCallbacksWhileNativePromiseIsPending() = assertQueuedCallbacksWhilePromiseIsPending("setImmediate")

    @Test
    fun drainsNextTickCallbacksWhileNativePromiseIsPending() = assertQueuedCallbacksWhilePromiseIsPending("process.nextTick")

    private fun assertQueuedCallbacksWhilePromiseIsPending(scheduler: String) =
        runAsyncRuntimeTest {
            val eventLoop = JsEventLoop(coroutineContext).apply { attachTo(context) }
            try {
                repeat(2) {
                    jsScoped(context) {
                        val start = CompletableDeferred<Unit>()
                        val result =
                            JsPromise {
                                start.await()
                                eval(
                                    """
                                    globalThis.queuedCallbackOrder = [];
                                    new Promise(resolve => {
                                        let scheduling = true;
                                        clearImmediate(setImmediate(() => queuedCallbackOrder.push('cancelled')));
                                        $scheduler(() => {
                                            if (scheduling) throw new Error('queue drained inside registration');
                                            queuedCallbackOrder.push('first');
                                            Promise.resolve().then(() => {
                                                queuedCallbackOrder.push('microtask');
                                                $scheduler(() => {
                                                    queuedCallbackOrder.push('second');
                                                    resolve(42);
                                                });
                                            });
                                        });
                                        scheduling = false;
                                    });
                                    """.trimIndent(),
                                ).await()
                            }
                        val running = async(start = CoroutineStart.UNDISPATCHED) { eventLoop.run() }
                        try {
                            // The loop is already waiting for the native Promise producer.
                            start.complete(Unit)
                            withTimeout(5_000) { running.await() }
                            assertEquals(42, withTimeout(5_000) { result.await().int })
                            assertEquals("first,microtask,second", eval("queuedCallbackOrder.join(',')").string)
                        } finally {
                            running.cancelAndJoin()
                        }
                    }
                }
            } finally {
                eventLoop.cancel()
                withTimeout(5_000) { eventLoop.run() }
            }
        }

    @Test
    fun runsNextTickCallbacksBeforeImmediateCallbacks() =
        runTestWithEventLoop { eventLoop ->
            context.evaluateScript(
                """
                globalThis.order = [];
                setImmediate(() => order.push("immediate"));
                process.nextTick(() => {
                    order.push("tick1");
                    process.nextTick(() => order.push("tick2"));
                });
                """.trimIndent(),
            )

            eventLoop.runAndComplete()

            assertEquals(
                JsString(context, "tick1,tick2,immediate"),
                context.evaluateScript("order.join(',')"),
            )
        }

    @Test
    fun runsPromiseMicrotasksQueuedByNextTickBeforeImmediateCallbacks() =
        runTestWithEventLoop { eventLoop ->
            context.evaluateScript(
                """
                globalThis.order = [];
                setImmediate(() => order.push("immediate"));
                process.nextTick(() => {
                    order.push("tick");
                    Promise.resolve().then(() => order.push("promise-after-tick"));
                });
                """.trimIndent(),
            )

            eventLoop.runAndComplete()

            assertEquals(
                JsString(context, "tick,promise-after-tick,immediate"),
                context.evaluateScript("order.join(',')"),
            )
        }

    @Test
    fun runsPromiseMicrotasksBetweenImmediateCallbacks() =
        runTestWithEventLoop { eventLoop ->
            context.evaluateScript(
                """
                globalThis.order = [];
                setImmediate(() => {
                    order.push("immediate1");
                    process.nextTick(() => order.push("tick-after-immediate1"));
                    Promise.resolve().then(() => order.push("promise-after-immediate1"));
                    setImmediate(() => order.push("immediate3"));
                });
                setImmediate(() => order.push("immediate2"));
                """.trimIndent(),
            )

            eventLoop.runAndComplete()

            assertEquals(
                JsString(context, "immediate1,tick-after-immediate1,promise-after-immediate1,immediate2,immediate3"),
                context.evaluateScript("order.join(',')"),
            )
        }

    @Test
    fun runsNextTickAndPromiseMicrotasksBeforeCallbacksQueuedByTimeoutCallback() =
        runTestWithEventLoop { eventLoop ->
            context.evaluateScript(
                """
                globalThis.order = [];
                setTimeout(() => {
                    order.push("timeout");
                    process.nextTick(() => order.push("tick-after-timeout"));
                    Promise.resolve().then(() => order.push("promise-after-timeout"));
                    setImmediate(() => order.push("immediate-after-timeout"));
                    setTimeout(() => order.push("timeout-after-timeout"), 0);
                }, 0);
                """.trimIndent(),
            )

            eventLoop.runAndComplete()

            assertEquals(
                JsString(context, "timeout,tick-after-timeout,promise-after-timeout,immediate-after-timeout,timeout-after-timeout"),
                context.evaluateScript("order.join(',')"),
            )
        }

    @Test
    fun runsCallbacksQueuedByPromiseMicrotasksAfterTickCallback() =
        runTestWithEventLoop { eventLoop ->
            context.evaluateScript(
                """
                globalThis.order = [];
                process.nextTick(() => {
                    order.push("tick");
                    Promise.resolve().then(() => {
                        order.push("promise");
                        setImmediate(() => order.push("immediate"));
                    });
                });
                """.trimIndent(),
            )

            eventLoop.runAndComplete()

            assertEquals(
                JsString(context, "tick,promise,immediate"),
                context.evaluateScript("order.join(',')"),
            )
        }

    @Test
    fun callsNativeFunctionWithoutArgumentsAsynchronously() =
        runTestWithEventLoop { eventLoop ->
            var callCount = 0
            val value =
                JsFunction(context) {
                    callCount++
                    assertEquals(emptyList(), it)
                    JsNumber(context, 3)
                }
            context.globalThis["f"] = value

            val result = context.evaluateScript("(async () => await f())()")
            eventLoop.run()

            assertEquals(1, callCount)
            assertEquals(JsNumber(context, 3), result.awaitEscaped())
            assertEquals(value, context.createValueAlias(value))
        }

    @Test
    fun callsNativeFunctionAsynchronously() =
        runTestWithEventLoop { eventLoop ->
            var callCount = 0
            context.globalThis["f"] =
                JsFunction(context) {
                    callCount++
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

            val result = context.evaluateScript("(async () => await f(1, null, undefined, 2))()")
            eventLoop.run()

            assertEquals(1, callCount)
            assertEquals(JsNumber(context, 5), result.awaitEscaped())
        }

    @Test
    fun callsNativeFunctionWithGivenThisAsynchronously() =
        runTestWithEventLoop { eventLoop ->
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

            val result = context.evaluateScript("(async () => await obj.f(1, 2, a, b))()")
            eventLoop.run()

            assertEquals(1, callCount)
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
            assertEquals(JsNumber(context, 5), result.awaitEscaped())
        }

    @Test
    fun nativeFunctionCanReadMethodReceiverAfterNativeWrapperIsClosedAsynchronously() =
        runTestWithEventLoop {
            val result =
                jsScoped(context) {
                    val obj = eval("globalThis.ZenMoney = {}; globalThis.ZenMoney") as JsObject
                    obj["callback"] =
                        JsFunction {
                            (thiz as JsObject)["data"]
                        }
                    eval(
                        """
                        (async () => {
                            ZenMoney.data = 42;
                            return await ZenMoney.callback();
                        })()
                        """.trimIndent(),
                    ).escape()
                }
            assertEquals(JsNumber(context, 42), result.awaitEscaped())
        }

    @Test
    fun callsNativeFunctionReturningArrayOfObjectsAsynchronously() =
        runTestWithEventLoop { eventLoop ->
            var callCount = 0
            val array =
                JsArray(
                    context,
                    ('a'..'z').map { context.evaluateScript("({$it: '$it'})") },
                )
            context.globalThis["f"] =
                JsFunction(context) {
                    callCount++
                    array
                }

            val result = context.evaluateScript("(async () => await f())()")
            eventLoop.run()
            val arrayResult = result.awaitEscaped()

            assertEquals(1, callCount)
            assertIs<JsArray>(arrayResult)
            assertEquals(26, arrayResult.size)
            assertEquals(
                ('a'..'z').map {
                    mapOf(it.toString() to it.toString())
                },
                arrayResult.toPlainList(),
            )
        }

    @Test
    fun callsNativeFunctionAsConstructorAsynchronously() =
        runTestWithEventLoop { eventLoop ->
            var callCount = 0
            var thiz: JsValue? = null
            context.globalThis["f"] =
                JsFunction(context) {
                    callCount++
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

            val result =
                context.evaluateScript(
                    """
                    (async () => {
                        const result = new f(1, null, undefined, 2);
                        if (result instanceof Promise) await result;
                    })()
                    """.trimIndent(),
                )
            eventLoop.run()

            assertEquals(1, callCount)
            assertIs<JsObject>(thiz)
            assertNotEquals(context.globalThis, thiz)
            assertEquals(context.UNDEFINED, result.awaitEscaped())
        }

    @Test
    fun throwsJsExceptionWithNativeExceptionCauseAsynchronously() =
        runTestWithEventLoop { eventLoop ->
            val exception = RuntimeException("my error message")
            val f =
                JsFunction(context) {
                    throw exception
                }
            context.globalThis["f"] = f

            var result = context.evaluateScript("(async () => await f(1, 2))()")
            var e = assertIs<JsException>(runCatching { result.awaitEscaped() }.exceptionOrNull())
            assertEquals("Error", e.name)
            assertEquals("my error message", e.message)
            assertEquals(exception, e.cause)
            assertEquals(emptyMap(), e.data)

            val asyncF = context.evaluateScript("(async (...args) => await f(...args))") as JsFunction
            result = asyncF.call(listOf(JsNumber(context, 1), JsNumber(context, 2)))
            e = assertIs<JsException>(runCatching { result.awaitEscaped() }.exceptionOrNull())
            assertEquals("Error", e.name)
            assertEquals("my error message", e.message)
            assertEquals(exception, e.cause)
            assertEquals(emptyMap(), e.data)
        }

    @Test
    fun throwsJsExceptionWithNativeExceptionCauseWithEmptyMessageAsynchronously() =
        runTestWithEventLoop {
            val exception = NullPointerException()
            context.globalThis["f"] =
                JsFunction(context) {
                    throw exception
                }

            val result = context.evaluateScript("(async () => await f(1, 2))()")
            val e = assertIs<JsException>(runCatching { result.awaitEscaped() }.exceptionOrNull())

            assertEquals("Error", e.name)
            assertEquals(exception, e.cause)
            assertEquals(emptyMap(), e.data)
        }

    @Test
    fun catchesNativeExceptionAsynchronously() =
        runTestWithEventLoop {
            val exception = RuntimeException("my error message")
            context.globalThis["f"] =
                JsFunction(context) {
                    throw exception
                }

            val error =
                context.evaluateScript(
                    """
                    (async () => {
                        try {
                            await f(1, 2);
                        } catch (e) {
                            return e;
                        }
                    })()
                    """.trimIndent(),
                )
            val e = JsException(error.awaitEscaped())

            assertEquals("Error", e.name)
            assertEquals("my error message", e.message)
            assertEquals(exception, e.cause)
            assertEquals(emptyMap(), e.data)
        }

    @Test
    fun rejectsLazyPromiseBeforeAccessingEventLoop() {
        jsScoped(context) {
            assertFailsWith<IllegalArgumentException> {
                JsPromise(start = CoroutineStart.LAZY) { error("Unexpected producer") }
            }
        }
    }

    @Test
    fun promiseOwnsItsValuesUntilLaunchedChildrenFinish() =
        runTestWithEventLoop {
            jsScoped(context) {
                val promise =
                    JsPromise {
                        val result = JsObject()
                        launch { result["answer"] = JsNumber(42) }
                        result
                    }
                val result = promise.await() as JsObject
                assertEquals(42, result["answer"].int)
            }
        }

    @Test
    fun failingChildRejectsOnlyItsOwnPromise() =
        runTestWithEventLoop {
            jsScoped(context) {
                val promise =
                    JsPromise {
                        launch { error("child failed") }
                        JsNumber(1)
                    }
                val other = JsPromise { JsNumber(42) }
                assertEquals("child failed", assertFailsWith<JsException> { promise.await() }.message)
                assertEquals(42, other.await().int)
            }
        }

    @Test
    fun cancellingPromiseScopeRejectsOnlyItsOwnPromise() =
        runTestWithEventLoop {
            jsScoped(context) {
                val promise =
                    JsPromise {
                        cancel("local cancellation")
                        JsNumber(1)
                    }
                val other = JsPromise { JsNumber(42) }
                val failure = assertFailsWith<JsException> { withTimeout(5_000) { promise.await() } }
                assertEquals("local cancellation", failure.message)
                assertEquals(42, other.await().int)
            }
        }

    @Test
    fun rejectsPromiseWhenNativeExecutorThrows() =
        runTestWithEventLoop {
            val exception = RuntimeException("executor failed")
            val result =
                JsPromise(context) { _, _ ->
                    throw exception
                }

            val e = assertIs<JsException>(runCatching { result.awaitEscaped() }.exceptionOrNull())
            assertEquals("Error", e.name)
            assertEquals("executor failed", e.message)
            assertEquals(exception, e.cause)
        }

    @Test
    fun objectReturnedFromNativeFunctionIsNotClosedAsynchronously() =
        runTestWithEventLoop { eventLoop ->
            var callCount = 0
            val a = JsObject(context)
            val b = JsObject(context)
            a["b"] = b
            context.globalThis["f"] =
                JsFunction(context) {
                    callCount++
                    a
                }

            val result = context.evaluateScript("(async () => await f())()")
            eventLoop.run()

            assertEquals(1, callCount)
            assertEquals(a, result.awaitEscaped())
            a["c"] = JsNumber(context, 1)
            a["d"] = JsNumber(context, 2)
        }

    @Test
    fun returnsJsErrorObjectAndConvertsItToJsExceptionAsynchronously() =
        runTestWithEventLoop {
            val exception = RuntimeException("my error message")
            context.globalThis["f"] =
                JsFunction(context) {
                    JsObject(exception)
                }

            val error = context.evaluateScript("(async () => await f(1, 2))()")
            val errorValue = error.awaitEscaped()
            assertIs<JsObject>(errorValue)
            context.globalThis["error"] = errorValue
            assertEquals(JsBoolean(context, true), context.evaluateScript("error instanceof Error"))
            val e = JsException(errorValue)
            assertEquals("Error", e.name)
            assertEquals("my error message", e.message)
            assertEquals(exception, e.cause)
            assertEquals(emptyMap(), e.data)
        }

    @Test
    fun callsFunctionAsConstructor() {
        val errorFunction = context.evaluateScript("Error")
        assertIs<JsFunction>(errorFunction)
        val error = errorFunction.callAsConstructor(listOf(JsString(context, "my message")))
        assertIs<JsObject>(error)
        context.globalThis["error"] = error
        assertEquals(JsBoolean(context, true), context.evaluateScript("error instanceof Error"))
        assertEquals(JsString(context, "my message"), context.evaluateScript("error.message"))
    }

    @Test
    fun doesNotThrowOnRepeatingValueClose() {
        val a = JsObject(context)
        assertFalse(a.isScoped)
        assertFalse(a.isClosed)
        a.close()
        assertTrue(a.isClosed)
        a.close()
    }

    @Test
    fun scopeClosesOwnedObjects() {
        lateinit var a: JsObject
        jsScoped(context) {
            a = JsObject()
            assertFalse(a.isClosed)
            assertTrue(a.isScoped)
        }
        assertTrue(a.isClosed)
        assertFails { a.getValue("a") }
    }

    @Test
    fun scopeDoesNotCloseEscapedObject() {
        lateinit var a: JsObject
        jsScoped(context) {
            a = JsObject().escape()
            assertFalse(a.isClosed)
            assertFalse(a.isScoped)
        }
        assertFalse(a.isClosed)
        a.getValue("a")
    }

    @Test
    fun scopedOperationsBorrowOuterValuesAndOwnTheirResults() {
        jsScoped(context) {
            val sourceScope = this
            val value = JsObject()
            val array = JsArray(listOf(value))
            val obj = JsObject().apply { this["value"] = value }
            val function = eval("(function (value) { return value; })") as JsFunction
            val results =
                jsScoped(context) {
                    listOf(JsValueAlias(value), array[0], obj["value"], function(value)).also { results ->
                        results.forEach {
                            assertTrue(it in this)
                            assertFalse(it in sourceScope)
                            assertEquals(value, it)
                        }
                        listOf(value, array, obj, function).forEach { assertTrue(it in sourceScope) }
                    }
                }
            results.forEach { assertTrue(it.isClosed) }
            listOf(value, array, obj, function).forEach { assertFalse(it.isClosed) }
        }
    }

    @Test
    fun scopedOperationsRejectAnotherContextBeforeExecutingJavascript() {
        val sourceContext = context
        createContext().use { otherContext ->
            jsScoped(sourceContext) {
                eval("globalThis.scopedOperationCalls = 0")
                val function = eval("(function () { scopedOperationCalls++; return {}; })") as JsFunction
                val obj = eval("({ get value() { scopedOperationCalls++; return {}; } })") as JsObject
                val array =
                    eval("Object.defineProperty([], '0', { get() { scopedOperationCalls++; return {}; } })") as JsArray
                jsScoped(otherContext) {
                    assertFailsWith<IllegalArgumentException> { obj["value"] }
                    assertFailsWith<IllegalArgumentException> { array[0] }
                    assertFailsWith<IllegalArgumentException> { function(thiz = sourceContext.globalThis) }
                    assertFailsWith<IllegalArgumentException> { function(emptyList(), thiz = sourceContext.globalThis) }
                    assertFailsWith<IllegalArgumentException> { function.invokeAsConstructor() }
                    assertFailsWith<IllegalArgumentException> { function.invokeAsConstructor(emptyList()) }
                    assertFailsWith<IllegalArgumentException> { JsValueAlias(obj) }
                }
                assertEquals(0, eval("scopedOperationCalls").int)
                listOf(function, obj, array).forEach {
                    assertFalse(it.isClosed)
                    assertTrue(it in this)
                }
            }
        }
    }

    @Test
    fun awaitRejectsAnotherContextBeforeAccessingEventLoop() =
        runTest {
            val sourceContext = context
            createContext().use { otherContext ->
                jsScoped(sourceContext) {
                    val value = JsObject()
                    jsScoped(otherContext) {
                        assertFailsWith<IllegalArgumentException> { value.await() }
                    }
                    assertFalse(value.isClosed)
                    assertTrue(value in this)
                }
            }
        }

    @Test
    fun promiseAndFunctionPreserveReturnedValuesOwnership() =
        runTestWithEventLoop {
            jsScoped(context) {
                val borrowed = JsObject()
                val function = JsFunction { borrowed }
                assertEquals(borrowed, function().await())

                val promise = JsPromise { borrowed }
                val result = promise.await()
                assertEquals(borrowed, result)
                assertTrue(result in this)
                assertTrue(borrowed in this)
                assertFalse(borrowed.isClosed)

                JsObject().escape().use { escaped ->
                    assertEquals(escaped, JsPromise { escaped }.await())
                    assertFalse(escaped.isClosed)
                    assertFalse(escaped.isScoped)
                }
            }
        }

    @Test
    fun callsOnCompletionListenerWhenEventLoopHasRunAndCompleted() =
        runTestWithEventLoop { eventLoop ->
            var isCancelled: Boolean? = null
            var e: Throwable? = null
            eventLoop.onCompletion = { cancelled, exception ->
                isCancelled = cancelled
                e = exception
            }
            eventLoop.runAndComplete()
            assertEquals(false, isCancelled)
            assertNull(e)
        }

    @Test
    fun callsOnCompletionListenerWhenEventLoopIsCancelled() =
        runTestWithEventLoop { eventLoop ->
            var isCancelled: Boolean? = null
            var e: Throwable? = null
            eventLoop.onCompletion = { cancelled, exception ->
                isCancelled = cancelled
                e = exception
            }
            eventLoop.cancel()
            eventLoop.run()
            assertEquals(true, isCancelled)
            assertNull(e)
        }

    @Test
    fun requiresDispatcher() {
        assertFailsWith<IllegalArgumentException> {
            JsEventLoop(EmptyCoroutineContext)
        }
        assertFailsWith<IllegalArgumentException> {
            JsEventLoop(Dispatchers.Unconfined)
        }
    }

    @Test
    fun runCompletesNormallyWhenEventLoopIsCancelledWithoutCause() =
        runTest {
            val eventLoop = JsEventLoop(coroutineContext)
            eventLoop.cancel()

            eventLoop.run()
        }

    @Test
    fun runThrowsEventLoopCancellationCause() =
        runTest {
            val eventLoop = JsEventLoop(coroutineContext)
            val exception = RuntimeException("cancelled because of an error")
            var completionException: Throwable? = null
            eventLoop.onCompletion = { _, cause ->
                completionException = cause
            }

            eventLoop.cancel(exception)

            assertSame(exception, assertFailsWith<RuntimeException> { eventLoop.run() })
            assertSame(exception, completionException)
        }

    @Test
    fun runThrowsExplicitCancellationException() =
        runTest {
            val eventLoop = JsEventLoop(coroutineContext)
            val exception = CancellationException("explicit cancellation cause")
            var completionException: Throwable? = null
            eventLoop.onCompletion = { _, cause ->
                completionException = cause
            }

            eventLoop.cancel(exception)

            assertSame(exception, assertFailsWith<CancellationException> { eventLoop.run() })
            assertSame(exception, completionException)
        }

    @Test
    fun runningRunThrowsEventLoopCancellationCause() =
        runTest {
            val eventLoop = JsEventLoop(coroutineContext)
            eventLoop.launch {
                awaitCancellation()
            }
            val result =
                async(start = CoroutineStart.UNDISPATCHED) {
                    runCatching {
                        eventLoop.run()
                    }
                }
            val exception = RuntimeException("cancelled while running")

            eventLoop.cancel(exception)

            assertSame(exception, result.await().exceptionOrNull())
        }

    @Test
    fun concurrentRunCallsThrowTheSameEventLoopCancellationCause() =
        runTest {
            val eventLoop = JsEventLoop(coroutineContext)
            eventLoop.launch {
                awaitCancellation()
            }
            val firstResult =
                async(start = CoroutineStart.UNDISPATCHED) {
                    runCatching {
                        eventLoop.run()
                    }
                }
            val secondResult =
                async(start = CoroutineStart.UNDISPATCHED) {
                    runCatching {
                        eventLoop.runAndComplete()
                    }
                }
            val exception = RuntimeException("cancelled while concurrently running")

            eventLoop.cancel(exception)

            assertSame(exception, firstResult.await().exceptionOrNull())
            assertSame(exception, secondResult.await().exceptionOrNull())
        }

    @Test
    fun serializesConcurrentRunAndCompleteCalls() =
        runTest {
            val eventLoop = JsEventLoop(coroutineContext)
            val childCanComplete = CompletableDeferred<Unit>()
            eventLoop.launch {
                childCanComplete.await()
            }
            val runCall =
                async(start = CoroutineStart.UNDISPATCHED) {
                    eventLoop.run()
                }
            val runAndCompleteCall =
                async(start = CoroutineStart.UNDISPATCHED) {
                    eventLoop.runAndComplete()
                }

            childCanComplete.complete(Unit)

            runCall.await()
            runAndCompleteCall.await()
        }

    @Test
    fun rejectsRunFromEventLoopCoroutine() =
        runTest {
            val eventLoop = JsEventLoop(coroutineContext)
            val result =
                eventLoop.async {
                    runCatching {
                        eventLoop.run()
                    }
                }

            assertIs<IllegalStateException>(result.await().exceptionOrNull())
            eventLoop.cancel()
            eventLoop.run()
        }

    @Test
    fun runAndCompleteThrowsEventLoopCancellationCause() =
        runTest {
            val eventLoop = JsEventLoop(coroutineContext)
            val exception = RuntimeException("cancelled because of an error")
            eventLoop.cancel(exception)

            assertSame(exception, assertFailsWith<RuntimeException> { eventLoop.runAndComplete() })
        }

    @Test
    fun callsOnCompletionListenerWhenEventLoopIsCancelledBecauseOfException() =
        runTest {
            val eventLoop = JsEventLoop(coroutineContext)
            var isCancelled: Boolean? = null
            var e: Throwable? = null
            eventLoop.onCompletion = { cancelled, exception ->
                isCancelled = cancelled
                e = exception
            }
            var exception: Throwable? = null
            val siblingJob =
                eventLoop.launch {
                    awaitCancellation()
                }
            assertTrue(siblingJob.isActive)
            val job =
                eventLoop.launch {
                    exception = RuntimeException()
                    throw exception
                }
            job.join()
            assertSame(exception, assertFailsWith<RuntimeException> { eventLoop.run() })
            assertEquals(true, isCancelled)
            assertEquals(exception, e)
            assertTrue(job.isCancelled)
            assertTrue(siblingJob.isCancelled)
        }

    @Test
    fun completedEventLoopRemainsAttached() =
        runAsyncRuntimeTest {
            val eventLoop =
                JsEventLoop(coroutineContext).apply {
                    attachTo(context)
                }

            eventLoop.runAndComplete()

            assertSame(eventLoop, context.eventLoop)

            val nextEventLoop =
                JsEventLoop(coroutineContext)
            assertFailsWith<IllegalArgumentException> {
                nextEventLoop.attachTo(context)
            }
            nextEventLoop.cancel()
            nextEventLoop.run()
        }

    @Test
    fun attachesContextWhileEventLoopIsClosing() =
        runTest {
            val eventLoop = JsEventLoop(coroutineContext)
            eventLoop.launch {
                awaitCancellation()
            }
            val runCall =
                async(start = CoroutineStart.UNDISPATCHED) {
                    eventLoop.run()
                }

            eventLoop.cancel()
            eventLoop.attachTo(context)
            runCall.await()

            assertSame(eventLoop, context.eventLoop)
        }

    @Test
    fun attachesContextWhileEventLoopIsRunning() =
        runAsyncRuntimeTest {
            val attachedContext = createContext()
            try {
                val eventLoop =
                    JsEventLoop(coroutineContext).apply {
                        attachTo(context)
                    }
                val childStarted = CompletableDeferred<Unit>()
                val childCanComplete = CompletableDeferred<Unit>()
                eventLoop.launch {
                    childStarted.complete(Unit)
                    childCanComplete.await()
                }
                val runCall =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        eventLoop.run()
                    }
                childStarted.await()

                eventLoop.attachTo(attachedContext)

                assertSame(eventLoop, attachedContext.eventLoop)
                childCanComplete.complete(Unit)
                runCall.await()
                eventLoop.runAndComplete()
            } finally {
                attachedContext.close()
            }
        }

    @Test
    fun attachingClosedContextReportsItsIdOrOriginalFailure() =
        runTest {
            val eventLoop = JsEventLoop(coroutineContext)
            context.close()
            val closed = assertFailsWith<JsContextClosedException> { eventLoop.attachTo(context) }
            assertEquals(context.id, closed.contextId)

            val original = IllegalArgumentException("Context failed")
            val other = createContext()
            other.core.closeWithCause(original)
            assertSame(original, assertFails { eventLoop.attachTo(other) })
            eventLoop.runAndComplete()
        }

    @Test
    fun attachesContextToClosedEventLoop() =
        runTest {
            val eventLoop = JsEventLoop(coroutineContext)
            eventLoop.runAndComplete()

            eventLoop.attachTo(context)

            assertSame(eventLoop, context.eventLoop)
        }

    @Test
    fun evalBlockScopedCreatesValidBindings() {
        jsScoped(context) {
            val a = JsObject()
            val obj =
                JsObject().apply {
                    this["a"] = a
                }
            assertEquals(JsString("undefined"), eval("typeof obj"))
            val result =
                evalBlockScoped(
                    "obj['a']",
                    "obj" to obj,
                )
            assertEquals(a, result)
            assertEquals(JsString("undefined"), eval("typeof obj"))
        }
    }

    @Test
    fun doesNotCloseSingletonValuesUntilContextIsClosed() {
        listOf(
            context.NULL,
            context.UNDEFINED,
            context.globalThis,
        ).forEach {
            if (it.isSingleton()) {
                it.close()
                assertFalse(it.isClosed)
            }
        }
    }

    @Test
    fun setsNativeObjectAsTag() {
        jsScoped(context) {
            val a1 = JsObject()
            val a2 = JsValueAlias(a1)
            assertNull(a1.getTag("nativeObject"))
            assertNull(a2.getTag("nativeObject"))
            val nativeObject = Any()
            a1.setTag("nativeObject", nativeObject)
            assertEquals(nativeObject, a1.getTag("nativeObject"))
            assertEquals(nativeObject, a2.getTag("nativeObject"))
            a2.removeTag("nativeObject")
            assertNull(a1.getTag("nativeObject"))
            assertNull(a2.getTag("nativeObject"))
        }
    }

    @Test
    fun keepsNativeFunctionCallbackAfterNativeWrapperIsClosedWhileJsRetainsFunction() =
        runTestWithEventLoop { eventLoop ->
            var callCount = 0
            val f =
                JsFunction(context) {
                    callCount++
                    JsNumber(context, 7)
                }
            context.globalThis["f"] = f
            f.close()

            val result = context.evaluateScript("f()")
            eventLoop.run()

            assertEquals(1, callCount)
            assertEquals(JsNumber(context, 7), result.awaitEscaped(checkType = false))
        }
}
