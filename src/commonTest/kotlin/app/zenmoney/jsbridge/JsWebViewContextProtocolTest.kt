package app.zenmoney.jsbridge

import androidx.collection.intIntMapOf
import app.zenmoney.jsbridge.TimerProtocol.withTimerWebView
import app.zenmoney.jsbridge.serialization.ExpressionValueCodec
import app.zenmoney.jsbridge.serialization.JsValueWire
import app.zenmoney.jsbridge.webview.JS_WEB_VIEW_BRIDGE
import app.zenmoney.jsbridge.webview.JsWebViewMessage
import app.zenmoney.jsbridge.webview.JsWebViewProtocolHandleType
import app.zenmoney.jsbridge.webview.JsWebViewProtocolValue
import app.zenmoney.jsbridge.webview.TestJsWebView
import app.zenmoney.jsbridge.webview.jsWebViewDisposeRuntimeScript
import app.zenmoney.jsbridge.webview.jsWebViewRuntimeScript
import app.zenmoney.jsbridge.webview.testJsWebViewContext
import app.zenmoney.jsbridge.webview.withEngineBackedWebView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.isActive
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class JsWebViewContextProtocolTest {
    @Test
    fun arrayConversionsReadLengthOnce() =
        runTest {
            withTimerWebView(policies = null) { context, _, view ->
                val array = context.evaluateScript("[1, 2]") as JsArray
                view.resetTraffic()
                assertEquals(listOf(1, 2), array.map { it.int })
                assertEquals(listOf("length"), view.propertyReads)

                view.resetTraffic()
                assertEquals(listOf(1.0, 2.0), array.toPlainList())
                assertEquals(listOf("length"), view.propertyReads)
            }
        }

    @Test
    fun staleIdleReplyCannotCompleteTheLoopDuringScriptExecution() =
        runTest {
            withTimerWebView(JsEventLoopPolicies()) { context, loop, view ->
                val oldSnapshot = view.holdReply()
                val running = async { loop.runAndComplete() }
                testScheduler.runCurrent()
                assertFalse(running.isCompleted)

                val forward = view.onMessage
                var completedDuringCall: Boolean? = null
                view.delayTimerNotifications = true
                view.onMessage = { message ->
                    if (message.startsWith("""["r",""") || message.startsWith("""["q",""")) {
                        view.onMessage = forward
                        // Main can process the earlier snapshot while waiting for this script's reply.
                        oldSnapshot()
                        testScheduler.runCurrent()
                        completedDuringCall = running.isCompleted
                    }
                    forward(message)
                }
                context.evaluateScript("globalThis.called = false; setImmediate(() => { called = true })").close()
                view.flushTimerNotifications()
                withTimeout(1_000) { running.await() }
                assertEquals(false, completedDuringCall)
                assertTrue(context.evaluateScript("called").use { it.boolean })
            }
        }

    @Test
    fun dispatchedCallWaitsForTheScriptBeingWrappedAndRetainsItsArguments() =
        runTest {
            withTimerWebView(JsEventLoopPolicies()) { context, _, view ->
                val read = context.evaluateScript("globalThis.state = 0; arg => { globalThis.observed = state + arg.n }") as JsFunction
                val argument = context.evaluateScript("({n: 2})")
                val forward = view.onMessage
                view.onMessage = { message ->
                    forward(message)
                    if (message.startsWith("""["x",""")) {
                        view.onMessage = forward
                        read.use { function ->
                            argument.use { context.invokeAfterPendingTasks(function, listOf(it)) }
                        }
                    }
                }
                context.evaluateScript("globalThis.state = 40").close()
                testScheduler.runCurrent()
                assertEquals(42, context.evaluateScript("observed").use { it.int })
            }
        }

    @Test
    fun disposingTheCallOrClosingTheContextDuringWrappingPreventsSubmission() =
        runTest {
            for (close in listOf(false, true)) {
                withTimerWebView(JsEventLoopPolicies()) { context, _, view ->
                    val function = context.evaluateScript("() => 42") as JsFunction
                    var delivered = false
                    view.resetTraffic()
                    val forward = view.onMessage
                    view.onMessage = { message ->
                        forward(message)
                        if (message.startsWith("""["x",""")) {
                            view.onMessage = forward
                            val handle = checkNotNull(context.invokeAfterPendingTasks(function) { delivered = true })
                            function.close()
                            if (close) context.close() else handle.dispose()
                        }
                    }
                    if (close) {
                        assertFailsWith<JsContextClosedException> { context.evaluateScript("42").close() }
                    } else {
                        context.evaluateScript("42").close()
                    }
                    testScheduler.runCurrent()
                    assertEquals(0, view.functionCalls)
                    assertFalse(delivered)
                    assertEquals(close, context.isClosed)
                }
            }
        }

    @Test
    fun dispatchedCallsBorrowArgumentsFromTheirOwnContext() =
        runTest {
            withTimerWebView { context, _, view ->
                val value = CompletableDeferred<String>()
                jsScoped(context) {
                    val function = eval("(o, n, s) => (o.value + n) + s") as JsFunction
                    val args = listOf(eval("({value: 20})"), JsNumber(22), JsString("!"))
                    view.resetTraffic()
                    assertFailsWith<IllegalArgumentException> { context.invokeAfterPendingTasks(args = args) {} }
                    JsEngineContext().use { other ->
                        assertFailsWith<IllegalArgumentException> { context.invokeAfterPendingTasks(function, listOf(other.NULL)) }
                    }
                    context.invokeAfterPendingTasks(function, args) { value.complete(it.getOrThrow()!!.string) }
                }
                assertEquals("42!", withTimeout(1_000) { value.await() })
                assertEquals(1, view.functionCalls)
                assertEquals(0, view.blockingFunctionCalls)
            }
        }

    @Test
    fun callBeforeAttachmentReleasesArgumentsOnTheOwnerAndDoesNotStrandIdleChecks() =
        runTest {
            val keep = TimerProtocol.keep
            // KEEP + SKIP has no installation script. The barrier itself is the next owner entry.
            for (policies in listOf(JsEventLoopPolicies(), JsEventLoopPolicies(keep, keep, keep))) {
                withTimerWebView(policies = null) { context, loop, view ->
                    var calls = 0
                    context.globalThis["nativeCall"] = JsFunction(context) { JsNumber(++calls) }
                    val deliver = view.holdMessage { it.startsWith("""["f",""") }
                    context
                        .evaluateScript(
                            """
                            globalThis.arg = { value: 42 };
                            nativeCall.call(arg, arg).then(result => { globalThis.skipped = result === undefined; });
                            """.trimIndent(),
                        ).close()
                    withContext(Dispatchers.Default) { deliver() }
                    assertEquals(0, view.callbackReplies)

                    loop.attachTo(context, policies)
                    withTimeout(1_000) { loop.run() }
                    assertEquals(0, calls)
                    assertEquals(1, view.callbackReplies)
                    assertTrue(context.evaluateScript("skipped").use { it.boolean })

                    context.evaluateScript("nativeCall(arg)").close()
                    withTimeout(1_000) { loop.runAndComplete() }
                    assertEquals(1, calls)
                }
            }
        }

    @Test
    fun deallocationBeforeEventLoopAttachmentDoesNotEscapeTheNativeCallback() {
        val webView =
            FakeJsWebView { script ->
                val requestId = requestIdRegex.find(script)?.groupValues?.get(1) ?: return@FakeJsWebView
                onMessage("""["r",$requestId,42]""")
            }
        testJsWebViewContext { webView }.use { context ->
            context.evaluateScript("42").close()
            webView.onMessage("""["d",7]""")
            assertEquals(42, context.evaluateScript("42").use { it.int })
        }
    }

    @Test
    fun deallocationStillReleasesMetadataAfterTheEventLoopCompletes() =
        runTest {
            val webView =
                FakeJsWebView { script ->
                    val id = requestIdRegex.find(script)?.groupValues?.get(1) ?: return@FakeJsWebView
                    onMessage("""["r",$id,["h",7]]""")
                }
            val eventLoop = JsEventLoop(coroutineContext)
            testJsWebViewContext { webView }.use { context ->
                // This protocol fake only needs native cleanup dispatch, not the JS attachment script.
                context.core.eventLoop = eventLoop
                try {
                    val value = assertIs<JsObject>(context.evaluateScript("({})"))
                    context.setTag(value, "marker", "retained")
                    value.close()
                    assertEquals("retained", context.getTag(value, "marker"))
                    withTimeout(1_000) { eventLoop.runAndComplete() }

                    webView.onMessage("""["d",7]""")
                    testScheduler.runCurrent()

                    assertNull(context.getTag(value, "marker"))
                } finally {
                    eventLoop.cancel()
                    withTimeout(1_000) { eventLoop.run() }
                }
            }
        }

    @Test
    fun evalFailureWhileReadingErrorDataPreservesTheOriginalException() {
        var requestCount = 0
        var nextHandle = 1
        var failEvaluation = true
        val webView =
            FakeJsWebView { script ->
                val requestId = requestIdRegex.find(script)?.groupValues?.get(1) ?: return@FakeJsWebView
                // Bound the broken implementation too: recursion must fail the test, not overflow its stack.
                check(++requestCount <= 12) { "Exception inspection recursed" }
                when {
                    script.contains("\"message\"") -> onMessage("""["r",$requestId,"CSP blocked eval"]""")
                    script.contains("\"name\"") -> onMessage("""["r",$requestId,"EvalError"]""")
                    failEvaluation -> onMessage("""["e",$requestId,["h",${nextHandle++}]]""")
                    else -> onMessage("""["r",$requestId,42]""")
                }
            }
        testJsWebViewContext { webView }.use { context ->
            repeat(2) {
                val exception = assertFailsWith<JsException> { context.evaluateScript("42") }
                assertEquals("CSP blocked eval", exception.message)
                assertEquals("EvalError", exception.name)
                assertTrue(exception.data.isEmpty())
                assertFalse(context.isClosed)
            }
            failEvaluation = false
            assertEquals(42, context.evaluateScript("42").use { it.int })
        }
    }

    @Test
    fun throwingErrorPropertiesDoNotRecursivelyInspectTheirErrors() {
        var requestCount = 0
        val webView =
            FakeJsWebView { script ->
                val requestId = requestIdRegex.find(script)?.groupValues?.get(1) ?: return@FakeJsWebView
                check(++requestCount <= 8) { "Exception inspection recursed" }
                onMessage("""["e",$requestId,["h",$requestCount]]""")
            }
        testJsWebViewContext { webView }.use { context ->
            val exception = assertFailsWith<JsException> { context.evaluateScript("throw hostileError") }
            assertEquals("JavaScript exception", exception.message)
            assertEquals("", exception.name)
            assertTrue(exception.data.isEmpty())
            assertFalse(context.isClosed)
        }
    }

    @Test
    fun expressionDecoderUsesRawWebViewCommandAndExpressionEncodedReferences() {
        val webView =
            FakeJsWebView { script ->
                val requestId = requestIdRegex.find(script)?.groupValues?.get(1) ?: return@FakeJsWebView
                val result =
                    when {
                        script.contains("""dispatch(["w",""") -> """["h",1]"""
                        script.contains("""dispatch(["g",""") -> """["h",8589934594]"""
                        script.contains("""dispatch(["c",""") -> """["h",8589934595]"""
                        script.contains("""dispatch(["v",""") -> """["h",4]"""
                        else -> error("Unexpected script: $script")
                    }
                onMessage("""["r",$requestId,$result]""")
            }
        val context = testJsWebViewContext { webView }

        ExpressionValueCodec.createDecoder(context).use { decoder ->
            context.createString("external").use { reference ->
                val decoded =
                    jsScoped(context) {
                        decoder
                            .decode(
                                JsValueWire("""["o",1,{"name":"Ada","external":["x",0]}]"""),
                                listOf(reference),
                            ).also {
                                assertIs<JsObject>(it)
                                assertTrue(it in this)
                            }
                    }
                assertTrue(decoded.isClosed)
                assertFalse(reference.isClosed)
            }
        }

        val decodeScript = webView.scripts.single { it.contains("""dispatch(["v",""") }
        assertTrue(
            decodeScript.contains(
                """dispatch(["v",3,["o",1,{"name":"Ada","external":["x",0]}],["external"]]""",
            ),
        )
        assertFalse(decodeScript.contains("JSON.parse"))
        context.close()
    }

    @Test
    fun contextOwnsRequestIdsAndRoutesResponses() {
        val webView =
            FakeJsWebView { script ->
                requestIdRegex.find(script)?.let {
                    onMessage("""["r",${it.groupValues[1]},7]""")
                }
            }
        val context = testJsWebViewContext { webView }

        val result = context.evaluateScript("6 + 1")

        assertEquals(7.0, assertIs<JsNumber>(result).toNumber())
        assertEquals(jsWebViewRuntimeScript, webView.scripts[0])
        assertTrue(webView.scripts[1].contains("""$JS_WEB_VIEW_BRIDGE.dispatch(["w""""))
        assertEquals(2, webView.scripts.size)
        context.close()
        assertTrue(webView.isClosed)
    }

    @Test
    fun decodesBigIntAsOrdinaryNumberAtNativeBoundary() {
        val webView =
            FakeJsWebView { script ->
                val requestId = requestIdRegex.find(script)?.groupValues?.get(1) ?: return@FakeJsWebView
                val result =
                    when {
                        script.contains("""dispatch(["w",""") -> """["i","9007199254740993"]"""
                        script.contains("""dispatch(["a",""") -> """["h",4294967297]"""
                        else -> error("Unexpected script: $script")
                    }
                onMessage("""["r",$requestId,$result]""")
            }
        val context = testJsWebViewContext { webView }

        context.evaluateScript("9007199254740993n").use { value ->
            assertEquals(9007199254740992.0, assertIs<JsNumber>(value).toNumber())
            context.createArray(listOf(value)).close()
        }

        val createArrayScript = webView.scripts.single { it.contains("""dispatch(["a",""") }
        assertTrue(createArrayScript.contains("""dispatch(["a",[9.007199254740992E15]"""))
        assertFalse(createArrayScript.contains("""["i"""))
        context.close()
    }

    @Test
    fun createsWebViewLazilyAndDoesNotCreateItOnClose() {
        var createCount = 0
        val context =
            testJsWebViewContext {
                createCount++
                FakeJsWebView()
            }

        assertEquals(0, createCount)
        context.close()

        assertEquals(0, createCount)
    }

    @Test
    fun initializesRuntimeOnlyOnce() {
        val webView =
            FakeJsWebView { script ->
                requestIdRegex.find(script)?.let {
                    onMessage("""["r",${it.groupValues[1]},["u"]]""")
                }
            }
        val context = testJsWebViewContext { webView }

        context.evaluateScript("undefined")
        context.evaluateScript("undefined")

        assertEquals(jsWebViewRuntimeScript, webView.scripts[0])
        assertEquals(1, webView.scripts.count { it == jsWebViewRuntimeScript })
        assertEquals(3, webView.scripts.size)
        context.close()
    }

    @Test
    fun readsUint8ArrayInSingleCommand() {
        val webView =
            FakeJsWebView { script ->
                val requestId = requestIdRegex.find(script)?.groupValues?.get(1) ?: return@FakeJsWebView
                val result =
                    when {
                        script.contains("""["y+",""") -> """["h",38654705668]"""
                        script.contains("""["y?",""") -> """["ui8",1,"AID/"]"""
                        else -> error("Unexpected script: $script")
                    }
                onMessage("""["r",$requestId,$result]""")
            }
        val context = testJsWebViewContext { webView }

        val value = JsUint8Array(context, byteArrayOf(0, 128.toByte(), 255.toByte()))

        assertContentEquals(byteArrayOf(0, 128.toByte(), 255.toByte()), value.toByteArray())
        assertEquals(1, webView.scripts.count { it.contains("""["y?",""") })
        assertEquals(3, webView.scripts.size)
        context.close()
    }

    @Test
    fun retainsOnlyReacquiredHandlesAndReleasesOnlyTheLastWrapper() {
        val webView =
            FakeJsWebView { script ->
                requestIdRegex.find(script)?.let {
                    val result =
                        if (script.endsWith(JsWebViewMessage.WrapScript("undefined").toScript(it.groupValues[1].toInt()))) {
                            """["u"]"""
                        } else {
                            """["h",7]"""
                        }
                    onMessage("""["r",${it.groupValues[1]},$result]""")
                }
            }
        val context = testJsWebViewContext { webView }
        assertTrue(webView.scripts.isEmpty())

        val first = context.evaluateScript("globalThis.value = {}")
        val second = context.evaluateScript("value")
        val alias = context.createValueAlias(first)
        assertEquals(3, webView.scripts.size)

        first.close()
        second.close()
        context.evaluateScript("undefined").close()
        assertFalse(webView.scripts.last().startsWith("""$JS_WEB_VIEW_BRIDGE.dispatch(["r*","""))
        alias.close()
        assertEquals(4, webView.scripts.size)
        context.evaluateScript("undefined").close()
        assertTrue(webView.scripts.last().startsWith(JsWebViewMessage.UpdateRefCounts(intIntMapOf(7, -1)).toScript()))

        val reacquired = context.evaluateScript("value")
        assertEquals(6, webView.scripts.size)
        context.evaluateScript("undefined").close()
        assertTrue(webView.scripts.last().startsWith(JsWebViewMessage.UpdateRefCounts(intIntMapOf(7, 1)).toScript()))
        reacquired.close()
        context.close()
    }

    @Test
    fun delayedNativeCallKeepsTheLoopOpenUntilItsReplyReachesJavaScript() =
        runTest {
            val keep = TimerProtocol.keep
            for (policies in listOf(TimerProtocol.observeAll, JsEventLoopPolicies(keep, keep, keep))) {
                withTimerWebView(policies) { context, loop, view ->
                    var calls = 0
                    context.globalThis["nativeCall"] = JsFunction(context) { JsNumber(++calls) }
                    val release = view.holdMessage { it.startsWith("""["f",""") }
                    context.evaluateScript("nativeCall().then(value => globalThis.done = value)").close()
                    val running = async { loop.runAndComplete() }
                    testScheduler.runCurrent()
                    assertFalse(running.isCompleted)
                    assertEquals(0, calls)
                    release()
                    withTimeout(1_000) { running.await() }
                    assertEquals(1, calls)
                    assertEquals(1, context.evaluateScript("done").use { it.int })
                }
            }
        }

    @Test
    fun barrierWaitsForAnInFlightTimerCancellation() =
        runTest {
            withTimerWebView(JsEventLoopPolicies()) { context, loop, view ->
                val release = view.holdMessage { it.contains("\"cancel\"") }
                context.evaluateScript("clearInterval(setInterval(() => {}, 10))").close()
                var delivered = false
                context.invokeAfterPendingTasks {
                    assertNull(it.getOrThrow())
                    delivered = true
                }
                testScheduler.runCurrent()
                assertFalse(delivered)
                release()
                testScheduler.runCurrent()
                assertTrue(delivered)
                withTimeout(100) { loop.runAndComplete() }
            }
        }

    @Test
    fun nativeReplyCanClearAnAlreadyReportedImmediate() = checkNativeReplyClear(wakeupFirst = true)

    @Test
    fun nativeReplyCanClearAnImmediateWhileItsWakeupIsInFlight() = checkNativeReplyClear(wakeupFirst = false)

    private fun checkNativeReplyClear(wakeupFirst: Boolean) =
        runTest {
            withTimerWebView(JsEventLoopPolicies()) { context, loop, view ->
                context.globalThis["nativeCall"] = JsFunction(context) { JsUndefined() }
                val release = view.holdMessage { it.contains("\"drained\"") }
                // Two microtasks put the native call behind the wakeup on the dispatcher.
                val call = if (wakeupFirst) "Promise.resolve().then(() => {}).then(() => nativeCall())" else "nativeCall()"
                context
                    .evaluateScript(
                        """
                        const id = setImmediate(() => { throw Error('Cleared immediate ran'); });
                        $call.then(() => clearImmediate(id));
                        """.trimIndent(),
                    ).close()
                testScheduler.runCurrent()
                assertEquals(listOf("queued", "drained"), view.nativeEvents)
                view.resetTraffic()
                withTimeout(1_000) { loop.run() }
                release()
                assertEquals(0, view.blockingFunctionCalls)
            }
        }

    @Test
    fun dispatchedScriptInvalidatesAnIdleCheckBeforeItsWakeupArrives() =
        runTest {
            for (withResult in listOf(false, true)) {
                withTimerWebView(JsEventLoopPolicies()) { context, loop, view ->
                    val start = context.evaluateScript("globalThis.calls = 0; () => { setImmediate(() => calls++); }") as JsFunction
                    val release = view.holdReply()
                    val running = async { loop.runAndComplete() }
                    testScheduler.runCurrent()
                    assertFalse(running.isCompleted)

                    view.delayTimerNotifications = true
                    start.use {
                        if (withResult) {
                            context.invokeAfterPendingTasks(it) { result -> assertSame(context.UNDEFINED, result.getOrThrow()) }
                        } else {
                            context.invokeAfterPendingTasks(it)
                        }
                    }
                    release()
                    withTimeout(1_000) { running.await() }
                    assertEquals(1, context.evaluateScript("calls").use { it.int })
                    view.flushTimerNotifications()
                }
            }
        }

    @Test
    fun dispatchedCallsWaitForEarlierNativeCallsEvenWhenTheyArriveOutOfOrder() =
        runTest {
            withTimerWebView { context, _, view ->
                val events = mutableListOf<String>()
                context.globalThis["nativeCall"] =
                    JsFunction(context) {
                        events += it[0].string
                        JsUndefined()
                    }
                val release = view.holdMessage { it.startsWith("""["f",""") }
                context.evaluateScript("nativeCall('first'); nativeCall('second')").close()
                val read = context.evaluateScript("() => 'ready'") as JsFunction
                val fail = context.evaluateScript("() => { throw Error('failed') }") as JsFunction
                val cancelled = context.invokeAfterPendingTasks { error("Disposed call ran") }
                context.invokeAfterPendingTasks(read) { events += it.getOrThrow()!!.string }
                context.invokeAfterPendingTasks(fail) { events += it.exceptionOrNull()!!.message!! }
                testScheduler.runCurrent()
                assertEquals(listOf("second"), events)
                cancelled?.dispose()
                release()
                testScheduler.runCurrent()
                assertEquals(listOf("second", "first", "ready", "failed"), events)
            }
        }

    @Test
    fun nativeCallDeliveryDoesNotAwaitTheReturnedPromise() =
        runTest {
            withTimerWebView { context, loop, view ->
                context.globalThis["nativeCall"] = JsFunction(context) { eval("new Promise(() => {})") }
                val release = view.holdMessage { it.startsWith("""["f",""") }
                context.evaluateScript("nativeCall()").close()
                val running = async { loop.runAndComplete() }
                testScheduler.runCurrent()
                assertFalse(running.isCompleted)
                release()
                withTimeout(1_000) { running.await() }
            }
        }

    @Test
    fun failedAttachmentIgnoresLateNotificationBeforeRetry() =
        runTest {
            withTimerWebView(policies = null) { context, loop, view ->
                view.delayTimerNotifications = true
                view.failTickExtraction = true
                assertFailsWith<IllegalStateException> { loop.attachTo(context) }
                assertEquals(1, view.delayedNotifications.size)
                view.resetTraffic()
                view.flushTimerNotifications()
                testScheduler.runCurrent()
                assertEquals(1, view.callbackReplies)
                loop.attachTo(context)
                withTimeout(1_000) { loop.runAndComplete() }
            }
        }

    @Test
    fun dispatchedCallsReportErrorsWithoutReadingThePageAgain() =
        runTest {
            withEngineBackedWebView { _, view ->
                val loop = JsEventLoop(coroutineContext)
                testJsWebViewContext { view }.use { context ->
                    context.core.eventLoop = loop
                    val fail = context.evaluateScript("() => { throw new TypeError('boom') }") as JsFunction
                    val badGetter = context.evaluateScript("() => { throw { get message() { throw 1 } } }") as JsFunction
                    val readNull = context.evaluateScript("() => null") as JsFunction
                    val forward = view.onMessage
                    var replies = 0
                    view.onMessage = {
                        if (!it.startsWith("""["d",""")) replies++
                        forward(it)
                    }
                    val errors = mutableListOf<JsException>()
                    val values = mutableListOf<JsValue?>()
                    context.invokeAfterPendingTasks { values.add(it.getOrThrow()) }
                    context.invokeAfterPendingTasks(readNull) { values.add(it.getOrThrow()) }
                    context.invokeAfterPendingTasks(fail) { errors.add(assertIs<JsException>(it.exceptionOrNull())) }
                    context.invokeAfterPendingTasks(badGetter) { errors.add(assertIs<JsException>(it.exceptionOrNull())) }
                    context.invokeAfterPendingTasks(fail)
                    testScheduler.runCurrent()

                    assertEquals(4, replies)
                    assertEquals(listOf<JsValue?>(null, context.NULL), values)
                    assertEquals("TypeError", errors.first().name)
                    assertEquals(listOf("boom", "JavaScript exception"), errors.map { it.message })
                }
                loop.runAndComplete()
            }
        }

    @Test
    fun unexpectedDispatchedReplyReleasesAllHandlesAndReportsFailure() =
        runTest {
            val webView =
                FakeJsWebView { script ->
                    val id = requestIdRegex.find(script)?.groupValues?.get(1) ?: return@FakeJsWebView
                    when (id) {
                        "2" -> onMessage("""["p",$id,["h",8589934594],["h",8589934595],["h",12884901889]]""")
                        else -> onMessage("""["r",$id,42]""")
                    }
                }
            val loop = JsEventLoop(coroutineContext)
            testJsWebViewContext { webView }.use { context ->
                context.core.eventLoop = loop
                var failure: Throwable? = null
                context.evaluateScript("42").close()
                context.invokeAfterPendingTasks { failure = it.exceptionOrNull() }
                testScheduler.runCurrent()
                assertIs<IllegalStateException>(failure)
                context.evaluateScript("42").close()
                val release = JsWebViewMessage.UpdateRefCounts(intIntMapOf(1, -1, 2, -1, 3, -1))
                assertTrue(webView.scripts.last().startsWith(release.toScript()))
            }
            loop.runAndComplete()
        }

    @Test
    fun disposedCallReleasesALateErrorWithoutInvokingItsCallback() = checkDisposedCall(replyQueued = false)

    @Test
    fun dispatchedObjectSurvivesReexportWhileWaitingForAnEarlierNativeCall() =
        runTest {
            withTimerWebView { context, _, view ->
                context.globalThis["nativeCall"] = JsFunction(context) { JsUndefined() }
                val read = context.evaluateScript("globalThis.obj = {x: 42}; () => obj") as JsFunction
                val release = view.holdMessage { it.startsWith("""["f",""") }
                context.evaluateScript("nativeCall()").close()
                var result: Result<Int>? = null
                read.use {
                    context.invokeAfterPendingTasks(read) { reply ->
                        result = reply.mapCatching { jsScoped(context) { (it as JsObject)["x"].int } }
                    }
                }
                // Re-export, release and flush the shared native reference before delivery.
                context.evaluateScript("obj").close()
                context.evaluateScript("0").close()
                assertNull(result)
                release()
                testScheduler.runCurrent()
                assertEquals(42, result!!.getOrThrow())
            }
        }

    @Test
    fun disposingWhileWaitingForAnEarlierNativeCallReleasesTheResult() =
        runTest {
            val webView =
                callbackWebView { id ->
                    if (id == "2") onMessage("""["R",2,["h",8],1]""") else onMessage("""["r",$id,42]""")
                }
            val loop = JsEventLoop(coroutineContext)
            testJsWebViewContext { webView }.use { context ->
                context.core.eventLoop = loop
                val callback = context.createFunction { context.UNDEFINED }
                val call = checkNotNull(context.invokeAfterPendingTasks(callback) { error("Disposed callback ran") })
                testScheduler.runCurrent()
                call.dispose()
                testScheduler.runCurrent()
                context.evaluateScript("42").close()
                // Discard both the shared native reference and the in-flight reference.
                assertTrue(webView.scripts.last().startsWith(JsWebViewMessage.UpdateRefCounts(intIntMapOf(8, -2)).toScript()))
            }
            loop.runAndComplete()
        }

    @Test
    fun disposedCallReleasesAQueuedErrorWithoutInvokingItsCallback() = checkDisposedCall(replyQueued = true)

    private fun checkDisposedCall(replyQueued: Boolean) =
        runTest {
            val failure = JsWebViewProtocolValue.Handle(8, JsWebViewProtocolHandleType.ERROR)
            var lateReply: String? = null
            val webView =
                callbackWebView { id ->
                    if (lateReply == null) lateReply = """["e",$id,${failure.value}]""" else onMessage("""["r",$id,42]""")
                }
            val loop = JsEventLoop(coroutineContext)
            testJsWebViewContext { webView }.use { context ->
                context.core.eventLoop = loop
                val callback = context.createFunction { context.UNDEFINED }
                val call = checkNotNull(context.invokeAfterPendingTasks(callback) { error("Disposed callback ran") })
                val reply = checkNotNull(lateReply)
                if (replyQueued) webView.onMessage(reply)
                call.dispose()
                if (!replyQueued) webView.onMessage(reply)
                testScheduler.runCurrent()
                context.evaluateScript("42").close()
                assertTrue(webView.scripts.last().startsWith(JsWebViewMessage.UpdateRefCounts(intIntMapOf(8, -1)).toScript()))
            }
            loop.runAndComplete()
        }

    @Test
    fun batchesReleasesBeforeTheNextRequestWithoutSeparateWebViewCalls() {
        var nextHandle = 7
        val webView =
            FakeJsWebView { script ->
                requestIdRegex.find(script)?.let {
                    onMessage("""["r",${it.groupValues[1]},["h",${nextHandle++}]]""")
                }
            }
        val context = testJsWebViewContext { webView }
        val values = List(3) { context.evaluateScript("({})") }
        val scriptCount = webView.scripts.size

        values.forEach { it.close() }
        assertEquals(scriptCount, webView.scripts.size)
        context.evaluateScript("42").close()

        assertEquals(scriptCount + 1, webView.scripts.size)
        assertEquals(
            JsWebViewMessage.UpdateRefCounts(intIntMapOf(7, -1, 8, -1, 9, -1)).toScript() +
                JsWebViewMessage.WrapScript("42").toScript(4),
            webView.scripts.last(),
        )
        context.close()
    }

    @Test
    fun coalescesReacquireAndReleaseButKeepsZeroDeltaForTransitCleanup() {
        val webView =
            FakeJsWebView { script ->
                requestIdRegex.find(script)?.let {
                    onMessage("""["r",${it.groupValues[1]},["h",7]]""")
                }
            }
        val context = testJsWebViewContext { webView }
        context.evaluateScript("globalThis.value = {}").close()
        context.evaluateScript("value").close()
        val scriptCount = webView.scripts.size

        context.evaluateScript("value").close()

        assertEquals(scriptCount + 1, webView.scripts.size)
        assertEquals(
            JsWebViewMessage.UpdateRefCounts(intIntMapOf(7, 0)).toScript() + JsWebViewMessage.WrapScript("value").toScript(3),
            webView.scripts.last(),
        )
        context.close()
    }

    @Test
    fun preservesPendingRefCountChangesWhenWebViewRejectsSubmission() {
        var rejectSubmission = false
        val webView =
            FakeJsWebView { script ->
                check(!rejectSubmission) { "Submission failed" }
                requestIdRegex.find(script)?.let {
                    onMessage("""["r",${it.groupValues[1]},["h",7]]""")
                }
            }
        val context = testJsWebViewContext { webView }
        context.evaluateScript("({})").close()
        rejectSubmission = true
        assertFailsWith<IllegalStateException> { context.evaluateScript("42") }
        rejectSubmission = false

        context.evaluateScript("42").close()

        assertEquals(
            JsWebViewMessage.UpdateRefCounts(intIntMapOf(7, -1)).toScript() + JsWebViewMessage.WrapScript("42").toScript(3),
            webView.scripts.last(),
        )
        context.close()
    }

    @Test
    fun mergesFailedBatchWithChangesQueuedDuringSubmission() {
        var nextHandle = 7
        var rejectSubmission = false
        var duringSubmission: (() -> Unit)? = null
        val webView =
            FakeJsWebView { script ->
                if (rejectSubmission) {
                    duringSubmission?.also { duringSubmission = null }?.invoke()
                    error("Submission failed")
                }
                requestIdRegex.find(script)?.let {
                    onMessage("""["r",${it.groupValues[1]},["h",${nextHandle++}]]""")
                }
            }
        val context = testJsWebViewContext { webView }
        val first = context.evaluateScript("({})")
        val second = context.evaluateScript("({})")
        first.close()
        duringSubmission = { second.close() }
        rejectSubmission = true
        repeat(2) {
            assertFailsWith<IllegalStateException> { context.evaluateScript("42") }
        }
        rejectSubmission = false

        context.evaluateScript("42").close()

        assertEquals(
            JsWebViewMessage.UpdateRefCounts(intIntMapOf(8, -1, 7, -1)).toScript() + JsWebViewMessage.WrapScript("42").toScript(5),
            webView.scripts.last(),
        )
        context.close()
    }

    @Test
    fun flushesPendingRefCountChangesBeforeCompletingNativeCallback() =
        runTest {
            val webView =
                FakeJsWebView { script ->
                    val id = requestIdRegex.find(script)?.groupValues?.get(1) ?: return@FakeJsWebView
                    val result = if (script.contains("""dispatch(["f",""")) """["h",8589934600]""" else """["h",7]"""
                    onMessage("""["r",$id,$result]""")
                }
            val context = testJsWebViewContext { webView }
            val eventLoop = JsEventLoop(coroutineContext)
            context.core.eventLoop = eventLoop
            context.createFunction { context.UNDEFINED }
            context.evaluateScript("globalThis.value = {}").close()

            webView.onMessage("""["f",1,0,["h",0],[["h",7]]]""")
            testScheduler.runCurrent()

            assertEquals(
                JsWebViewMessage.UpdateRefCounts(intIntMapOf(7, 0)).toScript() +
                    JsWebViewMessage.CompleteNativeCallback(1, JsWebViewProtocolValue.Undefined()).toScript(),
                webView.scripts.last(),
            )
            context.close()
            eventLoop.runAndComplete()
        }

    @Test
    fun closingAfterReplyWhileDecodingNativeCallbackDoesNotCancelEventLoop() = assertCloseDuringNativeCallback(isPromise = false)

    @Test
    fun closingWithPendingRequestInPromiseExecutorDoesNotCancelEventLoop() = assertCloseDuringNativeCallback(isPromise = true)

    @Test
    fun creatingPromiseWithoutEventLoopFailsBeforeExportingHandles() {
        var created = false
        testJsWebViewContext {
            created = true
            callbackWebView { error("Unexpected request") }
        }.use { context ->
            jsScoped(context) {
                val error = assertFailsWith<IllegalStateException> { JsPromise { _, _ -> error("Unexpected executor") } }
                assertEquals("JsContext has no event loop attached", error.message)
                assertFalse(created)
            }
        }
    }

    @Test
    fun invalidPromiseReplyReleasesAllExportedHandles() =
        runTest {
            val loop = JsEventLoop(coroutineContext)
            val webView =
                FakeJsWebView { script ->
                    val id = requestIdRegex.find(script)?.groupValues?.get(1) ?: return@FakeJsWebView
                    if (script.contains("""dispatch(["p"]""")) {
                        // The last handle describes an object instead of a promise.
                        onMessage("""["p",$id,["h",8589934594],["h",8589934595],["h",1]]""")
                    } else {
                        onMessage("""["r",$id,42]""")
                    }
                }
            testJsWebViewContext { webView }.use { context ->
                context.core.eventLoop = loop
                assertFailsWith<IllegalStateException> { context.createPromise { _, _ -> error("Unexpected executor") } }
                context.evaluateScript("42").close()
                assertEquals(
                    JsWebViewMessage.UpdateRefCounts(intIntMapOf(1, -1, 2, -1, 3, -1)).toScript() +
                        JsWebViewMessage.WrapScript("42").toScript(2),
                    webView.scripts.last(),
                )
                loop.runAndComplete()
            }
        }

    @Test
    fun mismatchedReplyKindsReleaseTheirHandlesWithoutRunningTheExecutor() =
        runTest {
            val loop = JsEventLoop(coroutineContext)
            val webView =
                FakeJsWebView { script ->
                    when (val id = requestIdRegex.find(script)?.groupValues?.get(1)) {
                        "1" -> onMessage("""["r",$id,["h",4]]""")
                        "2" -> onMessage("""["p",$id,["h",8589934594],["h",8589934595],["h",12884901889]]""")
                        "3" -> onMessage("""["r",$id,42]""")
                    }
                }
            testJsWebViewContext { webView }.use { context ->
                context.core.eventLoop = loop
                var called = false
                assertFailsWith<IllegalStateException> { context.createPromise { _, _ -> called = true } }
                assertFailsWith<IllegalStateException> { context.evaluateScript("42") }
                assertEquals(42, context.evaluateScript("42").use { it.int })
                assertEquals(
                    JsWebViewMessage.UpdateRefCounts(intIntMapOf(4, -1)).toScript() +
                        JsWebViewMessage.WrapScript("42").toScript(2),
                    webView.scripts[webView.scripts.lastIndex - 1],
                )
                assertEquals(
                    JsWebViewMessage.UpdateRefCounts(intIntMapOf(1, -1, 2, -1, 3, -1)).toScript() +
                        JsWebViewMessage.WrapScript("42").toScript(3),
                    webView.scripts.last(),
                )
                loop.runAndComplete()
                assertFalse(called)
            }
        }

    @Test
    fun cancellingBeforePromiseExecutorRunsReleasesHandlesWithoutCallingIt() =
        runTest {
            val loop = JsEventLoop(coroutineContext)
            val webView = callbackWebView { id -> onMessage("""["r",$id,42]""") }
            testJsWebViewContext { webView }.use { context ->
                context.core.eventLoop = loop
                var called = false
                jsScoped(context) { JsPromise { _, _ -> called = true } }
                loop.cancel()
                testScheduler.runCurrent()

                assertFalse(called)
                context.evaluateScript("42").close()
                assertEquals(
                    JsWebViewMessage.UpdateRefCounts(intIntMapOf(1, -1, 2, -1, 3, -1)).toScript() +
                        JsWebViewMessage.WrapScript("42").toScript(2),
                    webView.scripts.last(),
                )
            }
        }

    @Test
    fun cancellingLoopFromAnotherThreadReleasesQueuedPromiseOnItsDispatcher() =
        runTest {
            // Keep the JS dispatcher paused while another thread cancels the shared loop.
            val scheduler = TestCoroutineScheduler()
            val loop = JsEventLoop(StandardTestDispatcher(scheduler))
            val webView = callbackWebView { id -> onMessage("""["r",$id,42]""") }
            testJsWebViewContext { webView }.use { owner ->
                owner.core.eventLoop = loop
                var started = false
                jsScoped(owner) {
                    JsPromise {
                        started = true
                        JsNumber(42)
                    }
                }
                owner.evaluateScript("42").close() // Flush the released promise wrapper.

                val failure = IllegalArgumentException("Loop cancelled")
                withContext(Dispatchers.Default) { loop.cancel(failure) }
                owner.evaluateScript("42").close()
                assertEquals(JsWebViewMessage.WrapScript("42").toScript(3), webView.scripts.last())

                scheduler.runCurrent()
                assertFalse(started)
                owner.evaluateScript("42").close()
                assertEquals(
                    JsWebViewMessage.UpdateRefCounts(intIntMapOf(2, -1, 3, -1)).toScript() +
                        JsWebViewMessage.WrapScript("42").toScript(4),
                    webView.scripts.last(),
                )
                val received = withTimeout(1_000) { assertFailsWith<IllegalArgumentException> { loop.runAndComplete() } }
                assertSame(failure, received)
            }
        }

    private fun callbackWebView(onNestedRequest: FakeJsWebView.(String) -> Unit) =
        FakeJsWebView { script ->
            val id = requestIdRegex.find(script)?.groupValues?.get(1) ?: return@FakeJsWebView
            when {
                script.contains("""dispatch(["f",""") -> {
                    onMessage("""["r",$id,["h",8589934593]]""")
                }

                script.contains("""dispatch(["p"]""") -> {
                    onMessage("""["p",$id,["h",8589934594],["h",8589934595],["h",12884901889]]""")
                }

                else -> {
                    onNestedRequest(id)
                }
            }
        }

    private fun assertCloseDuringNativeCallback(isPromise: Boolean) =
        runTest {
            val eventLoop = JsEventLoop(coroutineContext)
            lateinit var context: JsWebViewContext
            val webView =
                callbackWebView { id ->
                    // Navigation can invalidate a document before a reply or between delivery and decoding.
                    if (!isPromise) onMessage("""["r",$id,42]""")
                    context.closeAsync()
                }
            context = testJsWebViewContext { webView }
            context.core.eventLoop = eventLoop
            try {
                if (isPromise) {
                    context.createPromise { _, _ -> context.evaluateScript("42").close() }
                } else {
                    context.createFunction { context.evaluateScript("42") }
                    webView.onMessage("""["f",1,0,["h",0],[]]""")
                }
                testScheduler.runCurrent()

                assertTrue(context.isClosed)
                assertTrue(webView.isClosed)
                withTimeout(1_000) { eventLoop.runAndComplete() }
            } finally {
                context.close()
                eventLoop.cancel()
            }
        }

    @Test
    fun closeDuringCallbackPreservesAnAlreadyRecordedRendererFailure() =
        runTest {
            val eventLoop = JsEventLoop(coroutineContext)
            val original = IllegalStateException("Renderer terminated")
            lateinit var context: JsWebViewContext
            val webView =
                callbackWebView {
                    // Close between recordCloseCause and takePendingRequests in onRendererTerminated.
                    context.core.recordCloseCause(original)
                    context.closeAsync()
                }
            context = testJsWebViewContext { webView }
            context.use {
                context.core.eventLoop = eventLoop
                context.createFunction { context.evaluateScript("42") }
                webView.onMessage("""["f",1,0,["h",0],[]]""")

                withTimeout(1_000) { eventLoop.runAndComplete() }
                assertTrue(context.isClosed)
                context.invokeOnClose { assertSame(original, it) }
            }
        }

    @Test
    fun asyncCloseWhileReadingRejectionPreservesTheRendererFailure() = assertCloseWhileReadingRejection(failRequest = false)

    @Test
    fun failedRequestWhileReadingRejectionDoesNotCancelTheLoop() = assertCloseWhileReadingRejection(failRequest = true)

    private fun assertCloseWhileReadingRejection(failRequest: Boolean) =
        runTest {
            withTimerWebView { context, loop, view ->
                val original = IllegalStateException("Renderer terminated")
                val promise = context.evaluateScript("Promise.reject(new Error('rejected'))")
                val result =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        runCatching { jsScoped(context) { promise.await() } }.exceptionOrNull()
                    }
                assertFalse(result.isCompleted)
                // The rejection is queued. Its first request will read the error's message.
                if (failRequest) {
                    view.onNextRequest = { reject -> reject(original) }
                } else {
                    view.beforeRequest = {
                        view.beforeRequest = null
                        context.core.recordCloseCause(original)
                        context.closeAsync()
                    }
                }
                testScheduler.runCurrent()

                assertTrue(context.isClosed)
                assertTrue(loop.isActive)
                val failure = assertIs<IllegalStateException>(result.await())
                // JVM stack-trace recovery may wrap the original exception.
                assertSame(original, generateSequence<Throwable>(failure) { it.cause }.last())
            }
        }

    @Test
    fun suspendingPromiseStillReportsClosureOfAnotherContext() =
        runTest {
            val eventLoop = JsEventLoop(coroutineContext)
            val other = testJsWebViewContext { error("Unexpected WebView creation") }.also { it.close() }
            val webView = callbackWebView { error("Unexpected nested request") }
            testJsWebViewContext { webView }.use { context ->
                context.core.eventLoop = eventLoop
                jsScoped(context) {
                    JsPromise {
                        context.closeAsync()
                        jsScoped(other) { eval("42") }
                    }
                }
                val failure = assertFailsWith<JsContextClosedException> { withTimeout(1_000) { eventLoop.runAndComplete() } }
                assertEquals(other.id, failure.contextId)
            }
        }

    @Test
    fun detachmentDoesNotHideAnotherContextsFailure() =
        runTest {
            val eventLoop = JsEventLoop(coroutineContext)
            val other = testJsWebViewContext { error("Unexpected WebView creation") }
            val failure = JsWebViewContextDetachedException(other.id)
            other.core.closeWithCause(failure)
            val webView = callbackWebView { error("Unexpected nested request") }
            testJsWebViewContext { webView }.use { context ->
                context.core.eventLoop = eventLoop
                jsScoped(context) {
                    JsPromise {
                        context.core.closeWithCause(JsWebViewContextDetachedException(context.id))
                        jsScoped(other) { eval("42") }
                    }
                }
                val received = assertFailsWith<JsWebViewContextDetachedException> { withTimeout(1_000) { eventLoop.runAndComplete() } }
                assertEquals(other.id, received.contextId)
                assertSame(failure, generateSequence<Throwable>(received) { it.cause }.last())
            }
        }

    @Test
    fun rendererLossDoesNotHideACallbackFailureWrappingTheCloseCause() =
        runTest {
            val loop = JsEventLoop(coroutineContext)
            val webView = callbackWebView { error("Unexpected nested request") }
            testJsWebViewContext { webView }.use { context ->
                context.core.eventLoop = loop
                val cause = IllegalStateException("Renderer failed")
                context.createFunction {
                    webView.rendererTermination.notifyTerminated(cause)
                    throw IllegalStateException("Callback failed", cause)
                }
                webView.onMessage("""["f",1,0,["h",0],[]]""")
                val failure = withTimeout(1_000) { assertFailsWith<IllegalStateException> { loop.runAndComplete() } }
                assertEquals("Callback failed", failure.message)
                assertSame(cause, failure.cause)
            }
        }

    @Test
    fun anUnrelatedCallbackFailureStillReachesTheLoopAfterClose() =
        runTest {
            val eventLoop = JsEventLoop(coroutineContext)
            val webView = callbackWebView { error("Unexpected nested request") }
            testJsWebViewContext { webView }.use { context ->
                context.core.eventLoop = eventLoop
                context.createFunction {
                    context.closeAsync()
                    error("callback failed")
                }
                webView.onMessage("""["f",1,0,["h",0],[]]""")
                val failure = assertFailsWith<IllegalStateException> { withTimeout(1_000) { eventLoop.runAndComplete() } }
                assertEquals("callback failed", failure.message)
            }
        }

    @Test
    fun closingContextDiscardsQueuedReleasesWithoutFlushing() {
        val webView =
            FakeJsWebView { script ->
                requestIdRegex.find(script)?.let {
                    onMessage("""["r",${it.groupValues[1]},["h",7]]""")
                }
            }
        val context = testJsWebViewContext { webView }
        context.evaluateScript("({})").close()
        val scriptCount = webView.scripts.size

        context.close()

        assertEquals(scriptCount + 1, webView.scripts.size)
        assertEquals(jsWebViewDisposeRuntimeScript, webView.scripts.last())
        assertTrue(webView.isClosed)
    }

    @Test
    fun doesNotReleaseHandlesWhileClosingContext() {
        val webView =
            FakeJsWebView { script ->
                requestIdRegex.find(script)?.let {
                    onMessage("""["r",${it.groupValues[1]},["h",7]]""")
                }
            }
        val context = testJsWebViewContext { webView }
        context.evaluateScript("({})")
        val scriptCount = webView.scripts.size

        context.close()

        assertEquals(scriptCount + 1, webView.scripts.size)
        assertEquals(jsWebViewDisposeRuntimeScript, webView.scripts.last())
    }

    @Test
    fun closeCancelsPendingRequestsAndClosesWebView() =
        runTest {
            val evaluated = CompletableDeferred<Unit>()
            val webView =
                FakeJsWebView { script ->
                    if (requestIdRegex.containsMatchIn(script)) {
                        evaluated.complete(Unit)
                    }
                }
            val context = testJsWebViewContext { webView }
            val result =
                async(Dispatchers.Default) {
                    runCatching {
                        context.evaluateScript("new Promise(() => {})")
                    }
                }

            evaluated.await()
            context.close()

            val failure = assertIs<JsContextClosedException>(result.await().exceptionOrNull())
            assertEquals(context.id, failure.contextId)
            assertTrue(webView.isClosed)
        }

    @Test
    fun closeAsyncCancelsPendingProtocolRequest() =
        runTest {
            val evaluated = CompletableDeferred<Unit>()
            val webView =
                FakeJsWebView { script ->
                    if (requestIdRegex.containsMatchIn(script)) {
                        evaluated.complete(Unit)
                    }
                }
            val context = testJsWebViewContext { webView }
            val result =
                async(Dispatchers.Default) {
                    runCatching { context.evaluateScript("new Promise(() => {})") }
                }

            evaluated.await()
            val closeJob = context.closeAsync()

            val failure = result.await().exceptionOrNull()
            assertIs<JsContextClosedException>(failure)
            assertEquals(context.id, failure.contextId)
            assertEquals("JsContext is closed", failure.message)
            closeJob.join()
            assertTrue(closeJob.isCompleted)
        }

    @Test
    fun customWebViewCloseImplementationControlsDisposal() {
        var wasDisposed = false
        val webView =
            FakeJsWebView(
                onEvaluate = { script ->
                    requestIdRegex.find(script)?.let {
                        onMessage("""["r",${it.groupValues[1]},["u"]]""")
                    }
                },
                onClose = { wasDisposed = true },
            )
        val context = testJsWebViewContext { webView }

        context.evaluateScript("undefined")
        context.close()

        assertTrue(wasDisposed)
        assertFalse(webView.isClosed)
    }

    private class FakeJsWebView(
        private val onClose: FakeJsWebView.() -> Unit = { isClosed = true },
        private val onEvaluate: FakeJsWebView.(String) -> Unit = {},
    ) : TestJsWebView() {
        val scripts = mutableListOf<String>()
        var isClosed = false

        override fun evaluateJavaScript(script: String) {
            scripts += script
            onEvaluate(script)
        }

        override fun close() {
            onClose()
        }
    }

    private companion object {
        val requestIdRegex = Regex(""",(\d+)\);$""")
    }
}
