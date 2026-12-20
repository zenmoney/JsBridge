package app.zenmoney.jsbridge.webview

import androidx.collection.IntIntMap
import app.zenmoney.jsbridge.JS_RUNTIME_BRIDGE
import app.zenmoney.jsbridge.JsContextClosedException
import app.zenmoney.jsbridge.expectJsonChar
import app.zenmoney.jsbridge.expectJsonEnd
import app.zenmoney.jsbridge.jsIsPromise
import app.zenmoney.jsbridge.peekJsonChar
import app.zenmoney.jsbridge.serialization.ExpressionValueCodec
import app.zenmoney.jsbridge.serialization.ExpressionValueTag
import app.zenmoney.jsbridge.serialization.JsValueWire
import app.zenmoney.jsbridge.serialization.expressionValueCoreCodecFactorySource
import app.zenmoney.jsbridge.skipJsonWhitespace
import app.zenmoney.jsbridge.toJson
import kotlin.jvm.JvmInline

internal enum class JsWebViewProtocolCode(
    val value: String,
) {
    COMMAND_CREATE_ARRAY("a"),
    COMMAND_CREATE_FUNCTION("f"),
    COMMAND_CREATE_OBJECT("o"),
    COMMAND_CREATE_PROMISE("p"),
    COMMAND_CREATE_UINT8ARRAY("y+"),

    COMMAND_WRAP_SCRIPT("w"),
    COMMAND_COMPLETE_EVALUATION("e!"),
    COMMAND_DECODE_EXPRESSION("v"),

    COMMAND_READ_UINT8ARRAY("y?"),

    COMMAND_GET_OBJECT_VALUE("g"),
    COMMAND_SET_OBJECT_VALUE("s"),

    COMMAND_CALL_FUNCTION("c"),
    COMMAND_CONSTRUCT("n"),
    COMMAND_UPDATE_REF_COUNTS("r*"),

    COMMAND_COMPLETE_NATIVE_CALLBACK("+"),
    COMMAND_FAIL_NATIVE_CALLBACK("-"),

    CALLBACK_RUNTIME_READY("i"),
    CALLBACK_RESULT("r"),
    CALLBACK_READY_RESULT("q"),
    CALLBACK_RETAINED_RESULT("R"),
    CALLBACK_ERROR("e"),
    CALLBACK_EXCEPTION("j"),
    CALLBACK_FUNCTION("f"),
    CALLBACK_ORDERED_NOTIFICATION("F"),
    CALLBACK_CANCELLABLE_NOTIFICATION("a"),
    CALLBACK_PROMISE_CREATED("p"),
    CALLBACK_DEALLOCATE("d"),
    CALLBACK_SCRIPT_WRAPPED("x"),
    ;

    private val json: String = "\"$value\""

    fun toJson(): String = json
}

internal enum class JsWebViewProtocolValueType {
    NULL,
    UNDEFINED,
    BOOLEAN,
    NUMBER,
    BIGINT,
    STRING,
    UINT8_ARRAY,
    HANDLE,
}

private const val JS_WEB_VIEW_HANDLE_TAG = "h"

@JvmInline
internal value class JsWebViewMessage private constructor(
    val value: String,
) {
    fun toScript(
        requestId: Int,
        before: JsWebViewMessage? = null,
    ): String = buildScript(requestId, true, before)

    fun toScript(before: JsWebViewMessage? = null): String = buildScript(0, false, before)

    private fun buildScript(
        requestId: Int,
        hasRequestId: Boolean,
        before: JsWebViewMessage?,
    ): String =
        buildString {
            if (before != null) {
                append(JS_WEB_VIEW_BRIDGE)
                append(".dispatch(")
                append(before.value)
                append(");")
            }
            append(JS_WEB_VIEW_BRIDGE)
            append(".dispatch(")
            append(value)
            if (hasRequestId) {
                append(',')
                append(requestId)
            }
            append(");")
        }

    fun forEachRefCountChange(block: (handle: Int, change: Int) -> Unit) {
        var index = value.indexOf('[', 1) + 1
        while (value[index] != ']') {
            val handle = value.decodePackedProtocolInt(index)
            index = value.expectJsonChar(handle.decodedProtocolIndex(), ',')
            val change = value.decodePackedProtocolInt(index)
            block(handle.decodedProtocolInt(), change.decodedProtocolInt())
            index = change.decodedProtocolIndex()
            if (value[index] == ',') index++
        }
    }

    companion object {
        private fun message(
            code: JsWebViewProtocolCode,
            arguments: String = "",
        ): JsWebViewMessage = JsWebViewMessage("""[${code.toJson()}$arguments]""")

        @Suppress("FunctionName")
        fun WrapScript(
            script: String,
            transformHandle: Int? = null,
        ): JsWebViewMessage =
            message(
                JsWebViewProtocolCode.COMMAND_WRAP_SCRIPT,
                ",${script.toJson()}" + (transformHandle?.let { ",$it" } ?: ""),
            )

        @Suppress("FunctionName")
        fun DecodeExpression(
            decoderHandle: Int,
            expression: String,
            resolvedReferenceValues: List<JsWebViewProtocolValue>,
        ): JsWebViewMessage =
            message(
                JsWebViewProtocolCode.COMMAND_DECODE_EXPRESSION,
                ",$decoderHandle,$expression,${resolvedReferenceValues.toJsonArray { it.value }}",
            )

        @Suppress("FunctionName")
        fun CreateArray(items: List<JsWebViewProtocolValue>): JsWebViewMessage =
            message(JsWebViewProtocolCode.COMMAND_CREATE_ARRAY, ",${items.toJsonArray { it.value }}")

        @Suppress("FunctionName")
        fun CreateUint8Array(value: ByteArray): JsWebViewMessage =
            message(JsWebViewProtocolCode.COMMAND_CREATE_UINT8ARRAY, ",${JsWebViewProtocolValue.Uint8Array(value).value}")

        @Suppress("FunctionName")
        fun ReadUint8Array(handle: Int): JsWebViewMessage = message(JsWebViewProtocolCode.COMMAND_READ_UINT8ARRAY, ",$handle")

        @Suppress("FunctionName")
        fun CreateFunction(callbackId: Int): JsWebViewMessage = message(JsWebViewProtocolCode.COMMAND_CREATE_FUNCTION, ",$callbackId")

        @Suppress("FunctionName")
        fun CreateObject(): JsWebViewMessage = message(JsWebViewProtocolCode.COMMAND_CREATE_OBJECT)

        @Suppress("FunctionName")
        fun CreatePromise(): JsWebViewMessage = message(JsWebViewProtocolCode.COMMAND_CREATE_PROMISE)

        @Suppress("FunctionName")
        fun GetObjectValue(
            receiverHandle: Int,
            key: String,
        ): JsWebViewMessage = message(JsWebViewProtocolCode.COMMAND_GET_OBJECT_VALUE, ",$receiverHandle,${key.toJson()}")

        @Suppress("FunctionName")
        fun GetObjectValue(
            receiverHandle: Int,
            index: Int,
        ): JsWebViewMessage = message(JsWebViewProtocolCode.COMMAND_GET_OBJECT_VALUE, ",$receiverHandle,$index")

        @Suppress("FunctionName")
        fun SetObjectValue(
            receiverHandle: Int,
            key: String,
            value: JsWebViewProtocolValue,
        ): JsWebViewMessage =
            message(
                JsWebViewProtocolCode.COMMAND_SET_OBJECT_VALUE,
                ",$receiverHandle,${key.toJson()},${value.value}",
            )

        // An evaluation completion without a value returns undefined. Its ordinary reply
        // orders us after previous commands without running a user function or parsing a script.
        val barrier = message(JsWebViewProtocolCode.COMMAND_COMPLETE_EVALUATION, ",false")

        @Suppress("FunctionName")
        fun CallFunction(
            functionHandle: Int,
            thisHandle: Int?,
            args: List<JsWebViewProtocolValue>,
            inlineError: Boolean = false,
        ): JsWebViewMessage =
            message(
                JsWebViewProtocolCode.COMMAND_CALL_FUNCTION,
                ",$functionHandle,${thisHandle ?: "null"},${args.toJsonArray { it.value }}" + if (inlineError) ",true" else "",
            )

        @Suppress("FunctionName")
        fun Construct(
            functionHandle: Int,
            args: List<JsWebViewProtocolValue>,
        ): JsWebViewMessage =
            message(
                JsWebViewProtocolCode.COMMAND_CONSTRUCT,
                ",$functionHandle,${args.toJsonArray { it.value }}",
            )

        @Suppress("FunctionName")
        fun UpdateRefCounts(changes: IntIntMap): JsWebViewMessage =
            JsWebViewMessage(
                buildString {
                    append('[')
                    append(JsWebViewProtocolCode.COMMAND_UPDATE_REF_COUNTS.toJson())
                    append(",[")
                    var first = true
                    changes.forEach { handle, change ->
                        if (!first) append(',')
                        first = false
                        append(handle)
                        append(',')
                        append(change)
                    }
                    append("]]")
                },
            )

        @Suppress("FunctionName")
        fun CompleteNativeCallback(
            jsCallbackId: Int,
            result: JsWebViewProtocolValue,
        ): JsWebViewMessage =
            message(
                JsWebViewProtocolCode.COMMAND_COMPLETE_NATIVE_CALLBACK,
                ",$jsCallbackId,${result.value}",
            )

        @Suppress("FunctionName")
        fun FailNativeCallback(
            jsCallbackId: Int,
            error: JsWebViewProtocolValue,
        ): JsWebViewMessage =
            message(
                JsWebViewProtocolCode.COMMAND_FAIL_NATIVE_CALLBACK,
                ",$jsCallbackId,${error.value}",
            )
    }
}

internal enum class JsWebViewProtocolHandleType(
    val code: Int,
) {
    OBJECT(0),
    ARRAY(1),
    FUNCTION(2),
    PROMISE(3),
    BOOLEAN_OBJECT(4),
    NUMBER_OBJECT(5),
    STRING_OBJECT(6),
    DATE(7),
    ERROR(8),
    UINT8_ARRAY(9),
    ;

    companion object {
        fun fromCode(code: Int): JsWebViewProtocolHandleType {
            for (type in entries) {
                if (type.code == code) return type
            }
            throw IllegalArgumentException("Unknown JsWebView handle type: $code")
        }
    }
}

@JvmInline
internal value class JsWebViewProtocolHandle private constructor(
    val encoded: Long,
) {
    val handle: Int
        get() = (encoded and UINT_MASK).toInt()

    val type: JsWebViewProtocolHandleType
        get() = JsWebViewProtocolHandleType.fromCode((encoded shr 32).toInt())

    companion object {
        private const val UINT_MASK = 0xffffffffL

        fun encode(
            handle: Int,
            type: JsWebViewProtocolHandleType,
        ): JsWebViewProtocolHandle {
            require(handle >= 0) { "JsWebView handle must be non-negative: $handle" }
            return JsWebViewProtocolHandle(
                (type.code.toLong() shl 32) or handle.toLong(),
            )
        }

        fun decode(encoded: Long): JsWebViewProtocolHandle {
            require(encoded >= 0) { "JsWebView encoded handle must be non-negative: $encoded" }
            val handle = encoded and UINT_MASK
            require(handle <= Int.MAX_VALUE) { "JsWebView handle is out of range: $handle" }
            JsWebViewProtocolHandleType.fromCode((encoded shr 32).toInt())
            return JsWebViewProtocolHandle(encoded)
        }
    }
}

internal sealed interface JsWebViewReply

/** A blocking script can confirm a turn before its notification reaches the owner. */
internal class JsWebViewReadyResult(
    val value: JsWebViewProtocolValue,
) : JsWebViewReply

/** A dispatched call keeps its object alive until the dispatcher accepts or discards the reply. */
internal class JsWebViewRetainedResult(
    val handle: JsWebViewProtocolHandle,
) : JsWebViewReply

internal class JsWebViewPromiseReply(
    val resolve: JsWebViewProtocolValue,
    val reject: JsWebViewProtocolValue,
    val promise: JsWebViewProtocolValue,
) : JsWebViewReply

@JvmInline
internal value class JsWebViewProtocolValue private constructor(
    val value: String,
) : JsWebViewReply {
    val type: JsWebViewProtocolValueType
        get() = value.readProtocolValueType()

    fun decodeBoolean(): Boolean = ExpressionValueCodec.decodeBoolean(JsValueWire(value))

    fun decodeNumber(): Double = ExpressionValueCodec.decodeNumber(JsValueWire(value))

    fun decodeBigIntString(): String = ExpressionValueCodec.decodeBigIntString(JsValueWire(value))

    fun decodeBigInt(): Double = decodeBigIntString().toDouble()

    fun decodeString(): String = ExpressionValueCodec.decodeString(JsValueWire(value))

    fun decodeUint8Array(): ByteArray = ExpressionValueCodec.decodeUint8Array(JsValueWire(value))

    fun decodeHandle(): JsWebViewProtocolHandle {
        var index = ExpressionValueCodec.tagPayloadStart(value, 0, JS_WEB_VIEW_HANDLE_TAG)
        index = value.skipJsonWhitespace(index)
        check(index >= value.length || value[index] != '-') { "JsWebView handle must be non-negative" }
        val numberStart = index
        var encoded = 0L
        while (index < value.length && value[index] in '0'..'9') {
            val digit = value[index] - '0'
            check(encoded <= (Long.MAX_VALUE - digit) / 10) { "JsWebView handle is out of range" }
            encoded = encoded * 10 + digit
            index++
        }
        check(index > numberStart) { "Expected integer at $numberStart" }
        check(index == numberStart + 1 || value[numberStart] != '0') { "JsWebView handle has a leading zero" }
        value.expectJsonEnd(ExpressionValueCodec.expectTaggedValueEnd(value, index))
        return JsWebViewProtocolHandle.decode(encoded)
    }

    companion object {
        private val nullValue = JsWebViewProtocolValue(ExpressionValueCodec.encodeNull().value)
        private val undefinedValue = JsWebViewProtocolValue(ExpressionValueCodec.encodeUndefined().value)
        private val falseValue = JsWebViewProtocolValue(ExpressionValueCodec.encodeBoolean(false).value)
        private val trueValue = JsWebViewProtocolValue(ExpressionValueCodec.encodeBoolean(true).value)

        @Suppress("FunctionName")
        fun Null(): JsWebViewProtocolValue = nullValue

        @Suppress("FunctionName")
        fun Undefined(): JsWebViewProtocolValue = undefinedValue

        @Suppress("FunctionName")
        fun Boolean(value: Boolean): JsWebViewProtocolValue = if (value) trueValue else falseValue

        @Suppress("FunctionName")
        fun Number(value: Number): JsWebViewProtocolValue = JsWebViewProtocolValue(ExpressionValueCodec.encodeNumber(value).value)

        @Suppress("FunctionName")
        fun BigInt(value: String): JsWebViewProtocolValue = JsWebViewProtocolValue(ExpressionValueCodec.encodeBigInt(value).value)

        @Suppress("FunctionName")
        fun String(value: String): JsWebViewProtocolValue = JsWebViewProtocolValue(ExpressionValueCodec.encodeString(value).value)

        @Suppress("FunctionName")
        fun Uint8Array(value: ByteArray): JsWebViewProtocolValue =
            JsWebViewProtocolValue(ExpressionValueCodec.encodeUint8Array(value).value)

        @Suppress("FunctionName")
        fun Handle(
            handle: Int,
            type: JsWebViewProtocolHandleType,
        ): JsWebViewProtocolValue =
            JsWebViewProtocolValue(
                "[${JS_WEB_VIEW_HANDLE_TAG.toJson()},${JsWebViewProtocolHandle.encode(handle, type).encoded}]",
            )

        internal fun fromEncoded(value: String): JsWebViewProtocolValue = JsWebViewProtocolValue(value)
    }
}

private fun String.readProtocolValueType(): JsWebViewProtocolValueType =
    if (ExpressionValueCodec.hasTag(this, 0, JS_WEB_VIEW_HANDLE_TAG)) {
        JsWebViewProtocolValueType.HANDLE
    } else {
        when (ExpressionValueCodec.valueTypeOf(this)) {
            ExpressionValueCodec.ValueType.NULL -> JsWebViewProtocolValueType.NULL
            ExpressionValueCodec.ValueType.UNDEFINED -> JsWebViewProtocolValueType.UNDEFINED
            ExpressionValueCodec.ValueType.BOOLEAN -> JsWebViewProtocolValueType.BOOLEAN
            ExpressionValueCodec.ValueType.NUMBER -> JsWebViewProtocolValueType.NUMBER
            ExpressionValueCodec.ValueType.BIGINT -> JsWebViewProtocolValueType.BIGINT
            ExpressionValueCodec.ValueType.STRING -> JsWebViewProtocolValueType.STRING
            ExpressionValueCodec.ValueType.UINT8_ARRAY -> JsWebViewProtocolValueType.UINT8_ARRAY
        }
    }

internal enum class JsWebViewCallbackKind {
    CALL,
    NOTIFICATION,
    CANCELLABLE_NOTIFICATION,
}

internal class JsWebViewMessageHandler(
    private val listener: Listener,
) {
    internal interface Listener {
        fun onRuntimeReady(sessionId: Int) {}

        fun onSuccess(
            requestId: Int,
            result: JsWebViewReply,
            afterCall: Int = 0,
        )

        fun onFailure(
            requestId: Int,
            error: JsWebViewProtocolValue,
        )

        fun onException(
            requestId: Int,
            name: String,
            message: String,
            afterCall: Int,
        ): Unit = error("Unexpected JavaScript exception")

        fun onFunction(
            jsCallbackId: Int,
            callbackId: Int,
            thiz: JsWebViewProtocolValue,
            args: List<JsWebViewProtocolValue>,
            call: Int,
            kind: JsWebViewCallbackKind,
            dependency: Int,
        )

        fun onDeallocate(handle: Int)

        fun onScriptWrapped(
            requestId: Int,
            readScript: () -> String,
        ): Unit = error("Unexpected wrapped script")
    }

    fun handle(message: String) {
        var index = message.expectJsonChar(0, '[')
        val decodedType = message.decodePackedProtocolCallbackType(index)
        val type = decodedType.decodedProtocolCode()
        index = message.expectJsonChar(decodedType.decodedProtocolIndex(), ',')

        when (type) {
            JsWebViewProtocolCode.CALLBACK_RESULT,
            JsWebViewProtocolCode.CALLBACK_READY_RESULT,
            JsWebViewProtocolCode.CALLBACK_RETAINED_RESULT,
            JsWebViewProtocolCode.CALLBACK_ERROR,
            JsWebViewProtocolCode.CALLBACK_SCRIPT_WRAPPED,
            -> {
                val request = message.decodePackedProtocolInt(index)
                val requestId = request.decodedProtocolInt()
                index = message.expectJsonChar(request.decodedProtocolIndex(), ',')
                val valueStart = message.skipJsonWhitespace(index)
                if (type == JsWebViewProtocolCode.CALLBACK_SCRIPT_WRAPPED) {
                    // Only the request header is needed on the native message thread.
                    listener.onScriptWrapped(requestId) { message.readCallbackValue(valueStart).decodeString() }
                } else if (type == JsWebViewProtocolCode.CALLBACK_ERROR) {
                    listener.onFailure(requestId, message.readCallbackValue(valueStart))
                } else {
                    val end = message.decodeProtocolValueEnd(valueStart)
                    val value = JsWebViewProtocolValue.fromEncoded(message.substring(valueStart, end))
                    val reply =
                        if (type == JsWebViewProtocolCode.CALLBACK_RETAINED_RESULT) {
                            JsWebViewRetainedResult(value.decodeHandle().also { check(it.handle != 0) })
                        } else if (type == JsWebViewProtocolCode.CALLBACK_READY_RESULT) {
                            JsWebViewReadyResult(value)
                        } else {
                            value
                        }
                    listener.onSuccess(requestId, reply, message.readCallNumber(end))
                }
            }

            JsWebViewProtocolCode.CALLBACK_EXCEPTION -> {
                val request = message.decodePackedProtocolInt(index)
                val nameStart = message.expectJsonChar(request.decodedProtocolIndex(), ',').let { message.skipJsonWhitespace(it) }
                val nameEnd = message.decodeProtocolValueEnd(nameStart)
                val messageStart = message.expectJsonChar(nameEnd, ',').let { message.skipJsonWhitespace(it) }
                val messageEnd = message.decodeProtocolValueEnd(messageStart)
                listener.onException(
                    request.decodedProtocolInt(),
                    JsWebViewProtocolValue.fromEncoded(message.substring(nameStart, nameEnd)).decodeString(),
                    JsWebViewProtocolValue.fromEncoded(message.substring(messageStart, messageEnd)).decodeString(),
                    message.readCallNumber(messageEnd),
                )
            }

            JsWebViewProtocolCode.CALLBACK_FUNCTION,
            JsWebViewProtocolCode.CALLBACK_ORDERED_NOTIFICATION,
            JsWebViewProtocolCode.CALLBACK_CANCELLABLE_NOTIFICATION,
            -> {
                val jsCallback = message.decodePackedProtocolInt(index)
                val jsCallbackId = jsCallback.decodedProtocolInt()
                index = message.expectJsonChar(jsCallback.decodedProtocolIndex(), ',')
                val callback = message.decodePackedProtocolInt(index)
                val callbackId = callback.decodedProtocolInt()
                index = message.expectJsonChar(callback.decodedProtocolIndex(), ',')

                val thisStart = message.skipJsonWhitespace(index)
                index = message.decodeProtocolValueEnd(thisStart)
                val thiz = JsWebViewProtocolValue.fromEncoded(message.substring(thisStart, index))
                index = message.expectJsonChar(index, ',')

                index = message.expectJsonChar(index, '[')
                val args: List<JsWebViewProtocolValue>
                if (message.peekJsonChar(index, ']')) {
                    index = message.expectJsonChar(index, ']')
                    args = emptyList()
                } else {
                    val decodedArgs = arrayListOf<JsWebViewProtocolValue>()
                    while (true) {
                        val valueStart = message.skipJsonWhitespace(index)
                        index = message.decodeProtocolValueEnd(valueStart)
                        decodedArgs.add(JsWebViewProtocolValue.fromEncoded(message.substring(valueStart, index)))
                        if (message.peekJsonChar(index, ']')) {
                            index = message.expectJsonChar(index, ']')
                            break
                        }
                        index = message.expectJsonChar(index, ',')
                    }
                    args = decodedArgs
                }
                // Only an ordered notification can depend on one specific earlier call.
                var dependency = 0
                val call =
                    if (type == JsWebViewProtocolCode.CALLBACK_ORDERED_NOTIFICATION) {
                        val number = message.decodePackedProtocolInt(message.expectJsonChar(index, ','))
                        dependency = message.readCallNumber(number.decodedProtocolIndex())
                        number.decodedProtocolInt().also { check(dependency < it) }
                    } else {
                        message.readCallNumber(index)
                    }
                if (type != JsWebViewProtocolCode.CALLBACK_FUNCTION) check(call > 0) { "Ordered notification requires a call number" }
                val kind =
                    when {
                        type == JsWebViewProtocolCode.CALLBACK_CANCELLABLE_NOTIFICATION -> JsWebViewCallbackKind.CANCELLABLE_NOTIFICATION
                        call == 0 || type == JsWebViewProtocolCode.CALLBACK_ORDERED_NOTIFICATION -> JsWebViewCallbackKind.NOTIFICATION
                        else -> JsWebViewCallbackKind.CALL
                    }
                listener.onFunction(jsCallbackId, callbackId, thiz, args, call, kind, dependency)
            }

            JsWebViewProtocolCode.CALLBACK_PROMISE_CREATED -> {
                val request = message.decodePackedProtocolInt(index)
                index = message.expectJsonChar(request.decodedProtocolIndex(), ',')

                val resolveStart = message.skipJsonWhitespace(index)
                index = message.decodeProtocolValueEnd(resolveStart)
                val resolve = JsWebViewProtocolValue.fromEncoded(message.substring(resolveStart, index))
                index = message.expectJsonChar(index, ',')

                val rejectStart = message.skipJsonWhitespace(index)
                index = message.decodeProtocolValueEnd(rejectStart)
                val reject = JsWebViewProtocolValue.fromEncoded(message.substring(rejectStart, index))
                index = message.expectJsonChar(index, ',')
                val promise = message.readCallbackValue(message.skipJsonWhitespace(index))
                listener.onSuccess(request.decodedProtocolInt(), JsWebViewPromiseReply(resolve, reject, promise))
            }

            JsWebViewProtocolCode.CALLBACK_RUNTIME_READY -> {
                val session = message.decodePackedProtocolInt(index)
                message.expectProtocolMessageEnd(session.decodedProtocolIndex())
                listener.onRuntimeReady(session.decodedProtocolInt())
            }

            JsWebViewProtocolCode.CALLBACK_DEALLOCATE -> {
                val handle = message.decodePackedProtocolInt(index)
                index = handle.decodedProtocolIndex()
                message.expectProtocolMessageEnd(index)
                listener.onDeallocate(handle.decodedProtocolInt())
            }

            else -> {
                error("Expected JsWebView callback code")
            }
        }
    }
}

// Cursor decoders pack the next source index into the upper half, avoiding an allocated Pair result.
private fun String.decodePackedProtocolCallbackType(startIndex: Int): Long {
    val index = skipJsonWhitespace(startIndex)
    check(index + 2 < length && this[index] == '"' && this[index + 2] == '"') {
        "Expected JsWebView callback tag at $index"
    }
    val type =
        when (this[index + 1]) {
            JsWebViewProtocolCode.CALLBACK_RUNTIME_READY.value[0] -> JsWebViewProtocolCode.CALLBACK_RUNTIME_READY
            JsWebViewProtocolCode.CALLBACK_RESULT.value[0] -> JsWebViewProtocolCode.CALLBACK_RESULT
            JsWebViewProtocolCode.CALLBACK_READY_RESULT.value[0] -> JsWebViewProtocolCode.CALLBACK_READY_RESULT
            JsWebViewProtocolCode.CALLBACK_RETAINED_RESULT.value[0] -> JsWebViewProtocolCode.CALLBACK_RETAINED_RESULT
            JsWebViewProtocolCode.CALLBACK_ERROR.value[0] -> JsWebViewProtocolCode.CALLBACK_ERROR
            JsWebViewProtocolCode.CALLBACK_EXCEPTION.value[0] -> JsWebViewProtocolCode.CALLBACK_EXCEPTION
            JsWebViewProtocolCode.CALLBACK_FUNCTION.value[0] -> JsWebViewProtocolCode.CALLBACK_FUNCTION
            JsWebViewProtocolCode.CALLBACK_CANCELLABLE_NOTIFICATION.value[0] -> JsWebViewProtocolCode.CALLBACK_CANCELLABLE_NOTIFICATION
            JsWebViewProtocolCode.CALLBACK_ORDERED_NOTIFICATION.value[0] -> JsWebViewProtocolCode.CALLBACK_ORDERED_NOTIFICATION
            JsWebViewProtocolCode.CALLBACK_PROMISE_CREATED.value[0] -> JsWebViewProtocolCode.CALLBACK_PROMISE_CREATED
            JsWebViewProtocolCode.CALLBACK_DEALLOCATE.value[0] -> JsWebViewProtocolCode.CALLBACK_DEALLOCATE
            JsWebViewProtocolCode.CALLBACK_SCRIPT_WRAPPED.value[0] -> JsWebViewProtocolCode.CALLBACK_SCRIPT_WRAPPED
            else -> throw IllegalArgumentException("Unknown JsWebView callback kind at ${index + 1}")
        }
    return ((index + 3).toLong() shl 32) or type.ordinal.toLong()
}

private fun String.readCallbackValue(start: Int): JsWebViewProtocolValue {
    val end = decodeProtocolValueEnd(start)
    expectProtocolMessageEnd(end)
    return JsWebViewProtocolValue.fromEncoded(substring(start, end))
}

// An omitted call number means a notification or a reply without earlier native calls.
private fun String.readCallNumber(index: Int): Int {
    if (peekJsonChar(index, ']')) {
        expectProtocolMessageEnd(index)
        return 0
    }
    val number = decodePackedProtocolInt(expectJsonChar(index, ','))
    expectProtocolMessageEnd(number.decodedProtocolIndex())
    return number.decodedProtocolInt().also { check(it > 0) }
}

private fun String.decodeProtocolValueEnd(startIndex: Int): Int {
    if (!ExpressionValueCodec.hasTag(this, startIndex, JS_WEB_VIEW_HANDLE_TAG)) {
        return ExpressionValueCodec.skipValue(this, startIndex)
    }
    var index = ExpressionValueCodec.tagPayloadStart(this, startIndex, JS_WEB_VIEW_HANDLE_TAG)
    index = skipProtocolHandle(index)
    return ExpressionValueCodec.expectTaggedValueEnd(this, index)
}

private fun Long.decodedProtocolCode(): JsWebViewProtocolCode = JsWebViewProtocolCode.entries[toInt()]

private fun String.decodePackedProtocolInt(startIndex: Int): Long {
    var index = skipJsonWhitespace(startIndex)
    val isNegative = index < length && this[index] == '-'
    if (isNegative) index++
    val numberStart = index
    val limit = if (isNegative) -(Int.MIN_VALUE.toLong()) else Int.MAX_VALUE.toLong()
    var value = 0L
    while (index < length && this[index] in '0'..'9') {
        val digit = this[index] - '0'
        check(value <= (limit - digit) / 10) { "Integer is out of range at $numberStart" }
        value = value * 10 + digit
        index++
    }
    check(index > numberStart) { "Expected integer at $numberStart" }
    check(index == numberStart + 1 || this[numberStart] != '0') { "Integer has a leading zero at $numberStart" }
    if (isNegative) value = -value
    return (index.toLong() shl 32) or (value and 0xffffffffL)
}

private fun Long.decodedProtocolIndex(): Int = (this ushr 32).toInt()

private fun Long.decodedProtocolInt(): Int = toInt()

private fun String.skipProtocolHandle(startIndex: Int): Int {
    var index = skipJsonWhitespace(startIndex)
    check(index >= length || this[index] != '-') { "JsWebView handle must be non-negative" }
    val numberStart = index
    var value = 0L
    while (index < length && this[index] in '0'..'9') {
        val digit = this[index] - '0'
        check(value <= (Long.MAX_VALUE - digit) / 10) { "JsWebView handle is out of range at $numberStart" }
        value = value * 10 + digit
        index++
    }
    check(index > numberStart) { "Expected integer at $numberStart" }
    check(index == numberStart + 1 || this[numberStart] != '0') { "JsWebView handle has a leading zero at $numberStart" }
    JsWebViewProtocolHandle.decode(value)
    return index
}

private fun String.expectProtocolMessageEnd(startIndex: Int) {
    expectJsonEnd(expectJsonChar(startIndex, ']'))
}

// A symbol keeps the runtime out of page code that copies or removes string-named globals.
internal const val JS_WEB_VIEW_BRIDGE = JS_RUNTIME_BRIDGE
internal const val JS_WEB_VIEW_ANDROID_INTERFACE = "__appZenmoneyJsBridgeNative"
internal const val JS_WEB_VIEW_IOS_HANDLER = "appZenmoneyJsBridge"

private val jsWebViewExpressionValueCodecTags =
    listOf(
        ExpressionValueTag.NULL,
        ExpressionValueTag.UNDEFINED,
        ExpressionValueTag.BOOLEAN,
        ExpressionValueTag.NUMBER,
        ExpressionValueTag.BIGINT,
        ExpressionValueTag.STRING,
        ExpressionValueTag.UINT8_ARRAY,
    )

internal val jsWebViewDisposeRuntimeScript: String =
    "$JS_WEB_VIEW_BRIDGE && $JS_WEB_VIEW_BRIDGE.dispose();"

// Protocol encoding may first be used on Main. Build the installer only when its script is requested.
internal val jsWebViewRuntimeInstaller by lazy(::buildJsWebViewRuntimeInstaller)

private fun buildJsWebViewRuntimeInstaller(): String =
    """
    (function (sessionId) {
        if ($JS_WEB_VIEW_BRIDGE && $JS_WEB_VIEW_BRIDGE.sessionId === sessionId) return;

        const coreCodec = ($expressionValueCoreCodecFactorySource)({
            enabledTags: [${jsWebViewExpressionValueCodecTags.joinToString(",") { it.toJson() }}],
            maxGraphId: 2147483647,
        });
        let wrapScript = ($jsWebViewAcornScriptWrapperSource);
        const isPromise = $jsIsPromise;
    """ + jsWebViewRuntimeBody()

// Drop indentation only from this body. It contains no multiline literals. Keep the
// embedded parser and codec above untouched, including their whitespace and comments.
private fun jsWebViewRuntimeBody(): String =
    """
        const objectByHandle = new Map();
        const handleByObject = new WeakMap();
        // Native wrappers share one reference; callbacks add temporary references to the same count.
        const refCountByHandle = new Map();
        const pendingJsCallbacks = new Map();
        const disposeCallbacks = new Set();
        // Roll back unposted handles unless a nested post published them.
        const unpublishedHandles = new Set();
        const contextClosedMessage = ${JsContextClosedException.MESSAGE.toJson()};
        let disposed = false;
        let finalizationRegistry = typeof FinalizationRegistry === "function"
            ? new FinalizationRegistry(handle => {
                try {
                    post('[${JsWebViewProtocolCode.CALLBACK_DEALLOCATE.toJson()},' + handle + ']');
                } catch (_) {
                }
            })
            : null;

        const maxHandle = 2147483647;
        let nextHandle = 1;
        let nextJsCallbackId = 1;
        let postedCalls = 0;
        const notificationReceiver = {};
        const oneWayNotificationReceiver = {};
        const orderedNotificationReceiver = {};
        const registrationCall = Symbol();
        const cancellableNotificationReceiver = {};
        const deferredResults = new WeakMap();
        let probeWork = null;
        // A wakeup can overtake a script reply, or reach native after a later
        // script has cancelled it. Use existing IDs to tell the two orders apart.
        // Positive IDs identify script results, negative IDs identify native replies.
        let lastReply = 0;

        objectByHandle.set(0, globalThis);
        handleByObject.set(globalThis, 0);

        function retainHandle(handle) {
            updateHandleRefCount(handle, 1);
        }

        function releaseHandle(handle) {
            updateHandleRefCount(handle, -1);
        }

        function retainCallbackHandles(handles) {
            for (let i = 0; i < handles.length; i += 2) retainHandle(handles[i]);
        }

        function releaseCallbackHandles(handles) {
            for (let i = 0; i < handles.length; i += 2) releaseHandle(handles[i]);
        }

        function commitHandles(handles) {
            // A nested call may send the same handle; an outer failure must then preserve it.
            if (unpublishedHandles.size === 0) return;
            for (let i = 0; i < handles.length; i += 2) unpublishedHandles.delete(handles[i]);
        }

        function rollbackHandles(handles) {
            // Pairs contain the handle and its change: 0 = existing, 1 = allocated, 2 = re-exported.
            for (let i = handles.length - 2; i >= 0; i -= 2) {
                const handle = handles[i];
                const state = handles[i + 1];
                if (state === 1 && unpublishedHandles.delete(handle)) {
                    const value = objectByHandle.get(handle);
                    handleByObject.delete(value);
                    if (finalizationRegistry) finalizationRegistry.unregister(value);
                    releaseHandle(handle);
                } else if (state === 2 && unpublishedHandles.delete(handle) && !refCountByHandle.has(handle)) {
                    objectByHandle.delete(handle);
                }
            }
        }

        function updateHandleRefCount(handle, change) {
            if (disposed || handle === 0) return;
            const refCount = (refCountByHandle.get(handle) || 0) + change;
            if (refCount > 0) {
                refCountByHandle.set(handle, refCount);
            } else {
                // A zero delta must also drop an unowned value kept alive by re-export.
                refCountByHandle.delete(handle);
                objectByHandle.delete(handle);
            }
        }

        // Capture the receiver as well as the method: subsequent page cleanup must not
        // disconnect callbacks by hiding webkit or the Android JavascriptInterface global.
        const androidChannel = window.$JS_WEB_VIEW_ANDROID_INTERFACE;
        const hasAndroidChannel = androidChannel && typeof androidChannel.postMessage === "function";
        const appleChannel = !hasAndroidChannel && window.webkit && window.webkit.messageHandlers && window.webkit.messageHandlers.$JS_WEB_VIEW_IOS_HANDLER;
        const sendToNative = hasAndroidChannel
            ? androidChannel.postMessage.bind(androidChannel)
            : appleChannel && typeof appleChannel.postMessage === "function"
                ? appleChannel.postMessage.bind(appleChannel)
                : null;
        function post(message) {
            if (disposed) throw new Error(contextClosedMessage);
            if (!sendToNative) throw new Error("JsWebView native bridge is not installed");
            if (hasAndroidChannel) sendToNative(message, sessionId);
            else sendToNative(message);
        }

        const handleTypeFactor = 4294967296;

        function encodeHandle(handle, type) {
            return type * handleTypeFactor + handle;
        }

        function decodeHandle(encodedHandle) {
            return encodedHandle % handleTypeFactor;
        }

        function decode(arg) {
            if (Array.isArray(arg) && arg[0] === ${JS_WEB_VIEW_HANDLE_TAG.toJson()}) {
                if (arg.length !== 2 || typeof arg[1] !== "number") {
                    throw new Error("Invalid JsWebView handle");
                }
                return objectByHandle.get(decodeHandle(arg[1]));
            }
            const graph = Array.isArray(arg) && arg[0] === ${ExpressionValueTag.UINT8_ARRAY.toJson()}
                ? coreCodec.createGraphContext()
                : undefined;
            const decoded = coreCodec.decode(arg, graph);
            if (decoded !== coreCodec.notHandled) return decoded;
            throw new Error("Unknown JsWebView argument");
        }

        function encode(value, handles, type) {
            if (disposed) throw new Error(contextClosedMessage);
            const valueType = typeof value;
            if (value === null || valueType !== "object" && valueType !== "function") {
                const encoded = coreCodec.encode(value);
                if (encoded === coreCodec.notHandled) throw new Error("Unsupported JsWebView value " + valueType);
                return coreCodec.stringifyJson(encoded);
            }
            if (!handles && value !== globalThis) throw new TypeError("One-way notifications require primitive arguments");
            let handle = handleByObject.get(value);
            let state = 0;
            if (handle === undefined) {
                if (nextHandle >= maxHandle) {
                    throw new Error("JsWebView handle limit reached");
                }
                handle = nextHandle++;
                handleByObject.set(value, handle);
                // Supply the first native reference without requiring a separate retain command.
                retainHandle(handle);
                unpublishedHandles.add(handle);
                state = 1;
                if (finalizationRegistry) {
                    finalizationRegistry.register(value, handle, value);
                }
            } else if (handle !== 0 && !objectByHandle.has(handle)) {
                state = 2;
                unpublishedHandles.add(handle);
            }
            if (handle !== 0) handles.push(handle, state);
            // Keep re-exported values reachable until the native refcount batch arrives.
            objectByHandle.set(handle, value);
            if (type === undefined) type = typeOf(value);
            return '[${JS_WEB_VIEW_HANDLE_TAG.toJson()},' + encodeHandle(handle, type) + ']';
        }

        function typeOf(value) {
            if (typeof value === "function") return ${JsWebViewProtocolHandleType.FUNCTION.code};
            try {
                if (Array.isArray(value)) return ${JsWebViewProtocolHandleType.ARRAY.code};
                if (value instanceof Uint8Array) return ${JsWebViewProtocolHandleType.UINT8_ARRAY.code};
                if (value instanceof Date) return ${JsWebViewProtocolHandleType.DATE.code};
                if (value instanceof Boolean) return ${JsWebViewProtocolHandleType.BOOLEAN_OBJECT.code};
                if (value instanceof Number) return ${JsWebViewProtocolHandleType.NUMBER_OBJECT.code};
                if (value instanceof String) return ${JsWebViewProtocolHandleType.STRING_OBJECT.code};
                if (value instanceof Error) return ${JsWebViewProtocolHandleType.ERROR.code};
            } catch (_) {
            }
            try {
                if (isPromise(value)) return ${JsWebViewProtocolHandleType.PROMISE.code};
            } catch (_) {
            }
            return ${JsWebViewProtocolHandleType.OBJECT.code};
        }

        function encodeAsList(values, handles) {
            let result = "[";
            for (let i = 0; i < values.length; i++) {
                if (i !== 0) {
                    result += ",";
                }
                result += encode(values[i], handles);
            }
            result += "]";
            return result;
        }

        function promiseReply(requestId, handles) {
            let resolve, reject;
            let called = false;
            const promise = new Promise((res, rej) => {
                if (called) return;
                called = true;
                resolve = res;
                reject = rej;
            });
            if (typeof resolve !== "function" || typeof reject !== "function") {
                throw new TypeError("Promise constructor must provide resolve and reject synchronously");
            }
            if (!isPromise(promise)) throw new TypeError("Expected a Promise or thenable");
            return '[${JsWebViewProtocolCode.CALLBACK_PROMISE_CREATED.toJson()},' + requestId + ',' +
                encode(resolve, handles, ${JsWebViewProtocolHandleType.FUNCTION.code}) + ',' +
                encode(reject, handles, ${JsWebViewProtocolHandleType.FUNCTION.code}) + ',' +
                encode(promise, handles, ${JsWebViewProtocolHandleType.PROMISE.code}) + ']';
        }

        // A dispatched call must not require synchronous property reads from native code.
        function postException(requestId, error, afterCall) {
            let name = "Error";
            let message = "JavaScript exception";
            if (error === null || (typeof error !== "object" && typeof error !== "function")) {
                message = String(error);
            } else {
                // Either property can be a throwing getter.
                try {
                    const value = error.name;
                    if (typeof value === "string") name = value;
                } catch (_) {}
                try {
                    const value = error.message;
                    if (typeof value === "string") message = value;
                } catch (_) {}
            }
            post('[${JsWebViewProtocolCode.CALLBACK_EXCEPTION.toJson()},' + requestId + ',' +
                coreCodec.stringifyJson(name) + ',' + coreCodec.stringifyJson(message) + (afterCall ? ',' + afterCall : '') + ']');
        }

        function runCommand (command, handles) {
            switch (command[0]) {
                case ${JsWebViewProtocolCode.COMMAND_COMPLETE_EVALUATION.toJson()}: {
                    if (command[1]) throw command[2];
                    if (command[3] === undefined) return encode(command[2], handles);
                    const transform = objectByHandle.get(command[3]);
                    if (typeof transform !== "function") throw new Error("Unknown evaluation value transform handle");
                    return encode(transform(command[2]), handles);
                }

                case ${JsWebViewProtocolCode.COMMAND_DECODE_EXPRESSION.toJson()}: {
                    if (command.length !== 4 || typeof command[1] !== "number" || !Array.isArray(command[3])) {
                        throw new Error("Invalid expression decode command");
                    }
                    const decoder = objectByHandle.get(command[1]);
                    if (typeof decoder !== "function") throw new Error("Unknown expression decoder handle");
                    return encode(decoder(command[2], command[3].map(decode), true), handles);
                }

                case ${JsWebViewProtocolCode.COMMAND_CREATE_ARRAY.toJson()}:
                    return encode(command[1].map(decode), handles);

                case ${JsWebViewProtocolCode.COMMAND_CREATE_OBJECT.toJson()}:
                    return encode({}, handles);

                case ${JsWebViewProtocolCode.COMMAND_CREATE_UINT8ARRAY.toJson()}: {
                    if (!Array.isArray(command[1]) || command[1][0] !== ${ExpressionValueTag.UINT8_ARRAY.toJson()}) {
                        throw new Error("Expected encoded Uint8Array");
                    }
                    const value = coreCodec.decode(command[1], coreCodec.createGraphContext());
                    return encode(value, handles);
                }

                case ${JsWebViewProtocolCode.COMMAND_READ_UINT8ARRAY.toJson()}: {
                    const encoded = coreCodec.encode(objectByHandle.get(command[1]), coreCodec.createGraphContext());
                    if (encoded === coreCodec.notHandled || encoded[0] !== ${ExpressionValueTag.UINT8_ARRAY.toJson()}) {
                        throw new Error("Expected Uint8Array handle");
                    }
                    return coreCodec.stringifyJson(encoded);
                }

                case ${JsWebViewProtocolCode.COMMAND_CREATE_FUNCTION.toJson()}: {
                    const callbackId = command[1];
                    return encode(function (...args) {
                        if (disposed) throw new Error(contextClosedMessage);
                        // ID zero needs no reply, Promise or retained callback handles.
                        if (this === oneWayNotificationReceiver) {
                            post('[${JsWebViewProtocolCode.CALLBACK_FUNCTION.toJson()},0,' + callbackId + ',' +
                                encode(globalThis) + ',' + encodeAsList(args) + ']');
                            return;
                        }
                        const orderedNotification = this === orderedNotificationReceiver;
                        const cancellableNotification = this === cancellableNotificationReceiver;
                        const registration = orderedNotification ? args.shift() : null;
                        const dependency = registration && registration[registrationCall];
                        const notification = orderedNotification || cancellableNotification || this === notificationReceiver;
                        const thiz = notification ? globalThis : this;
                        let call = 0;
                        const reply = new Promise((resolve, reject) => {
                            const jsCallbackId = nextJsCallbackId++;
                            const callbackHandles = [];
                            try {
                                const encodedThis = encode(thiz, callbackHandles);
                                const encodedArgs = encodeAsList(args, callbackHandles);
                                retainCallbackHandles(callbackHandles);
                                pendingJsCallbacks.set(jsCallbackId, { resolve, reject, handles: callbackHandles, notification });
                                // Number calls that must precede an idle reply. Encoding can reenter this function
                                // or fail, and a failed post must leave no gap for the next idle check.
                                if (this !== notificationReceiver) call = ++postedCalls;
                                const type = orderedNotification
                                    ? '${JsWebViewProtocolCode.CALLBACK_ORDERED_NOTIFICATION.toJson()}'
                                    : cancellableNotification ? '${JsWebViewProtocolCode.CALLBACK_CANCELLABLE_NOTIFICATION.toJson()}'
                                    : '${JsWebViewProtocolCode.CALLBACK_FUNCTION.toJson()}';
                                post(
                                    '[' + type + ',' +
                                    jsCallbackId + ',' + callbackId + ',' + encodedThis + ',' + encodedArgs +
                                    (call ? ',' + call : '') + (dependency ? ',' + dependency : '') + ']'
                                );
                                commitHandles(callbackHandles);
                            } catch (error) {
                                if (call && call === postedCalls) postedCalls--;
                                call = 0;
                                if (pendingJsCallbacks.delete(jsCallbackId)) releaseCallbackHandles(callbackHandles);
                                rollbackHandles(callbackHandles);
                                reject(error);
                            }
                        });
                        if (cancellableNotification) reply[registrationCall] = call;
                        return reply;
                    }, handles);
                }

                case ${JsWebViewProtocolCode.COMMAND_GET_OBJECT_VALUE.toJson()}: {
                    const receiver = objectByHandle.get(command[1]);
                    return encode(receiver[command[2]], handles);
                }

                case ${JsWebViewProtocolCode.COMMAND_SET_OBJECT_VALUE.toJson()}: {
                    const receiver = objectByHandle.get(command[1]);
                    receiver[command[2]] = decode(command[3]);
                    return encode(undefined, handles);
                }

                case ${JsWebViewProtocolCode.COMMAND_CALL_FUNCTION.toJson()}: {
                    const f = objectByHandle.get(command[1]);
                    const thiz = command[2] == null ? globalThis : objectByHandle.get(command[2]);
                    const value = f.apply(thiz, command[3].map(decode));
                    if (handles && value !== null && typeof value === "object") {
                        const read = deferredResults.get(value);
                        if (read) return read;
                    }
                    return handles === undefined ? undefined : encode(value, handles);
                }

                case ${JsWebViewProtocolCode.COMMAND_CONSTRUCT.toJson()}: {
                    const f = objectByHandle.get(command[1]);
                    const value = new f(...command[2].map(decode));
                    return encode(value, handles);
                }

                case ${JsWebViewProtocolCode.COMMAND_UPDATE_REF_COUNTS.toJson()}: {
                    const changes = command[1];
                    for (let i = 0; i < changes.length; i += 2) {
                        updateHandleRefCount(changes[i], changes[i + 1]);
                    }
                    return encode(undefined, handles);
                }

                default:
                    throw new Error("unexpected JsWebView message " + command[0]);
            }
        }

        function postResult(id, result, handles, afterCall, dispatched, ready) {
            if (!dispatched) lastReply = id;
            // While delivery waits for earlier calls another wrapper can release the same object.
            const hold = dispatched && handles.length;
            const tag = ready === true ? '${JsWebViewProtocolCode.CALLBACK_READY_RESULT.toJson()}'
                : hold ? '${JsWebViewProtocolCode.CALLBACK_RETAINED_RESULT.toJson()}' : '${JsWebViewProtocolCode.CALLBACK_RESULT.toJson()}';
            if (hold) retainHandle(handles[0]);
            try {
                post('[' + tag + ',' + id + ',' + result + (afterCall ? ',' + afterCall : '') + ']');
            } catch (error) {
                if (hold) releaseHandle(handles[0]);
                throw error;
            }
        }

        async function finishCall(id, read, handles, afterCall, dispatched) {
            await undefined;
            // Match the wakeup delay on registration. A chained continuation may
            // retract an earlier turn before the script's reply reaches native.
            if (typeof read !== "function") await undefined;
            if (disposed) return;
            try {
                if (typeof read === "function") {
                    postResult(id, encode(read(), handles), handles, afterCall, dispatched);
                } else {
                    // A direct Promise continuation may have cancelled the reported turn.
                    postResult(id, read, handles, afterCall, dispatched, !!(probeWork && probeWork()));
                }
                commitHandles(handles);
            } catch (error) {
                rollbackHandles(handles);
                postException(id, error, afterCall);
            }
        }

        const bridge = {
            sessionId,
            get lastReply() { return lastReply; },
            // Only notifications covered by a state snapshot may arrive after an idle reply.
            // An ordered notification takes the registration Promise as its first argument.
            // Only its call number crosses the bridge, so unrelated calls never delay cancellation.
            asNotification(callback, mode) {
                if (mode === "oneWay") return callback.bind(oneWayNotificationReceiver);
                if (mode === "cancellable") return callback.bind(cancellableNotificationReceiver);
                if (mode === "ordered") return callback.bind(orderedNotificationReceiver);
                return callback.bind(notificationReceiver);
            },
            // Returning this token samples read() one microtask later in the same reply.
            // Ordinary functions, objects and Promises keep their normal return semantics.
            deferResult(read) {
                const token = {};
                deferredResults.set(token, read);
                return token;
            },
            setWorkProbe(probe) {
                probeWork = probe;
            },
            addDisposeCallback (callback) {
                if (disposed) {
                    try { callback(); } catch (_) {}
                    return () => {};
                }
                disposeCallbacks.add(callback);
                return () => { disposeCallbacks.delete(callback); };
            },
            dispose () {
                if (disposed) return;
                disposed = true;
                const callbacks = Array.from(disposeCallbacks);
                disposeCallbacks.clear();
                for (const callback of callbacks) {
                    try { callback(); } catch (_) {}
                }
                const error = new Error(contextClosedMessage);
                for (const callback of pendingJsCallbacks.values()) callback.reject(error);
                pendingJsCallbacks.clear();
                objectByHandle.clear();
                refCountByHandle.clear();
                unpublishedHandles.clear();
                wrapScript = null;
                finalizationRegistry = null;
                if ($JS_WEB_VIEW_BRIDGE === bridge) delete $JS_WEB_VIEW_BRIDGE;
            },
            dispatch (message, requestId) {
                if (disposed) return;
                if (requestId !== undefined) {
                    const handles = [];
                    // Only dispatched calls and barriers wait for delivery of earlier native calls.
                    // Blocking calls must never wait for the dispatcher that is making the request.
                    const dispatched = message[0] === ${JsWebViewProtocolCode.COMMAND_CALL_FUNCTION.toJson()} && message[4] === true;
                    const afterCall = (
                        dispatched ||
                        message[0] === ${JsWebViewProtocolCode.COMMAND_COMPLETE_EVALUATION.toJson()} && message.length === 2
                    ) ? postedCalls : 0;
                    try {
                        if (message[0] === ${JsWebViewProtocolCode.COMMAND_WRAP_SCRIPT.toJson()}) {
                            const script = wrapScript(message[1], requestId, message[2]);
                            post('[${JsWebViewProtocolCode.CALLBACK_SCRIPT_WRAPPED.toJson()},' + requestId + ',' + coreCodec.stringifyJson(script) + ']');
                            return;
                        }
                        if (message[0] === ${JsWebViewProtocolCode.COMMAND_CREATE_PROMISE.toJson()}) {
                            const reply = promiseReply(requestId, handles);
                            lastReply = requestId;
                            post(reply);
                        } else {
                            const result = runCommand(message, handles);
                            if (typeof result === "function" || (!dispatched && probeWork && probeWork())) {
                                finishCall(requestId, result, handles, afterCall, dispatched);
                                return;
                            }
                            postResult(requestId, result, handles, afterCall, dispatched);
                        }
                        commitHandles(handles);
                    } catch (error) {
                        rollbackHandles(handles);
                        if (dispatched) {
                            postException(requestId, error, afterCall);
                            return;
                        }
                        const errorHandles = [];
                        try {
                            lastReply = requestId;
                            post('[${JsWebViewProtocolCode.CALLBACK_ERROR.toJson()},' + requestId + ',' + encode(error, errorHandles) + ']');
                            commitHandles(errorHandles);
                        } catch (postError) {
                            rollbackHandles(errorHandles);
                            throw postError;
                        }
                    }
                    return;
                }

                if (message[0] === ${JsWebViewProtocolCode.COMMAND_CALL_FUNCTION.toJson()}) {
                    // This call has no result listener. A JS exception is not a native evaluation failure.
                    try { runCommand(message); } catch (_) {}
                    return;
                }

                if (message[0] === ${JsWebViewProtocolCode.COMMAND_UPDATE_REF_COUNTS.toJson()}) {
                    runCommand(message);
                    return;
                }

                const jsCallbackId = message[1];
                const callback = pendingJsCallbacks.get(jsCallbackId);
                if (!callback) {
                    return;
                }
                pendingJsCallbacks.delete(jsCallbackId);
                if (!callback.notification) lastReply = -jsCallbackId;
                try {
                    switch (message[0]) {
                        case ${JsWebViewProtocolCode.COMMAND_COMPLETE_NATIVE_CALLBACK.toJson()}:
                            callback.resolve(decode(message[2]));
                            break;
                        case ${JsWebViewProtocolCode.COMMAND_FAIL_NATIVE_CALLBACK.toJson()}:
                            callback.reject(decode(message[2]));
                            break;
                        default:
                            callback.reject(new Error("unexpected JsWebView message " + message[0]));
                    }
                } catch (e) {
                    callback.reject(e);
                } finally {
                    releaseCallbackHandles(callback.handles);
                }
            },
        };
        Object.defineProperty(globalThis, globalThis.Symbol.for('app.zenmoney.jsbridge'), {
            value: bridge, configurable: true, writable: false, enumerable: false,
        });
        if (sessionId !== null) post('[${JsWebViewProtocolCode.CALLBACK_RUNTIME_READY.toJson()},' + sessionId + ']');
    })
    """.lineSequence().joinToString("\n") {
        it.trimStart()
    }

internal fun createJsWebViewRuntimeScript(sessionId: Int): String = "$jsWebViewRuntimeInstaller($sessionId); true;"

private fun <T> List<T>.toJsonArray(item: (T) -> String): String = joinToString(separator = ",", prefix = "[", postfix = "]") { item(it) }
