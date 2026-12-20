package app.zenmoney.jsbridge

expect sealed interface JsArray : JsObject {
    val size: Int
}

internal fun JsArray.getValue(index: Int): JsValue = context.getObjectValue(this, index)

internal fun JsArray(
    context: JsContext,
    value: Iterable<JsValue>,
): JsArray = context.createArray(value)

context(scope: JsScope)
fun JsArray(value: Iterable<JsValue>): JsArray = JsArray(scope.context, value).autoClose()

context(scope: JsScope)
operator fun JsArray.get(index: Int): JsValue {
    scope.requireSameContext(this)
    return getValue(index).autoClose()
}

inline fun <R, C : MutableCollection<in R>> JsArray.mapTo(
    destination: C,
    transform: JsScope.(JsValue) -> R,
): C =
    jsScoped(context) {
        val n = size
        for (i in 0 until n) {
            destination.add(transform(this, get(i)))
        }
        return destination
    }

inline fun <T> JsArray.map(transform: JsScope.(JsValue) -> T): List<T> =
    jsScoped(context) {
        List(size) { index -> transform(this, get(index)) }
    }

inline fun JsArray.forEach(action: JsScope.(JsValue) -> Unit) =
    jsScoped(context) {
        val n = size
        for (i in 0 until n) {
            action(get(i))
        }
    }

fun JsArray.toPlainList(): List<Any?> = context.core.toPlainList(this)
