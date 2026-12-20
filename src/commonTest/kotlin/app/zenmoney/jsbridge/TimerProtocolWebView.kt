package app.zenmoney.jsbridge

import app.zenmoney.jsbridge.JsEventLoopPolicy.ExistingApiAction.KEEP
import app.zenmoney.jsbridge.JsEventLoopPolicy.ExistingApiAction.OBSERVE
import app.zenmoney.jsbridge.JsEventLoopPolicy.MissingApiAction.SKIP
import app.zenmoney.jsbridge.webview.JS_WEB_VIEW_ANDROID_INTERFACE
import app.zenmoney.jsbridge.webview.JsWebViewEvaluationEvent
import app.zenmoney.jsbridge.webview.JsWebViewMessage
import app.zenmoney.jsbridge.webview.JsWebViewProtocolValue
import app.zenmoney.jsbridge.webview.TestJsWebView
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.withTimeout

internal object TimerProtocol {
    val observe = JsEventLoopPolicy(OBSERVE, SKIP)
    val keep = JsEventLoopPolicy(KEEP, SKIP)
    val observeTimers = JsEventLoopPolicies(observe, keep, keep)
    val observeAll = JsEventLoopPolicies(observe, observe, observe)

    suspend fun TestScope.withTimerWebView(
        policies: JsEventLoopPolicies? = observeTimers,
        block: suspend (JsWebViewContext, JsEventLoop, TimerProtocolWebView) -> Unit,
    ) {
        val loop = JsEventLoop(coroutineContext)
        try {
            withDocument(loop, policies) { context, view -> block(context, loop, view) }
        } finally {
            loop.cancel()
            withTimeout(1_000) { loop.run() }
        }
    }

    suspend fun withDocument(
        loop: JsEventLoop,
        policies: JsEventLoopPolicies? = observeAll,
        block: suspend (JsWebViewContext, TimerProtocolWebView) -> Unit,
    ) {
        JsEngineContext().use { backing ->
            val webView = TimerProtocolWebView(backing)
            jsScoped(backing) {
                eval(TIMER_PROTOCOL_BROWSER_SCRIPT)
                eval("globalThis.window = globalThis; globalThis.$JS_WEB_VIEW_ANDROID_INTERFACE = {}")
                val native = eval(JS_WEB_VIEW_ANDROID_INTERFACE) as JsObject
                native["postMessage"] =
                    JsFunction { args ->
                        webView.receiveMessage(args[0].string)
                        JsUndefined()
                    }
            }
            val context =
                JsWebViewContext(createAdapter = { creation ->
                    creation.create { webView }
                })
            try {
                if (policies != null) loop.attachTo(context, policies)
                block(context, webView)
            } finally {
                webView.failNextEvaluation = false
                context.close()
            }
        }
    }
}

internal class TimerProtocolWebView(
    private val backing: JsEngineContext,
) : TestJsWebView() {
    var delayTimerNotifications = false
    var delayCallbackReplies = false
    val delayedCallbackReplies = mutableListOf<String>()
    val nativeEvents = mutableListOf<String>()
    val functionResults = mutableListOf<String>()
    val propertyReads = mutableListOf<String>()
    var functionCalls = 0
        private set
    var callbackReplies = 0
        private set
    var callbackReplyAcknowledgements = 0
        private set
    private val callRequests = mutableSetOf<String>()

    fun resetTraffic() {
        nativeEvents.clear()
        functionResults.clear()
        propertyReads.clear()
        functionCalls = 0
        callbackReplies = 0
        callbackReplyAcknowledgements = 0
    }

    fun rejectNotification(message: String) {
        val id = message.substringAfter(',').substringBefore(',').toInt()
        backing
            .evaluateScript(
                JsWebViewMessage.FailNativeCallback(id, JsWebViewProtocolValue.String("test rejection")).toScript(),
            ).close()
    }

    fun flushCallbackReplies() {
        delayedCallbackReplies.toList().also { delayedCallbackReplies.clear() }.forEach {
            backing.evaluateScript(it).close()
        }
    }

    fun flushTimerNotifications() {
        delayTimerNotifications = false
        delayedNotifications.toList().also { delayedNotifications.clear() }.forEach(onMessage)
    }

    val delayedNotifications = mutableListOf<String>()
    private var timerListenerId: String? = null
    var failTickExtraction = false
    var failNextEvaluation = false
    var onNextRequest: (((Throwable) -> Unit) -> Unit)? = null
    var failedEvaluations = 0
        private set

    fun detachOnNextRequest(contextId: Int) {
        onNextRequest = { onFailure -> onFailure(JsWebViewContextDetachedException(contextId)) }
    }

    fun receiveMessage(message: String) {
        RESULT.find(message)?.let {
            if (callRequests.remove(it.groupValues[1])) functionResults += it.groupValues[2]
        }
        val callbackId = CALLBACK_ID.find(message)?.groupValues?.get(1)
        if (callbackId != null) EVENT.find(message)?.let { nativeEvents += it.groupValues[1] }
        if (delayTimerNotifications && callbackId != null) {
            if (timerListenerId == null) timerListenerId = callbackId
            if (callbackId == timerListenerId) {
                delayedNotifications += message
                return
            }
        }
        onMessage(message)
    }

    override fun evaluateJavaScript(script: String) {
        PROPERTY_READ
            .find(script)
            ?.groupValues
            ?.get(1)
            ?.let { propertyReads += it }
        if (CALLBACK_REPLY.containsMatchIn(script)) callbackReplies++
        CALL.find(script)?.let {
            functionCalls++
            callRequests += it.groupValues[1]
        }
        if (delayCallbackReplies && script.contains(".dispatch([\"+\",")) {
            delayedCallbackReplies += script
            return
        }
        if (failTickExtraction && TICK_EXTRACTION.containsMatchIn(script)) {
            failTickExtraction = false
            // The attachment script has installed its wrappers, but native code has not
            // finished reading the returned functions. Queue a notification before failing that RPC.
            backing.evaluateScript("globalThis.failedAttachmentTimer = setTimeout(() => {}, 100)").close()
            error("Attachment tick extraction failed")
        }
        if (failNextEvaluation) {
            failNextEvaluation = false
            failedEvaluations++
            error("WebView no longer accepts the queued disposal command")
        }
        backing.evaluateScript(script).close()
    }

    override fun evaluateJavaScript(
        script: String,
        onEvaluationEvent: (JsWebViewEvaluationEvent) -> Unit,
        onFailure: (Throwable) -> Unit,
    ) {
        if (CALLBACK_REPLY.containsMatchIn(script)) callbackReplyAcknowledgements++
        onNextRequest?.let {
            onNextRequest = null
            it(onFailure)
            return
        }
        evaluateJavaScript(script)
    }

    private companion object {
        val CALLBACK_REPLY = Regex("""\.dispatch\(\["[+-]",""")
        val CALL = Regex("""\.dispatch\(\["c",\d+,.*],(\d+)\);$""")
        val RESULT = Regex("""^\["r",(\d+),(.+)]$""")
        val EVENT = Regex(""",\["(schedule|cancel|queued|observe)"(?:,|\])""")
        val CALLBACK_ID = Regex("""^\["f",\d+,(\d+),""")
        val TICK_EXTRACTION = Regex("""dispatch\(\["g",\d+,"tick"\]""")
        val PROPERTY_READ = Regex("""dispatch\(\["g",\d+,"([^"]+)"\]""")
    }
}

private val TIMER_PROTOCOL_BROWSER_SCRIPT =
    """
    (() => {
        let nextId = 1;
        const pending = new Map();
        function schedule(callback, args, repeat) {
            const id = nextId++;
            pending.set(id, { callback, args, repeat });
            return id;
        }
        globalThis.setTimeout = function (callback, delay, ...args) { return schedule(callback, args, false); };
        globalThis.setInterval = function (callback, delay, ...args) { return schedule(callback, args, true); };
        globalThis.clearTimeout = globalThis.clearInterval = function (id) { pending.delete(id); };
        globalThis.__fireBrowserTimer = function (id) {
            const timer = pending.get(id);
            if (!timer) throw new Error('Unknown browser timer');
            if (!timer.repeat) pending.delete(id);
            timer.callback.apply(globalThis, timer.args);
        };
    })();
    """.trimIndent()
