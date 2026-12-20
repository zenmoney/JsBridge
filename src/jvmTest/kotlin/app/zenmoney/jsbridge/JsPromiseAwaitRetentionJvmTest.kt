package app.zenmoney.jsbridge

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import java.lang.ref.WeakReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class JsPromiseAwaitRetentionJvmTest {
    @Test
    fun pendingThenableKeepsOnlyTheCurrentStepAlive() =
        runTest {
            JsEngineContext().use { context ->
                val loop = JsEventLoop(coroutineContext).apply { attachTo(context) }
                try {
                    jsScoped(context) {
                        eval("globalThis.chain = n => ({ then(resolve) { if (n > 0) resolve(chain(n - 1)); } })")

                        suspend fun referencesWhilePending(depth: Int): Int {
                            val source = eval("chain($depth)")
                            val waiter = launch(start = CoroutineStart.UNDISPATCHED) { source.await() }
                            try {
                                assertTrue(waiter.isActive)
                                return context.v8Runtime.referenceCount
                            } finally {
                                waiter.cancelAndJoin()
                                source.close()
                            }
                        }
                        val single = referencesWhilePending(0)
                        // The caller still owns the original thenable when the last one is pending.
                        assertTrue(referencesWhilePending(100) <= single + 1)
                    }
                    loop.runAndComplete()
                } finally {
                    loop.cancel()
                }
            }
        }

    @Test
    fun repeatedAwaitsReleaseNativeRegistrationHandlesWithinTheCallingScope() =
        runTest {
            JsEngineContext().use { context ->
                val loop = JsEventLoop(coroutineContext).apply { attachTo(context) }
                try {
                    jsScoped(context) {
                        val resolved = eval("Promise.resolve(42)")
                        val pending = eval("new Promise(() => {})")
                        val baseline = context.v8Runtime.referenceCount
                        repeat(100) {
                            assertEquals(42, resolved.await().int)
                            launch(start = CoroutineStart.UNDISPATCHED) { pending.await() }.cancelAndJoin()
                        }
                        assertEquals(baseline, context.v8Runtime.referenceCount)
                    }
                    loop.runAndComplete()
                } finally {
                    loop.cancel()
                }
            }
        }

    @Test
    fun retainedReactionsReleaseTheirWaiters() =
        runTest {
            JsEngineContext().use { context ->
                val loop = JsEventLoop(coroutineContext).apply { attachTo(context) }
                try {
                    val scopes = mutableListOf<WeakReference<JsScope>>()
                    val pending = context.evaluateScript("new Promise(resolve => globalThis.finishLater = resolve)")
                    val waiter =
                        launch(start = CoroutineStart.UNDISPATCHED) {
                            jsScoped(context) {
                                scopes += WeakReference(this)
                                pending.await()
                            }
                        }
                    waiter.cancelAndJoin()

                    context.evaluateScript("globalThis.reactions = []").close()

                    suspend fun awaitThenable(body: String) =
                        jsScoped(context) {
                            scopes += WeakReference(this)
                            eval("({ then(resolve, reject) { reactions.push(resolve, reject); $body } })").await().int
                        }

                    assertEquals(42, awaitThenable("resolve(42)"))
                    val rejection =
                        assertFailsWith<JsException> {
                            awaitThenable("reject({get message() { resolve(0); return 'rejected'; }})")
                        }
                    assertEquals("rejected", rejection.message)
                    assertFailsWith<JsException> { awaitThenable("throw new Error('registration failed')") }

                    yield()
                    assertReleased(scopes)
                    context.evaluateScript("finishLater(0); reactions.forEach(callback => callback(0))").close()
                    loop.runAndComplete()
                } finally {
                    loop.cancel()
                }
            }
        }

    private fun assertReleased(scopes: List<WeakReference<JsScope>>) {
        repeat(40) {
            System.gc()
            if (scopes.all { it.get() == null }) return
            Thread.sleep(25)
        }
        assertTrue(scopes.all { it.get() == null }, "JavaScript still holds an awaiter's closed scope")
    }
}
