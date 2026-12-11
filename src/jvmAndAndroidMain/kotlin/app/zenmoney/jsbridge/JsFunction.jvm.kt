package app.zenmoney.jsbridge

import com.caoccao.javet.values.reference.V8ValueObject

actual sealed interface JsFunction : JsObject

internal class JsFunctionImpl(
    context: JsContext,
    v8Function: V8ValueObject,
) : JsObjectImpl(context, v8Function),
    JsFunction
