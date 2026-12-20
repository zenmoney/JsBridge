package app.zenmoney.jsbridge

import app.zenmoney.jsbridge.webview.testJsWebViewContext
import app.zenmoney.jsbridge.webview.withEngineBackedWebView
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class JsWebViewCallbackDisposalTest {
    @Test
    fun closingTheContextReleasesReplacementCallbacksInASurvivingWebView() =
        runTest {
            withEngineBackedWebView { backing, webView ->
                val context = testJsWebViewContext { webView }
                val loop = JsEventLoop(coroutineContext)
                try {
                    context.evaluateScript("0").close()
                    backing.evaluateScript(jsCaptureTimerMaps).close()
                    loop.attachTo(context)
                    backing
                        .evaluateScript(
                            """
                            globalThis.Map = __originalMap;
                            globalThis.queues = [];
                            const callback = () => {};
                            setInterval(callback, 100);
                            const push = Array.prototype.push;
                            Array.prototype.push = function(item) {
                                if (item && item.callback === callback) push.call(queues, this);
                                return push.apply(this, arguments);
                            };
                            try {
                                setImmediate(callback);
                                process.nextTick(callback);
                            } finally {
                                Array.prototype.push = push;
                            }
                            """.trimIndent(),
                        ).close()
                    testScheduler.runCurrent()
                    val counts = "[__timerMaps[0].size, ...queues.map(queue => queue.length)].join(',')"
                    assertEquals("1,1,1", backing.evaluateScript(counts).use { it.string })

                    // The interval registration has already been accepted. Rejecting pending
                    // native calls alone cannot release it or either of the JavaScript queues.
                    context.close()
                    assertEquals("0,0,0", backing.evaluateScript(counts).use { it.string })
                } finally {
                    context.close()
                    loop.cancel()
                    loop.run()
                }
            }
        }

    @Test
    fun disposingHandledCallbackDoesNotKeepSchedulingRejectionNotifications() =
        assertDisposalStopsScheduling("__pendingCall({}).catch(error => { __rejection = error.message; })", pending = true)

    @Test
    fun disposingUnhandledCallbackDoesNotKeepSchedulingRejectionNotifications() =
        assertDisposalStopsScheduling("__pendingCall({})", pending = true)

    @Test
    fun callingDisposedCallbackDoesNotScheduleRejectionNotifications() =
        assertDisposalStopsScheduling("try { __pendingCall({}); } catch (error) { __rejection = error.message; }", pending = false)

    private fun assertDisposalStopsScheduling(
        script: String,
        pending: Boolean,
    ) = runTest {
        withEngineBackedWebView { backing, webView ->
            val context = testJsWebViewContext { webView }
            val eventLoop = JsEventLoop(coroutineContext)
            var nativeCalls = 0
            try {
                context.evaluateScript("0").close()
                // The runtime has captured Map already. Capture only the timer scheduler's map during attachment.
                backing.evaluateScript(jsCaptureTimerMaps).close()
                eventLoop.attachTo(context)
                backing.evaluateScript(jsBoundTimerScheduling).close()
                assertEquals(1, backing.evaluateScript("__timerMaps.length").use { it.int })
                context.globalThis["__pendingCall"] =
                    JsFunction(context) {
                        nativeCalls++
                        context.UNDEFINED
                    }
                // Do not advance the Kotlin dispatcher: any native invocation stays pending until disposal.
                if (pending) backing.evaluateScript("$script; undefined").close()
                context.close()
                if (!pending) backing.evaluateScript(script).close()
                assertEquals(0, backing.evaluateScript("__timerMaps[0].size").use { it.int })
                val unhandled = pending && !script.contains("catch")
                assertEquals(if (unhandled) 2 else 0, backing.evaluateScript("__timerScheduleCount").use { it.int })
                if (!unhandled) {
                    assertEquals("JsContext is closed", backing.evaluateScript("__rejection").use { it.string })
                }
                assertEquals(
                    if (unhandled) "JsContext is closed" else "",
                    backing.evaluateScript("__unhandledReasons.join(';')").use { it.string },
                )
                assertEquals(0, nativeCalls)
            } finally {
                context.close()
                eventLoop.cancel()
                eventLoop.run()
            }
        }
    }
}

internal val jsCaptureTimerMaps =
    """
    globalThis.__originalMap = globalThis.Map;
    globalThis.__timerMaps = [];
    globalThis.Map = class extends Map {
        constructor(...args) { super(...args); __timerMaps.push(this); }
    };
    """.trimIndent()

internal val jsBoundTimerScheduling =
    """
    globalThis.Map = __originalMap;
    globalThis.__timerScheduleCount = 0;
    globalThis.__rejection = '';
    globalThis.__unhandledReasons = [];
    globalThis.onunhandledrejection = function (event) {
        __unhandledReasons.push(event.reason.message);
        event.preventDefault();
    };
    (() => {
        const schedule = globalThis.setTimeout;
        globalThis.setTimeout = function (...args) {
            // Bound a recursive microtask regression so it fails instead of hanging the suite.
            if (++__timerScheduleCount > 20) return -1;
            return schedule(...args);
        };
    })();
    """.trimIndent()
