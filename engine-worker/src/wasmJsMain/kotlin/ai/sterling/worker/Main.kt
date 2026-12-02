@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package ai.sterling.worker

import ai.sterling.engine.ml.SearchPacing

/**
 * Entry point of the engine Worker. Load this module with
 * `new Worker('mancala-engine-worker.mjs', { type: 'module' })`, or from Kotlin with
 * `createWorkerAiBackend`.
 *
 * `?yield=<strategy>&slice=<ms>` on the module's URL chooses how searches pause (see
 * [SearchPacing.fromQuery]). It travels on the URL so that the protocol's messages stay
 * as they are.
 */
fun main() {
    runEngineWorker(SearchPacing.fromQuery(scriptParameter("yield"), scriptParameter("slice")))
}

@JsFun("(name) => new URLSearchParams(self.location.search).get(name)")
private external fun scriptParameter(name: String): String?
