@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package ai.sterling.worker

import ai.sterling.engine.asBackend
import ai.sterling.engine.ml.NeuralNetEngine
import ai.sterling.engine.ml.SearchPacing
import ai.sterling.loading.downloadWeightBytes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Turns the current module Worker into an engine worker. Call it from the `main` of a
 * Kotlin/Wasm module that is loaded with `new Worker(url, { type: 'module' })`; the
 * `:engine-worker` module is exactly that.
 *
 * The worker downloads and caches the weights itself (`fetch`, `DecompressionStream`
 * and IndexedDB all exist in a Worker), so the page never holds the 20 MB blob and never
 * copies it across the boundary. It needs no `document` or `window`: this module does
 * not contain Compose, and without a `window` kotlinx.coroutines schedules through
 * `setTimeout`.
 *
 * See [EngineWorkerServer] for what each request does and `createWorkerAiBackend` for
 * the page's side. [pacing] says how the worker's searches pause, which is when the
 * worker notices a cancel.
 */
fun runEngineWorker(pacing: SearchPacing = SearchPacing()) {
    check(isDedicatedWorker()) { "runEngineWorker() must be called inside a dedicated Worker" }
    val server = EngineWorkerServer(
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        loadWeights = { url, cacheKey, onState -> downloadWeightBytes(url, cacheKey, onState) },
        createBackend = { bytes -> NeuralNetEngine.create(searchDepth = 1, weightBytes = bytes, pacing = pacing).asBackend() },
        send = { reply -> postToPage(reply.toJs()) },
    )
    onMessageFromPage { data -> server.onRequest(decodeEngineRequest(data)) }
    // The page waits for this before it posts anything. A message posted right after
    // `new Worker(...)` was never delivered (seen in Chrome 156): the module's loader
    // is still awaiting the Wasm instance then, so the handler above does not exist yet.
    server.start()
}

@JsFun("() => typeof DedicatedWorkerGlobalScope !== 'undefined' && self instanceof DedicatedWorkerGlobalScope")
private external fun isDedicatedWorker(): Boolean

@JsFun("(message) => self.postMessage(message)")
private external fun postToPage(message: JsAny)

@JsFun("(handler) => { self.onmessage = (event) => handler(event.data); }")
private external fun onMessageFromPage(handler: (JsAny) -> Unit)
