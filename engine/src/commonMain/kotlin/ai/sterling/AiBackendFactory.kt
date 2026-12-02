package ai.sterling

import ai.sterling.engine.AiBackend
import ai.sterling.loading.WeightLoadingState

/**
 * Platform-specific factory: parses [weightBytes] (the uncompressed
 * `mancala_weights.bin`) and returns a ready [AiBackend].
 *
 * - JVM: always runs the engine in-process.
 * - Wasm: uses [MancalaBackendFactory.override] if the host installed one (for example
 *   a Web Worker proxy of its own), otherwise runs the engine in-process on the calling
 *   (main) thread.
 */
expect suspend fun createAiBackend(weightBytes: ByteArray): AiBackend

/**
 * CoroutineContext the repository uses to run AI compute. JVM = a single-lane
 * `Dispatchers.Default` (the engine's mutable search tree + TT make concurrent calls
 * unsafe, so we pin one worker thread) so the search doesn't block the UI thread.
 * Wasm = `EmptyCoroutineContext` because the platform has no background threads;
 * the worker actual handles off-main work via `MancalaBackendFactory.override`.
 */
internal expect val aiDispatcher: kotlin.coroutines.CoroutineContext

/**
 * Override hook for the wasm backend factory. The host site sets this at startup
 * (e.g. to plug in a Web Worker host that knows its own bundle URL), and the
 * platform-specific [createAiBackend] consults it before falling back to in-process.
 *
 * Setting this is a no-op on JVM. Kept in commonMain so the call site doesn't need
 * platform-specific initialization code.
 */
public object MancalaBackendFactory {
    /**
     * Set by the host before the first backend is created (e.g. before `MancalaGame` mounts).
     *
     * `MancalaGame` asks for one backend per game and calls [AiBackend.close] on it when
     * the game leaves the screen, so return a new backend each time.
     */
    public var override: (suspend (ByteArray) -> AiBackend)? = null

    /**
     * Set by a host whose backend fetches its own weights, such as the Web Worker engine:
     *
     *     MancalaBackendFactory.selfLoading = { onState ->
     *         createWorkerAiBackend(workerUrl = "mancala-engine-worker.mjs", onState = onState)
     *     }
     *
     * When this is set the UI downloads nothing itself. It calls the factory once per
     * game (and once ahead of time if the host preloads), shows the states passed to
     * `onState` on its loading screen, and closes the backend when the game goes away.
     * Takes precedence over [override], which still receives weight bytes downloaded on
     * the calling thread.
     *
     * The factory must return a new backend on every call, and must release whatever it
     * started if it is cancelled before it returns (`createWorkerAiBackend` does).
     */
    public var selfLoading: (suspend (onState: (WeightLoadingState) -> Unit) -> AiBackend)? = null
}
