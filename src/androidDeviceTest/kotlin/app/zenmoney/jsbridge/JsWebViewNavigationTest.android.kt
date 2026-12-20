package app.zenmoney.jsbridge

import android.content.Context
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import app.zenmoney.jsbridge.JsEventLoopPolicy.ExistingApiAction.OBSERVE
import app.zenmoney.jsbridge.JsEventLoopPolicy.MissingApiAction.SKIP
import app.zenmoney.jsbridge.webview.JS_WEB_VIEW_ANDROID_INTERFACE
import app.zenmoney.jsbridge.webview.JS_WEB_VIEW_BRIDGE
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JsWebViewNavigationTest {
    @Test
    fun externalOwnerClosesThePreviousDocumentAndKeepsPluginTimersWorking() =
        runBlocking {
            val webView = createWebView()
            val eventLoop = JsEventLoop(coroutineContext)
            val document = JsWebViewContext(acquireWebView = { JsWebViewBinding(webView) }, releaseWebView = {})
            try {
                JsEngineContext().use { plugin ->
                    val observe = JsEventLoopPolicy(OBSERVE, SKIP)
                    eventLoop.attachTo(document, JsEventLoopPolicies(observe, observe, observe))
                    eventLoop.attachTo(plugin)
                    document.evaluateScript("new Promise(() => {})").use { promise ->
                        val waiting =
                            async(start = CoroutineStart.UNDISPATCHED) {
                                assertFailsWith<JsContextClosedException> { promise.awaitEscaped() }
                            }
                        val running = async(start = CoroutineStart.UNDISPATCHED) { eventLoop.run() }
                        assertFalse(running.isCompleted)
                        loadPage(webView, 1)
                        assertFalse(document.isClosed)
                        document.closeAsync().join()
                        withTimeout(5_000) {
                            running.await()
                            waiting.await()
                        }
                        assertTrue(document.isClosed)
                        val timers = "globalThis.called = 0; for (let i = 1; i <= 5; i++) setTimeout(() => called++, i * 10)"
                        plugin.evaluateScript(timers).close()
                        withTimeout(5_000) { eventLoop.run() }
                        assertEquals(5, plugin.evaluateScript("called").use { it.int })
                    }
                }
            } finally {
                document.closeAsync().join()
                eventLoop.cancel()
                eventLoop.run()
                onMain { webView.destroy() }
            }
        }

    @Test
    fun missingBridgeAndNativeExecutionFailureRejectWithoutRpcTimeout() =
        runBlocking {
            for (missingBridge in listOf(false, true)) {
                val webView = createWebView()
                val binding = JsWebViewBinding(webView)
                try {
                    JsWebViewContext(acquireWebView = { binding }, releaseWebView = {}).use { context ->
                        context.evaluateScript("42").close()
                        val ready = CompletableDeferred<Unit>()
                        val script =
                            if (missingBridge) {
                                "delete $JS_WEB_VIEW_BRIDGE"
                            } else {
                                "$JS_WEB_VIEW_BRIDGE.dispatch = () => { throw new Error('native failure'); }"
                            }
                        onMain { webView.evaluateJavascript(script) { ready.complete(Unit) } }
                        withTimeout(2_000) { ready.await() }
                        val started = System.nanoTime()
                        val error = assertFailsWith<IllegalStateException> { context.evaluateScript("43") }
                        assertEquals(missingBridge, error is JsWebViewContextDetachedException)
                        assertTrue(System.nanoTime() - started < 2_000_000_000, "A native failure must not wait for the RPC timeout")
                        assertTrue(context.isClosed)
                    }
                } finally {
                    onMain { webView.destroy() }
                }
            }
        }

    @Test
    fun deletingStringBridgeGlobalsPreservesEvaluationAndCallbacks() =
        runBlocking {
            val webView = createWebView()
            val binding = JsWebViewBinding(webView)
            val eventLoop = JsEventLoop(coroutineContext)
            try {
                JsWebViewContext(acquireWebView = { binding }, releaseWebView = {}).use { context ->
                    eventLoop.attachTo(context)
                    jsScoped(context) {
                        context.globalThis["echo"] = JsFunction { it[0] }
                        eval("delete globalThis.__appZenmoneyJsBridge; delete globalThis.$JS_WEB_VIEW_ANDROID_INTERFACE")
                        withTimeout(2_000) { assertEquals(42, eval("echo(42)").await().int) }
                        context.globalThis["echoAfterCleanup"] = JsFunction { it[0] }
                        withTimeout(2_000) { assertEquals(43, eval("echoAfterCleanup(43)").await().int) }
                    }
                }
            } finally {
                eventLoop.cancel()
                withTimeout(2_000) { eventLoop.run() }
                onMain { webView.destroy() }
            }
        }

    @Test
    fun executesOnPageWithStrictCsp() =
        runBlocking {
            val webView = createWebView()
            val binding = JsWebViewBinding(webView)
            try {
                // Android needs the native interface registered before loading the document.
                JsWebViewContext(acquireWebView = { binding }, releaseWebView = {}).use { first ->
                    first.evaluateScript("0").close()
                    loadPage(webView, 0, "<meta http-equiv=\"Content-Security-Policy\" content=\"script-src 'none'\"><body>CSP test</body>")
                }
                JsWebViewContext(acquireWebView = { binding }, releaseWebView = {}).use { context ->
                    assertWebViewWorksWithStrictCsp(context)
                    assertWebViewAsyncWorksWithStrictCsp(context)
                }
            } finally {
                onMain { webView.destroy() }
            }
        }

    @Test
    fun reconnectsRepeatedlyWithoutRebindingOrReloadingTheNativeInterface() =
        runBlocking {
            lateinit var webView: CountingWebView
            onMain { webView = CountingWebView(ApplicationProvider.getApplicationContext<Context>()) }
            val binding = JsWebViewBinding(webView)
            val eventLoop = JsEventLoop(coroutineContext)
            var calls = 0
            try {
                repeat(5) { generation ->
                    val context = JsWebViewContext(acquireWebView = { binding }, releaseWebView = {})
                    try {
                        eventLoop.attachTo(context)
                        jsScoped(context) {
                            if (generation == 0) {
                                eval("globalThis.firstNativeBridge = $JS_WEB_VIEW_ANDROID_INTERFACE; globalThis.previousGeneration = -1")
                            }
                            assertTrue(eval("firstNativeBridge === $JS_WEB_VIEW_ANDROID_INTERFACE").boolean)
                            assertEquals(generation - 1, eval("previousGeneration").int)
                            assertEquals(context.id, eval("$JS_WEB_VIEW_BRIDGE.sessionId").int)
                            context.globalThis["nativeGeneration"] =
                                JsFunction {
                                    calls++
                                    JsNumber(generation)
                                }
                            withTimeout(5_000) {
                                assertEquals(generation, eval("nativeGeneration()").await().int)
                            }
                            eval("globalThis.previousGeneration = $generation")
                        }
                    } finally {
                        if (generation % 2 == 0) context.close() else context.closeAsync().join()
                    }
                    onMain {
                        assertEquals(1, webView.bridgeInstallations)
                        assertEquals(0, webView.bridgeRemovals)
                    }
                }
                assertEquals(5, calls)
            } finally {
                eventLoop.cancel()
                eventLoop.run()
                onMain { webView.destroy() }
            }
        }

    @Test
    fun initializesWebViewOnlyOnFirstUse() {
        val webView = createWebView()
        val binding = JsWebViewBinding(webView)
        var disposed = false
        try {
            JsWebViewContext(acquireWebView = { binding }, releaseWebView = { disposed = true }).use {
                onMain { assertFalse(webView.settings.javaScriptEnabled) }
            }
            assertFalse(disposed)
            onMain { assertFalse(webView.settings.javaScriptEnabled) }

            JsWebViewContext(acquireWebView = { binding }, releaseWebView = {}).use { context ->
                onMain { assertFalse(webView.settings.javaScriptEnabled) }
                assertEquals(context.id, context.evaluateScript("$JS_WEB_VIEW_BRIDGE.sessionId").use { it.int })
                onMain { assertTrue(webView.settings.javaScriptEnabled) }
            }
        } finally {
            onMain { webView.destroy() }
        }
    }

    @Test
    fun reconnectsAfterRepeatedNavigation() =
        runBlocking {
            val webView = createWebView()
            val binding = JsWebViewBinding(webView)
            var context = JsWebViewContext(acquireWebView = { binding }, releaseWebView = {})
            val eventLoop = JsEventLoop(coroutineContext)
            try {
                assertEquals(3, context.evaluateScript("1 + 2").use { it.int })
                repeat(3) { page ->
                    loadPage(webView, page)
                    context.closeAsync().join()
                    context = JsWebViewContext(acquireWebView = { binding }, releaseWebView = {})
                    eventLoop.attachTo(context)
                    assertEquals(page, context.evaluateScript("document.body.textContent * 1").use { it.int })
                    context.globalThis["nativeAnswer"] = JsFunction(context) { JsNumber(context, 42) }
                    context.evaluateScript("nativeAnswer()").use { promise ->
                        withTimeout(5_000) {
                            assertEquals(42, promise.awaitEscaped().use { it.int })
                        }
                    }
                }
            } finally {
                context.closeAsync().join()
                eventLoop.cancel()
                eventLoop.run()
                onMain { webView.destroy() }
            }
        }

    @Test
    fun ignoresPreviousSessionResponseWithReusedRequestId() {
        val webView = createWebView()
        val binding = JsWebViewBinding(webView)
        try {
            JsWebViewContext(acquireWebView = { binding }, releaseWebView = {}).use { context ->
                context.evaluateScript("globalThis.previousBridge = $JS_WEB_VIEW_BRIDGE; 1").close()
            }
            JsWebViewContext(acquireWebView = { binding }, releaseWebView = {}).use { context ->
                // Both contexts start at request 1. Deliver the old response before the real one.
                assertEquals(
                    42,
                    context.evaluateScript("previousBridge.dispatch(['w', '-1'], 1); 42").use { it.int },
                )
            }
        } finally {
            onMain { webView.destroy() }
        }
    }

    @Test
    fun ignoresPreviousSessionCallbackWithReusedCallbackId() =
        runBlocking {
            val webView = createWebView()
            val binding = JsWebViewBinding(webView)
            val eventLoop = JsEventLoop(coroutineContext)
            var oldCalls = 0
            var newCalls = 0
            try {
                JsWebViewContext(acquireWebView = { binding }, releaseWebView = {}).use { context ->
                    eventLoop.attachTo(context)
                    context.globalThis["previousCallback"] =
                        JsFunction(context) {
                            oldCalls++
                            context.UNDEFINED
                        }
                }
                JsWebViewContext(acquireWebView = { binding }, releaseWebView = {}).use { context ->
                    eventLoop.attachTo(context)
                    context.globalThis["currentCallback"] =
                        JsFunction(context) {
                            newCalls++
                            JsNumber(context, 42)
                        }
                    context
                        .evaluateScript(
                            """
                            (() => {
                                let message;
                                try { previousCallback(); } catch (error) { message = error.message; }
                                if (message !== 'JsContext is closed') throw new Error('Unexpected closed callback result');
                                return currentCallback();
                            })()
                            """.trimIndent(),
                        ).use { promise ->
                            withTimeout(5_000) {
                                assertEquals(42, promise.awaitEscaped().use { it.int })
                            }
                        }
                }
                assertEquals(0, oldCalls)
                assertEquals(1, newCalls)
            } finally {
                eventLoop.cancel()
                eventLoop.run()
                onMain { webView.destroy() }
            }
        }

    @Test
    fun rejectingConcurrentContextDoesNotDetachActiveSession() {
        val webView = createWebView()
        val binding = JsWebViewBinding(webView)
        try {
            JsWebViewContext(acquireWebView = { binding }, releaseWebView = {}).use { active ->
                assertEquals(1, active.evaluateScript("1").use { it.int })
                JsWebViewContext(acquireWebView = { binding }, releaseWebView = {}).use { other ->
                    assertFailsWith<IllegalStateException> { other.evaluateScript("2") }
                }
                assertEquals(3, active.evaluateScript("3").use { it.int })
            }
        } finally {
            onMain { webView.destroy() }
        }
    }

    @Test
    fun closesEachSessionOnceAndAllowsFinalDisposal() =
        runBlocking {
            val webView = createWebView()
            val binding = JsWebViewBinding(webView)
            var disposals = 0
            val keepWebView: (JsWebViewBinding<WebView>) -> Unit = { disposals++ }
            val first = JsWebViewContext(acquireWebView = { binding }, releaseWebView = keepWebView)
            try {
                first.evaluateScript("1").close()
                first.close()
                withTimeout(5_000) { first.closeAsync().join() }
                assertEquals(1, disposals)
                val second = JsWebViewContext(acquireWebView = { binding }, releaseWebView = keepWebView)
                second.use {
                    second.evaluateScript("2").close()
                    first.close()
                    assertEquals(3, second.evaluateScript("3").use { it.int })
                    assertEquals(1, disposals)
                }
                withTimeout(5_000) { second.closeAsync().join() }
                assertEquals(2, disposals)
            } finally {
                first.close()
                onMain { webView.destroy() }
            }
        }

    private fun createWebView(): WebView {
        lateinit var webView: WebView
        onMain { webView = WebView(ApplicationProvider.getApplicationContext<Context>()) }
        return webView
    }

    private suspend fun loadPage(
        webView: WebView,
        page: Int,
        html: String = "<html><body>$page</body></html>",
    ) {
        val loaded = CompletableDeferred<Unit>()
        onMain {
            webView.webViewClient =
                object : WebViewClient() {
                    override fun onPageFinished(
                        view: WebView,
                        url: String,
                    ) {
                        loaded.complete(Unit)
                    }
                }
            webView.loadDataWithBaseURL("https://jsbridge.test/$page", html, "text/html", "UTF-8", null)
        }
        withTimeout(10_000) { loaded.await() }
    }

    private fun onMain(block: () -> Unit) {
        InstrumentationRegistry.getInstrumentation().runOnMainSync(block)
    }

    private class CountingWebView(
        context: Context,
    ) : WebView(context) {
        var bridgeInstallations = 0
            private set
        var bridgeRemovals = 0
            private set

        override fun addJavascriptInterface(
            obj: Any,
            interfaceName: String,
        ) {
            if (interfaceName == JS_WEB_VIEW_ANDROID_INTERFACE) bridgeInstallations++
            super.addJavascriptInterface(obj, interfaceName)
        }

        override fun removeJavascriptInterface(interfaceName: String) {
            if (interfaceName == JS_WEB_VIEW_ANDROID_INTERFACE) bridgeRemovals++
            super.removeJavascriptInterface(interfaceName)
        }
    }
}
