package app.zenmoney.jsbridge

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs

class JsUint8ArrayTest {
    @Test
    fun readingAViewPreservesTransferOfItsBuffer() {
        JsEngineContext().use { context ->
            jsScoped(context) {
                if (!eval("typeof ArrayBuffer.prototype.transfer === 'function'").boolean) return@jsScoped
                val value = assertIs<JsUint8Array>(eval("globalThis.view = new Uint8Array([0, 1, 2, 3]).subarray(1, 3)"))
                assertContentEquals(byteArrayOf(1, 2), value.toByteArray())
                val moved = assertIs<JsUint8Array>(eval("new Uint8Array(view.buffer.transfer())"))
                assertContentEquals(byteArrayOf(0, 1, 2, 3), moved.toByteArray())
                assertEquals(0, eval("view.byteLength").int)
                assertEquals(0, value.size)
                assertContentEquals(byteArrayOf(), value.toByteArray())
            }
        }
    }

    @Test
    fun arrayCreatedFromKotlinCanTransferItsBuffer() {
        JsEngineContext().use { context ->
            jsScoped(context) {
                if (!eval("typeof ArrayBuffer.prototype.transfer === 'function'").boolean) return@jsScoped
                context.globalThis["view"] = JsUint8Array(byteArrayOf(1, 2))
                val moved = assertIs<JsUint8Array>(eval("new Uint8Array(view.buffer.transfer())"))
                assertContentEquals(byteArrayOf(1, 2), moved.toByteArray())
                assertEquals(0, eval("view.byteLength").int)
            }
        }
    }

    @Test
    fun nativeArrayTypeAndCopyIgnoreModifiedPrototypesAndGlobals() {
        JsEngineContext().use { context ->
            jsScoped(context) {
                val value =
                    eval(
                        """
                        const bytes = new Uint8Array([33, 1]);
                        Object.setPrototypeOf(bytes, null);
                        globalThis.Uint8Array = null;
                        bytes;
                        """.trimIndent(),
                    )
                assertContentEquals(byteArrayOf(33, 1), assertIs<JsUint8Array>(value).toByteArray())
                assertFalse(eval("({})") is JsUint8Array)
            }
        }
    }

    @Test
    fun nativeAndJavaScriptArraysOwnIndependentCopies() {
        JsEngineContext().use { context ->
            val original = ByteArray(256 * 1024) { it.toByte() }
            val source = original.copyOf()
            jsScoped(context) {
                context.globalThis["bytes"] = JsUint8Array(source)
                assertContentEquals(byteArrayOf(), JsUint8Array(byteArrayOf()).toByteArray())
            }
            source.fill(0)
            jsScoped(context) {
                val value = assertIs<JsUint8Array>(eval("bytes"))
                val copy = value.toByteArray()
                assertContentEquals(original, copy)
                copy.fill(1)
                assertContentEquals(original, value.toByteArray())
                eval("bytes.fill(255)")
                assertEquals(1, copy[0].toInt())
                assertEquals(0, source[0].toInt())
                assertEquals(-1, value.toByteArray()[0].toInt())
            }
        }
    }

    @Test
    fun copyUsesIntrinsicViewBounds() {
        JsEngineContext().use { context ->
            jsScoped(context) {
                val value =
                    assertIs<JsUint8Array>(
                        eval(
                            """
                            const view = new Uint8Array([0, 10, 255, 0]).subarray(1, 3);
                            Object.defineProperties(view, {
                                byteOffset: { value: 100 },
                                byteLength: { value: 200 },
                                buffer: { value: null },
                            });
                            view;
                            """.trimIndent(),
                        ),
                    )

                assertEquals(2, value.size)
                assertContentEquals(byteArrayOf(10, -1), value.toByteArray())
            }
        }
    }

    @Test
    fun customPrototypeCannotExposeUnrelatedStorage() {
        JsEngineContext().use { context ->
            jsScoped(context) {
                assertFalse(eval("Object.create(Uint8Array.prototype)") is JsUint8Array)
                assertFalse(eval("Object.setPrototypeOf(new Uint16Array(2), Uint8Array.prototype)") is JsUint8Array)
            }
        }
    }
}
