package app.zenmoney.jsbridge

import com.eclipsesource.v8.V8
import com.eclipsesource.v8.V8Array
import com.eclipsesource.v8.V8ArrayBuffer
import com.eclipsesource.v8.V8Function
import com.eclipsesource.v8.V8Object
import com.eclipsesource.v8.V8TypedArray
import com.eclipsesource.v8.V8Value
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import java.nio.ByteBuffer
import kotlin.Throws

actual sealed class JsContext actual constructor(
    unit: Unit,
) : AutoCloseable {
    companion object {}

    internal actual abstract val core: JsContextCore
    actual abstract var getPlainValueOf: JsScope.(value: JsValue, state: JsPlainValueState) -> Any?
    actual abstract val globalThis: JsObject
    internal actual abstract val NULL: JsNull
    internal actual abstract val UNDEFINED: JsUndefined

    @Throws(JsException::class)
    internal actual abstract fun evaluateScript(script: String): JsValue

    @Throws(JsException::class)
    internal actual abstract fun callFunction(
        f: JsFunction,
        args: List<JsValue>,
        thiz: JsValue,
    ): JsValue

    internal actual abstract fun invokeAfterPendingTasks(
        function: JsFunction?,
        args: List<JsValue>,
        onResult: ((Result<JsValue?>) -> Unit)?,
    ): DisposableHandle?

    @Throws(JsException::class)
    internal actual abstract fun callFunctionAsConstructor(
        f: JsFunction,
        args: List<JsValue>,
    ): JsValue

    internal actual abstract fun createArray(value: Iterable<JsValue>): JsArray

    internal actual abstract fun createBoolean(value: Boolean): JsBoolean

    internal actual abstract fun createBooleanObject(value: Boolean): JsBooleanObject

    internal actual abstract fun createDate(millis: Long): JsDate

    internal actual abstract fun createError(exception: Throwable): JsObject

    internal actual abstract fun createException(error: JsValue): JsException

    internal actual abstract fun createFunction(value: JsFunctionScope.(args: List<JsValue>) -> JsValue): JsFunction

    internal actual abstract fun createNumber(value: Number): JsNumber

    internal actual abstract fun createNumberObject(value: Number): JsNumberObject

    internal actual abstract fun createObject(): JsObject

    internal actual abstract fun createPromise(executor: JsScope.(resolve: JsFunction, reject: JsFunction) -> Unit): JsPromise

    internal actual abstract fun createString(value: String): JsString

    internal actual abstract fun createStringObject(value: String): JsStringObject

    internal actual abstract fun createUint8Array(value: ByteArray): JsUint8Array

    internal actual abstract fun <T : JsValue> createValueAlias(value: T): T

    internal actual abstract fun closeValue(value: JsValue)

    actual fun invokeOnClose(handler: (cause: Throwable?) -> Unit): DisposableHandle = core.invokeOnClose(handler)

    actual fun closeAsync(): Job = core.closeAsync()

    actual abstract override fun close()

    internal actual abstract fun getObjectValue(
        obj: JsArray,
        index: Int,
    ): JsValue

    internal actual abstract fun getObjectValue(
        obj: JsObject,
        key: String,
    ): JsValue
}

actual class JsEngineContext :
    JsContext(Unit),
    AutoCloseable {
    actual override val core = JsContextCore(this, nativeExceptions = JsNativeExceptionState(::hasCapturedError))
    private val v8Runtime: V8 = V8.createV8Runtime()

    actual override var getPlainValueOf: JsScope.(value: JsValue, state: JsPlainValueState) -> Any? = { value, state ->
        toBasicPlainValue(value, state)
    }

    actual override val globalThis: JsObject =
        JsObjectImpl(this, v8Runtime.executeObjectScript("this"))
            .also { registerValue(it) }

    actual override val NULL: JsNull =
        JsNullImpl(this, null)
            .also { registerValue(it) }
    actual override val UNDEFINED: JsUndefined =
        JsUndefinedImpl(this, v8Runtime.executeScript("undefined"))
            .also { registerValue(it) }

    init {
        v8Runtime.executeScript(jsPromiseRejectionTrackingScript)
    }

    private val cachedValues =
        listOf(
            NULL,
            UNDEFINED,
            globalThis,
        )

    private val exceptionMarker = JsV8ExceptionMarker()
    private val jsThrown = v8Runtime.executeScript(exceptionMarker.script) as V8Function

    private fun hasCapturedError(): Boolean = jsThrown.getBoolean("pending")

    private val jsEvaluateScript: V8Function =
        v8Runtime.executeScript(
            """
            (capture => function (script) {
                try {
                    const value = (0, eval)(script);
                    return typeof value === "bigint" ? Number(value) : value;
                } catch (e) {
                    return capture(typeof e === "bigint" ? Number(e) : e);
                }
            })(${exceptionMarker.capture})
            """.trimIndent(),
        ) as V8Function
    private val jsGetValue: V8Function =
        v8Runtime.executeScript(
            """
            (function (key) {
                const value = this[key];
                return typeof value === "bigint" ? Number(value) : value;
            })
            """.trimIndent(),
        ) as V8Function

    private val jsTypeOf: V8Function =
        v8Runtime.executeScript(
            """
            (isPromise => function () {
                try {
                    if (this instanceof Date) return 'date';
                    if (this instanceof Boolean) return 'boolean';
                    if (this instanceof Number) return 'number';
                    if (this instanceof String) return 'string';
                } catch (error) {
                    if (isPromise(this)) return 'Promise';
                    throw error;
                }
                if (isPromise(this)) return 'Promise';
                return typeof this;
            })($jsIsPromise)
            """.trimIndent(),
        ) as V8Function

    private val callFunction: JsFunction =
        evaluateScript(
            """
            (capture => function () {
                var f = arguments[0];
                var thiz = arguments[1];
                var args = Array.prototype.slice.call(arguments, 2);
                try {
                    const value = f.apply(thiz, args);
                    return typeof value === "bigint" ? Number(value) : value;
                } catch (e) {
                    return capture(typeof e === "bigint" ? Number(e) : e);
                }
            })(${exceptionMarker.capture})
            """.trimIndent(),
        ) as JsFunction
    private val callFunctionAsConstructor: JsFunction =
        evaluateScript(
            """
            (function (f, ...args) {
                return new f(...args);
            })
            """.trimIndent(),
        ) as JsFunction

    private val booleanClass: JsFunction = evaluateScript("Boolean") as JsFunction
    private val dateClass: JsFunction = evaluateScript("Date") as JsFunction
    private val errorClass: JsFunction = evaluateScript("Error") as JsFunction
    private val numberClass: JsFunction = evaluateScript("Number") as JsFunction
    private val promiseClass: JsFunction = evaluateScript("Promise") as JsFunction
    private val stringClass: JsFunction = evaluateScript("String") as JsFunction

    internal val jsGetTime: V8Function =
        v8Runtime.executeScript(
            """
            (function () {
                return this.getTime();
            })
            """.trimIndent(),
        ) as V8Function

    @Throws(JsException::class)
    actual override fun evaluateScript(script: String): JsValue =
        callV8 {
            val v8Value =
                withV8Array {
                    it.push(script)
                    jsEvaluateScript.call(null, it)
                }
            createResult(v8Value)
        }

    @Throws(JsException::class)
    actual override fun callFunction(
        f: JsFunction,
        args: List<JsValue>,
        thiz: JsValue,
    ): JsValue =
        callV8 {
            val v8Value =
                createArray(
                    listOf(
                        f,
                        thiz,
                        *args.toTypedArray(),
                    ),
                ).use { fullArgs ->
                    (callFunction as JsFunctionImpl).v8Function.call(
                        null,
                        (fullArgs as JsArrayImpl).v8Array,
                    )
                }
            createResult(v8Value)
        }

    actual override fun invokeAfterPendingTasks(
        function: JsFunction?,
        args: List<JsValue>,
        onResult: ((Result<JsValue?>) -> Unit)?,
    ): DisposableHandle? = invokeAfterNativeCalls(function, args, onResult)

    @Throws(JsException::class)
    actual override fun callFunctionAsConstructor(
        f: JsFunction,
        args: List<JsValue>,
    ): JsValue =
        callFunctionAsConstructor.call(
            ArrayList<JsValue>(args.size + 1).apply {
                add(f)
                addAll(args)
            },
        )

    private fun createResult(value: Any?): JsValue =
        if (value is V8Function) {
            createNativeValue(value) {
                if (it.strictEquals(jsThrown)) {
                    throw createValue(jsThrown.call(null, null)).use { error -> createException(error) }
                }
            }
        } else {
            createValue(value)
        }

    actual override fun createArray(value: Iterable<JsValue>): JsArray =
        withNativeCall {
            createNativeValue(
                V8Array(v8Runtime),
                wrap = { JsArrayImpl(this, it).also { registerValue(it) } },
            ) { array ->
                value.forEach { value ->
                    if (value == NULL) {
                        array.pushNull()
                        return@forEach
                    }
                    if (value == UNDEFINED) {
                        array.pushUndefined()
                        return@forEach
                    }
                    val valueV8Value = (value as? JsValueImpl)?.v8Value as? V8Value
                    if (valueV8Value != null) {
                        array.push(valueV8Value)
                        return@forEach
                    }
                    when (value) {
                        is JsBoolean -> array.push(value.toBoolean())
                        is JsNumber -> array.push(value.toNumber().toDouble())
                        is JsString -> array.push(value.toString())
                        else -> TODO()
                    }
                }
            } as JsArray
        }

    actual override fun createBoolean(value: Boolean): JsBoolean = createValue(value) as JsBoolean

    actual override fun createBooleanObject(value: Boolean): JsBooleanObject =
        jsScoped(this) {
            (booleanClass.invokeAsConstructor(JsBoolean(value)) as JsBooleanObject).escape()
        }

    actual override fun createDate(millis: Long): JsDate =
        jsScoped(this) {
            (dateClass.invokeAsConstructor(JsNumber(millis)) as JsDate).escape()
        }

    actual override fun createException(error: JsValue): JsException {
        val message =
            if (error is JsString) {
                error.toString()
            } else {
                (error as? JsObject)
                    ?.getValue("message")
                    ?.use { it.takeIf { it !is JsUndefined }?.toString() }
                    ?: error.toString()
            }
        return JsException(
            message,
            nativeExceptions.takeMatchingCause { "${it.message}" == message || message == "Unhandled Java Exception" },
            (if (error is JsObject) error.toPlainMap() else null) ?: emptyMap(),
            (error as? JsObject)
                ?.getValue("name")
                ?.use { (it as? JsString)?.toString() }
                ?: if (error is JsString) "Error" else "",
        )
    }

    actual override fun createError(exception: Throwable): JsObject {
        nativeExceptions.recordNativeException(exception)
        return jsScoped(this) {
            (errorClass.invokeAsConstructor(JsString(exception.message?.ifBlank { null } ?: exception.toString())) as JsObject).escape()
        }
    }

    actual override fun createFunction(value: JsFunctionScope.(args: List<JsValue>) -> JsValue): JsFunction =
        createNativeValue(
            V8Function(v8Runtime) { thiz, args ->
                jsFunctionScoped(this) {
                    val context = context as JsEngineContext
                    val result =
                        try {
                            _thiz = context.createValue(thiz.twin()).autoClose()
                            value(
                                this,
                                args?.let {
                                    List(it.length()) { index ->
                                        context.getObjectValue(it, index).autoClose()
                                    }
                                } ?: emptyList(),
                            )
                        } catch (e: Exception) {
                            context.nativeExceptions.recordNativeException(e)
                            throw e
                        }
                    // Closing the context releases the result. The outer native call reports the closure.
                    if (core.isClosed) return@jsFunctionScoped V8.getUndefined()
                    val nativeResult = (result as JsValueImpl).v8Value
                    if (nativeResult is V8Value) nativeResult.twin() else nativeResult
                }
            },
        ) as JsFunction

    actual override fun createNumber(value: Number): JsNumber = createValue(value) as JsNumber

    actual override fun createNumberObject(value: Number): JsNumberObject =
        jsScoped(this) {
            (numberClass.invokeAsConstructor(JsNumber(value)) as JsNumberObject).escape()
        }

    actual override fun createObject(): JsObject =
        createNativeValue(
            V8Object(v8Runtime),
            wrap = { JsObjectImpl(this, it).also { registerValue(it) } },
        ) as JsObject

    actual override fun createPromise(executor: JsScope.(resolve: JsFunction, reject: JsFunction) -> Unit): JsPromise =
        jsScoped(this) {
            createPromise(executor) { (promiseClass.invokeAsConstructor(it) as JsPromise).escape() }
        }

    actual override fun createString(value: String): JsString = createValue(value) as JsString

    actual override fun createStringObject(value: String): JsStringObject =
        jsScoped(this) {
            (stringClass.invokeAsConstructor(JsString(value)) as JsStringObject).escape()
        }

    actual override fun createUint8Array(value: ByteArray): JsUint8Array = createValue(value) as JsUint8Array

    private fun createValue(value: Any?): JsValue =
        when (value) {
            is V8Value -> {
                createNativeValue(value)
            }

            is ByteArray -> {
                val buffer = V8ArrayBuffer(v8Runtime, ByteBuffer.allocateDirect(value.size).apply { put(value) })
                try {
                    createNativeValue(
                        V8TypedArray(
                            v8Runtime,
                            buffer,
                            V8Value.UNSIGNED_INT_8_ARRAY,
                            0,
                            value.size,
                        ),
                    )
                } finally {
                    buffer.closeQuietly()
                }
            }

            else -> {
                wrapValue(value)
            }
        }

    // Until wrapping and registration succeed, this method owns the incoming native handle.
    private inline fun <T : V8Value> createNativeValue(
        value: T,
        wrap: (T) -> JsValue = { wrapValue(it) },
        initialize: (T) -> Unit = {},
    ): JsValue =
        try {
            core.checkOpen()
            initialize(value)
            wrap(value)
        } catch (e: Throwable) {
            value.closeQuietly()
            throw e
        }

    private fun wrapValue(value: Any?): JsValue {
        if (value == null) {
            return NULL
        }
        if (value is V8Value) {
            if (!value.isUndefined && value.runtime != v8Runtime) {
                throw IllegalArgumentException("value runtime must match the JsContext runtime")
            }
            cachedValues.forEach {
                val cachedV8Value = (it as JsValueImpl).v8Value
                if (cachedV8Value == value) {
                    if (value !== cachedV8Value) {
                        value.closeQuietly()
                    }
                    return it
                }
            }
        }
        return when (value) {
            is Boolean -> {
                JsBooleanImpl(this, value)
            }

            is Number -> {
                JsNumberImpl(this, value.toDouble())
            }

            is String -> {
                JsStringImpl(this, value)
            }

            is V8Function -> {
                JsFunctionImpl(this, value)
            }

            is V8TypedArray -> {
                if (value.type == V8TypedArray.UNSIGNED_INT_8_ARRAY) JsUint8ArrayImpl(this, value) else wrapObject(value)
            }

            is V8Array -> {
                JsArrayImpl(this, value)
            }

            is V8Object -> {
                wrapObject(value)
            }

            else -> {
                throw IllegalArgumentException("unexpected value ${value::class} $value")
            }
        }.also { registerValue(it) }
    }

    private fun wrapObject(value: V8Object): JsObject =
        when (jsTypeOf.call(value, null)) {
            "boolean" -> JsBooleanObjectImpl(this, value)
            "date" -> JsDateImpl(this, value)
            "number" -> JsNumberObjectImpl(this, value)
            "string" -> JsStringObjectImpl(this, value)
            "Promise" -> JsPromiseImpl(this, value)
            else -> JsObjectImpl(this, value)
        }

    actual override fun <T : JsValue> createValueAlias(value: T): T =
        withNativeCall {
            require(value.context === this) { "Value belongs to another JsContext" }
            if (value.isSingleton()) return@withNativeCall value
            val alias =
                if (value is JsObjectImpl) {
                    createNativeValue(value.v8Object.twin() as V8Object, wrap = { wrapAlias(value, it) })
                } else {
                    wrapValue((value as JsValueImpl).v8Value)
                }
            @Suppress("UNCHECKED_CAST")
            alias as T
        }

    private fun wrapAlias(
        source: JsObjectImpl,
        handle: V8Object,
    ): JsObject =
        when (source) {
            is JsArray -> JsArrayImpl(this, handle as V8Array)
            is JsFunction -> JsFunctionImpl(this, handle as V8Function)
            is JsUint8Array -> JsUint8ArrayImpl(this, handle as V8TypedArray)
            is JsPromise -> JsPromiseImpl(this, handle)
            is JsDate -> JsDateImpl(this, handle, source.toMillis())
            is JsBooleanObject -> JsBooleanObjectImpl(this, handle, source.toBoolean())
            is JsNumberObject -> JsNumberObjectImpl(this, handle, source.toNumber().toDouble())
            is JsStringObject -> JsStringObjectImpl(this, handle)
            else -> JsObjectImpl(this, handle)
        }.also { registerValue(it) }

    internal fun registerValue(value: JsValue) {
        core.addValue(value)
    }

    actual override fun closeValue(value: JsValue) {
        ((value as JsValueImpl).v8Value as? V8Value)?.closeQuietly()
        core.removeValue(value)
    }

    actual override fun close() =
        core.close {
            jsGetTime.closeQuietly()
            jsTypeOf.closeQuietly()
            jsThrown.closeQuietly()
            jsEvaluateScript.closeQuietly()
            jsGetValue.closeQuietly()
            core.closeRuntimeAfterNativeCalls { v8Runtime.close() }
        }

    actual override fun getObjectValue(
        obj: JsArray,
        index: Int,
    ): JsValue = withNativeCall { getObjectValue((obj as JsArrayImpl).v8Array, index) }

    actual override fun getObjectValue(
        obj: JsObject,
        key: String,
    ): JsValue = withNativeCall { getObjectValue((obj as JsObjectImpl).v8Object, key) }

    private fun getObjectValue(
        obj: V8Object,
        key: Int,
    ): JsValue =
        withV8Array {
            it.push(key)
            createValue(jsGetValue.call(obj, it))
        }

    private fun getObjectValue(
        obj: V8Object,
        key: String,
    ): JsValue =
        withV8Array {
            it.push(key)
            createValue(jsGetValue.call(obj, it))
        }

    private inline fun <T> withV8Array(block: (V8Array) -> T): T {
        val args = V8Array(v8Runtime)
        try {
            return block(args)
        } finally {
            args.closeQuietly()
        }
    }
}

private fun V8Value.closeQuietly() {
    try {
        close()
    } catch (_: Exception) {
    }
}

private fun <T> V8Array.map(action: (Any?) -> T): List<T> {
    val result = arrayListOf<T>()
    var i = 0
    while (i < length()) {
        result.add(action(get(i++)))
    }
    return result
}
