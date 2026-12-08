package app.zenmoney.jsbridge

import app.zenmoney.jsbridge.webview.JsWebView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class JsContextCloseCauseJvmTest {
    @Test
    fun concurrentSubscriptionAlwaysReceivesThePublishedCloseCause() {
        val executor = Executors.newFixedThreadPool(2)
        try {
            repeat(100) {
                JsWebViewContext(UninitializedWebView()).use { context ->
                    val failure = IllegalStateException("Context failed")
                    val start = CountDownLatch(1)
                    val calls = AtomicInteger()
                    val observed = AtomicReference<Throwable?>()
                    val registration =
                        executor.submit(
                            Runnable {
                                check(start.await(5, TimeUnit.SECONDS))
                                context.invokeOnClose {
                                    observed.set(it)
                                    calls.incrementAndGet()
                                }
                            },
                        )
                    val closing =
                        executor.submit(
                            Runnable {
                                check(start.await(5, TimeUnit.SECONDS))
                                context.core.closeWithCause(failure)
                            },
                        )
                    start.countDown()
                    registration.get(5, TimeUnit.SECONDS)
                    closing.get(5, TimeUnit.SECONDS)

                    assertEquals(1, calls.get())
                    assertSame(failure, observed.get())
                    assertTrue(context.isClosed)
                }
            }
        } finally {
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    private class UninitializedWebView : JsWebView {
        override var onMessage: (String) -> Unit = {}

        override fun evaluateJavaScript(script: String) = error("Unexpected WebView initialization")

        override fun close() = Unit
    }
}
