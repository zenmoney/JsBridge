package app.zenmoney.jsbridge.webview

import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

internal actual val jsWebViewPauseMonitor: JsWebViewPauseMonitor? = null

internal actual fun createJsWebView(creation: JsWebViewCreation): JsWebView =
    creation.create { throw UnsupportedOperationException("JsWebViewContext is not available on JVM") }

internal actual fun runOnWebViewThreadBlocking(block: () -> JsWebView): JsWebView = block()

internal actual class JsWebViewRequestSignal {
    private val semaphore = Semaphore(0)

    actual fun signal() = semaphore.release()

    actual fun await(timeoutMillis: Long) {
        semaphore.tryAcquire(timeoutMillis, TimeUnit.MILLISECONDS)
    }
}
