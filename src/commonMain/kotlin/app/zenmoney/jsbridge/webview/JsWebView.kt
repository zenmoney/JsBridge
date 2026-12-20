package app.zenmoney.jsbridge.webview

import app.zenmoney.jsbridge.JsWebViewBinding
import app.zenmoney.jsbridge.JsWebViewContextDetachedException
import app.zenmoney.jsbridge.JsWebViewRendererTerminationSignal
import co.touchlab.stately.concurrency.Lock
import co.touchlab.stately.concurrency.withLock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.completeWith
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi

internal interface JsWebView : AutoCloseable {
    val rendererTermination: JsWebViewRendererTerminationSignal
    var onMessage: (String) -> Unit

    fun initializeRuntime(
        onEvaluationEvent: (JsWebViewEvaluationEvent) -> Unit,
        onFailure: (Throwable) -> Unit,
    )

    /**
     * Invalidates queued work immediately, as [close] does.
     * Await the returned completion to observe the outcome of native cleanup.
     */
    fun closeAsync(): Deferred<Unit>

    fun evaluateJavaScript(script: String)

    /** Reports native evaluation events and failures that cannot arrive through the page's message bridge. */
    fun evaluateJavaScript(
        script: String,
        onEvaluationEvent: (JsWebViewEvaluationEvent) -> Unit,
        onFailure: (Throwable) -> Unit,
    )
}

internal abstract class AbstractJsWebView<T : Any>(
    private val contextId: Int,
    private val binding: JsWebViewBinding<T>,
    private val releaseWebView: (JsWebViewBinding<T>) -> Unit,
) : JsWebView {
    protected val webView: T get() = binding.webView
    final override val rendererTermination get() = binding.rendererTermination

    // A queued script can reach the renderer after a replacement session has been installed.
    private val sessionGuard = "if ($JS_WEB_VIEW_BRIDGE && $JS_WEB_VIEW_BRIDGE.sessionId === $contextId) {"

    private val closeLock = Lock()
    private val closeCompletion = CompletableDeferred<Unit>()

    @Volatile
    protected var isClosed = false
        private set

    // The renderer and its session must still be valid to submit disposal after logical closure.
    protected open val isCurrentSession: Boolean get() = true

    private val canEvaluateJavaScript: Boolean
        get() = !rendererTermination.isTerminated && isCurrentSession

    private val isSessionActive: Boolean
        get() = !isClosed && canEvaluateJavaScript

    protected abstract fun runOnWebViewThread(block: () -> Unit)

    protected abstract fun evaluateOnWebViewThread(
        script: String,
        onComplete: ((result: Boolean?, error: Throwable?) -> Unit)?,
    )

    protected abstract fun closeOnWebViewThread()

    final override fun closeAsync(): Deferred<Unit> {
        val cleanup =
            closeLock.withLock {
                if (isClosed) return closeCompletion
                isClosed = true
                onMessage = {}
                val disposeScript = guardScript(jsWebViewDisposeRuntimeScript)
                // Publish pending cleanup before another close returns and the caller can reuse the view.
                JsWebViewDeferredCleanup.enqueue {
                    closeCompletion.completeWith(runCatching { disposeOnWebViewThread(disposeScript) })
                }
            }
        // Main may be waiting for this caller. The replacement adapter can also claim this cleanup.
        runOnWebViewThread(cleanup)
        return closeCompletion
    }

    private fun disposeOnWebViewThread(disposeScript: String) {
        AutoCloseable { releaseWebView(binding) }.use {
            try {
                if (canEvaluateJavaScript) evaluateOnWebViewThread(disposeScript, null)
            } finally {
                closeOnWebViewThread()
            }
        }
    }

    final override fun close() {
        val completion = closeAsync()
        if (completion.isCompleted) completion.getCompleted()
    }

    private fun guardScript(script: String): String = "$sessionGuard $script }"

    final override fun initializeRuntime(
        onEvaluationEvent: (JsWebViewEvaluationEvent) -> Unit,
        onFailure: (Throwable) -> Unit,
    ) = submit(createJsWebViewRuntimeScript(contextId), onEvaluationEvent, onFailure) { result ->
        if (result == true) null else IllegalStateException("JsWebView runtime installation failed")
    }

    final override fun evaluateJavaScript(script: String) {
        val guardedScript = guardScript(script)
        runOnWebViewThread {
            if (isSessionActive) evaluateOnWebViewThread(guardedScript, null)
        }
    }

    final override fun evaluateJavaScript(
        script: String,
        onEvaluationEvent: (JsWebViewEvaluationEvent) -> Unit,
        onFailure: (Throwable) -> Unit,
    ) {
        // Keep Script scope so plugin var declarations remain visible to the next evaluation.
        val guardedScript = "$sessionGuard $script\n; true; } else { false; }"
        submit(guardedScript, onEvaluationEvent, onFailure) { result ->
            when (result) {
                true -> null
                false -> JsWebViewContextDetachedException(contextId)
                null -> IllegalStateException("Unexpected JsWebView native execution result")
            }
        }
    }

    private fun submit(
        script: String,
        onEvaluationEvent: (JsWebViewEvaluationEvent) -> Unit,
        onFailure: (Throwable) -> Unit,
        failureForResult: (Boolean?) -> Throwable?,
    ) {
        onEvaluationEvent(JsWebViewEvaluationEvent.DISPATCH_REQUESTED)
        runOnWebViewThread {
            if (!isSessionActive) {
                onFailure(rendererTermination.terminationCause ?: IllegalStateException("JsWebView is closed"))
                return@runOnWebViewThread
            }
            onEvaluationEvent(JsWebViewEvaluationEvent.NATIVE_EVALUATION_REQUESTED)
            val onComplete = { result: Boolean?, error: Throwable? ->
                val failure = error ?: failureForResult(result)
                if (failure == null) {
                    onEvaluationEvent(JsWebViewEvaluationEvent.NATIVE_EVALUATION_SUCCEEDED)
                } else {
                    onEvaluationEvent(JsWebViewEvaluationEvent.NATIVE_EVALUATION_FAILED)
                    onFailure(failure)
                }
            }
            try {
                evaluateOnWebViewThread(script, onComplete)
            } catch (error: Exception) {
                onComplete(null, error)
                return@runOnWebViewThread
            }
            onEvaluationEvent(JsWebViewEvaluationEvent.NATIVE_EVALUATION_RETURNED)
        }
    }
}

/** Tracks native ownership even when the calling thread stops waiting while the factory is running. */
@OptIn(ExperimentalAtomicApi::class)
internal class JsWebViewCreation(
    val contextId: Int,
    val onDocumentDetached: () -> Unit = {},
) {
    private val claimed = AtomicBoolean(false)
    private val adapter = CompletableDeferred<JsWebView?>()

    fun create(factory: () -> JsWebView): JsWebView {
        check(claimed.compareAndSet(false, true)) { "JsWebView creation is closed" }
        val created = runCatching(factory)
        // A failed rollback may already have completed this deferred exceptionally.
        adapter.complete(created.getOrNull())
        return created.getOrThrow()
    }

    fun <V : Any> attachOnWebViewThread(
        acquireWebView: () -> JsWebViewBinding<V>,
        releaseWebView: (JsWebViewBinding<V>) -> Unit,
        createAdapter: (binding: JsWebViewBinding<V>, contextId: Int, release: (JsWebViewBinding<V>) -> Unit) -> JsWebView,
    ): JsWebView =
        runOnWebViewThreadBlocking {
            JsWebViewDeferredCleanup.finishPending()
            create {
                val binding = acquireWebView()
                try {
                    binding.rendererTermination.terminationCause?.let { throw it }
                    createAdapter(binding, contextId, releaseWebView)
                } catch (failure: Throwable) {
                    try {
                        releaseWebView(binding)
                    } catch (releaseFailure: Throwable) {
                        // closeAsync must observe cleanup even if the caller has stopped waiting for creation.
                        adapter.completeExceptionally(releaseFailure)
                    }
                    throw failure
                }
            }
        }

    fun cancelIfNotStarted() {
        if (claimed.compareAndSet(false, true)) adapter.complete(null)
    }

    fun closeAsync(): Deferred<Unit> {
        cancelIfNotStarted()
        return CoroutineScope(Dispatchers.Unconfined).async {
            // Read the original cleanup exception without coroutine stack-trace recovery.
            adapter.join()
            val cleanup = adapter.getCompleted()?.closeAsync() ?: return@async
            cleanup.join()
            cleanup.getCompleted()
        }
    }
}

/** Creates the native WebView that the context will release when it closes. */
internal expect fun createJsWebView(creation: JsWebViewCreation): JsWebView

internal expect fun runOnWebViewThreadBlocking(block: () -> JsWebView): JsWebView
