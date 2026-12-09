package app.zenmoney.jsbridge

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.DisposableHandle

/** A native WebView and the termination signal shared by all document contexts that use it. */
class JsWebViewBinding<out V : Any>(
    val webView: V,
    val rendererTermination: JsWebViewRendererTerminationSignal = JsWebViewRendererTerminationSignal(),
)

/** The WebView owner's native termination callback reports the first renderer failure here. */
class JsWebViewRendererTerminationSignal {
    private val termination = CompletableDeferred<Throwable>()

    val isTerminated: Boolean get() = termination.isCompleted

    /** The first reported failure, or null while the renderer is available. */
    val terminationCause: Throwable?
        get() = if (isTerminated) termination.getCompleted() else null

    /** Wakes pending bridge requests. Returns true only for the first notification. */
    fun notifyTerminated(cause: Throwable): Boolean = termination.complete(cause)

    internal fun invokeOnTermination(handler: (Throwable) -> Unit): DisposableHandle =
        termination.invokeOnCompletion { handler(termination.getCompleted()) }
}
