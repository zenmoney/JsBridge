package app.zenmoney.jsbridge

import platform.Foundation.NSDate
import platform.Foundation.timeIntervalSince1970
import platform.JavaScriptCore.JSValue
import kotlin.math.roundToLong

actual sealed interface JsDate : JsObject {
    actual fun toMillis(): Long
}

context(scope: JsScope)
fun JsDate(date: NSDate): JsDate = JsDate(scope.context, (date.timeIntervalSince1970 * 1000.0).toLong()).autoClose()

internal class JsDateImpl(
    context: JsContext,
    jsValue: JSValue,
    private val millis: Long = (jsValue.toDate()!!.timeIntervalSince1970 * 1000.0).roundToLong(),
) : JsObjectImpl(context, jsValue),
    JsDate {
    override fun hashCode(): Int = toMillis().toInt()

    override fun equals(other: Any?): Boolean = other is JsDate && context === other.context && toMillis() == other.toMillis()

    override fun toMillis(): Long = millis
}
