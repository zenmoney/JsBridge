package app.zenmoney.jsbridge

import platform.JavaScriptCore.JSValue
import platform.JavaScriptCore.objectForKeyedSubscript

actual sealed interface JsArray : JsObject {
    actual val size: Int
}

internal class JsArrayImpl(
    context: JsContext,
    jsValue: JSValue,
) : JsObjectImpl(context, jsValue),
    JsArray {
    override val size: Int
        get() = context.withNativeCall { jsValue.objectForKeyedSubscript("length")?.toInt32() ?: 0 }
}
