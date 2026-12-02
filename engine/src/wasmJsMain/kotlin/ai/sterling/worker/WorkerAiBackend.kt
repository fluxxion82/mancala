@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package ai.sterling.worker

import ai.sterling.engine.AiBackend
import ai.sterling.loading.MANCALA_WEIGHTS_GZ_PATH
import ai.sterling.loading.WeightLoadingState
import ai.sterling.loading.defaultWeightsCacheKey

/**
 * An [AiBackend] whose engine runs in a Web Worker, so a search never occupies the
 * page's main thread. Create one with [createWorkerAiBackend], and [close] it when the
 * game is over: the worker holds a thread and the parsed weights.
 *
 * One caller at a time. A second [selectMove] while one is waiting replaces it in the
 * worker, and the first caller gets an [EngineWorkerException].
 */
class WorkerAiBackend internal constructor(
    private val worker: JsAny,
    private val client: EngineWorkerClient,
) : AiBackend by client {

    /** Terminates the worker. Calls still waiting, and later ones, fail with [EngineWorkerException]. */
    override fun close() {
        terminateWorker(worker)
        client.onTransportError("the worker was closed")
    }
}

/**
 * Starts the engine in a module Worker and returns once it has loaded its weights and
 * can search.
 *
 * @param workerUrl URL of the `:engine-worker` module's `.mjs` file (served next to its
 *   `.wasm`), absolute or relative to the page.
 * @param weightsUrl URL of the gzipped weights, absolute or relative to the page. The
 *   worker downloads them itself; they are cached in IndexedDB under [cacheKey].
 * @param cacheKey identifies the weights in the cache. The default is right for the
 *   weights this build ships, wherever they are served from. Pass your own key for a
 *   different model, and change it whenever the file behind [weightsUrl] changes.
 * @param startTimeoutMs how long to wait for the worker script to load and start.
 * @param onState loading progress, for a loading screen. Ends on
 *   [WeightLoadingState.Initializing]; the engine is ready when this function returns.
 * @throws EngineWorkerException if the worker does not start, comes from a different
 *   build than this page, or cannot load the weights. The worker is terminated first.
 */
suspend fun createWorkerAiBackend(
    workerUrl: String,
    weightsUrl: String = MANCALA_WEIGHTS_GZ_PATH,
    cacheKey: String = defaultWeightsCacheKey(weightsUrl),
    startTimeoutMs: Long = EngineWorkerClient.DEFAULT_START_TIMEOUT_MS,
    onState: (WeightLoadingState) -> Unit = {},
): WorkerAiBackend {
    val worker = newModuleWorker(workerUrl)
    val client = EngineWorkerClient { request -> postToWorker(worker, request.toJs()) }
    // After a fatal error the client fails every call, so the worker has no further use.
    val fail: (String) -> Unit = { message ->
        client.onTransportError(message)
        terminateWorker(worker)
    }
    listenToWorker(
        worker,
        onMessage = { data ->
            val reply = try {
                decodeEngineReply(data)
            } catch (unreadable: IllegalArgumentException) {
                null.also { fail("unreadable message from the worker: ${unreadable.message}") }
            }
            if (reply != null) client.onReply(reply)
        },
        onError = fail,
    )
    try {
        // Resolved here because the worker would resolve a relative URL against its own script.
        client.load(resolveAgainstPage(weightsUrl), cacheKey, startTimeoutMs, onState)
    } catch (failure: Throwable) {
        terminateWorker(worker)
        throw failure
    }
    return WorkerAiBackend(worker, client)
}

@JsFun("(url) => new Worker(url, { type: 'module' })")
private external fun newModuleWorker(url: String): JsAny

@JsFun("(worker, message) => worker.postMessage(message)")
private external fun postToWorker(worker: JsAny, message: JsAny)

@JsFun(
    """
    (worker, onMessage, onError) => {
        worker.onmessage = (event) => onMessage(event.data);
        worker.onerror = (event) => {
            const where = event && event.filename ? ' (' + event.filename + ':' + event.lineno + ')' : '';
            onError((event && event.message ? event.message : 'the worker script failed to load or threw') + where);
        };
        worker.onmessageerror = () => onError('a message from the worker could not be read');
    }
    """,
)
private external fun listenToWorker(worker: JsAny, onMessage: (JsAny) -> Unit, onError: (String) -> Unit)

@JsFun("(worker) => worker.terminate()")
private external fun terminateWorker(worker: JsAny)

@JsFun("(url) => new URL(url, (typeof document !== 'undefined' && document.baseURI) ? document.baseURI : self.location.href).href")
private external fun resolveAgainstPage(url: String): String
