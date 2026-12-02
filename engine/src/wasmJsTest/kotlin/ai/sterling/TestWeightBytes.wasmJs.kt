@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package ai.sterling

// The engine's Wasm tests run on Node (see engine/build.gradle.kts), so the weights
// are read from disk with Node's fs module. `process.getBuiltinModule` needs Node 22.3+.

@JsFun("() => (typeof process !== 'undefined' && process.env && process.env.MANCALA_WEIGHTS) || null")
private external fun weightsPathOrNull(): String?

@JsFun("(p) => { const b = process.getBuiltinModule('fs').readFileSync(p); return new Int8Array(b.buffer, b.byteOffset, b.byteLength); }")
private external fun readFileAsInt8Array(path: String): JsAny

@JsFun("(a) => a.length")
private external fun int8ArrayLength(a: JsAny): Int

@JsFun("(a, i) => a[i]")
private external fun int8ArrayGet(a: JsAny, i: Int): Int

private val weightBytes: ByteArray by lazy {
    val path = requireNotNull(weightsPathOrNull()) {
        "MANCALA_WEIGHTS environment variable not set (see engine/build.gradle.kts)"
    }
    val js = readFileAsInt8Array(path)
    ByteArray(int8ArrayLength(js)) { int8ArrayGet(js, it).toByte() }
}

internal actual fun loadTestWeightBytes(): ByteArray = weightBytes
