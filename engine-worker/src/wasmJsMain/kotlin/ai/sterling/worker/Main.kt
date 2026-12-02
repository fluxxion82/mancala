package ai.sterling.worker

/**
 * Entry point of the engine Worker. Load this module with
 * `new Worker('mancala-engine-worker.mjs', { type: 'module' })`, or from Kotlin with
 * `createWorkerAiBackend`.
 */
fun main() {
    runEngineWorker()
}
