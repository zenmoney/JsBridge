package app.zenmoney.jsbridge

import com.caoccao.javet.enums.V8ValueInternalType
import com.caoccao.javet.enums.V8ValueType
import com.caoccao.javet.interop.V8Host
import com.caoccao.javet.interop.V8Runtime
import com.caoccao.javet.interop.callback.IJavetDirectCallable
import com.caoccao.javet.interop.callback.JavetCallbackContext
import com.caoccao.javet.interop.callback.JavetCallbackType
import com.caoccao.javet.values.V8Value
import com.caoccao.javet.values.primitive.V8ValueBigNumber
import com.caoccao.javet.values.primitive.V8ValueBoolean
import com.caoccao.javet.values.primitive.V8ValueDouble
import com.caoccao.javet.values.primitive.V8ValueInteger
import com.caoccao.javet.values.primitive.V8ValueNull
import com.caoccao.javet.values.primitive.V8ValueString
import com.caoccao.javet.values.primitive.V8ValueUndefined
import com.caoccao.javet.values.primitive.V8ValueZonedDateTime
import com.caoccao.javet.values.reference.V8ValueArray
import com.caoccao.javet.values.reference.V8ValueBooleanObject
import com.caoccao.javet.values.reference.V8ValueDoubleObject
import com.caoccao.javet.values.reference.V8ValueFunction
import com.caoccao.javet.values.reference.V8ValueIntegerObject
import com.caoccao.javet.values.reference.V8ValueObject
import com.caoccao.javet.values.reference.V8ValuePromise
import com.caoccao.javet.values.reference.V8ValueProxy
import com.caoccao.javet.values.reference.V8ValueStringObject
import com.caoccao.javet.values.reference.V8ValueTypedArray
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import kotlin.Throws

actual sealed class JsContext actual constructor(
    unit: Unit,
) : AutoCloseable {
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
    actual override val core = JsContextCore(this)
    internal val v8Runtime: V8Runtime = V8Host.getV8Instance().createV8Runtime()

    actual override var getPlainValueOf: JsScope.(value: JsValue, state: JsPlainValueState) -> Any? = { value, state ->
        toBasicPlainValue(value, state)
    }

    actual override val globalThis: JsObject =
        JsObjectImpl(this, v8Runtime.getExecutor("this").execute())
            .also { registerValue(it) }

    actual override val NULL: JsNull =
        JsNullImpl(this, v8Runtime.createV8ValueNull())
            .also { registerValue(it) }
    actual override val UNDEFINED: JsUndefined =
        JsUndefinedImpl(this, v8Runtime.createV8ValueUndefined())
            .also { registerValue(it) }

    init {
        evaluateScript(jsPromiseRejectionTrackingScript).close()
    }

    private var lastException: Throwable? = null

    private var callbackContextIndex = 0
    private var callbackContextHandles = LongArray(10) { 0 }

    private val callFunction: JsFunctionImpl =
        evaluateScript(
            """
            (function () {
                var f = arguments[0];
                var thiz = arguments[1];
                var args = Array.prototype.slice.call(arguments, 2);
                try {
                    appZenmoneyError = undefined;
                    appZenmoneyErrorOccurred = undefined;
                    return f.apply(thiz, args);
                } catch (e) {
                    appZenmoneyError = e;
                    appZenmoneyErrorOccurred = true;
                }
            })
            """.trimIndent(),
        ) as JsFunctionImpl
    private val callFunctionAsConstructor: JsFunction =
        evaluateScript(
            """
            (function (f, ...args) {
                return new f(...args);
            })
            """.trimIndent(),
        ) as JsFunction

    private val errorClass: JsFunction = evaluateScript("Error") as JsFunction
    private val promiseClass: JsFunction = evaluateScript("Promise") as JsFunction

    @Throws(JsException::class)
    actual override fun evaluateScript(script: String): JsValue =
        core.withNativeCall {
            val v8Value: V8Value =
                try {
                    v8Runtime
                        .getExecutor(
                            """
                            var appZenmoneyError = undefined;
                            var appZenmoneyErrorOccurred = undefined;
                            try {
                                $script
                            } catch (e) {
                                appZenmoneyError = e;
                                appZenmoneyErrorOccurred = true;
                            }
                            """.trimIndent(),
                        ).execute()
                } catch (e: Exception) {
                    throw JsException(e.message ?: e.toString(), e, emptyMap())
                }
            createNativeValue(v8Value) { throwExceptionIfNeeded() }
        }

    @Throws(JsException::class)
    actual override fun callFunction(
        f: JsFunction,
        args: List<JsValue>,
        thiz: JsValue,
    ): JsValue =
        core.withNativeCall {
            val v8Value: V8Value =
                (callFunction.v8Value as V8ValueFunction).call(
                    v8Runtime.globalObject,
                    *Array(args.size + 2) {
                        when (it) {
                            0 -> (f as JsFunctionImpl).v8Value
                            1 -> (thiz as JsValueImpl).v8Value
                            else -> (args[it - 2] as JsValueImpl).v8Value
                        }
                    },
                )
            createNativeValue(v8Value) { throwExceptionIfNeeded() }
        }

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

    private fun throwExceptionIfNeeded() {
        jsScoped(this) {
            val arr =
                createValue(
                    v8Runtime.getExecutor("[appZenmoneyError, appZenmoneyErrorOccurred]").execute(),
                ).autoClose() as JsArray
            val hasError = arr[1]
            if (hasError is JsBoolean && hasError.toBoolean()) {
                val error = arr[0]
                val e = createException(error)
                throw e
            }
        }
    }

    actual override fun createArray(value: Iterable<JsValue>): JsArray =
        core.withNativeCall {
            createNativeValue(
                v8Runtime.createV8ValueArray(),
                wrap = { JsArrayImpl(this, it).also { registerValue(it) } },
            ) { array ->
                if (value is List) {
                    array.push(*Array(value.size) { (value[it] as JsValueImpl).v8Value })
                } else {
                    value.forEach {
                        array.push((it as JsValueImpl).v8Value)
                    }
                }
            } as JsArray
        }

    actual override fun createBoolean(value: Boolean): JsBoolean = createValue(value) as JsBoolean

    actual override fun createBooleanObject(value: Boolean): JsBooleanObject =
        createValue(v8Runtime.createV8ValueBooleanObject(value)) as JsBooleanObject

    actual override fun createDate(millis: Long): JsDate = createValue(v8Runtime.createV8ValueZonedDateTime(millis)) as JsDate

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
            lastException
                ?.takeIf {
                    "${it.message}" == message || message == "Uncaught JavaError in function callback"
                }?.also { lastException = null },
            (if (error is JsObject) error.toPlainMap() else null) ?: emptyMap(),
            (error as? JsObject)
                ?.getValue("name")
                ?.use { (it as? JsString)?.toString() }
                ?: "",
        )
    }

    actual override fun createError(exception: Throwable): JsObject {
        lastException = exception
        return jsScoped(this) {
            (errorClass.invokeAsConstructor(JsString(exception.message?.ifBlank { null } ?: exception.toString())) as JsObject).escape()
        }
    }

    actual override fun createFunction(value: JsFunctionScope.(args: List<JsValue>) -> JsValue): JsFunction {
        val name = "f$value${value.hashCode()}".filter { it.isLetterOrDigit() }
        val callbackContext =
            JavetCallbackContext(
                name,
                JavetCallbackType.DirectCallThisAndResult,
                IJavetDirectCallable.ThisAndResult<Exception> { thiz, args ->
                    jsFunctionScoped(this) {
                        val context = context as JsEngineContext
                        val result =
                            try {
                                _thiz = context.createValue(thiz.toClone()).autoClose()
                                value(
                                    this,
                                    args?.map { arg -> context.createValue(arg.toClone()).autoClose() } ?: emptyList(),
                                )
                            } catch (e: Exception) {
                                context.lastException = e
                                throw e
                            }
                        // Closing the context releases the result. The outer native call reports the closure.
                        if (core.isClosed) return@jsFunctionScoped v8Runtime.createV8ValueUndefined()
                        (result as JsValueImpl).v8Value.toClone<V8Value>()
                    }
                },
            )
        return (createValue(v8Runtime.createV8ValueFunction(callbackContext)) as JsFunction).also {
            registerCallbackContextHandle(callbackContext.handle)
        }
    }

    actual override fun createNumber(value: Number): JsNumber = createValue(value) as JsNumber

    actual override fun createNumberObject(value: Number): JsNumberObject =
        createValue(
            when (value) {
                is Int -> v8Runtime.createV8ValueIntegerObject(value)
                else -> v8Runtime.createV8ValueDoubleObject(value.toDouble())
            },
        ) as JsNumberObject

    actual override fun createObject(): JsObject =
        createNativeValue(
            v8Runtime.createV8ValueObject(),
            wrap = { JsObjectImpl(this, it).also { registerValue(it) } },
        ) as JsObject

    actual override fun createPromise(executor: JsScope.(resolve: JsFunction, reject: JsFunction) -> Unit): JsPromise =
        jsScoped(this) {
            (
                promiseClass.invokeAsConstructor(
                    JsFunction {
                        executor(
                            this,
                            it[0] as JsFunction,
                            it[1] as JsFunction,
                        )
                        UNDEFINED
                    },
                ) as JsPromise
            ).escape()
        }

    actual override fun createString(value: String): JsString = createValue(value) as JsString

    actual override fun createStringObject(value: String): JsStringObject =
        createValue(v8Runtime.createV8ValueStringObject(value)) as JsStringObject

    actual override fun createUint8Array(value: ByteArray): JsUint8Array = core.withNativeCall { createValue(value) as JsUint8Array }

    private fun createValue(value: Any?): JsValue =
        when (value) {
            null -> {
                NULL
            }

            is Boolean -> {
                createNativeValue(v8Runtime.createV8ValueBoolean(value))
            }

            is Int -> {
                createNativeValue(v8Runtime.createV8ValueInteger(value))
            }

            is Number -> {
                createNativeValue(v8Runtime.createV8ValueDouble(value.toDouble()))
            }

            is String -> {
                createNativeValue(v8Runtime.createV8ValueString(value))
            }

            is ByteArray -> {
                createNativeValue(v8Runtime.createV8ValueTypedArray(V8ValueType.Uint8Array, value.size)) {
                    it.fromBytes(value)
                }
            }

            is V8Value -> {
                createNativeValue(value)
            }

            else -> {
                throw IllegalArgumentException("unexpected value ${value::class}")
            }
        }

    // Until wrapping and registration succeed, this method owns the incoming native handle.
    private inline fun <T : V8Value> createNativeValue(
        value: T,
        wrap: (T) -> JsValue = { wrapNativeValue(it) },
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

    private fun V8Value.isCallable(): Boolean =
        this is V8ValueFunction || (this is V8ValueProxy && hasInternalType(V8ValueInternalType.Function))

    private fun wrapObject(value: V8ValueObject): JsObject =
        when {
            value.isCallable() -> JsFunctionImpl(this, value)
            value is V8ValuePromise || value.get<V8Value>("then").use { it.isCallable() } -> JsPromiseImpl(this, value)
            else -> JsObjectImpl(this, value)
        }

    private fun wrapNativeValue(value: V8Value): JsValue {
        if (value.v8Runtime != v8Runtime) {
            throw IllegalArgumentException("value runtime must match the JsContext runtime")
        }
        if (value is V8ValueNull) {
            return NULL
        }
        if (value is V8ValueUndefined) {
            return UNDEFINED
        }
        if (value is V8ValueObject) {
            val global = (globalThis as JsValueImpl).v8Value
            if (value !== global && value.strictEquals(global)) {
                value.closeQuietly()
                return globalThis
            }
        }
        return when (value) {
            is V8ValueBoolean -> {
                JsBooleanImpl(this, value)
            }

            is V8ValueBooleanObject -> {
                JsBooleanObjectImpl(this, value)
            }

            is V8ValueBigNumber<*> -> {
                value.use {
                    // Javet may already have narrowed BigInt to a signed Long before this boundary.
                    JsNumberImpl(this, v8Runtime.createV8ValueDouble((it.value as Number).toDouble()))
                }
            }

            is V8ValueInteger -> {
                JsNumberImpl(this, value)
            }

            is V8ValueIntegerObject -> {
                JsNumberObjectImpl(this, value)
            }

            is V8ValueDouble -> {
                JsNumberImpl(this, value)
            }

            is V8ValueDoubleObject -> {
                JsNumberObjectImpl(this, value)
            }

            is V8ValueString -> {
                JsStringImpl(this, value)
            }

            is V8ValueStringObject -> {
                JsStringObjectImpl(this, value)
            }

            is V8ValueZonedDateTime -> {
                JsDateImpl(this, value)
            }

            is V8ValueTypedArray -> {
                if (value.type == V8ValueType.Uint8Array) {
                    JsUint8ArrayImpl(this, value)
                } else {
                    wrapObject(value)
                }
            }

            is V8ValueArray -> {
                JsArrayImpl(this, value)
            }

            is V8ValueObject -> {
                wrapObject(value)
            }

            else -> {
                TODO()
            }
        }.also { registerValue(it) }
    }

    actual override fun <T : JsValue> createValueAlias(value: T): T =
        core.withNativeCall {
            @Suppress("UNCHECKED_CAST")
            createValue((value as JsValueImpl).v8Value.toClone()) as T
        }

    internal fun registerValue(value: JsValue) {
        core.addValue(value)
    }

    actual override fun closeValue(value: JsValue) {
        (value as JsValueImpl).v8Value.closeQuietly()
        core.removeValue(value)
    }

    private fun registerCallbackContextHandle(handle: Long) {
        if (callbackContextHandles.size <= callbackContextIndex) {
            callbackContextHandles = callbackContextHandles.copyOf(callbackContextHandles.size * 3 / 2)
        }
        callbackContextHandles[callbackContextIndex++] = handle
    }

    actual override fun close() =
        core.close {
            callbackContextHandles.forEach { v8Runtime.removeCallbackContext(it) }
            callbackContextIndex = 0
            core.afterNativeCalls { v8Runtime.close() }
        }

    actual override fun getObjectValue(
        obj: JsArray,
        index: Int,
    ): JsValue = core.withNativeCall { createValue((obj as JsArrayImpl).v8Array.get(index)) }

    actual override fun getObjectValue(
        obj: JsObject,
        key: String,
    ): JsValue = core.withNativeCall { createValue((obj as JsObjectImpl).v8Object.get(key)) }
}

internal fun V8Value.closeQuietly() {
    try {
        close()
    } catch (_: Exception) {
    }
}
