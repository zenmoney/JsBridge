package app.zenmoney.jsbridge.webview

import co.touchlab.stately.concurrency.Lock
import co.touchlab.stately.concurrency.withLock

/** Allows a replacement adapter to finish pending cleanup before reusing the same native WebView. */
internal class JsWebViewDeferredCleanup<T : Any> {
    private class Cleanup(
        val action: () -> Unit,
    )

    private val lock = Lock()
    private val pending = mutableMapOf<T, Cleanup>()

    fun enqueue(
        webView: T,
        action: () -> Unit,
    ): () -> Unit {
        val cleanup = Cleanup(action)
        lock.withLock {
            check(webView !in pending) { "WebView cleanup is already pending" }
            pending[webView] = cleanup
        }
        return {
            val claimed =
                lock.withLock {
                    if (pending[webView] === cleanup) pending.remove(webView) else null
                }
            claimed?.action?.invoke()
        }
    }

    /** Must run on the native WebView thread, as must the action returned by [enqueue]. */
    fun finish(webView: T) {
        lock.withLock { pending.remove(webView) }?.action?.invoke()
    }
}
