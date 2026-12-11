package app.zenmoney.jsbridge

import app.zenmoney.jsbridge.webview.JsWebView
import app.zenmoney.jsbridge.webview.testJsWebViewContext
import app.zenmoney.jsbridge.webview.withEngineBackedWebView
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class JsWebViewPromiseTest {
    @Test
    fun callableThenableRemainsAFunction() =
        runPromiseTest {
            val value = eval("Object.assign(() => 0, { then(resolve) { resolve(42); } })")
            assertIs<JsFunction>(value)
            assertEquals(0, value().int)
            assertEquals(42, value.await().int)
            assertIs<JsFunction>(eval("new Proxy(() => 0, { getPrototypeOf() { throw new Error('private prototype'); } })"))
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
}
