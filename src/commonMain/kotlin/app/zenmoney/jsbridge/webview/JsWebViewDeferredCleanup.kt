package app.zenmoney.jsbridge.webview

import co.touchlab.stately.concurrency.Lock
import co.touchlab.stately.concurrency.withLock

/** Releases queued by close() and claimed exactly once on the native WebView thread. */
internal object JsWebViewDeferredCleanup {
    private val lock = Lock()
    private val pending = linkedSetOf<() -> Unit>()

    fun enqueue(action: () -> Unit): () -> Unit {
        lock.withLock { pending.add(action) }
        return {
            if (lock.withLock { pending.remove(action) }) action()
        }
    }

    fun finishPending() {
        // The owner chooses the next binding inside acquireWebView, so finish releases before calling it.
        while (true) {
            val action = lock.withLock { pending.firstOrNull()?.also { pending.remove(it) } } ?: return
            action()
        }
    }
}
