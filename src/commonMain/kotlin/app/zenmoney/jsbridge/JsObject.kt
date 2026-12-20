package app.zenmoney.jsbridge

expect sealed interface JsObject : JsValue {
    operator fun set(
        key: String,
        value: JsValue?,
    )
}

internal fun JsObject.getValue(key: String): JsValue = context.getObjectValue(this, key)

internal fun JsObject(context: JsContext): JsObject = context.createObject()

context(scope: JsScope)
fun JsObject(): JsObject = JsObject(scope.context).autoClose()

context(scope: JsScope)
operator fun JsObject.get(key: String): JsValue {
    scope.requireSameContext(this)
    return getValue(key).autoClose()
}

val JsObject.keys: Set<String>
    get() =
        jsScoped(context) {
            val keysFunc = eval("Object.keys") as JsFunction
            val keys = keysFunc(this@keys) as JsArray
            val result = linkedSetOf<String>()
            for (index in 0 until keys.size) {
                result.add(keys.getValue(index).use { it.toString() })
            }
            result
        }

fun JsObject.toPlainMap(): Map<String, Any?> = context.core.toPlainMap(this)

fun JsObject.defineProperty(
    key: String,
    value: JsValue? = null,
    get: JsFunction? = null,
    set: JsFunction? = null,
    configurable: Boolean? = null,
    enumerable: Boolean? = null,
    writable: Boolean? = null,
) {
    JsString(context, key).use { key ->
        defineProperty(
            key,
            value,
            get,
            set,
            configurable,
            enumerable,
            writable,
        )
    }
}

fun JsObject.defineProperty(
    key: JsValue,
    value: JsValue? = null,
    get: JsFunction? = null,
    set: JsFunction? = null,
    configurable: Boolean? = null,
    enumerable: Boolean? = null,
    writable: Boolean? = null,
) {
    jsScoped(context) {
        val defineProperty = eval("Object.defineProperty") as JsFunction
        defineProperty(
            this@defineProperty,
            key,
            JsObject().apply {
                value?.let { this["value"] = value }
                get?.let { this["get"] = get }
                set?.let { this["set"] = set }
                configurable?.let { this["configurable"] = JsBoolean(configurable) }
                enumerable?.let { this["enumerable"] = JsBoolean(enumerable) }
                writable?.let { this["writable"] = JsBoolean(writable) }
            },
        )
    }
}

inline fun <reified T> JsObject.getTag(key: String): T? = _getTag(key) as? T

@Suppress("FunctionName")
@PublishedApi
internal fun JsObject._getTag(key: String): Any? = core.context.core.getTag(this, key)

fun JsObject.setTag(
    key: String,
    value: Any,
) = core.context.core.setTag(this, key, value)

fun JsObject.removeTag(key: String) = core.context.core.removeTag(this, key)
