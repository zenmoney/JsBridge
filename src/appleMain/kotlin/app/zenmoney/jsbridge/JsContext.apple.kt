package app.zenmoney.jsbridge

import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import platform.JavaScriptCore.JSContext
import platform.JavaScriptCore.JSValue
import platform.JavaScriptCore.objectForKeyedSubscript
import platform.JavaScriptCore.valueAtIndex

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
    actual override val core = JsContextCore(this)

    @Suppress("PropertyName")
    private var _jsContext: JSContext? = JSContext()
    internal val jsContext: JSContext
        get() = _jsContext.checkNotNull()

    private fun <T : Any> T?.checkNotNull(): T {
        if (this != null) return this
        core.checkOpen()
        error("Missing JavaScriptCore value")
    }

    actual override var getPlainValueOf: JsScope.(value: JsValue, state: JsPlainValueState) -> Any? = { value, state ->
        toBasicPlainValue(value, state)
    }

    actual override val globalThis: JsObject =
        JsObjectImpl(this, jsContext.globalObject!!)
            .also { registerValue(it) }

    actual override val NULL: JsNull =
        JsNullImpl(this, JSValue.valueWithNullInContext(jsContext)!!)
            .also { registerValue(it) }
    actual override val UNDEFINED: JsUndefined =
        JsUndefinedImpl(this, JSValue.valueWithUndefinedInContext(jsContext)!!)
            .also { registerValue(it) }

    init {
        evaluateScript(jsPromiseRejectionTrackingScript).close()
    }

    private var jsCallFunction: JSValue? =
        jsContext.evaluateScript(
            """
            (function () {
                var f = arguments[0];
                var thiz = arguments[1];
                var args = Array.prototype.slice.call(arguments, 2);
                return f.apply(thiz, args);
            })
            """.trimIndent(),
        )
    private var jsBoolean: JSValue? = jsContext.evaluateScript("Boolean")!!
    private var jsBooleanValueOf: JSValue? = jsContext.evaluateScript("Function.prototype.call.bind(Boolean.prototype.valueOf)")!!
    private var jsDate: JSValue? = jsContext.evaluateScript("Date")!!

    // Keep the native cause alive for exactly as long as its JS error, including across Promise jobs.
    private var jsCreateError: JSValue? =
        jsContext.evaluateScript(
            """
            (Error => {
                const causes = new WeakMap();
                const set = causes.set.bind(causes);
                function createError(message, cause) {
                    const error = new Error(message);
                    set(error, cause);
                    return error;
                }
                createError.causeOf = causes.get.bind(causes);
                return createError;
            })(Error)
            """.trimIndent(),
        )!!
    private var jsCauseOf: JSValue? = jsCreateError!!.objectForKeyedSubscript("causeOf")!!

    private var jsNumber: JSValue? = jsContext.evaluateScript("Number")!!
    private var jsPromise: JSValue? = jsContext.evaluateScript("Promise")!!
    private var jsString: JSValue? = jsContext.evaluateScript("String")!!
    private var jsUint8Array: JSValue? = jsContext.evaluateScript("Uint8Array")!!
    private var jsTypeOf: JSValue? =
        jsContext.evaluateScript(
            """
            (isPromise => value => {
                if (typeof value !== 'object') return typeof value;
                try {
                    if (value instanceof Boolean) return 'boolean';
                    if (value instanceof Number) return 'number';
                    if (value instanceof String) return 'string';
                } catch (error) {
                    if (isPromise(value)) return 'Promise';
                    throw error;
                }
                if (isPromise(value)) return 'Promise';
                return typeof value;
            })($jsIsPromise)
            """.trimIndent(),
        )!!
    private var jsWrapFunction: JSValue? =
        jsContext.evaluateScript(
            """
            (function (f) {
                return new Proxy(f, {
                    apply(target, thisArg, args) {
                        return target.apply(thisArg, args);
                    },
                    construct(target, args, newTarget) {
                        const obj = Object.create(target.prototype);
                        const result = target.apply(obj, args);
                        return (result !== null && (typeof result === "object" || typeof result === "function"))
                            ? result
                            : obj;
                    }
                });
            })
            """.trimIndent(),
        )!!

    @Throws(JsException::class)
    actual override fun evaluateScript(script: String): JsValue =
        withNativeCall {
            val jsValue = jsContext.evaluateScript(script)
            throwExceptionIfNeeded()
            createValue(jsValue)
        }

    @Throws(JsException::class)
    actual override fun callFunction(
        f: JsFunction,
        args: List<JsValue>,
        thiz: JsValue,
    ): JsValue =
        withNativeCall {
            val jsValue =
                jsCallFunction.checkNotNull().callWithArguments(
                    ArrayList<JSValue>(args.size + 2).apply {
                        add((f as JsFunctionImpl).jsValue)
                        add((thiz as JsValueImpl).jsValue)
                        args.forEach { add((it as JsValueImpl).jsValue) }
                    },
                )
            throwExceptionIfNeeded()
            createValue(jsValue)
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
        withNativeCall {
            val jsValue =
                (f as JsFunctionImpl).jsValue.constructWithArguments(args.map { (it as JsValueImpl).jsValue })
            throwExceptionIfNeeded()
            createValue(jsValue)
        }

    private fun throwExceptionIfNeeded() {
        val e = jsContext.exception
        if (e != null) {
            jsContext.exception = null
            try {
                throw createException(e)
            } finally {
                // A throwing getter can leave a second exception on the JSContext.
                jsContext.exception = null
            }
        }
    }

    actual override fun createArray(value: Iterable<JsValue>): JsArray =
        JsArrayImpl(
            this,
            JSValue.valueWithObject(
                value.map { (it as JsValueImpl).jsValue },
                jsContext,
            )!!,
        ).also { registerValue(it) }

    actual override fun createBoolean(value: Boolean): JsBoolean = createValue(value) as JsBoolean

    actual override fun createBooleanObject(value: Boolean): JsBooleanObject =
        JsBooleanObjectImpl(
            this,
            jsBoolean.checkNotNull().constructWithArguments(
                listOf(
                    JSValue.valueWithBool(value, jsContext)!!,
                ),
            )!!,
            value,
        ).also { registerValue(it) }

    private fun getBooleanObjectValue(value: JSValue): Boolean {
        val primitiveValue = jsBooleanValueOf.checkNotNull().callWithArguments(listOf(value))
        throwExceptionIfNeeded()
        return primitiveValue!!.toBool()
    }

    actual override fun createDate(millis: Long): JsDate =
        createValue(jsDate.checkNotNull().constructWithArguments(listOf(millis))) as JsDate

    actual override fun createError(exception: Throwable): JsObject =
        JsObjectImpl(this, createJsError(exception))
            .also { registerValue(it) }

    actual override fun createException(error: JsValue): JsException = withNativeCall { createException((error as JsValueImpl).jsValue) }

    private fun createException(error: JSValue): JsException =
        JsException(
            if (error.isString) {
                error.toString_() ?: error.toString()
            } else {
                (
                    error
                        .takeIf { it.isObject }
                        ?.objectForKeyedSubscript("message")
                        ?.takeIf { it.isString }
                        ?: error
                ).let {
                    it.toString_() ?: it.toString()
                }
            },
            if (error.isObject) jsCauseOf.checkNotNull().callWithArguments(listOf(error))?.toObject() as? Throwable else null,
            (if (error.isObject) error.toDictionary()?.mapKeys { it.key.toString() } else null) ?: emptyMap(),
            error
                .takeIf { it.isObject }
                ?.objectForKeyedSubscript("name")
                ?.takeIf { it.isString }
                ?.let {
                    it.toString_() ?: it.toString()
                } ?: "",
        )

    private fun createJsError(exception: Throwable): JSValue {
        val message = exception.message?.ifBlank { null } ?: exception.toString()
        return jsCreateError.checkNotNull().callWithArguments(listOf(message, exception))!!
    }

    actual override fun createFunction(value: JsFunctionScope.(args: List<JsValue>) -> JsValue): JsFunction {
        // A callback can close the context while JavaScriptCore still needs its return value.
        // Keep the raw undefined alive for this frame, without retaining it in the block.
        val f: () -> JSValue = callback@{
            if (core.isClosed) return@callback JSValue.valueWithUndefinedInContext(JSContext.currentContext()!!)!!
            val undefined = (UNDEFINED as JsValueImpl).jsValue
            try {
                jsFunctionScoped(this) {
                    _thiz = createValue(JSContext.currentThis()).autoClose()
                    val result = value(this, JSContext.currentArguments()?.map { createValue(it).autoClose() } ?: emptyList())
                    if (core.isClosed) undefined else (result as JsValueImpl).jsValue
                }
            } catch (e: Exception) {
                if (!core.isClosed) jsContext.exception = createJsError(e)
                undefined
            }
        }
        return JsFunctionImpl(
            this,
            jsWrapFunction.checkNotNull().callWithArguments(listOf(JSValue.valueWithObject(f, jsContext)!!)) as JSValue,
        ).also { registerValue(it) }
    }

    actual override fun createNumber(value: Number): JsNumber = createValue(value) as JsNumber

    private fun createBigIntNumber(value: JSValue): JsNumber =
        JsNumberImpl(
            this,
            jsNumber.checkNotNull().callWithArguments(listOf(value)) as JSValue,
        )

    actual override fun createNumberObject(value: Number): JsNumberObject =
        JsNumberObjectImpl(
            this,
            jsNumber.checkNotNull().constructWithArguments(
                listOf(
                    JSValue.valueWithDouble(value.toDouble(), jsContext)!!,
                ),
            )!!,
        ).also { registerValue(it) }

    actual override fun createObject(): JsObject =
        JsObjectImpl(this, JSValue.valueWithNewObjectInContext(jsContext)!!)
            .also { registerValue(it) }

    actual override fun createPromise(executor: JsScope.(resolve: JsFunction, reject: JsFunction) -> Unit): JsPromise =
        withNativeCall {
            createPromise(executor) {
                val promise = jsPromise.checkNotNull().constructWithArguments(listOf((it as JsFunctionImpl).jsValue))
                throwExceptionIfNeeded()
                JsPromiseImpl(this, promise!!).also { registerValue(it) }
            }
        }

    actual override fun createString(value: String): JsString = createValue(value) as JsString

    actual override fun createStringObject(value: String): JsStringObject =
        JsStringObjectImpl(
            this,
            jsString.checkNotNull().constructWithArguments(
                listOf(
                    JSValue.valueWithObject(value, jsContext)!!,
                ),
            )!!,
        ).also { registerValue(it) }

    actual override fun createUint8Array(value: ByteArray): JsUint8Array =
        withNativeCall {
            JsUint8ArrayImpl(this, jsContext.createUint8Array(value)).also { registerValue(it) }
        }

    internal fun copyUint8Array(view: JSValue): JSValue {
        val copy = jsUint8Array.checkNotNull().constructWithArguments(listOf(view))
        throwExceptionIfNeeded()
        return copy.checkNotNull()
    }

    private fun createValue(value: Any?): JsValue =
        when (value) {
            null -> {
                NULL
            }

            is JsValue -> {
                value
            }

            is Boolean -> {
                JsBooleanImpl(this, JSValue.valueWithBool(value, jsContext)!!)
            }

            is Int -> {
                JsNumberImpl(this, JSValue.valueWithInt32(value, jsContext)!!)
            }

            is Number -> {
                JsNumberImpl(this, JSValue.valueWithDouble(value.toDouble(), jsContext)!!)
            }

            is String -> {
                JsStringImpl(this, JSValue.valueWithObject(value, jsContext)!!)
            }

            is ByteArray -> {
                createUint8Array(value)
            }

            is JSValue -> {
                when {
                    value.context != jsContext -> {
                        throw IllegalArgumentException("value runtime must match the JsContext runtime")
                    }

                    value.isNull -> {
                        NULL
                    }

                    value.isUndefined -> {
                        UNDEFINED
                    }

                    value.isBoolean -> {
                        JsBooleanImpl(this, value)
                    }

                    value.isNumber -> {
                        JsNumberImpl(this, value)
                    }

                    value.isString -> {
                        JsStringImpl(this, value)
                    }

                    value.isEqualToObject((globalThis as JsValueImpl).jsValue) -> {
                        globalThis
                    }

                    value.isArray -> {
                        JsArrayImpl(this, value)
                    }

                    value.isDate -> {
                        JsDateImpl(this, value)
                    }

                    value.isUint8Array() -> {
                        JsUint8ArrayImpl(this, value)
                    }

                    else -> {
                        val typeValue = jsTypeOf.checkNotNull().callWithArguments(listOf(value))
                        throwExceptionIfNeeded()
                        val type = typeValue!!.toString_()
                        when {
                            type == "Promise" -> JsPromiseImpl(this, value)
                            type == "boolean" -> JsBooleanObjectImpl(this, value, getBooleanObjectValue(value))
                            type == "number" -> JsNumberObjectImpl(this, value)
                            type == "bigint" -> createBigIntNumber(value)
                            type == "string" -> JsStringObjectImpl(this, value)
                            type == "function" -> JsFunctionImpl(this, value)
                            value.isObject -> JsObjectImpl(this, value)
                            else -> TODO()
                        }
                    }
                }
            }

            else -> {
                TODO()
            }
        }.also { registerValue(it) }

    actual override fun <T : JsValue> createValueAlias(value: T): T =
        withNativeCall {
            require(value.context === this) { "Value belongs to another JsContext" }
            if (value.isSingleton()) return@withNativeCall value
            val handle = (value as JsValueImpl).jsValue
            @Suppress("UNCHECKED_CAST")
            when (value) {
                is JsArray -> JsArrayImpl(this, handle)
                is JsFunction -> JsFunctionImpl(this, handle)
                is JsUint8Array -> JsUint8ArrayImpl(this, handle)
                is JsPromise -> JsPromiseImpl(this, handle)
                is JsDate -> JsDateImpl(this, handle, value.toMillis())
                is JsBooleanObject -> JsBooleanObjectImpl(this, handle, value.toBoolean())
                is JsNumberObject -> JsNumberObjectImpl(this, handle)
                is JsStringObject -> JsStringObjectImpl(this, handle)
                is JsObject -> JsObjectImpl(this, handle)
                is JsBoolean -> JsBooleanImpl(this, handle)
                is JsNumber -> JsNumberImpl(this, handle)
                is JsString -> JsStringImpl(this, handle)
                else -> error("Unexpected JsValue type")
            }.also { registerValue(it) } as T
        }

    internal fun registerValue(value: JsValue) {
        core.addValue(value)
    }

    actual override fun closeValue(value: JsValue) {
        core.removeValue(value)
    }

    actual override fun close() =
        core.close {
            _jsContext = null
            jsCallFunction = null
            jsBoolean = null
            jsBooleanValueOf = null
            jsDate = null
            jsCreateError = null
            jsCauseOf = null
            jsNumber = null
            jsPromise = null
            jsString = null
            jsTypeOf = null
            jsUint8Array = null
            jsWrapFunction = null
            null
        }

    actual override fun getObjectValue(
        obj: JsArray,
        index: Int,
    ): JsValue = withNativeCall { createValue((obj as JsArrayImpl).jsValue.valueAtIndex(index.toULong())) }

    actual override fun getObjectValue(
        obj: JsObject,
        key: String,
    ): JsValue = withNativeCall { createValue((obj as JsObjectImpl).jsValue.objectForKeyedSubscript(key)) }
}
