package app.zenmoney.jsbridge

import app.zenmoney.jsbridge.webview.TestJsWebView
import app.zenmoney.jsbridge.webview.testJsWebViewContext
import app.zenmoney.jsbridge.webview.withEngineBackedWebView
import kotlinx.coroutines.test.runTest
import java.lang.ref.WeakReference
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JsWebViewFactoryRetentionJvmTest {
    @Test
    fun replacementFunctionsDoNotRetainEarlierWebViewSessions() =
        runTest {
            withEngineBackedWebView { backing, view ->
                backing.evaluateScript("globalThis.sessions = []").close()
                repeat(10) {
                    val context = testJsWebViewContext { view }
                    val loop = JsEventLoop(coroutineContext)
                    try {
                        loop.attachTo(context)
                        backing.evaluateScript("sessions.push(new WeakRef($JS_RUNTIME_BRIDGE))").close()
                    } finally {
                        context.closeAsync().join()
                        loop.cancel()
                        loop.run()
                    }
                }
                repeat(3) { backing.v8Runtime.lowMemoryNotification() }
                // Only the most recently installed replacement functions remain on this page.
                assertTrue(backing.evaluateScript("sessions.slice(0, -1).every(ref => !ref.deref())").use { it.boolean })
            }
        }

    @Test
    fun initializationReleasesTheFactoryCapture() {
        val (context, capture) = createContextWithFactoryCapture()
        context.use {
            assertRetained(capture)
            context.evaluateScript("undefined").close()
            assertReleased(capture)
        }
    }

    @Test
    fun closingWithoutInitializationReleasesTheFactoryCapture() {
        val (context, capture) = createContextWithFactoryCapture()
        context.use {
            assertRetained(capture)
            context.close()
            assertReleased(capture)
        }
    }

    private fun createContextWithFactoryCapture(): Pair<JsWebViewContext, WeakReference<ByteArray>> {
        val captured = ByteArray(1024)
        val reference = WeakReference(captured)
        val context =
            testJsWebViewContext {
                check(captured[0] == 0.toByte())
                FactoryWebView()
            }
        return context to reference
    }

    private fun assertRetained(reference: WeakReference<*>) {
        assertNotNull(reference.get())
    }

    private fun assertReleased(reference: WeakReference<*>) {
        repeat(40) {
            System.gc()
            if (reference.get() == null) return
            Thread.sleep(25)
        }
        assertNull(reference.get(), "The context must release values captured only by its factory")
    }

    private class FactoryWebView : TestJsWebView() {
        override fun evaluateJavaScript(script: String) {
            requestIdRegex.find(script)?.let { match ->
                onMessage("""["r",${match.groupValues[1]},["u"]]""")
            }
        }
    }

    private companion object {
        val requestIdRegex = Regex(""",(\d+)\);$""")
    }
}
