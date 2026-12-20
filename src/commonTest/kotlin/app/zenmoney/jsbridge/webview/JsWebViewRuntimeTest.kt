package app.zenmoney.jsbridge.webview

import app.zenmoney.jsbridge.JsContext
import app.zenmoney.jsbridge.JsString
import kotlin.test.Test
import kotlin.test.assertEquals

class JsWebViewRuntimeTest {
    @Test
    fun readOnlyLegacyGlobalAndNativeChannelCleanupPreserveTheRuntime() {
        for (appleChannel in listOf(false, true)) {
            for (accessor in listOf(false, true)) {
                assertEquals(
                    "ok",
                    evaluateRuntime(
                        """
                        const bridge = $JS_WEB_VIEW_BRIDGE;
                        check(!Object.getOwnPropertyNames(globalThis).some(name => globalThis[name] === bridge),
                            "bridge must not be exposed as a string-named global");
                        delete globalThis.__appZenmoneyJsBridge;
                        delete globalThis.$JS_WEB_VIEW_ANDROID_INTERFACE;
                        delete globalThis.webkit;
                        nativeChannel.postMessage = () => { throw new Error("replaced native method"); };
                        bridge.dispatch(["w", "40 + 2"], 1);
                        check(messages.pop()[2] === 42, "evaluation must survive native global cleanup");
                        bridge.dispatch(["f", 7], 2);
                        const created = messages.pop();
                        check(created[0] === "r" && created[2][0] === "h", "function registration must survive cleanup");
                        bridge.dispatch(["s", 0, "callbackAfterCleanup", created[2]], 3);
                        messages.pop();
                        callbackAfterCleanup(43);
                        const callback = messages.pop();
                        check(callback[0] === "f" && callback[4][0] === 43, "callback must use captured native channel");
                        bridge.dispatch(["+", callback[1], ["u"]]);
                        return "ok";
                        """.trimIndent(),
                        beforeRuntime =
                            """
                            Object.defineProperty(globalThis, '__appZenmoneyJsBridge', $accessor
                                ? { configurable: true, get() { return undefined; } }
                                : { configurable: true, writable: false, value: undefined });
                            """.trimIndent(),
                        appleChannel = appleChannel,
                    ),
                )
            }
        }
    }

    @Test
    fun acornRejectsInvalidScriptsBeforeNativeExecution() {
        assertEquals(
            "ok",
            evaluateRuntime(
                """
                const bridge = $JS_WEB_VIEW_BRIDGE;
                const invalidScripts = ["let = ;", "let x; let x;", "return 42;", "const f = () => { let = ; }"];
                for (let index = 0; index < invalidScripts.length; index++) {
                    const requestId = index + 1;
                    bridge.dispatch(["w", "globalThis.__invalidScriptRan = true; " + invalidScripts[index]], requestId);
                    check(nativeExecutions === 0, "Acorn errors must not request native execution");
                    check(messages.length === 1, "parsing must send exactly one final error response");
                    const response = messages.pop();
                    check(response[0] === "e" && response[1] === requestId, "parsing must fail the original request");
                    bridge.dispatch(["s", 0, "__syntaxError", response[2]], 20);
                    messages.pop();
                    check(__syntaxError.name === "SyntaxError", "preserve the Acorn syntax error");
                    check(globalThis.__invalidScriptRan === undefined, "invalid source must have no side effects");
                }
                bridge.dispatch(["w", "42"], 30);
                const success = messages.pop();
                check(nativeExecutions === 1 && success[0] === "r" && success[2] === 42, "valid source must still execute");
                bridge.dispatch(["w", "throw 7"], 31);
                const failure = messages.pop();
                check(nativeExecutions === 2 && failure[0] === "e" && failure[2] === 7, "runtime errors require execution");
                return "ok";
                """.trimIndent(),
            ),
        )
    }

    @Test
    fun withStatementsPreserveCompletionsAndReleaseTemporaryState() {
        assertEquals(
            "ok",
            evaluateRuntime(
                """
                const bridge = $JS_WEB_VIEW_BRIDGE;
                Object.defineProperty(globalThis, "__appZenmoneyCompletionState1", { value: 123, configurable: true });
                const keys = Object.getOwnPropertyNames(globalThis).join("\n");
                const proxy = "new Proxy({}, { has: () => true, get: () => 0 })";
                const scripts = [
                    "with (" + proxy + ") 42;",
                    "with (" + proxy + ") { try { 42; } finally { 7; } }",
                    "with (" + proxy + ") { try { throw 42; } catch (error) { error; } }",
                    "outer: { with (" + proxy + ") { 42; break outer; } }",
                    "with ({}) with (" + proxy + ") 42;",
                    "with (" + proxy + ") throw 7;"
                ];
                for (const script of scripts) {
                    let expected, failed = false;
                    try { expected = nativeEvaluate("{\n" + script + "\n}"); }
                    catch (error) { expected = error; failed = true; }
                    bridge.dispatch(["w", script], 1);
                    const response = messages.pop();
                    check(response[0] === (failed ? "e" : "r") && response[2] === expected, "with completion differs: " + script);
                    check(Object.getOwnPropertyNames(globalThis).join("\n") === keys, "temporary state must be removed on success and failure");
                    check(globalThis.__appZenmoneyCompletionState1 === 123, "existing page properties must be preserved");
                }
                return "ok";
                """.trimIndent(),
            ),
        )
    }

    @Test
    fun nativeEvaluationPreservesScriptCompletionValues() {
        assertEquals(
            "ok",
            evaluateRuntime(
                """
                const bridge = $JS_WEB_VIEW_BRIDGE;
                const scripts = [
                    "", ";", "42;", "(42); // trailing comment", "1; var x;", "1; let x;",
                    "1; {}", "1; { 2; var x; }", "1; if (false) 2", "1; if (true) {}",
                    "1; if (true) 2; else 3", "1; while (false) 2", "1; for (let i=0; i<3; i++) i",
                    "1; for (const x of [2, 3]) x", "for (let i=0; i<3; i++) { i; if (i === 1) break; }",
                    "1; label: {}", "outer: inner: for (let i=0; i<2; i++) { i; continue outer; }",
                    "outer: for (let i=0; i<2; i++) { 42; break outer; }",
                    "1; switch (0) { case 1: 2; break; }", "switch (0) { case 0: 2; case 1: 3; }",
                    "1; try {} catch (e) {}", "try { 1; } finally { 2; }", "try { throw 3; } catch (e) { e; }",
                    "try { 1; } finally { try { 2; } finally { 3; } }",
                    "outer: { try { 1; } finally { 2; break outer; } }",
                    "outer: { try { 1; break outer; } finally { 2; } }",
                    "1; with ({x: 42}) x", "1; with ({}) {}",
                    "let Symbol = 42; Symbol;", "const Symbol = null; 43;",
                    "let undefined = 42; if (false) 7;", "let undefined = 42; while (false) 7;",
                    "let undefined = 42; try {} finally {}", "let undefined = 42; try { throw 7; } catch (error) {}",
                    "let undefined = 42; switch (0) {}", "let undefined = 42; with ({}) {}",
                    "const pattern = /[;{}]/; pattern.test(';')", "`a;\u0024{1 + 2}`",
                    "1\n2", "(function () { return 42; })()", "let x = 1; (() => ++x)()",
                    "var __appZenmoneyCompletionValue = 42; __appZenmoneyCompletionValue",
                    "var \\u005f_appZenmoneyCompletionValue = 43; \\u005f_appZenmoneyCompletionValue",
                    "1; function f() {}", "1; class C {}", "1; debugger;"
                ];
                for (const script of scripts) {
                    const expected = nativeEvaluate("{\n" + script + "\n}");
                    bridge.dispatch(["w", script], 1);
                    const response = messages.pop();
                    check(response[0] === "r", "evaluation failed: " + script);
                    const expectedWire = expected === undefined ? '["u"]' : JSON.stringify(expected);
                    check(JSON.stringify(response[2]) === expectedWire, "completion differs: " + script);
                }
                return "ok";
                """.trimIndent(),
            ),
        )
    }

    @Test
    fun disposeCallbacksRunOnceAndFailuresDoNotPreventRuntimeCleanup() {
        assertEquals(
            "ok",
            evaluateRuntime(
                """
                const bridge = $JS_WEB_VIEW_BRIDGE;
                bridge.dispatch(["f", 1], 1);
                bridge.dispatch(["s", 0, "__callback", messages.pop()[2]], 2);
                __callback({}).catch(() => {});
                const state = __diagnostics;
                check(state.pendingJsCallbacks.size === 1, "test must have a pending native callback");
                const calls = [];
                let handlesAvailableDuringDispose = false;
                bridge.addDisposeCallback(() => {
                    calls.push("first");
                    handlesAvailableDuringDispose = state.objectByHandle.size > 0;
                });
                const unregister = bridge.addDisposeCallback(() => calls.push("removed"));
                unregister();
                unregister();
                bridge.addDisposeCallback(() => {
                    calls.push("failure");
                    throw new Error("cleanup callback failed");
                });
                bridge.addDisposeCallback(() => calls.push("last"));

                bridge.dispose();
                bridge.dispose();

                check(calls.join(",") === "first,failure,last", "registered callbacks must run only once");
                check(handlesAvailableDuringDispose, "dispose callbacks must run before handles are cleared");
                check(state.pendingJsCallbacks.size === 0, "failure must not prevent native callback cleanup");
                check(state.objectByHandle.size === 0, "failure must not prevent object cleanup");
                check(state.refCountByHandle.size === 0, "failure must not prevent reference count cleanup");
                check(state.unpublishedHandles.size === 0, "failure must not prevent transit handle cleanup");
                let lateCalls = 0;
                const unregisterLate = bridge.addDisposeCallback(() => { lateCalls++; });
                unregisterLate();
                bridge.dispose();
                check(lateCalls === 1, "registration after disposal must clean up immediately");
                return "ok";
                """.trimIndent(),
                inspectHandles = true,
            ),
        )
    }

    @Test
    fun callbackRetainsThisAndRepeatedArgumentsUntilBothOwnersRelease() {
        assertEquals(
            "ok",
            evaluateRuntime(
                """
                const bridge = $JS_WEB_VIEW_BRIDGE;
                bridge.dispatch(["f", 1], 1);
                bridge.dispatch(["s", 0, "__callback", messages.pop()[2]], 2);
                for (const completion of ["+", "-"]) {
                    for (const nativeFirst of [true, false]) {
                        globalThis.__value = {};
                        __callback.call(__value, __value, null, __value).catch(() => {});
                        const callback = messages.pop();
                        const encoded = callback[3];
                        const handle = encoded[1] % 4294967296;
                        const isRetained = () => {
                            bridge.dispatch(["s", 0, "__probe", encoded], 3);
                            return __probe === __value;
                        };
                        const release = () => bridge.dispatch(["r*", [handle, -1]]);
                        const complete = () => bridge.dispatch([completion, callback[1], encoded]);
                        check(isRetained(), "callback arguments must be retained");
                        if (nativeFirst) release(); else complete();
                        check(isRetained(), "the remaining owner must keep this and repeated arguments alive");
                        if (nativeFirst) complete(); else release();
                        check(!isRetained(), "the last release must remove the handle");
                    }
                }
                return "ok";
                """.trimIndent(),
            ),
        )
    }

    @Test
    fun overlappingCallbacksKeepIndependentRetainsWhenNativeReacquiresHandle() {
        assertEquals(
            "ok",
            evaluateRuntime(
                """
                const bridge = $JS_WEB_VIEW_BRIDGE;
                bridge.dispatch(["f", 1], 1);
                bridge.dispatch(["s", 0, "__callback", messages.pop()[2]], 2);
                for (const reacquire of [false, true]) {
                    globalThis.__value = {};
                    __callback(__value).catch(() => {});
                    const first = messages.pop();
                    __callback(__value).catch(() => {});
                    const second = messages.pop();
                    const encoded = first[4][0];
                    const handle = encoded[1] % 4294967296;
                    const isRetained = () => {
                        bridge.dispatch(["s", 0, "__probe", encoded], 3);
                        return __probe === __value;
                    };
                    bridge.dispatch(["r*", [handle, -1]]);
                    if (reacquire) {
                        bridge.dispatch(["w", "__value"], 4);
                        check(messages.pop()[2][1] === encoded[1], "re-export must preserve the handle");
                        bridge.dispatch(["r*", [handle, 1]]);
                    }
                    bridge.dispatch(["-", first[1], "failure"]);
                    check(isRetained(), "the second callback must retain its arguments");
                    bridge.dispatch(["+", second[1], encoded]);
                    check(isRetained() === reacquire, "native ownership must be independent of callback retains");
                    if (reacquire) bridge.dispatch(["r*", [handle, -1]]);
                    check(!isRetained(), "all owners have released the object");
                }
                return "ok";
                """.trimIndent(),
            ),
        )
    }

    @Test
    fun nativeRetainSurvivesAnOlderNativeReleaseInFlight() {
        assertEquals(
            "ok",
            evaluateRuntime(
                """
                const bridge = $JS_WEB_VIEW_BRIDGE;
                bridge.dispatch(["f", 1], 1);
                bridge.dispatch(["s", 0, "__callback", messages.pop()[2]], 2);
                globalThis.__value = {};
                bridge.dispatch(["w", "__value"], 3);
                const encoded = messages.pop()[2];
                const handle = encoded[1] % 4294967296;
                __callback(__value).catch(() => {});
                const callback = messages.pop();
                // The previous wrapper closes before native receives the already posted callback.
                bridge.dispatch(["r*", [handle, -1]]);
                bridge.dispatch(["r*", [handle, 1]]);
                // Native escapes the new argument wrapper and completes its callback.
                bridge.dispatch(["+", callback[1], ["u"]]);
                bridge.dispatch(["s", 0, "__probe", encoded], 4);
                check(__probe === __value, "escaped native wrapper must survive callback completion");
                bridge.dispatch(["r*", [handle, -1]]);
                bridge.dispatch(["s", 0, "__probe", encoded], 5);
                check(__probe === undefined, "closing the escaped wrapper must remove the handle");
                return "ok";
                """.trimIndent(),
            ),
        )
    }

    @Test
    fun reexportDoesNotAddReferencesAndGlobalHandleNeedsNoRetain() {
        assertEquals(
            "ok",
            evaluateRuntime(
                """
                const bridge = $JS_WEB_VIEW_BRIDGE;
                globalThis.__value = {};
                bridge.dispatch(["w", "__value"], 1);
                const encoded = messages.pop()[2];
                const handle = encoded[1] % 4294967296;
                bridge.dispatch(["w", "__value"], 2);
                check(messages.pop()[2][1] === encoded[1], "aliases must share a handle");
                bridge.dispatch(["r*", [handle, -1]]);
                bridge.dispatch(["s", 0, "__probe", encoded], 3);
                check(__probe === undefined, "re-export must not add another implicit retain");
                bridge.dispatch(["r*", [0, 1]]);
                bridge.dispatch(["r*", [0, -1]]);
                bridge.dispatch(["s", 0, "__probe", ["h", 0]], 4);
                check(__probe === globalThis, "global handle must remain available");
                return "ok";
                """.trimIndent(),
            ),
        )
    }

    @Test
    fun zeroRefCountBatchPreservesOwnedValuesAndReleasesUnownedTransitValues() {
        assertEquals(
            "ok",
            evaluateRuntime(
                """
                const bridge = $JS_WEB_VIEW_BRIDGE;
                globalThis.__value = {};
                bridge.dispatch(["w", "__value"], 1);
                const encoded = messages.pop()[2];
                const handle = encoded[1] % 4294967296;
                bridge.dispatch(["r*", [handle, 0]]);
                bridge.dispatch(["s", 0, "__probe", encoded], 2);
                check(__probe === __value, "cancelled release/retain must preserve native ownership");

                bridge.dispatch(["r*", [handle, -1]]);
                bridge.dispatch(["w", "__value"], 3);
                check(messages.pop()[2][1] === encoded[1], "re-export must preserve the handle");
                bridge.dispatch(["s", 0, "__probe", encoded], 4);
                check(__probe === __value, "re-export must hold the value in transit before native responds");
                // Native reacquires and immediately closes the wrapper before sending another request.
                bridge.dispatch(["r*", [handle, 0]]);
                bridge.dispatch(["s", 0, "__probe", encoded], 5);
                check(__probe === undefined, "cancelled retain/release must clean up the unowned transit value");
                return "ok";
                """.trimIndent(),
            ),
        )
    }

    @Test
    fun nativeEvaluationPreservesNestedErrorsAndGlobalDeclarations() {
        assertEquals(
            "ok",
            evaluateRuntime(
                """
                const bridge = $JS_WEB_VIEW_BRIDGE;
                const evaluate = (script, id) => {
                    bridge.dispatch(["w", script], id);
                    return messages.pop();
                };
                const assertNoErrorSlot = () => check(
                    !Object.prototype.hasOwnProperty.call(globalThis, "__appZenmoneyEvalError"),
                    "eval must remove its temporary error slot"
                );
                check(evaluate("throw null", 1)[2] === null, "null must remain a thrown value");
                assertNoErrorSlot();
                check(evaluate("throw undefined", 2)[0] === "e", "undefined must remain an error");
                assertNoErrorSlot();
                check(evaluate("let = ;", 3)[0] === "e", "syntax errors must be reported");
                assertNoErrorSlot();
                check(evaluate("var __globalEvalValue = 41; __globalEvalValue + 1", 4)[2] === 42, "global eval semantics");
                check(__globalEvalValue === 41, "var must remain global");

                // The inner request posts its error before the outer request completes successfully.
                const nested = "$JS_WEB_VIEW_BRIDGE.dispatch(['w', 'throw 7'], 6); 42";
                check(evaluate(nested, 5)[2] === 42, "inner failure must not fail the outer eval");
                check(messages.pop()[2] === 7, "inner failure must retain its own value");
                assertNoErrorSlot();
                globalThis.__appZenmoneyEvalError = undefined;
                check(evaluate("42", 9)[2] === 42, "stale error state must not affect success");
                check(Object.prototype.hasOwnProperty.call(globalThis, "__appZenmoneyEvalError"), "preserve existing slot");
                return "ok";
                """.trimIndent(),
            ),
        )
    }

    @Test
    fun throwingPromiseGetterDoesNotPreventRuntimeInstallationOrThenableDetection() {
        assertEquals(
            "ok",
            evaluateRuntime(
                """
                const bridge = $JS_WEB_VIEW_BRIDGE;
                bridge.dispatch(["w", "21 * 2"], 1);
                check(messages.pop()[2] === 42, "ordinary evaluation must still work");
                bridge.dispatch(["w", "({ then(resolve) { resolve(42); } })"], 2);
                const [tag, request, value] = messages.pop();
                check(tag === "r" && request === 2 && value[0] === "h", "missing thenable handle");
                check(Math.floor(value[1] / 4294967296) === ${JsWebViewProtocolHandleType.PROMISE.code}, "expected promise");
                return "ok";
                """.trimIndent(),
                beforeRuntime =
                    """
                    Object.defineProperty(globalThis, "Promise", {
                        configurable: true,
                        get() { throw new Error("blocked Promise"); }
                    });
                    """.trimIndent(),
            ),
        )
    }

    @Test
    fun postedCallDoesNotExportItsResultOrSendAReply() {
        assertEquals(
            "ok",
            evaluateRuntime(
                """
                const bridge = $JS_WEB_VIEW_BRIDGE;
                bridge.dispatch(["w", "(x => { globalThis.postedValue = x; return {}; })"], 1);
                const handle = messages.pop()[2][1] % 4294967296;
                const baseline = __diagnostics.objectByHandle.size;
                bridge.dispatch(["c", handle, null, [42]]);
                check(globalThis.postedValue === 42, "call must run with its arguments");
                check(messages.length === 0, "posted calls have no reply");
                check(__diagnostics.objectByHandle.size === baseline, "unused result must not retain an object");
                return "ok";
                """.trimIndent(),
                inspectHandles = true,
            ),
        )
    }

    @Test
    fun dispatchedCallsRetainOnlyObjectResultsUntilDeliveryAndRollBackFailedPosts() {
        assertEquals(
            "ok",
            evaluateRuntime(
                """
                const bridge = $JS_WEB_VIEW_BRIDGE;
                const { objectByHandle, refCountByHandle, unpublishedHandles } = __diagnostics;
                bridge.dispatch(["w", "(x => x || {})"], 1);
                const fn = messages.pop()[2][1] % 4294967296;
                const baseline = objectByHandle.size;
                bridge.dispatch(["c", fn, null, [42], true], 2);
                check(messages.pop()[0] === "r", "primitive results must not carry a reference");
                bridge.dispatch(["c", fn, null, [], true], 3);
                const [tag, id, result] = messages.pop();
                const handle = result[1] % 4294967296;
                check(tag === "R" && id === 3 && refCountByHandle.get(handle) === 2, "missing transit reference");
                bridge.dispatch(["r*", [handle, -2]]);
                postFailure = true;
                try { bridge.dispatch(["c", fn, null, [], true], 4); } catch (_) {}
                check(objectByHandle.size === baseline, "failed post leaked an object");
                check(refCountByHandle.size === 1 && unpublishedHandles.size === 0, "failed post leaked a reference");
                return "ok";
                """.trimIndent(),
                inspectHandles = true,
            ),
        )
    }

    @Test
    fun promiseCreationPublishesAllHandlesInOneReply() {
        assertEquals(
            "ok",
            evaluateRuntime(
                """
                const bridge = $JS_WEB_VIEW_BRIDGE;
                const { objectByHandle, refCountByHandle, unpublishedHandles } = __diagnostics;
                const baseline = objectByHandle.size;
                bridge.dispatch(["p"], 42);
                check(messages.length === 1, "promise creation must post exactly one reply");
                const [tag, request, resolve, reject, promise] = messages.pop();
                check(tag === "p" && request === 42, "reply must identify the request");
                const handles = [resolve, reject, promise].map(value => value[1] % 4294967296);
                check(typeof objectByHandle.get(handles[0]) === "function", "missing resolve");
                check(typeof objectByHandle.get(handles[1]) === "function", "missing reject");
                check(objectByHandle.get(handles[2]) instanceof Promise, "missing promise");
                check(unpublishedHandles.size === 0, "all handles must be published");
                bridge.dispatch(["r*", [handles[0], -1, handles[1], -1, handles[2], -1]]);
                check(objectByHandle.size === baseline && refCountByHandle.size === 0, "all handles must be releasable");
                return "ok";
                """.trimIndent(),
                inspectHandles = true,
            ),
        )
    }

    @Test
    fun failedCallbackEncodingAndPostingRollBackPendingCallbacksAndHandles() {
        assertEquals(
            "ok",
            evaluateRuntime(
                """
                const bridge = $JS_WEB_VIEW_BRIDGE;
                bridge.dispatch(["f", 1], 1);
                bridge.dispatch(["s", 0, "__callback", messages.pop()[2]], 2);
                messages.length = 0;
                const { pendingJsCallbacks, objectByHandle, refCountByHandle, unpublishedHandles } = __diagnostics;
                const baselineObjects = objectByHandle.size;
                const baselineRefs = refCountByHandle.size;
                const checkClean = () => {
                    check(pendingJsCallbacks.size === 0, "failed callback must not remain pending");
                    check(objectByHandle.size === baselineObjects, "failed transfer must not retain objects");
                    check(refCountByHandle.size === baselineRefs, "failed transfer must not retain counts");
                    check(unpublishedHandles.size === 0, "failed transfer must clear handles pending send");
                };
                for (let i = 0; i < 1000; i++) {
                    __callback(Symbol("unsupported")).catch(() => {});
                    __callback.call({}, {}, {}, Symbol("unsupported")).catch(() => {});
                }
                check(messages.length === 0, "encoding failure must not post a callback");
                checkClean();

                const value = {};
                __callback(value, Symbol("unsupported")).catch(() => {});
                __callback(value).catch(() => {});
                const callback = messages.pop();
                check(callback[5] === 1, "failed encoding must not consume a call number");
                const handle = callback[4][0][1] % 4294967296;
                check(refCountByHandle.get(handle) === 2, "retry needs the implicit native and temporary callback references");
                bridge.dispatch(["+", callback[1], ["u"]]);
                bridge.dispatch(["r*", [handle, -1]]);
                checkClean();

                // Previously exported handles keep their identity after a failed re-export.
                globalThis.__value = value;
                bridge.dispatch(["w", "__value"], 3);
                const reexported = messages.pop()[2][1] % 4294967296;
                check(reexported === handle, "published handle identity must survive native release");
                bridge.dispatch(["r*", [handle, 0]]);
                __callback(value, Symbol("unsupported")).catch(() => {});
                checkClean();

                postFailure = true;
                try {
                    __callback.call({}, {}, {}).catch(() => {});
                    checkClean();
                    try { bridge.dispatch(["w", "({})"], 4); } catch (_) {}
                    checkClean();
                    try { bridge.dispatch(["p"], 5); } catch (_) {}
                    checkClean();
                } finally {
                    postFailure = false;
                }
                bridge.dispatch(["f", 2], 6);
                bridge.dispatch(["s", 0, "__notify", messages.pop()[2]], 7);
                bridge.asNotification(__notify)("queued");
                const notification = messages.pop();
                check(notification.length === 5, "notifications must not reserve a place in the idle check");
                __callback();
                const next = messages.pop();
                check(next[5] === 2, "failed posts and notifications must not consume call numbers");
                bridge.dispatch(["e!", false], 8);
                check(messages.pop()[3] === 2, "barrier must include preceding native calls");
                bridge.dispatch(["+", notification[1], ["u"]]);
                bridge.dispatch(["+", next[1], ["u"]]);
                return "ok";
                """.trimIndent(),
                inspectHandles = true,
            ),
        )
    }

    @Test
    fun failedOuterEncodingPreservesHandlesPublishedByReentrantCallback() {
        assertEquals(
            "ok",
            evaluateRuntime(
                """
                const bridge = $JS_WEB_VIEW_BRIDGE;
                bridge.dispatch(["f", 1], 1);
                bridge.dispatch(["s", 0, "__callback", messages.pop()[2]], 2);
                messages.length = 0;
                let entered = false;
                const value = { get then() {
                    if (!entered) {
                        entered = true;
                        __callback(value).catch(() => {});
                    }
                }};
                __callback(value, Symbol("unsupported")).catch(() => {});
                check(messages.length === 1, "only the inner callback should be posted");
                const callback = messages.pop();
                check(callback[5] === 1, "calls must be numbered in post order");
                const handle = callback[4][0][1] % 4294967296;
                const state = __diagnostics;
                check(state.pendingJsCallbacks.size === 1, "only the inner callback should remain pending");
                check(state.unpublishedHandles.size === 0, "inner post must mark the shared handle as sent");
                check(state.refCountByHandle.get(handle) === 2, "outer failure must preserve inner callback and native refs");
                bridge.dispatch(["r*", [handle, -1]]);
                // A malformed completion rejects the callback and still releases its temporary reference.
                bridge.dispatch(["+", callback[1], ["h", "invalid"]]);
                check(state.pendingJsCallbacks.size === 0, "malformed completion must remove the callback");
                check(!state.objectByHandle.has(handle), "malformed completion must release the final reference");
                check(!state.refCountByHandle.has(handle), "malformed completion must remove the count");
                return "ok";
                """.trimIndent(),
                inspectHandles = true,
            ),
        )
    }

    @Test
    fun failedOuterEncodingPreservesUncountedReexportPublishedByNestedRequest() {
        assertEquals(
            "ok",
            evaluateRuntime(
                """
                const bridge = $JS_WEB_VIEW_BRIDGE;
                bridge.dispatch(["f", 1], 1);
                bridge.dispatch(["s", 0, "__callback", messages.pop()[2]], 2);
                let reenter = false;
                globalThis.__value = { get then() {
                    if (reenter) {
                        reenter = false;
                        bridge.dispatch(["w", "__value"], 10);
                    }
                }};
                bridge.dispatch(["w", "__value"], 3);
                const handle = messages.pop()[2][1] % 4294967296;
                bridge.dispatch(["r*", [handle, -1]]);
                messages.length = 0;
                reenter = true;
                __callback(__value, Symbol("unsupported")).catch(() => {});
                const state = __diagnostics;
                check(messages.length === 1 && messages[0][1] === 10, "nested request must send the re-exported handle");
                check(state.pendingJsCallbacks.size === 0, "failed outer callback must not remain pending");
                check(state.unpublishedHandles.size === 0, "nested post must mark the re-exported handle as sent");
                check(!state.refCountByHandle.has(handle), "native retain has not arrived yet");
                check(state.objectByHandle.get(handle) === __value, "outer rollback must preserve the value in transit");
                bridge.dispatch(["r*", [handle, 1]]);
                bridge.dispatch(["s", 0, "__probe", messages[0][2]], 4);
                check(__probe === __value, "nested native owner must be able to use the reacquired handle");
                bridge.dispatch(["r*", [handle, -1]]);
                check(!state.objectByHandle.has(handle), "last native release must remove the handle");
                return "ok";
                """.trimIndent(),
                inspectHandles = true,
            ),
        )
    }

    @Test
    fun scalarTagsIgnoreInheritedToJsonHooks() {
        assertEquals(
            "ok",
            evaluateRuntime(
                """
                const bridge = $JS_WEB_VIEW_BRIDGE;
                const scripts = ["undefined", "NaN", "Infinity", "-Infinity", "-0", "123n"];
                const expected = ['["u"]', '["n","nan"]', '["n","+inf"]', '["n","-inf"]', '["n","-0"]', '["i","123"]'];
                bridge.dispatch(["y+", ["ui8", 1, "AID/"]], 1);
                const bytesHandle = messages.pop()[2][1] % 4294967296;
                for (const prototype of [Object.prototype, Array.prototype]) {
                    const original = Object.getOwnPropertyDescriptor(prototype, "toJSON");
                    let hookCalls = 0;
                    Object.defineProperty(prototype, "toJSON", {
                        configurable: true,
                        get() { hookCalls++; throw new Error("inherited toJSON must not run"); },
                    });
                    const responses = [];
                    try {
                        for (let index = 0; index < scripts.length; index++) {
                            bridge.dispatch(["w", scripts[index]], index + 2);
                            responses.push(messages.pop());
                        }
                        bridge.dispatch(["y?", bytesHandle], 10);
                        responses.push(messages.pop());
                    } finally {
                        if (original) Object.defineProperty(prototype, "toJSON", original);
                        else delete prototype.toJSON;
                    }
                    check(hookCalls === 0, "protocol serialization must not inspect inherited toJSON");
                    for (let index = 0; index < expected.length; index++) {
                        check(responses[index][0] === "r", "scalar evaluation must succeed");
                        check(JSON.stringify(responses[index][2]) === expected[index], "preserve scalar tag " + scripts[index]);
                    }
                    check(JSON.stringify(responses[expected.length][2]) === '["ui8",1,"AID/"]', "preserve binary tag");
                }
                return "ok";
                """.trimIndent(),
            ),
        )
    }

    private fun evaluateRuntime(
        body: String,
        inspectHandles: Boolean = false,
        beforeRuntime: String = "",
        appleChannel: Boolean = false,
    ): String =
        JsContext().use { context ->
            val runtime =
                if (inspectHandles) {
                    jsWebViewRuntimeScript.replace(
                        "const unpublishedHandles = new Set();",
                        "const unpublishedHandles = new Set(); " +
                            "globalThis.__diagnostics = { pendingJsCallbacks, objectByHandle, refCountByHandle, unpublishedHandles };",
                    )
                } else {
                    jsWebViewRuntimeScript
                }
            (
                context.evaluateScript(
                    """
                    (() => {
                        globalThis.window = globalThis;
                        const messages = [];
                        const nativeEvaluate = globalThis.eval;
                        let nativeExecutions = 0;
                        let postFailure = false;
                        const nativeChannel = {
                            postMessage(message) {
                                if (postFailure) throw new Error("post failed");
                                if (this !== nativeChannel) throw new Error("incorrect native channel receiver");
                                const decoded = JSON.parse(message);
                                if (decoded[0] === "x") {
                                    nativeExecutions++;
                                    (0, nativeEvaluate)(decoded[2]);
                                } else messages.push(decoded);
                            }
                        };
                        if ($appleChannel) {
                            globalThis.webkit = { messageHandlers: { $JS_WEB_VIEW_IOS_HANDLER: nativeChannel } };
                        } else {
                            globalThis.$JS_WEB_VIEW_ANDROID_INTERFACE = nativeChannel;
                        }
                        $beforeRuntime
                        $runtime
                        const check = (condition, message) => { if (!condition) throw new Error(message); };
                        $body
                    })()
                    """.trimIndent(),
                ) as JsString
            ).use { it.toString() }
        }
}
