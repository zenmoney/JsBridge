# JsBridge

A Kotlin Multiplatform library that provides JavaScript engine integration for multiple platforms (Android, iOS, macOS, JVM).

## Features

- JavaScript engine integration using V8 (Javet on JVM, J2V8 on Android)
- Native JavaScript engine integration for iOS/macOS platforms
- Kotlin Multiplatform API for JavaScript evaluation and bridging
- Supports Android, iOS, macOS, and JVM targets

## WebView and Content Security Policy

`JsWebViewContext` executes scripts through the native WebView API, including on pages with `script-src 'none'` or without `unsafe-eval`. It preserves access to the page's globals and DOM, object identity, functions, promises and JavaScript exceptions. The page's CSP still applies to explicit `eval()` calls made by page or plugin code.

The bridge parses scripts with a bundled Acorn parser and captures their completion values before native execution. See [the evaluation implementation notes](docs/webview-evaluation.md) for the protocol and parser update procedure.

## WebView page globals

The WebView runtime uses a non-enumerable symbol property instead of a string-named
`window` property. Copying or deleting string properties such as `__appZenmoneyJsBridge`
does not affect its session. The runtime captures the native message channel during
initialization, so hiding its global or replacing `postMessage` afterwards does not
interrupt existing callbacks.

## JavaScript event loop

`JsEventLoop` is a coroutine scope bound to a single-threaded dispatcher.
Call `attachTo` on that thread. The loop owns each attachment and releases it
when the context closes. Consumers can access the loop through `context.eventLoop`.
`run()` waits for child jobs, queued JavaScript work and observed callbacks.
It can be called again. `runAndComplete()` also completes the scope and releases
its scheduling resources once idle. Each context keeps its reference to the
completed loop until the context closes. Both methods wait for lazy child jobs without starting
them. The owner of a lazy job must start or cancel it. Call both methods from
outside the loop's own scope.

On completion or cancellation, the loop invokes `onCompletion` on its dispatcher
after cleanup and before resuming callers. A listener failure
reaches those callers. If the loop already failed, the original error is
preserved and the listener failure is suppressed.

`JsEventLoop.attachTo` accepts a `JsEventLoopPolicies` object with three fields:
`timers` (`setTimeout`, `setInterval` and their clear functions), `immediate`
(`setImmediate` and `clearImmediate`), and `nextTick` (`process.nextTick`).
Each field is a `JsEventLoopPolicy` with two required fields:

| Field | Action | Behavior |
| --- | --- | --- |
| `ifPresent` | `KEEP` | Leave the existing functions unchanged, without awaiting their work. |
| `ifPresent` | `OBSERVE` | Wrap existing functions and await callbacks through their original scheduler. |
| `ifPresent` | `REPLACE` | Replace the group with functions scheduled by this event loop. |
| `ifMissing` | `SKIP` | Leave the entire group untouched. |
| `ifMissing` | `INSTALL` | Install the entire group with functions scheduled by this event loop. |
| `ifMissing` | `FAIL` | Fail attachment with a `JsException` identifying the missing group and function. |

The action enums are nested in `JsEventLoopPolicy`: `ExistingApiAction` and
`MissingApiAction`. A group is present only when all its members are functions.
Missing or non-function members select `ifMissing` for the whole group;
`INSTALL` also replaces any remaining members to keep scheduling and cancellation
consistent. Installing `nextTick` creates `process` when it is null or absent;
an existing object retains its other properties.

`KEEP + SKIP` leaves properties untouched without reading getters.
`REPLACE + INSTALL` installs functions without reading the originals. Other
combinations check availability and may invoke getters. Getter errors and failures
to observe or install functions fail attachment and roll back its changes; they
are not treated as missing APIs. Both replacement and installation support
configurable read-only placeholders.

Each field defaults to `REPLACE + INSTALL`, so `attachTo(context)` installs all
three groups. For a page context that should only observe browser timers:

```kotlin
import app.zenmoney.jsbridge.JsEventLoopPolicy.ExistingApiAction.KEEP
import app.zenmoney.jsbridge.JsEventLoopPolicy.ExistingApiAction.OBSERVE
import app.zenmoney.jsbridge.JsEventLoopPolicy.MissingApiAction.SKIP

val untouched = JsEventLoopPolicy(ifPresent = KEEP, ifMissing = SKIP)

eventLoop.attachTo(
    context,
    policies = JsEventLoopPolicies(
        timers = JsEventLoopPolicy(
            ifPresent = OBSERVE,
            ifMissing = SKIP,
        ),
        immediate = untouched,
        nextTick = untouched,
    ),
)
```

This leaves `process`, `setImmediate` and `clearImmediate` untouched, including when
absent. Omitted fields keep their own `REPLACE + INSTALL` defaults. To observe all
available groups, pass an `OBSERVE + SKIP` policy to all three fields. Use
`OBSERVE + INSTALL` to also provide missing APIs, or `OBSERVE + FAIL` to require
existing implementations. `KEEP + INSTALL` provides only missing groups; work
through existing groups is not awaited. A `JsEventLoopPolicies` object can be reused
across contexts or adjusted with `copy(timers = ...)`, `copy(immediate = ...)`, or
`copy(nextTick = ...)`.

Observation retains the original scheduler's timing, handles, execution and error
handling. Cancellation restores the original descriptors where the page has not
replaced or locked the wrappers; scheduled work continues.
Reattaching the same context keeps its original configuration. Observation covers
only calls through the installed wrappers: earlier registrations, saved original
functions and string timer handlers are excluded, and returned callback promises
are not awaited. Observed intervals keep `run()` pending until cleared through a
wrapped clear function. The loop runs queued callbacks even while waiting for
native Promises. The original scheduler runs observed callbacks, and the loop
waits for them to finish or be cancelled.

The loop keeps one queue of contexts ready to run `setImmediate` or
`process.nextTick` callbacks. A context gets one turn, then moves to the back
of the queue if it still has work. Each turn drains pending nextTicks or
runs one immediate and its nextTicks. An exception interrupts `run()`.
A later `run()` can process the remaining callbacks.

Each replacement timer runs its own callback on the loop dispatcher, even
before `run()` starts or after its caller is cancelled. An interval waits for
the callback to return before scheduling its next firing. A Promise returned
by the callback does not delay the next firing. Throwing from the timer
callback fails the loop. Errors from nextTicks and immediates scheduled
by the timer are reported by `run()`.
Cancelling a timer job releases its JavaScript callback even when the loop
stays open. A WebView receives the IDs of timers cancelled together in one
asynchronous call. Timers cleared by JavaScript need no such call.
If the page clears a timer before its registration is acknowledged, the bridge
includes the registration's call number in the cancellation. A cancellation
delivered first waits only for that registration. Completed timers need no
record in the loop.

Local engines drain Promise jobs before a top-level script or function call
returns. A nested run waits for the outermost call to finish before executing
that context's queued callbacks or declaring it idle. Local engines need no
extra JavaScript call to check for idle unless they observe callbacks.
Completing a local barrier leaves the ready queue intact. Only a snapshot
or an explicit cancellation can retract a reported turn. Work that interrupts
an idle check invalidates its outstanding replies.
The loop uses `invokeAfterPendingTasks` to check for idle. A context with a
separate queue runs the check after earlier scripts and their microtasks.
It delivers earlier calls to native functions, including timer registrations,
before reporting the result. If a native reply or another script is submitted
during the check, the loop repeats it for that context.
Arbitrary unresolved Promises and future external events are outside the check.

A runtime that requires explicit job processing must run those jobs after
outermost JS calls or schedule them independently on its own dispatcher.
A Kotlin child job can be awaiting their result before the loop checks for idle.

Plugin timers and pending Promises do not poll unrelated WebViews. Explicit
JavaScript calls and turns with ready callbacks are synchronous. The WebView
bridge can include work queued by a direct Promise continuation in the same
turn's reply. Other runtimes can return immediately and signal new work later.
WebView script replies can confirm work before the original wakeup reaches
the dispatcher. Wakeups carry the last reply ID seen by the page so the loop
can recognize work posted after a script or a native reply. The dispatcher
processes posted cancellations before the next turn. When an earlier wakeup
still needs confirmation, the loop checks
the queue asynchronously while other contexts continue to run. A nested
check also waits for the current script to finish, including script preparation.

Before waiting for observed callbacks or returning, the loop checks each
initialized WebView asynchronously. The reply includes queue and observer
changes whose notifications may still be in transit. The loop rechecks
documents with observers to catch registrations made during the first check.
Choosing `KEEP + SKIP` for all three groups leaves an unused WebView uninitialized.

All documents share a 10-second budget per idle check. While observed callbacks
are pending, the loop can still wait for a state change and check again. If it
cannot confirm idle and has no known work to wait for, `run()` and
`runAndComplete()` throw `JsEventLoopIdleTimeoutException`. The loop and
its contexts remain open for a retry.

When `JsWebViewContext()` owns the WebView, native navigation callbacks
report a replacement document and release pending Promise waiters and observed
intervals. When supplying your own WebView, close the old document's context
with `closeAsync()` and await cleanup before reusing the WebView. Forward
renderer termination through the binding's separate signal.

This is resilience within the page's JavaScript realm, not isolation from arbitrary
page changes. Removing the bridge's symbol property, modifying JavaScript built-ins,
or hiding the native channel before initialization can still prevent execution.
A detached context must be replaced; native WebView navigation and cookie APIs have
an independent lifetime.

## BigInt values

Primitive JavaScript BigInt values are exposed as `JsNumber` with Double precision and are passed back to JavaScript as `number`. Boxed BigInt values (`Object(1n)`) remain `JsObject` instances and retain their JavaScript object identity.

On JVM, Javet 5.0.11 can truncate some BigInt values outside the signed 64-bit range before the bridge receives them; for example, `9223372036854775808n` can acquire the wrong sign. Convert such values explicitly with `Number(value)` in JavaScript to avoid this limitation. The bridge does not add JavaScript wrappers to ordinary operations to work around it.

## Usage Examples

```kotlin
JsContext().use { context ->
    val sum = jsScoped(context) {
        context.globalThis["sumOf"] = JsFunction { args ->
            JsNumber(args.sumOf { it.double })
        }
        eval("sumOf(1, 2, 3, 4, 5)").double
    }
    println("sum = $sum") // sum = 15.0
}
```
