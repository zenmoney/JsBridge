package app.zenmoney.jsbridge

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

abstract class JsV8ContextCloseTest {
    protected abstract fun isRuntimeClosed(context: JsEngineContext): Boolean

    @Test
    fun closingInsideUndispatchedPromiseWaitsForConstructorReturn() =
        runTest {
            JsEngineContext().use { engine ->
                val loop = JsEventLoop(coroutineContext).apply { attachTo(engine) }
                try {
                    var notified = false
                    var closedInside = false
                    var releasedInside = false
                    engine.invokeOnClose { notified = true }
                    val failure =
                        assertFailsWith<JsContextClosedException> {
                            jsScoped(engine) {
                                JsPromise(CoroutineStart.UNDISPATCHED) {
                                    val result = JsNumber(42)
                                    engine.close()
                                    closedInside = notified && _context == null && result.core.scope == null && engine.eventLoop == null
                                    releasedInside = isRuntimeClosed(engine)
                                    result
                                }
                            }
                        }
                    assertEquals(engine.id, failure.contextId)
                    assertTrue(closedInside)
                    assertFalse(releasedInside)
                    assertTrue(isRuntimeClosed(engine))
                    withTimeout(1_000) { loop.runAndComplete() }
                } finally {
                    loop.cancel()
                }
            }
        }

    @Test
    fun closeAsyncFailureInsideCallbackDoesNotInterruptOtherContexts() =
        runTest {
            val loop = JsEventLoop(UnconfinedTestDispatcher(testScheduler))
            try {
                JsEngineContext().use { engine ->
                    JsEngineContext().use { other ->
                        loop.attachTo(engine)
                        loop.attachTo(other)
                        val failure = IllegalArgumentException("Close handler failed")
                        engine.invokeOnClose { throw failure }
                        var reported: Throwable? = null
                        var pending = false
                        engine.globalThis["closeContext"] =
                            JsFunction(engine) {
                                val result = JsObject()
                                val cleanup = engine.closeAsync()
                                pending = !cleanup.isCompleted && !isRuntimeClosed(engine)
                                cleanup.invokeOnCompletion { reported = it }
                                result
                            }
                        engine.evaluateScript("setImmediate(closeContext)").close()
                        other.evaluateScript("globalThis.result = 0; setImmediate(() => { result = 42; })").close()

                        withTimeout(1_000) { loop.runAndComplete() }

                        assertTrue(pending)
                        assertTrue(isRuntimeClosed(engine))
                        assertSame(failure, reported)
                        assertEquals(42, other.evaluateScript("result").use { it.int })
                    }
                }
            } finally {
                loop.cancel()
            }
        }

    @Test
    fun closeAsyncInNestedCallbackWaitsForOutermostCall() {
        JsEngineContext().use { engine ->
            lateinit var closed: Job
            var nestedFailure: Throwable? = null
            var pendingAfterNestedCall = false
            engine.globalThis["closeContext"] =
                JsFunction(engine) {
                    closed = engine.closeAsync()
                    engine.UNDEFINED
                }
            engine.globalThis["outer"] =
                JsFunction(engine) {
                    nestedFailure = runCatching { eval("closeContext()") }.exceptionOrNull()
                    pendingAfterNestedCall = engine.isClosed && !closed.isCompleted && !isRuntimeClosed(engine)
                    engine.UNDEFINED
                }

            assertFailsWith<JsContextClosedException> { engine.evaluateScript("outer()") }
            assertIs<JsContextClosedException>(nestedFailure)
            assertTrue(pendingAfterNestedCall)
            assertTrue(closed.isCompleted)
            assertFalse(closed.isCancelled)
            assertTrue(isRuntimeClosed(engine))
        }
    }

    @Test
    fun closingInPropertyGetterDoesNotReturnAClosedSingleton() {
        JsEngineContext().use { engine ->
            jsScoped(engine) {
                engine.globalThis["closeContext"] =
                    JsFunction {
                        engine.close()
                        engine.UNDEFINED
                    }
                val obj = eval("({ get value() { closeContext(); } })") as JsObject
                assertFailsWith<JsContextClosedException> { obj["value"] }
                assertTrue(isRuntimeClosed(engine))
            }
        }
    }
}
