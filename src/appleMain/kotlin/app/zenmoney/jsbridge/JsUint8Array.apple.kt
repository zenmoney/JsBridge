@file:OptIn(kotlinx.cinterop.BetaInteropApi::class, kotlinx.cinterop.ExperimentalForeignApi::class)

package app.zenmoney.jsbridge

import kotlinx.cinterop.addressOf
import kotlinx.cinterop.autoreleasepool
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.usePinned
import platform.JavaScriptCore.JSContext
import platform.JavaScriptCore.JSGlobalContextRef
import platform.JavaScriptCore.JSObjectGetTypedArrayByteLength
import platform.JavaScriptCore.JSObjectGetTypedArrayBytesPtr
import platform.JavaScriptCore.JSObjectMakeTypedArray
import platform.JavaScriptCore.JSObjectMakeTypedArrayWithBytesNoCopy
import platform.JavaScriptCore.JSTypedArrayType.kJSTypedArrayTypeUint8Array
import platform.JavaScriptCore.JSValue
import platform.JavaScriptCore.JSValueGetTypedArrayType
import platform.JavaScriptCore.JSValueRef
import platform.JavaScriptCore.valueWithJSValueRef
import platform.posix.free
import platform.posix.malloc
import platform.posix.memcpy

actual sealed interface JsUint8Array : JsObject {
    actual val size: Int

    actual fun toByteArray(): ByteArray
}

// A custom prototype can satisfy instanceof without providing Uint8Array storage.
internal fun JSValue.isUint8Array(): Boolean =
    JSValueGetTypedArrayType(context!!.JSGlobalContextRef(), JSValueRef(), null) == kJSTypedArrayTypeUint8Array

internal fun JSContext.createUint8Array(bytes: ByteArray): JSValue {
    val ctx = JSGlobalContextRef()!!
    val length = bytes.size.toULong()
    val view =
        if (bytes.isEmpty()) {
            JSObjectMakeTypedArray(ctx, kJSTypedArrayTypeUint8Array, length, null)
        } else {
            val storage = malloc(length) ?: throw JsException("Cannot allocate Uint8Array storage")
            bytes.usePinned { pinned -> memcpy(storage, pinned.addressOf(0), length) }
            // JavaScriptCore owns the copy and invokes the deallocator even on a JS exception.
            JSObjectMakeTypedArrayWithBytesNoCopy(
                ctx,
                kJSTypedArrayTypeUint8Array,
                storage,
                length,
                staticCFunction { pointer, _ -> free(pointer) },
                null,
                null,
            )
        } ?: throw JsException("Cannot allocate Uint8Array")
    // Drop the autoreleased reference before the next write in a long native loop.
    return autoreleasepool { JSValue.valueWithJSValueRef(view, this)!! }
}

internal class JsUint8ArrayImpl(
    context: JsContext,
    jsValue: JSValue,
) : JsObjectImpl(context, jsValue),
    JsUint8Array {
    private inline fun <T> withView(block: (JSGlobalContextRef, Int) -> T): T =
        context.withNativeCall {
            val ctx = jsValue.context!!.JSGlobalContextRef()!!
            val view = jsValue.JSValueRef()!!
            val length = JSObjectGetTypedArrayByteLength(ctx, view, null)
            if (length > Int.MAX_VALUE.toULong()) throw JsException("Uint8Array is too large for a ByteArray")
            block(ctx, length.toInt())
        }

    override val size: Int
        get() = withView { _, length -> length }

    override fun toByteArray(): ByteArray =
        withView { ctx, length ->
            val result = ByteArray(length)
            if (result.isEmpty()) return@withView result
            // Exposing the original storage to native code can prevent ArrayBuffer.transfer()
            // from detaching it. The intrinsic constructor copies just the view, at offset zero.
            autoreleasepool {
                val copy = (context as JsEngineContext).copyUint8Array(jsValue)
                val view = copy.JSValueRef()!!
                check(JSObjectGetTypedArrayByteLength(ctx, view, null) == length.toULong())
                result.usePinned { pinned ->
                    val storage = JSObjectGetTypedArrayBytesPtr(ctx, view, null) ?: throw JsException("Cannot access Uint8Array storage")
                    memcpy(pinned.addressOf(0), storage, length.toULong())
                }
            }
            result
        }
}
