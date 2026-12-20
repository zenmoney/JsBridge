package app.zenmoney.jsbridge

import kotlinx.coroutines.CancellationException

// V8 can run microtasks that re-enter this context before Kotlin receives an exception.
// The JVM evaluates scripts at top level. Give their catch blocks a unique lexical binding
// and keep the actual marker (pop) private. A successful call never needs another script.
internal class JsV8ExceptionMarker {
    val capture = "__appZenmoneyCapture${kotlin.uuid.Uuid.random().toHexString()}"

    val script: String
        get() =
            """
            const $capture = (() => {
                let top;
                function pop() {
                    const { error, previous } = top;
                    top = previous;
                    return error;
                }
                Object.defineProperty(pop, "pending", { get: () => !!top });
                return function capture(error) {
                    if (arguments.length) top = { error, previous: top };
                    return pop;
                };
            })();
            $capture()
            """.trimIndent()
}

// The engine can also throw when converting a value, e.g. while reading "then" or
// "message". Normalize those exceptions before withNativeCall delivers deferred callbacks.
internal inline fun JsEngineContext.callV8(block: () -> JsValue): JsValue =
    callJavaScript {
        try {
            block()
        } catch (error: Exception) {
            if (error is JsException || error is CancellationException) throw error
            core.checkOpen()
            throw JsException(error.message ?: "JavaScript exception", error)
        }
    }
