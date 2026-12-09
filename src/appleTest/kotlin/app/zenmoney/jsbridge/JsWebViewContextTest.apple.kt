package app.zenmoney.jsbridge

import app.zenmoney.jsbridge.webview.AppleJsWebView
import app.zenmoney.jsbridge.webview.JsWebView
import app.zenmoney.jsbridge.webview.JsWebViewCreation
import app.zenmoney.jsbridge.webview.JsWebViewMessage
import app.zenmoney.jsbridge.webview.assertNativeWebViewEvaluationEvents
import app.zenmoney.jsbridge.webview.createJsWebView
import app.zenmoney.jsbridge.webview.createTestWebViewRequest
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.withContext
import platform.CoreGraphics.CGRectMake
import platform.Foundation.NSThread
import platform.Foundation.NSURL
import platform.WebKit.WKNavigation
import platform.WebKit.WKNavigationDelegateProtocol
import platform.WebKit.WKWebView
import platform.WebKit.WKWebViewConfiguration
import platform.darwin.NSObject
import platform.darwin.dispatch_async
import platform.darwin.dispatch_queue_create
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

class JsWebViewContextTest : JsWebViewContextBaseTest() {
    @Test
    fun reportsRuntimeInstallationAndEvaluationEvents() {
        assertNativeWebViewEvaluationEvents(createJsWebView(JsWebViewCreation(1)))
    }

    override fun createContext(): JsContext = JsWebViewContext()

    override fun runBrowserTimerTest(block: suspend TestScope.() -> Unit) {
        val request = createTestWebViewRequest<Unit>("browser timer test with active main run loop")
        val queue = dispatch_queue_create("app.zenmoney.jsbridge.browser.timers.test", null)
        dispatch_async(queue) {
            request.complete(runCatching { super.runBrowserTimerTest(block) })
        }
        request.await()
    }

    override fun runAsyncRuntimeTest(block: suspend CoroutineScope.() -> Unit) {
        // WebKit callbacks need an active main run loop and real time. Advancing runTest's
        // virtual checkpoint timeout while callbacks are in transit can keep run() retrying.
        runBrowserTimerTest { withContext(Dispatchers.Default.limitedParallelism(1), block) }
    }

    override val expectedUnhandledRejectionCallbackEvents: List<String> =
        listOf(
            "globalThis.onunhandledrejection:callback probe",
            "globalThis.addEventListener:callback probe",
        )
    override val expectPromiseOverride: Boolean = false

    @Test
    @OptIn(ExperimentalForeignApi::class)
    fun executesOnPageWithStrictCsp() {
        val webView = WKWebView(CGRectMake(0.0, 0.0, 0.0, 0.0), WKWebViewConfiguration())
        val binding = JsWebViewBinding(webView)
        val loaded = createTestWebViewRequest<Unit>("CSP test page load")
        val delegate =
            object : NSObject(), WKNavigationDelegateProtocol {
                override fun webView(
                    webView: WKWebView,
                    didFinishNavigation: WKNavigation?,
                ) {
                    loaded.complete(Result.success(Unit))
                }
            }
        webView.navigationDelegate = delegate
        try {
            webView.loadHTMLString(
                """<meta http-equiv="Content-Security-Policy" content="script-src 'none'"><body>CSP test</body>""",
                NSURL(string = "https://example.test"),
            )
            loaded.await()
            // Keep the weakly held navigation delegate alive throughout loading.
            assertSame(delegate, webView.navigationDelegate)
            JsWebViewContext(acquireWebView = { binding }, releaseWebView = {}).use { context ->
                assertWebViewWorksWithStrictCsp(context)
                runBrowserTimerTest { assertWebViewAsyncWorksWithStrictCsp(context) }
            }
        } finally {
            webView.navigationDelegate = null
        }
    }

    @Test
    @OptIn(ExperimentalForeignApi::class)
    fun staleCommandDoesNotMutateAReplacementContext() {
        val webView = WKWebView(CGRectMake(0.0, 0.0, 0.0, 0.0), WKWebViewConfiguration())
        val binding = JsWebViewBinding(webView)
        lateinit var oldAdapter: JsWebView
        JsWebViewContext(createAdapter = { creation ->
            creation.attachOnWebViewThread({ binding }, {}, ::AppleJsWebView).also { oldAdapter = it }
        }).use { first ->
            first.evaluateScript("1").close()
        }
        JsWebViewContext(acquireWebView = { binding }, releaseWebView = {}).use { replacement ->
            replacement.evaluateScript("globalThis.sessionValue = 'replacement'").close()
            oldAdapter.evaluateJavaScript(
                JsWebViewMessage.WrapScript("globalThis.sessionValue = 'stale'").toScript(),
            )
            replacement.evaluateScript("sessionValue").use { value ->
                assertEquals("replacement", value.toString())
            }
        }
    }

    @Test
    @OptIn(ExperimentalForeignApi::class)
    fun lazilyAcquiresAndReleasesTheSameBindingOnMain() {
        var acquisitions = 0
        var releases = 0
        lateinit var acquired: JsWebViewBinding<WKWebView>

        fun context() =
            JsWebViewContext(
                acquireWebView = {
                    assertTrue(NSThread.isMainThread())
                    acquisitions++
                    JsWebViewBinding(WKWebView(CGRectMake(0.0, 0.0, 0.0, 0.0), WKWebViewConfiguration())).also { acquired = it }
                },
                releaseWebView = {
                    assertTrue(NSThread.isMainThread())
                    assertSame(acquired, it)
                    releases++
                },
            )

        context().close()
        assertEquals(0, acquisitions)
        assertEquals(0, releases)
        context().use { context ->
            repeat(2) { context.evaluateScript("42").close() }
            context.closeAsync()
        }
        assertEquals(1, acquisitions)
        assertEquals(1, releases)
    }

    @Test
    fun executesFromBackgroundThread() {
        val request = createTestWebViewRequest<Double>("background test")
        val queue = dispatch_queue_create("app.zenmoney.jsbridge.test", null)
        dispatch_async(queue) {
            request.complete(
                runCatching {
                    JsWebViewContext().use { context ->
                        val result = context.evaluateScript("40 + 2")

                        assertIs<JsNumber>(result).toNumber().toDouble()
                    }
                },
            )
        }

        assertEquals(42.0, request.await())
    }
}
