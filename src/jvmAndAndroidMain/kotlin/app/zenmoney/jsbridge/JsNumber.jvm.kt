package app.zenmoney.jsbridge

import com.caoccao.javet.values.primitive.V8ValueNumber
import com.caoccao.javet.values.reference.V8ValueDoubleObject
import com.caoccao.javet.values.reference.V8ValueIntegerObject
import com.caoccao.javet.values.reference.V8ValueObject

actual sealed interface JsNumber : JsValue {
    actual fun toNumber(): Number
}

actual sealed interface JsNumberObject :
    JsObject,
    JsNumber

internal class JsNumberImpl(
    context: JsContext,
    v8Value: V8ValueNumber<*>,
) : JsValueImpl(context, v8Value),
    JsNumber {
    override fun hashCode(): Int = toNumber().hashCode()

    override fun equals(other: Any?): Boolean =
        other is JsNumber &&
            other !is JsObject &&
            context === other.context &&
            toNumber() == other.toNumber()

    override fun toNumber(): Number = ((v8Value as V8ValueNumber<*>).value as Number).toDouble()
}

internal class JsNumberObjectImpl(
    context: JsContext,
    v8Value: V8ValueObject,
    private val value: Number,
) : JsObjectImpl(context, v8Value),
    JsNumberObject {
    constructor(
        context: JsContext,
        v8Value: V8ValueIntegerObject,
    ) : this(context, v8Value, v8Value.valueOf().use { it.asDouble() })

    constructor(
        context: JsContext,
        v8Value: V8ValueDoubleObject,
    ) : this(context, v8Value, v8Value.valueOf().use { it.asDouble() })

    override fun toNumber(): Number = value
}
