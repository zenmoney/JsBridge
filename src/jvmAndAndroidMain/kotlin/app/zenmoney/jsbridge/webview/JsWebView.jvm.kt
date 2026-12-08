package app.zenmoney.jsbridge.webview

import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

internal actual fun createJsWebView(contextId: Int): JsWebView =
    throw UnsupportedOperationException("JsWebViewContext is not available on JVM")

internal actual class JsWebViewRequestSignal {
    private val semaphore = Semaphore(0)

    actual fun signal() = semaphore.release()

    actual fun await(timeoutMillis: Long) {
        semaphore.tryAcquire(timeoutMillis, TimeUnit.MILLISECONDS)
    }
}
