package app.zenmoney.jsbridge

import app.zenmoney.jsbridge.webview.JS_WEB_VIEW_ANDROID_INTERFACE
import app.zenmoney.jsbridge.webview.JsWebView
import app.zenmoney.jsbridge.webview.JsWebViewProtocolHandle
import app.zenmoney.jsbridge.webview.testJsWebViewContext
import app.zenmoney.jsbridge.webview.withEngineBackedWebView
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

class JsWebViewPromiseTest {
    @Test
    fun callablePromiseHandlersDoNotRequirePrototypeAccess() =
        runPromiseTest {
            eval(
                """
                globalThis.Promise = new Proxy(Promise, {
                    construct(target, [executor]) {
                        globalThis.Promise = target;
                        const handler = { getPrototypeOf() { throw new Error("private prototype"); } };
                        return new target((resolve, reject) => executor(new Proxy(resolve, handler), reject));
                    }
                });
                """.trimIndent(),
            )
            assertEquals(42, JsPromise { JsNumber(42) }.await().int)
        }

    @Test
    fun callableThenableRemainsAFunction() =
        runPromiseTest {
            val value = eval("Object.assign(() => 0, { then(resolve) { resolve(42); } })")
            assertIs<JsFunction>(value)
            assertEquals(0, value().int)
            assertEquals(42, value.await().int)
            assertIs<JsFunction>(eval("new Proxy(() => 0, { getPrototypeOf() { throw new Error('private prototype'); } })"))
        }

    @Test
    fun callableThenableIsReadBackAsAFunction() = assertPromiseRoundTrip<JsFunction>("() => promise")

    @Test
    fun dateThenableIsReadBackAsADate() = assertPromiseRoundTrip<JsDate>("new Date()")

    private inline fun <reified T : JsObject> assertPromiseRoundTrip(expression: String) =
        runPromiseTest {
            eval(
                """
                globalThis.Promise = new Proxy(Promise, {
                    construct(target, [executor]) {
                        globalThis.Promise = target;
                        const promise = new target(executor);
                        const result = $expression;
                        result.then = promise.then.bind(promise);
                        return result;
                    }
                });
                """.trimIndent(),
            )
            jsScoped(context) {
                val promise = JsPromise { JsNumber(42) }
                context.globalThis["savedPromise"] = promise
                assertEquals(42, promise.await().int)
            }
            val saved = assertIs<T>(context.globalThis["savedPromise"])
            assertEquals(42, saved.await().int)
        }

    @Test
    fun repeatedExecutorCallsKeepTheFirstPairOfCallbacks() =
        runPromiseTest {
            eval(
                """
                globalThis.Promise = new Proxy(Promise, {
                    construct(target, [executor]) {
                        globalThis.Promise = target;
                        return new target((resolve, reject) => {
                            executor(resolve, reject);
                            executor(() => {}, () => {});
                        });
                    }
                });
                """.trimIndent(),
            )
            assertEquals(42, JsPromise { JsNumber(42) }.await().int)
        }

    @Test
    fun invalidPromiseResultFailsCreationWithoutQueuingTheExecutor() =
        runPromiseTest {
            eval(
                """
                globalThis.Promise = new Proxy(Promise, {
                    construct(target, [executor]) {
                        globalThis.Promise = target;
                        executor(() => {}, () => {});
                        return {};
                    }
                });
                """.trimIndent(),
            )
            var called = false
            val failure = assertFailsWith<JsException> { JsPromise { _, _ -> called = true } }
            assertEquals("TypeError", failure.name)
            assertEquals(42, JsPromise { JsNumber(42) }.await().int)
            assertFalse(called)
        }

    @Test
    fun deferredExecutorFailsCreationWithoutCancellingTheLoop() =
        runPromiseTest {
            eval(
                """
                globalThis.Promise = new Proxy(Promise, {
                    construct(target, [executor]) {
                        globalThis.Promise = target;
                        return new target((resolve, reject) => {
                            target.resolve().then(() => executor(resolve, reject));
                        });
                    }
                });
                """.trimIndent(),
            )
            val failure = assertFailsWith<JsException> { JsPromise { error("Unexpected producer") } }
            assertEquals("TypeError", failure.name)
            assertEquals(42, JsPromise { JsNumber(42) }.await().int)
        }

    @Test
    fun invalidPromiseReplyFailsCreationWithoutStartingTheExecutorOrCancellingTheLoop() =
        runPromiseTest { view ->
            val forward = view.onMessage
            view.onMessage = { message ->
                if (message.startsWith("""["p",""")) {
                    forward(message.substringBeforeLast(""",["h",""") + ",42]")
                } else {
                    forward(message)
                }
            }
            var called = false
            assertFailsWith<IllegalStateException> { JsPromise { _, _ -> called = true } }
            view.onMessage = forward
            assertEquals(42, JsPromise { JsNumber(42) }.await().int)
            assertFalse(called)
        }

    @Test
    fun invalidResolveRejectsThePromiseWithoutLeavingItsProducerPending() =
        runPromiseTest { view ->
            val forward = view.onMessage
            view.onMessage = { message ->
                if (message.startsWith("""["p",""")) {
                    // Keep the resolve handle but report its type as object instead of function.
                    val encoded = message.substringAfter("""["h",""").substringBefore(']')
                    val handle = JsWebViewProtocolHandle.decode(encoded.toLong()).handle
                    forward(message.replaceFirst(encoded, handle.toString()))
                } else {
                    forward(message)
                }
            }
            var started = false
            val promise =
                JsPromise(start = CoroutineStart.UNDISPATCHED) {
                    started = true
                    JsNumber(1)
                }
            assertFailsWith<JsException> { promise.await() }
            assertFalse(started)
            view.onMessage = forward
            assertEquals(42, JsPromise { JsNumber(42) }.await().int)
        }

    private fun runPromiseTest(block: suspend JsScope.(JsWebView) -> Unit) =
        runTest {
            withEngineBackedWebView { _, view ->
                val loop = JsEventLoop(coroutineContext)
                testJsWebViewContext { view }.use { context ->
                    try {
                        loop.attachTo(context)
                        withTimeout(1_000) {
                            jsScoped(context) { block(view) }
                            loop.runAndComplete()
                        }
                    } finally {
                        loop.cancel()
                    }
                }
            }
        }

    @Test
    fun failedPromiseReplyDoesNotQueueAnExecutorAndAllowsRetry() =
        runTest {
            withEngineBackedWebView { backing, view ->
                // Fail the first combined reply but let the bridge report the error and process a retry.
                jsScoped(backing) {
                    eval(
                        """
                        (() => {
                            const channel = globalThis.$JS_WEB_VIEW_ANDROID_INTERFACE;
                            const forward = channel.postMessage.bind(channel);
                            let fail = true;
                            channel.postMessage = function (message, ...args) {
                                if (fail && JSON.parse(message)[0] === "p") {
                                    fail = false;
                                    throw new Error("promise reply failed");
                                }
                                return forward(message, ...args);
                            };
                        })();
                        """.trimIndent(),
                    )
                }
                val loop = JsEventLoop(coroutineContext)
                testJsWebViewContext { view }.use { context ->
                    try {
                        loop.attachTo(context)
                        jsScoped(context) {
                            val failure = assertFailsWith<JsException> { JsPromise { error("Unexpected producer") } }
                            assertEquals("promise reply failed", failure.message)
                            assertFalse(context.isClosed)
                            val retry = JsPromise { JsNumber(42) }
                            assertEquals(42, withTimeout(1_000) { retry.await().int })
                        }
                        withTimeout(1_000) { loop.runAndComplete() }
                    } finally {
                        loop.cancel()
                    }
                }
            }
        }

    @Test
    fun rendererLossBeforeCallbackDeliverySkipsTheProducerForEverySupportedStartMode() {
        for (start in CoroutineStart.entries - CoroutineStart.LAZY) {
            var started = false
            runPromiseTest { view ->
                JsPromise(start = start) {
                    started = true
                    awaitCancellation()
                }
                view.rendererTermination.notifyTerminated(IllegalArgumentException("Renderer failed"))
            }
            assertFalse(started, "Start mode: $start")
        }
    }

    @Test
    fun rendererLossDuringExposedFunctionStopsItsProducerAndDeliversCloseToPlugin() =
        runTest {
            withEngineBackedWebView { _, view ->
                JsEngineContext().use { plugin ->
                    val loop = JsEventLoop(coroutineContext)
                    testJsWebViewContext { view }.use { page ->
                        try {
                            loop.attachTo(plugin)
                            loop.attachTo(page)
                            val failure = IllegalStateException("Renderer terminated")
                            var started = false
                            var stopped = false
                            var closeCause: Throwable? = null
                            plugin.evaluateScript("globalThis.events = []").close()
                            page.invokeOnClose { cause ->
                                closeCause = cause
                                loop.launch { plugin.evaluateScript("events.push('close')").close() }
                            }
                            val promise =
                                jsScoped(page) {
                                    page.globalThis["exposed"] =
                                        JsFunction {
                                            JsPromise {
                                                started = true
                                                try {
                                                    awaitCancellation()
                                                } finally {
                                                    stopped = true
                                                }
                                            }
                                        }
                                    eval("exposed()").escape()
                                }
                            testScheduler.runCurrent()
                            assertTrue(started)
                            val waiter = async(start = CoroutineStart.UNDISPATCHED) { runCatching { promise.awaitEscaped() } }

                            withContext(Dispatchers.Default) { view.rendererTermination.notifyTerminated(failure) }
                            withTimeout(1_000) { loop.run() }

                            assertTrue(page.isClosed)
                            assertSame(failure, closeCause)
                            assertTrue(stopped)
                            assertTrue(loop.isActive)
                            assertEquals("close", plugin.evaluateScript("events.join(',')").use { it.string })
                            val error = assertIs<IllegalStateException>(waiter.await().exceptionOrNull())
                            // JVM stack-trace recovery may copy the exception with the original as its cause.
                            assertSame(failure, generateSequence<Throwable>(error) { it.cause }.last())
                            withTimeout(1_000) { loop.runAndComplete() }
                        } finally {
                            loop.cancel()
                        }
                    }
                }
            }
        }
}
