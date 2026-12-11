package app.zenmoney.jsbridge

import com.caoccao.javet.values.reference.V8ValueTypedArray

actual sealed interface JsUint8Array : JsObject {
    actual val size: Int

    actual fun toByteArray(): ByteArray
}

internal class JsUint8ArrayImpl(
    context: JsContext,
    v8Value: V8ValueTypedArray,
) : JsObjectImpl(context, v8Value),
    JsUint8Array {
    override val size: Int
        get() = context.core.withNativeCall { (v8Value as V8ValueTypedArray).byteLength }

    override fun toByteArray(): ByteArray {
        val contextCore = context.core
        return contextCore.withNativeCall {
            val array = v8Value as V8ValueTypedArray
            val length = array.byteLength
            contextCore.checkOpen()
            val result = ByteArray(length)
            if (result.isEmpty()) return@withNativeCall result
            // Javet reads these properties through JavaScript. Finish those reads before obtaining
            // the direct buffer: a getter can change the backing store or close the context.
            val byteOffset = array.byteOffset
            contextCore.checkOpen()
            array.buffer.use { buffer ->
                contextCore.checkOpen()
                val bytes = buffer.byteBuffer.duplicate()
                bytes.position(byteOffset)
                bytes.get(result)
            }
            result
        }
    }
}
