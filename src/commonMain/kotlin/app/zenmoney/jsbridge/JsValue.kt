package app.zenmoney.jsbridge

import kotlin.contracts.contract

expect sealed interface JsValue : AutoCloseable {
    val context: JsContext
}

internal val JsValue.core: JsValueCore
    get() = (this as JsValueCoreOwner)._core

internal interface JsValueCoreOwner : JsValue {
    @Suppress("PropertyName")
    val _core: JsValueCore
}

internal class JsValueCore(
    context: JsContext,
) : JsScopeItem() {
    init {
        scope = context.core.scope
    }

    val context: JsContext
        get() = checkNotNull(scope) { "JsValue is already closed" }.context

    fun close(value: JsValue): Boolean {
        if (value.isSingleton() && scope?.isClosed == false) {
            return false
        }
        scope?._context?.closeValue(value)
        scope = null
        return true
    }
}

internal fun JsValue.isSingleton(): Boolean {
    val context = core.scope?._context ?: return false
    return this === context.globalThis || this === context.NULL || this === context.UNDEFINED
}

/**
 * Creates an independently owned wrapper in [scope] without changing [value]'s ownership.
 * The alias preserves the original wrapper type without inspecting the value in JavaScript again.
 * Both must belong to the same context. Context singletons are returned unchanged.
 */
@Suppress("FunctionName")
context(scope: JsScope)
fun <T : JsValue> JsValueAlias(value: T): T {
    scope.requireSameContext(value)
    return scope.context.createValueAlias(value).autoClose()
}

context(scope: JsScope)
fun <T : JsValue> T.autoClose(): T = also { scope.autoClose(it) }

context(scope: JsScope)
fun <T : Collection<JsValue>> T.autoClose(): T = also { scope.autoClose(it) }

/** Moves this wrapper from its owning scope to its context's lifetime, without creating an alias. */
fun <T : JsValue> T.escape(): T = also { core.scope?.escape(it) }

fun <T : Collection<JsValue>> T.escape(): T = also { forEach { value -> value.escape() } }

fun JsValue.toJson(): String =
    jsScoped(context) {
        val stringify = eval("JSON.stringify") as JsFunction
        stringify(this@toJson).toString()
    }

fun JsValue.toPlainValue(): Any? = context.core.toPlainValue(this)

/** Whether this value or its owning context is closed. Runtime cleanup may still be pending. */
val JsValue.isClosed: Boolean
    get() = core.scope?.isClosed != false

val JsValue.isScoped: Boolean
    get() =
        core.scope?.let {
            it !==
                core.scope
                    ?._context
                    ?.core
                    ?._scope
        } ?: false

internal fun JsScope.toBasicPlainValue(
    value: JsValue,
    state: JsPlainValueState,
): Any? {
    return when (value) {
        context.NULL,
        context.UNDEFINED,
        -> null

        is JsBoolean -> return value.toBoolean()

        is JsNumber -> return value.toNumber()

        is JsString -> return value.toString()

        is JsDate -> return value.toMillis()

        is JsUint8Array -> return value.toByteArray()

        is JsArray -> return context.core.toPlainList(value)

        is JsObject -> return context.core.toPlainMap(value)

        else -> value.toString()
    }
}

fun JsValue?.isNullOrUndefined(): Boolean {
    contract {
        returns(false) implies (this@isNullOrUndefined != null)
    }
    return this == null || this == context.NULL || this == context.UNDEFINED
}

val JsValue.boolean: Boolean
    get() =
        booleanOrNull
            ?: throw IllegalStateException("$this does not represent a Boolean")

val JsValue.booleanOrNull: Boolean?
    get() = (this as? JsBoolean)?.toBoolean()

val JsValue.double: Double
    get() =
        doubleOrNull
            ?: throw NumberFormatException("$this is not a Double")

val JsValue.doubleOrNull: Double?
    get() = (this as? JsNumber)?.toNumber()?.toDouble()

val JsValue.float: Float
    get() =
        floatOrNull
            ?: throw NumberFormatException("$this is not a Float")

val JsValue.floatOrNull: Float?
    get() = (this as? JsNumber)?.toNumber()?.toFloat()

val JsValue.int: Int
    get() =
        intOrNull
            ?: throw NumberFormatException("$this is not an Int")

val JsValue.intOrNull: Int?
    get() =
        when (val n = (this as? JsNumber)?.toNumber()) {
            null -> {
                null
            }

            is Int -> {
                n
            }

            is Byte,
            is Short,
            -> {
                n.toInt()
            }

            else -> {
                when (val l = longOrNull) {
                    null -> null
                    in Int.MIN_VALUE..Int.MAX_VALUE -> l.toInt()
                    else -> null
                }
            }
        }

val JsValue.long: Long
    get() =
        longOrNull
            ?: throw NumberFormatException("$this is not a Long")

val JsValue.longOrNull: Long?
    get() =
        when (val n = (this as? JsNumber)?.toNumber()) {
            null -> {
                null
            }

            is Long -> {
                n
            }

            is Byte,
            is Int,
            is Short,
            -> {
                n.toLong()
            }

            is Float -> {
                val l = n.toLong()
                if (l.toFloat() == n) l else null
            }

            else -> {
                val d = (n as? Double) ?: n.toDouble()
                val l = n.toLong()
                if (l.toDouble() == d) l else null
            }
        }

val JsValue.string: String
    get() =
        stringOrNull
            ?: throw IllegalStateException("$this is not a String")

val JsValue.stringOrNull: String?
    get() = (this as? JsString)?.toString()
