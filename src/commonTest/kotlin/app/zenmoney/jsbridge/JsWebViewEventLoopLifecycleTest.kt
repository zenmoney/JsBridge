package app.zenmoney.jsbridge

import app.zenmoney.jsbridge.TimerProtocol.withTimerWebView
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JsWebViewEventLoopLifecycleTest {
    @Test
    fun aLostWebViewDuringTickDoesNotCancelOtherContextsOrTheirTimers() =
        assertOtherTimersSurvive { context, webView ->
            webView.detachOnNextRequest(context.id)
        }

    @Test
    fun rendererLossDuringTickDoesNotCancelOtherTimers() =
        assertOtherTimersSurvive { _, webView ->
            webView.onNextRequest = { webView.rendererTermination.notifyTerminated(IllegalArgumentException("Renderer failed")) }
        }

    @Test
    fun rendererLossDuringSuspendingPromiseEvaluationDoesNotCancelOtherTimers() =
        assertOtherTimersSurvive { context, webView ->
            jsScoped(context) {
                JsPromise {
                    yield()
                    webView.onNextRequest = { webView.rendererTermination.notifyTerminated(IllegalStateException("Renderer failed")) }
                    eval("42")
                }
            }
        }

    @Test
    fun closingAfterDetachmentBeforeTickResumesDoesNotCancelOtherTimers() =
        assertOtherTimersSurvive { context, webView ->
            webView.onNextRequest = { onFailure ->
                onFailure(JsWebViewContextDetachedException(context.id))
                context.closeAsync()
            }
        }

    @Test
    fun detachingDuringTickReleasesSuspendedProducerWithoutCancellingOtherTimers() =
        assertOtherTimersSurvive { context, webView ->
            jsScoped(context) {
                JsPromise {
                    webView.detachOnNextRequest(context.id)
                    awaitCancellation()
                }
            }
        }

    @Test
    fun detachingDuringPromiseEvalDoesNotCancelOtherTimers() =
        assertOtherTimersSurvive { context, webView ->
            jsScoped(context) {
                JsPromise {
                    webView.detachOnNextRequest(context.id)
                    eval("42")
                }
            }
        }

    @Test
    fun detachingAcrossCoroutineBoundaryDoesNotCancelOtherTimers() =
        assertOtherTimersSurvive { context, webView ->
            jsScoped(context) {
                JsPromise {
                    coroutineScope {
                        yield()
                        webView.detachOnNextRequest(context.id)
                        eval("42")
                    }
                }
            }
        }

    @Test
    fun detachingDuringPromiseResolutionDoesNotCancelOtherTimers() =
        assertOtherTimersSurvive { context, webView ->
            jsScoped(context) {
                JsPromise {
                    webView.detachOnNextRequest(context.id)
                    JsNumber(42)
                }
            }
        }

    @Test
    fun detachingDuringNativeCallbackDoesNotCancelOtherTimers() =
        assertOtherTimersSurvive { context, webView ->
            jsScoped(context) {
                context.globalThis["nativeCallback"] =
                    JsFunction {
                        webView.detachOnNextRequest(context.id)
                        eval("42")
                    }
                eval("nativeCallback()")
            }
        }

    @Test
    fun closingWebViewDuringTickDoesNotCancelOtherContextsOrTheirTimers() =
        assertOtherTimersSurvive { context, webView -> webView.onNextRequest = { context.closeAsync() } }

    @Test
    fun closingWebViewBeforeReturningASingletonDoesNotCancelOtherTimers() {
        for (returnNull in listOf(false, true)) {
            assertOtherTimersSurvive { context, _ ->
                jsScoped(context) {
                    context.globalThis["closeWebView"] =
                        JsFunction {
                            val result = if (returnNull) JsNull() else JsUndefined()
                            context.close()
                            result
                        }
                    eval("closeWebView()")
                }
            }
        }
    }

    @Test
    fun closingDuringEvalInSuspendingPromiseDoesNotCancelOtherTimers() =
        assertOtherTimersSurvive { context, webView ->
            jsScoped(context) {
                JsPromise {
                    webView.onNextRequest = { context.closeAsync() }
                    eval("42")
                }
            }
        }

    @Test
    fun closingBeforePromiseExecutorRunsSkipsTheProducer() =
        assertOtherTimersSurvive { context, _ ->
            jsScoped(context) {
                JsPromise { error("Queued producer started after close") }
                JsPromise(start = CoroutineStart.UNDISPATCHED) { error("Producer started before receiving its callbacks") }
            }
            context.closeAsync()
        }

    @Test
    fun closingTheOwnerCancelsNestedAsyncAndKeepsOtherContextsRunning() =
        runTest {
            withTimerWebView { owner, loop, _ ->
                JsEngineContext().use { other ->
                    loop.attachTo(other)
                    var started = false
                    var stopped = false
                    jsScoped(owner) {
                        JsPromise {
                            async {
                                started = true
                                try {
                                    awaitCancellation()
                                } finally {
                                    stopped = true
                                }
                            }.await()
                        }
                    }
                    testScheduler.runCurrent()
                    assertTrue(started)
                    owner.closeAsync().join()
                    withTimeout(1_000) {
                        jsScoped(other) { assertEquals(42, JsPromise { JsNumber(42) }.await().int) }
                        loop.runAndComplete()
                    }
                    assertTrue(stopped)
                }
            }
        }

    @Test
    fun closingWhilePromiseIsSuspendedReleasesItsEventLoopJob() =
        runTest {
            withTimerWebView { context, eventLoop, _ ->
                var started = false
                jsScoped(context) {
                    JsPromise {
                        started = true
                        awaitCancellation()
                    }
                }
                testScheduler.runCurrent()
                assertTrue(started)
                context.closeAsync()

                withTimeout(1_000) { eventLoop.runAndComplete() }
            }
        }

    private fun assertOtherTimersSurvive(interruptWebView: (JsWebViewContext, TimerProtocolWebView) -> Unit) =
        runTest {
            withTimerWebView { context, eventLoop, webView ->
                JsEngineContext().use { plugin ->
                    eventLoop.attachTo(plugin)
                    plugin.evaluateScript("globalThis.timerFinished = false; setTimeout(() => { timerFinished = true; }, 1)").close()
                    interruptWebView(context, webView)

                    withTimeout(1_000) { eventLoop.run() }

                    assertTrue(context.isClosed)
                    assertFalse(plugin.isClosed)
                    assertTrue(plugin.evaluateScript("timerFinished").use { it.boolean })
                    assertTrue(eventLoop.coroutineContext[Job]!!.isActive)
                }
            }
        }
}
