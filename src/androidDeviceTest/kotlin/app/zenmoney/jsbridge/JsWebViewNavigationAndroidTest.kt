package app.zenmoney.jsbridge

import android.content.Context
import android.webkit.ValueCallback
import android.webkit.WebView
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import app.zenmoney.jsbridge.JsEventLoopPolicy.ExistingApiAction.OBSERVE
import app.zenmoney.jsbridge.JsEventLoopPolicy.MissingApiAction.SKIP
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals

class JsWebViewNavigationAndroidTest {
    @Test
    fun navigationCanKeepTheDocumentWhileItsCheckpointIsInFlight() = navigateDuringCheckpoint(replace = false)

    @Test
    fun navigationCanCloseTheDocumentWhileItsCheckpointIsInFlight() = navigateDuringCheckpoint(replace = true)

    private fun navigateDuringCheckpoint(replace: Boolean) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        lateinit var view: NavigationWebView
        instrumentation.runOnMainSync { view = NavigationWebView(ApplicationProvider.getApplicationContext()) }
        try {
            Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { worker ->
                runBlocking(worker) {
                    val loop = JsEventLoop(worker)
                    val observe = JsEventLoopPolicy(OBSERVE, SKIP)
                    val document = JsWebViewContext(acquireWebView = { JsWebViewBinding(view) }, releaseWebView = {})
                    try {
                        loop.attachTo(document, JsEventLoopPolicies(observe, observe, observe))
                        val decision = CompletableDeferred<Result<Unit>>()
                        instrumentation.runOnMainSync {
                            view.onNextCall = {
                                decision.complete(
                                    runCatching {
                                        JsContext.runBlocking {
                                            withTimeout(2_000) {
                                                loop
                                                    .async {
                                                        if (replace) document.closeAsync().join()
                                                    }.await()
                                            }
                                        }
                                    },
                                )
                            }
                        }
                        withTimeout(5_000) {
                            loop.run()
                            decision.await().getOrThrow()
                        }
                        assertEquals(replace, document.isClosed)
                        if (!replace) assertEquals(42, document.evaluateScript("42").use { it.int })
                    } finally {
                        document.closeAsync().join()
                        loop.cancel()
                        loop.run()
                    }
                }
            }
        } finally {
            instrumentation.runOnMainSync { view.destroy() }
        }
    }

    private class NavigationWebView(
        context: Context,
    ) : WebView(context) {
        var onNextCall: (() -> Unit)? = null

        override fun evaluateJavascript(
            script: String,
            resultCallback: ValueCallback<String>?,
        ) {
            // Model a renderer that accepts a call but cannot run JS until the synchronous
            // navigation decision on Main returns. The plugin thread must still be available.
            if (script.contains(".dispatch([\"c\",")) {
                val navigate = onNextCall
                onNextCall = null
                navigate?.invoke()
            }
            super.evaluateJavascript(script, resultCallback)
        }
    }
}
