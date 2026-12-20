package app.zenmoney.jsbridge

import com.caoccao.javet.values.primitive.V8ValueBoolean
import com.caoccao.javet.values.reference.V8ValueBooleanObject

actual sealed interface JsBoolean : JsValue {
    actual fun toBoolean(): Boolean
}

actual sealed interface JsBooleanObject :
    JsObject,
    JsBoolean

internal class JsBooleanImpl(
    context: JsContext,
    v8Value: V8ValueBoolean,
) : JsValueImpl(context, v8Value),
    JsBoolean {
    override fun hashCode(): Int = toBoolean().hashCode()

    override fun equals(other: Any?): Boolean =
        other is JsBoolean &&
            other !is JsObject &&
            context === other.context &&
            toBoolean() == other.toBoolean()

    override fun toBoolean(): Boolean = (v8Value as V8ValueBoolean).value
}

internal class JsBooleanObjectImpl(
    context: JsContext,
    v8Value: V8ValueBooleanObject,
    private val value: Boolean = v8Value.valueOf().use { it.value },
) : JsObjectImpl(context, v8Value),
    JsBooleanObject {
    override fun toBoolean(): Boolean = value
}
