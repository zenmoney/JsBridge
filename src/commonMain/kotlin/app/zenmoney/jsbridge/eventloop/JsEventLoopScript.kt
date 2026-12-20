package app.zenmoney.jsbridge.eventloop

import app.zenmoney.jsbridge.JS_RUNTIME_BRIDGE
import app.zenmoney.jsbridge.JsEventLoopPolicies

internal fun eventLoopScript(
    policies: JsEventLoopPolicies,
    asyncNotifications: Boolean,
): String =
    """
    (() => {
        const runtime = $asyncNotifications ? $JS_RUNTIME_BRIDGE : null;
        // The idle snapshot covers queue and observer changes. Timer registration and
        // cancellation must reach native before the context can report idle.
        const supportsNotifications = runtime && typeof runtime.asNotification === "function";
        const wake = supportsNotifications ? runtime.asNotification(nativeTimerEvent) : nativeTimerEvent;
        const notify = supportsNotifications ? runtime.asNotification(nativeTimerEvent, "oneWay") : nativeTimerEvent;
        const deferredTurn = runtime && typeof runtime.deferResult === "function"
            ? runtime.deferResult(finishTurn) : null;
        // The native dispatcher serializes turns, including the deferred read of their result.
        let currentTimerId;
        let retryTimer;
        let nextId = 0;
        function nextCallbackId () {
            return nextId++;
        }
        function validateCallback (callback) {
            if (typeof callback !== "function") {
                throw new TypeError("The \"callback\" argument must be of type function.");
            }
        }
        const nextTicks = [];
        let nextTickHead = 0;
        const immediates = [];
        function enqueue(queue, callback, args) {
            validateCallback(callback);
            if (isDisposed) throw new Error("JsEventLoop is closed");
            const id = nextCallbackId();
            queue.push({ id, callback, args });
            notifyQueuedCallbacks();
            return id;
        }
        function runCallback(item) {
            item.callback(...item.args);
        }
        function runNextTicks() {
            while (nextTicks.length) {
                // Release each callback before invoking it. A throw must leave the rest in FIFO order.
                const item = nextTicks[nextTickHead];
                nextTicks[nextTickHead++] = undefined;
                if (nextTickHead === nextTicks.length) {
                    nextTicks.length = nextTickHead = 0;
                } else if (nextTickHead >= 1024 && nextTickHead * 2 >= nextTicks.length) {
                    // Bound the unused prefix when callbacks keep appending more work.
                    nextTicks.splice(0, nextTickHead);
                    nextTickHead = 0;
                }
                runCallback(item);
            }
        }
        function createNativeTimerScheduler () {
            const scheduled = new Map();
            // A cancellation can arrive before its registration. Preserve it across
            // child cancellation and include it in the next idle check.
            const notifyCancellation = supportsNotifications
                ? runtime.asNotification(nativeTimerEvent, "ordered") : cancelAfterRegistration;
            function cancelAfterRegistration(registration, event, id) {
                // Without ordered delivery the cancellation must wait for registration.
                if (registration && typeof registration.then === "function") {
                    return registration.then(accepted => accepted && nativeTimerEvent(event, id));
                }
                return nativeTimerEvent(event, id);
            }
            // cancelChildren() can discard a registration. Its acknowledgement cannot run user JS.
            const register = supportsNotifications
                ? runtime.asNotification(nativeTimerEvent, "cancellable") : nativeTimerEvent;
            return {
                has(id) { return scheduled.has(id); },
                release(ids) {
                    for (const id of ids.split(",")) scheduled.delete(Number(id));
                },
                schedule(callback, args, delay, shouldRepeat) {
                    validateCallback(callback);
                    // A synchronous engine reports the original native exception and its cause.
                    if ($asyncNotifications && isDisposed) throw new Error("JsEventLoop is closed");
                    const id = nextCallbackId();
                    shouldRepeat = Boolean(shouldRepeat);
                    const item = { callback, args, shouldRepeat };
                    scheduled.set(id, item);
                    try {
                        // Converting an object can reenter clearInterval before any registration.
                        const delayMs = Math.trunc(Number(delay)) || 0;
                        if (!scheduled.has(id)) return id;
                        const result = register("schedule", id, delayMs);
                        item.registration = result || null;
                        // WebView resolves cancelled native calls with undefined. Rejecting them
                        // would let the rejection observer register another timer after shutdown.
                        if (result && typeof result.then === "function") {
                            result.then(
                                accepted => {
                                    if (!accepted) scheduled.delete(id);
                                    else {
                                        const registered = scheduled.get(id);
                                        if (registered) registered.registration = null;
                                    }
                                },
                                () => scheduled.delete(id),
                            );
                        }
                    } catch (e) {
                        scheduled.delete(id);
                        throw e;
                    }
                    return id;
                },
                remove(id) {
                    if (typeof id !== "number") {
                        return;
                    }
                    const item = scheduled.get(id);
                    if (!item) return;
                    scheduled.delete(id);
                    if (item.registration !== undefined) {
                        ignoreRejection(notifyCancellation(item.registration, "cancel", id));
                    }
                },
                run(id) {
                    const item = scheduled.get(id);
                    if (item === undefined) return;
                    const { callback, args, shouldRepeat } = item;
                    if (!shouldRepeat) scheduled.delete(id);
                    // The callback receives a fresh receiver, never the interval's registration.
                    runCallback({ id, callback, args });
                },
                dispose() { scheduled.clear(); },
            };
        }
        let nativeTimerScheduler = null;
        // A snapshot covers both kinds of notification up to the same revision.
        let stateRevision = 0;
        let observedCallbackCount = 0;
        let areTimerEventsEnabled = false;
        // A pending wakeup can still be suppressed locally. A reported one belongs to the host.
        let queueWakeup = null;
        let isTicking = false;
        let nextTickFailure = null;
        let isDisposed = false;
        let unregister = null;
        const installedProperties = [];
        const observers = [];
        function ignoreNotificationError() {}
        function ignoreRejection (result) {
            if (result && typeof result.catch === 'function') result.catch(ignoreNotificationError);
        }
        function notifyQueuedCallbacks () {
            if (!areTimerEventsEnabled || queueWakeup || isTicking) return;
            queueWakeup = "pending";
            if ($asyncNotifications) notifyAfterRegistration();
            else sendWakeup();
        }
        async function notifyAfterRegistration () {
            // Finish registration, then let direct Promise continuations from the
            // same script cancel the last immediate before posting a wakeup.
            await undefined;
            await undefined;
            if (!hasQueuedCallbacks()) {
                queueWakeup = null;
                return;
            }
            sendWakeup();
        }
        // A completed replacement-only loop skips disposal until the first late wakeup.
        function onWakeupReply (accepted) {
            if (accepted === false) disposeBinding();
        }
        function sendWakeup () {
            if (!areTimerEventsEnabled) return;
            queueWakeup = "reported";
            try {
                const result = runtime && runtime.lastReply
                    ? wake("queued", ++stateRevision, runtime.lastReply) : wake("queued", ++stateRevision);
                if (result && typeof result.then === "function") result.then(onWakeupReply, ignoreNotificationError);
                else onWakeupReply(result);
            } catch (_) { queueWakeup = null; }
        }
        async function retractWakeup () {
            // A replacement in the same script can reuse the reported turn.
            if ($asyncNotifications) await undefined;
            if (!areTimerEventsEnabled || queueWakeup !== "reported" || hasQueuedCallbacks()) return;
            queueWakeup = null;
            try { ignoreRejection(notify("drained", ++stateRevision)); } catch (_) {}
        }
        // Define properties explicitly: assignment can silently ignore read-only placeholders.
        // Observers preserve descriptor flags; replacements make configurable properties writable.
        function installProperty (target, name, value, observed = false) {
            const descriptor = Object.getOwnPropertyDescriptor(target, name);
            if (descriptor ? !descriptor.configurable && !descriptor.writable : !Object.isExtensible(target)) {
                throw new TypeError('Cannot install event loop property ' + name);
            }
            Object.defineProperty(target, name, {
                value,
                writable: observed && descriptor && 'writable' in descriptor ? descriptor.writable : true,
                configurable: descriptor ? descriptor.configurable : true,
                enumerable: descriptor ? descriptor.enumerable : true,
            });
            installedProperties.push({ target, name, value, descriptor, observed });
        }
        function restoreProperties (rollback) {
            for (let i = installedProperties.length - 1; i >= 0; i--) {
                const item = installedProperties[i];
                if (!rollback && !item.observed) continue;
                try {
                    const current = Object.getOwnPropertyDescriptor(item.target, item.name);
                    if (current && current.value === item.value) {
                        if (item.descriptor) Object.defineProperty(item.target, item.name, item.descriptor);
                        else delete item.target[item.name];
                    }
                } catch (_) {} // Frozen observer wrappers continue to delegate after disposal.
            }
        }
        function changeObservedCallbackCount (delta) {
            const hadObservedCallbacks = observedCallbackCount > 0;
            observedCallbackCount += delta;
            const hasObservedCallbacks = observedCallbackCount > 0;
            // Only transitions to or from zero change whether the loop needs to wait.
            if (hadObservedCallbacks === hasObservedCallbacks) return;
            stateRevision++;
            // During a tick the result carries the final state back to native.
            if (areTimerEventsEnabled && !isTicking) notifyObservedCallbacks();
        }
        function notifyObservedCallbacks () {
            try {
                // WebView callbacks return Promises. Observation must preserve scheduler errors.
                ignoreRejection(notify("observe", stateRevision, observedCallbackCount));
            } catch (_) {}
        }
        function createObserver (callbackKey = false, timerFunctions = null) {
            const scheduled = new Map();
            let objectIds;
            let numericIds = false;
            let wideIdClears;
            const registeringIntervals = [];
            let running = 0;
            let previousCount = 0;
            function changed() {
                if (isDisposed) return;
                const count = scheduled.size + running;
                const delta = count - previousCount;
                previousCount = count;
                changeObservedCallbackCount(delta);
            }
            function scheduleOriginal(original, receiver, args) {
                const id = Reflect.apply(original, receiver, args);
                // Remember opaque handles even for string handlers and repeated clears,
                // without keeping the handles alive or disabling numeric ID matching.
                if (timerFunctions) {
                    if (typeof id === 'number') {
                        numericIds = true;
                        if (id !== (id | 0)) {
                            // A custom timeout need not replace the browser's interval API.
                            if (!wideIdClears) wideIdClears = new Set();
                            if (original === timerFunctions[0]) wideIdClears.add(timerFunctions[2]);
                            if (original === timerFunctions[1]) wideIdClears.add(timerFunctions[3]);
                        }
                    } else if ((typeof id === 'object' && id !== null) || typeof id === 'function') {
                        if (!objectIds) objectIds = new WeakSet();
                        objectIds.add(id);
                    }
                }
                return id;
            }
            function normalizeTimerId(original, args) {
                const id = args[0];
                if (scheduled.has(id) || (objectIds && objectIds.has(id))) return;
                if (typeof id === 'symbol' || typeof id === 'bigint') return;
                // Preserve repeated clears of a wide handle. An interval executing during
                // registration may also be clearing an opaque handle we haven't seen yet.
                if (typeof id === 'number' && wideIdClears && wideIdClears.has(original)) return;
                if (registeringIntervals.length && typeof id !== 'string') return;
                // Apply Web IDL conversion once unless the scheduler owns this exact ID.
                const number = +id;
                const key = scheduled.has(number) ? number : number | 0;
                if (typeof id !== 'string' || scheduled.has(key)) args[0] = key;
            }
            const observer = {
                schedule(original, repeat, receiver, args) {
                    const callback = args[0];
                    // Preserve string/TrustedScript handling and CSP checks in the original API.
                    if (isDisposed) return Reflect.apply(original, receiver, args);
                    if (typeof callback !== 'function') return scheduleOriginal(original, receiver, args);
                    let id;
                    let finished = false;
                    let registeringInterval = repeat;
                    let cleared;
                    const wrapped = function () {
                        'use strict';
                        if (isDisposed) return Reflect.apply(callback, this, arguments);
                        // A custom interval can run and clear itself before returning its ID.
                        if (registeringInterval) {
                            if (!cleared) cleared = new Set();
                            registeringIntervals.push(cleared);
                        }
                        running++;
                        changed();
                        try {
                            return Reflect.apply(callback, this, arguments);
                        } finally {
                            if (registeringInterval) registeringIntervals.pop();
                            finished = !repeat;
                            running--;
                            const key = callbackKey ? wrapped : id;
                            if (!repeat && scheduled.get(key) === wrapped) scheduled.delete(key);
                            changed();
                        }
                    };
                    args[0] = wrapped;
                    id = scheduleOriginal(original, receiver, args);
                    registeringInterval = false;
                    if (cleared) {
                        finished = cleared.has(id);
                        cleared = undefined;
                    }
                    // Coercion can dispose the attachment, and a custom scheduler can call back
                    // synchronously. Neither case should leave a phantom pending callback.
                    if (!isDisposed && !finished) {
                        scheduled.set(callbackKey ? wrapped : id, wrapped);
                        changed();
                    }
                    return id;
                },
                clear(original, receiver, args) {
                    if (isDisposed) return Reflect.apply(original, receiver, args);
                    // Even the first browser ID conversion can register the timer being cleared.
                    if (timerFunctions && (numericIds || !objectIds)) normalizeTimerId(original, args);
                    const id = args[0];
                    const callback = scheduled.get(id);
                    // A cross-clear also identifies a function that accepts wide IDs.
                    if (callback && wideIdClears && typeof id === 'number' && id !== (id | 0)) wideIdClears.add(original);
                    const result = Reflect.apply(original, receiver, args);
                    for (const cleared of registeringIntervals) {
                        // The return value will tell us whether the ID was a string or a number.
                        cleared.add(id);
                        if (typeof id === 'string') cleared.add(+id);
                    }
                    // The original clear function can reenter the wrapper and reuse this ID.
                    if (callback && scheduled.get(id) === callback) {
                        scheduled.delete(id);
                        changed();
                    }
                    return result;
                },
                dispose() { scheduled.clear(); },
            };
            observers.push(observer);
            return observer;
        }
        function resolveApiGroup (group, getTarget, names, ifPresent, ifMissing) {
            // These combinations do not need to inspect existing functions.
            if (ifPresent === 'KEEP' && ifMissing === 'SKIP') return { action: 'KEEP' };
            const target = getTarget();
            if (ifPresent === 'REPLACE' && ifMissing === 'INSTALL') return { action: 'REPLACE', target };
            const originals = names.map(name => target && target[name]);
            const missingIndex = originals.findIndex(original => typeof original !== 'function');
            if (missingIndex !== -1) {
                if (ifMissing === 'FAIL') {
                    throw new TypeError('Missing event loop API group ' + group + ': ' + names[missingIndex]);
                }
                return { action: ifMissing === 'INSTALL' ? 'REPLACE' : 'KEEP', target };
            }
            if (ifPresent === 'OBSERVE') {
                names.forEach(name => {
                    const descriptor = Object.getOwnPropertyDescriptor(target, name);
                    if (descriptor && !descriptor.configurable && !descriptor.writable) {
                        throw new TypeError('Cannot observe event loop function ' + name);
                    }
                });
            }
            return { action: ifPresent, target, originals };
        }
        function disposeBinding (rollback = false) {
            if (!isDisposed) {
                isDisposed = true;
                areTimerEventsEnabled = false;
                nextTicks.length = nextTickHead = 0;
                immediates.length = 0;
                nextTickFailure = null;
                if (nativeTimerScheduler) nativeTimerScheduler.dispose();
                // Native completion/detachment already drops the observer's state.
                // Update the snapshot without sending an idle notification back to native.
                changeObservedCallbackCount(-observedCallbackCount);
                if (runtime && typeof runtime.setWorkProbe === 'function') runtime.setWorkProbe(null);
                if (unregister) {
                    try { unregister(); } catch (_) {}
                    unregister = null;
                }
                observers.forEach(observer => observer.dispose());
            }
            restoreProperties(rollback);
            // Replacement functions can outlive their WebView session. Keeping descriptors
            // would retain every previous installation through the original functions.
            installedProperties.length = 0;
        }
        let hasTick;
        try {
            const timers = resolveApiGroup('TIMERS', () => globalThis,
                ['setTimeout', 'setInterval', 'clearTimeout', 'clearInterval'],
                '${policies.timers.ifPresent}',
                '${policies.timers.ifMissing}');
            if (timers.action === 'OBSERVE') {
                const originals = timers.originals;
                const observer = createObserver(false, originals);
                installProperty(globalThis, 'setTimeout', function setTimeout(callback, delay) {
                    'use strict'; return observer.schedule(originals[0], false, this, arguments);
                }, true);
                installProperty(globalThis, 'setInterval', function setInterval(callback, delay) {
                    'use strict'; return observer.schedule(originals[1], true, this, arguments);
                }, true);
                installProperty(globalThis, 'clearTimeout', function clearTimeout(id) {
                    'use strict'; return observer.clear(originals[2], this, arguments);
                }, true);
                installProperty(globalThis, 'clearInterval', function clearInterval(id) {
                    'use strict'; return observer.clear(originals[3], this, arguments);
                }, true);
            } else if (timers.action === 'REPLACE') {
                nativeTimerScheduler = createNativeTimerScheduler();
                installProperty(globalThis, 'clearInterval', function clearInterval (id) {
                    nativeTimerScheduler.remove(id);
                });
                installProperty(globalThis, 'clearTimeout', function clearTimeout (id) {
                    nativeTimerScheduler.remove(id);
                });
                installProperty(globalThis, 'setInterval', function setInterval (callback, delay, ...args) {
                    return nativeTimerScheduler.schedule(callback, args, delay, true);
                });
                installProperty(globalThis, 'setTimeout', function setTimeout (callback, delay, ...args) {
                    return nativeTimerScheduler.schedule(callback, args, delay);
                });
            }
            const immediate = resolveApiGroup('IMMEDIATE', () => globalThis, ['setImmediate', 'clearImmediate'],
                '${policies.immediate.ifPresent}',
                '${policies.immediate.ifMissing}');
            if (immediate.action === 'OBSERVE') {
                const originals = immediate.originals;
                const observer = createObserver();
                installProperty(globalThis, 'setImmediate', function setImmediate(callback) {
                    'use strict'; return observer.schedule(originals[0], false, this, arguments);
                }, true);
                installProperty(globalThis, 'clearImmediate', function clearImmediate(id) {
                    'use strict'; return observer.clear(originals[1], this, arguments);
                }, true);
            } else if (immediate.action === 'REPLACE') {
                installProperty(globalThis, 'clearImmediate', function clearImmediate (id) {
                    const index = immediates.findIndex(item => item.id === id);
                    if (index < 0) return;
                    immediates.splice(index, 1);
                    if (queueWakeup === "reported" && !hasQueuedCallbacks()) retractWakeup();
                });
                installProperty(globalThis, 'setImmediate', function setImmediate (callback, ...args) {
                    return enqueue(immediates, callback, args);
                });
            }
            const nextTick = resolveApiGroup('NEXT_TICK', () => globalThis.process, ['nextTick'],
                '${policies.nextTick.ifPresent}',
                '${policies.nextTick.ifMissing}');
            if (nextTick.action === 'OBSERVE') {
                const process = nextTick.target;
                const originals = nextTick.originals;
                // nextTick has no cancellation handle; each callback needs its own registry key.
                const observer = createObserver(true);
                installProperty(process, 'nextTick', function nextTick(callback) {
                    'use strict'; return observer.schedule(originals[0], false, this, arguments);
                }, true);
            } else if (nextTick.action === 'REPLACE') {
                const existingProcess = nextTick.target;
                const process = existingProcess == null ? {} : existingProcess;
                if (typeof process !== 'object' && typeof process !== 'function') {
                    throw new TypeError('Cannot install event loop property process');
                }
                if (existingProcess == null) installProperty(globalThis, 'process', process);
                installProperty(process, 'nextTick', function nextTick (callback, ...args) {
                    enqueue(nextTicks, callback, args);
                });
            }
            hasTick = timers.action === 'REPLACE' ||
                immediate.action === 'REPLACE' || nextTick.action === 'REPLACE';
            // A supplied WebView can outlive the context. Runtime disposal must also
            // release queued callbacks and timers when all installed APIs are replacements.
            if (observers.length > 0 || (hasTick && runtime)) {
                const bridge = runtime || $JS_RUNTIME_BRIDGE;
                if (bridge && typeof bridge.addDisposeCallback === 'function') {
                    unregister = bridge.addDisposeCallback(disposeBinding);
                    if (hasTick && runtime && typeof runtime.setWorkProbe === 'function') {
                        // The reply can precede both the notification and its delivery to Kotlin.
                        runtime.setWorkProbe(() => queueWakeup !== null && hasQueuedCallbacks());
                    }
                }
            }
        } catch (error) {
            disposeBinding(true);
            throw error;
        }
        // Accessors can schedule callbacks and then throw. Publish observation only after
        // installation succeeds. The first snapshot accounts for earlier registrations.
        areTimerEventsEnabled = !isDisposed;
        if (hasQueuedCallbacks()) notifyQueuedCallbacks();
        function hasQueuedCallbacks () {
            return nextTickFailure !== null || nextTicks.length > 0 || immediates.length > 0;
        }
        // nextTick callbacks run before Promise jobs. Their errors belong to run(), even
        // when a timer job drains them before returning to the engine.
        function runTimerNextTicks () {
            if (nextTickFailure !== null || nextTicks.length === 0) return false;
            try {
                runNextTicks();
            } catch (error) {
                nextTickFailure = { error };
            }
            return true;
        }
        function runQueuedCallbacks () {
            if (nextTickFailure !== null) {
                const failure = nextTickFailure;
                nextTickFailure = null;
                throw failure.error;
            }
            if (nextTicks.length === 0 && immediates.length > 0) runCallback(immediates.shift());
            runNextTicks();
        }
        function finishTurn () {
            const queued = hasQueuedCallbacks();
            queueWakeup = queued ? "reported" : null;
            // clearInterval may still be in transit. Only a live timer needs another call.
            const pending = currentTimerId !== undefined && nativeTimerScheduler.has(currentTimerId);
            return encodeState(queued, pending ? (retryTimer ? 2 : 4) : 0);
        }
        function tick (timerId) {
            const hadObservedCallbacks = observedCallbackCount > 0;
            isTicking = true;
            queueWakeup = null;
            try {
                currentTimerId = timerId;
                retryTimer = false;
                if (timerId === undefined) {
                    runQueuedCallbacks();
                } else if (runTimerNextTicks()) {
                    // Report the drained queue even if a nextTick cancels the timer before retry.
                    retryTimer = true;
                } else {
                    nativeTimerScheduler.run(timerId);
                    runTimerNextTicks();
                }
                // A direct Promise continuation can enqueue or cancel the next callback.
                // Deeper chains can still send a wakeup after finishTurn runs.
                if (deferredTurn) {
                    queueWakeup = "pending";
                    return deferredTurn;
                }
                return finishTurn();
            } catch (error) {
                // A failed tick returns no snapshot. Publish any change to the observer's
                // pending state before a retry can wait on an already cancelled callback.
                isTicking = false;
                if (areTimerEventsEnabled && hadObservedCallbacks !== (observedCallbackCount > 0)) notifyObservedCallbacks();
                if (hasQueuedCallbacks()) notifyQueuedCallbacks();
                throw error;
            } finally {
                isTicking = false;
            }
        }
        function encodeState (needsTurn, timerState = 0) {
            const revision = observedCallbackCount > 0 ? stateRevision : -stateRevision;
            return revision * 8 + timerState + (needsTurn ? 1 : 0);
        }
        function readState () {
            const queued = hasQueuedCallbacks();
            // A cancellation can empty the queue before the wakeup reaches the host.
            if (!queued) queueWakeup = null;
            return encodeState(queued);
        }
        // Share the installation handle for rollback, disposal and selective timer cancellation.
        // Registering a timer only transfers its numeric id and delay.
        function dispose (rollback = false, timerIds) {
            if (timerIds === undefined) disposeBinding(rollback);
            else nativeTimerScheduler.release(timerIds);
        }
        Object.defineProperties(dispose, {
            tick: { value: hasTick ? tick : null },
            readState: { value: readState },
            dispose: { value: observers.length > 0 ? dispose : null },
        });
        return dispose;
    })()
    """.trimIndent()
