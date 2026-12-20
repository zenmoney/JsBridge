package app.zenmoney.jsbridge

import kotlin.test.Test
import kotlin.test.assertEquals

class JsEngineValueAliasTest {
    @Test
    fun aliasDoesNotInvokeProxyTrapsOrReadThenAgain() {
        JsEngineContext().use { context ->
            jsScoped(context) {
                val original =
                    eval(
                        """
                        globalThis.reads = globalThis.traps = 0;
                        new Proxy({ value: 42, get then() { reads++; } }, {
                            get(target, key) { traps++; return target[key]; },
                            getPrototypeOf(target) { traps++; return Object.getPrototypeOf(target); }
                        })
                        """.trimIndent(),
                    ) as JsObject
                eval("reads = traps = 0")
                val alias = JsValueAlias(original)
                assertEquals(0, eval("reads").int)
                assertEquals(0, eval("traps").int)
                original.close()
                assertEquals(42, alias["value"].int)
            }
        }
    }

    @Test
    fun aliasPreservesPromiseWrapperAfterThenIsRemoved() {
        JsEngineContext().use { context ->
            jsScoped(context) {
                val original = eval("globalThis.thenable = { then() {} }") as JsPromise
                eval("delete thenable.then")
                val alias: JsPromise = JsValueAlias(original)
                assertEquals(context.UNDEFINED, alias["then"])
            }
        }
    }

    @Test
    fun aliasKeepsCachedValuesWithoutCallingOverriddenMethods() {
        JsEngineContext().use { context ->
            jsScoped(context) {
                val date = eval("globalThis.date = new Date(123)") as JsDate
                val boolean = eval("globalThis.flag = new Boolean(true)") as JsBooleanObject
                val number = eval("globalThis.num = new Number(42)") as JsNumberObject
                eval(
                    """
                    date.setTime(456);
                    date.getTime = flag.toString = num.toString = () => { throw Error('unexpected conversion'); };
                    """.trimIndent(),
                )
                assertEquals(123L, JsValueAlias(date).toMillis())
                assertEquals(true, JsValueAlias(boolean).toBoolean())
                assertEquals(42, JsValueAlias(number).int)
            }
        }
    }
}
