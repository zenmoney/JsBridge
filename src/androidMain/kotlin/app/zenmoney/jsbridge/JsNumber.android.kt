package app.zenmoney.jsbridge

import com.eclipsesource.v8.V8Object

actual sealed interface JsNumber : JsValue {
    actual fun toNumber(): Number
}

actual sealed interface JsNumberObject :
    JsObject,
    JsNumber

internal class JsNumberImpl(
    context: JsContext,
    value: Double,
) : JsValueImpl(context, value),
    JsNumber {
    override fun hashCode(): Int = toNumber().hashCode()

    override fun equals(other: Any?): Boolean =
        other is JsNumber &&
            other !is JsObject &&
            context === other.context &&
            toNumber() == other.toNumber()

    override fun toNumber(): Number = v8Value as Number
}

internal class JsNumberObjectImpl(
    context: JsContext,
    v8Value: V8Object,
    private val value: Double = v8Value.toString().toDouble(),
) : JsObjectImpl(context, v8Value),
    JsNumberObject {
    override fun toNumber(): Number = value
}
