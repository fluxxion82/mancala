package ai.sterling.worker

import ai.sterling.engine.AiBackend
import ai.sterling.loading.WeightLoadingState
import ai.sterling.model.Game
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The worker's side of the protocol: owns the engine, runs one search at a time and
 * answers every [EngineRequest] through [send].
 *
 * It knows nothing about Web Workers. On Kotlin/Wasm `runEngineWorker` connects it to
 * `self.onmessage` and `self.postMessage`; tests connect it directly to an
 * [EngineWorkerClient].
 *
 * Not thread-safe: call [onRequest] from the thread [scope] runs on. A Worker has only
 * one thread, so that holds by construction there.
 *
 * @param loadWeights fetches the uncompressed weight bytes, reporting progress as it goes.
 * @param createBackend builds the engine from those bytes.
 */
internal class EngineWorkerServer(
    private val scope: CoroutineScope,
    private val loadWeights: suspend (url: String, cacheKey: String, onState: (WeightLoadingState) -> Unit) -> ByteArray,
    private val createBackend: suspend (weightBytes: ByteArray) -> AiBackend,
    private val send: (EngineReply) -> Unit,
) {
    private var backend: AiBackend? = null
    private var loading: Job? = null

    /**
     * The engine keeps one mutable search tree and transposition table, so everything
     * that touches it takes this lock. A cancelled search holds it until it has really
     * stopped; whatever comes next waits its turn, in the order it was asked for.
     */
    private val engineLock = Mutex()
    private var search: Job? = null
    private var searchId = NO_SEARCH

    /** Tell the page the worker is listening. Call once the message handler is installed. */
    fun start() {
        send(EngineReply.Started(ENGINE_PROTOCOL_VERSION))
    }

    fun onRequest(request: EngineRequest) {
        when (request) {
            is EngineRequest.Load -> load(request)
            is EngineRequest.SelectMove -> selectMove(request)
            is EngineRequest.Cancel -> if (request.id == searchId) search?.cancel()
            EngineRequest.Reset -> reset()
        }
    }

    private fun load(request: EngineRequest.Load) {
        if (backend != null) {
            send(EngineReply.Ready)
            return
        }
        if (loading?.isActive == true) return
        loading = scope.launch {
            try {
                val bytes = loadWeights(request.weightsUrl, request.cacheKey) { state ->
                    if (state.isInProgress()) send(EngineReply.Loading(state))
                }
                backend = createBackend(bytes)
                send(EngineReply.Ready)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                send(EngineReply.LoadFailed(failure.describe()))
            }
        }
    }

    private fun selectMove(request: EngineRequest.SelectMove) {
        val engine = backend
        if (engine == null) {
            send(EngineReply.Failed(request.id, "selectMove before the weights were loaded"))
            return
        }
        // A newer request replaces the one in flight; its caller hears Cancelled.
        search?.cancel()
        val job = scope.launch {
            engineLock.withLock {
                val reply = try {
                    val game = Game.newGameWithPosition(request.pockets, request.playerOneToMove)
                    val position = engine.selectMove(game, request.mode)
                    EngineReply.Move(request.id, position, engine.lastSearchTelemetry())
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    EngineReply.Failed(request.id, failure.describe())
                }
                // A search that only noticed the cancel after it finished still counts
                // as cancelled: exactly one of Move, Failed or Cancelled is sent per id.
                ensureActive()
                send(reply)
            }
        }
        search = job
        searchId = request.id
        job.invokeOnCompletion { cause ->
            when (cause) {
                null -> Unit
                is CancellationException -> send(EngineReply.Cancelled(request.id))
                // The job died outside the try above, for instance because the reply
                // could not be posted. Still answer, so the caller is not left waiting.
                else -> try {
                    send(EngineReply.Failed(request.id, cause.describe()))
                } catch (_: Throwable) {
                    // The page cannot be reached at all; nothing more can be done here.
                }
            }
        }
    }

    private fun reset() {
        // Queued behind the lock, so it runs after the search in flight has ended. That
        // search is left alone: stopping it is its caller's decision (see Cancel).
        scope.launch {
            engineLock.withLock { backend?.resetSearchState() }
        }
    }

    private fun WeightLoadingState.isInProgress(): Boolean =
        this is WeightLoadingState.Checking ||
            this is WeightLoadingState.Downloading ||
            this is WeightLoadingState.Decompressing ||
            this is WeightLoadingState.Initializing

    private fun Throwable.describe(): String = "${this::class.simpleName}: $message"

    private companion object {
        const val NO_SEARCH = -1
    }
}
