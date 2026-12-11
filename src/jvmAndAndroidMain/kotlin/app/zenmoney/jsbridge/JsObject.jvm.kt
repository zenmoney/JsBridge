package app.zenmoney.jsbridge

import com.caoccao.javet.values.reference.V8ValueObject

actual sealed interface JsObject : JsValue {
    actual operator fun set(
        key: String,
        value: JsValue?,
    )
}

internal open class JsObjectImpl(
    context: JsContext,
    v8Object: V8ValueObject,
) : JsValueImpl(context, v8Object),
    JsObject {
    private val hashCode = v8Object.identityHash

    val v8Object: V8ValueObject
        get() = v8Value as V8ValueObject

    override fun hashCode(): Int = hashCode

    override fun toString(): String = context.core.withNativeCall { super.toString() }

    override fun set(
        key: String,
        value: JsValue?,
    ) {
        context.core.withNativeCall {
            v8Object.set(key, ((value ?: context.NULL) as JsValueImpl).v8Value)
        }
    }
}
