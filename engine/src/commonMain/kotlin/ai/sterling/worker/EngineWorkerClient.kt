package ai.sterling.worker

import ai.sterling.AiMode
import ai.sterling.engine.AiBackend
import ai.sterling.engine.MoveTelemetry
import ai.sterling.loading.WeightLoadingState
import ai.sterling.model.Game
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The page's side of the protocol: an [AiBackend] whose engine lives somewhere else.
 * Each call becomes an [EngineRequest] handed to [send]; feed every answer to [onReply].
 *
 * [selectMove] is an ordinary suspending call. Cancelling the caller sends
 * [EngineRequest.Cancel], and an answer that arrives for a request nobody is waiting on
 * any more is dropped.
 *
 * It knows nothing about Web Workers. On Kotlin/Wasm `createWorkerAiBackend` connects it
 * to a `Worker`; tests connect it directly to an [EngineWorkerServer].
 *
 * One caller at a time: a second [selectMove] while one is waiting replaces it in the
 * worker, and the first caller gets an [EngineWorkerException].
 *
 * Not thread-safe: use it from one thread (in a browser, the page's main thread).
 */
internal class EngineWorkerClient(private val send: (EngineRequest) -> Unit) : AiBackend {

    private val started = CompletableDeferred<Unit>()
    private var loading: CompletableDeferred<Unit>? = null
    private var onLoadingState: (WeightLoadingState) -> Unit = {}
    private val pending = mutableMapOf<Int, CompletableDeferred<EngineReply.Move>>()
    private var nextId = 1
    private var telemetry: MoveTelemetry? = null
    private var dead: EngineWorkerException? = null

    /**
     * Have the worker fetch and parse the weights at [weightsUrl] (absolute), reporting
     * progress to [onState]. Returns once the engine can search. Waits for the worker to
     * announce itself first, because a Worker drops messages posted before it listens.
     *
     * A worker that has not announced itself after [startTimeoutMs] is given up on: a
     * script that loads but never starts (an older build served from a cache, say)
     * raises no error of its own. There is no deadline on the download itself.
     *
     * @throws EngineWorkerException if the worker did not start, comes from another
     *   build, could not load the weights, or is gone.
     * @throws IllegalStateException if another load is still in flight.
     */
    suspend fun load(
        weightsUrl: String,
        cacheKey: String,
        startTimeoutMs: Long = DEFAULT_START_TIMEOUT_MS,
        onState: (WeightLoadingState) -> Unit = {},
    ) {
        dead?.let { throw it }
        check(loading == null) { "a load is already in flight on this client" }
        val done = CompletableDeferred<Unit>()
        loading = done
        onLoadingState = onState
        try {
            val announced = withTimeoutOrNull(startTimeoutMs) { started.await() }
            if (announced == null) onTransportError("it did not start within $startTimeoutMs ms")
            // Also covers an error that arrived between the announcement and this point.
            dead?.let { throw it }
            send(EngineRequest.Load(weightsUrl, cacheKey))
            done.await()
        } finally {
            if (loading === done) {
                loading = null
                onLoadingState = {}
            }
        }
    }

    override suspend fun selectMove(game: Game, mode: AiMode): Int {
        dead?.let { throw it }
        val id = nextId++
        val reply = CompletableDeferred<EngineReply.Move>()
        pending[id] = reply
        send(
            EngineRequest.SelectMove(
                id = id,
                pockets = game.board.pockets,
                playerOneToMove = game.status == Game.GameStatus.PlayerOneTurn,
                mode = mode,
            ),
        )
        val move = try {
            reply.await()
        } catch (cancelled: CancellationException) {
            // The caller gave up. Forget the request, so a late answer is dropped, and
            // let the worker stop early.
            if (pending.remove(id) != null) send(EngineRequest.Cancel(id))
            throw cancelled
        }
        telemetry = move.telemetry
        return move.position
    }

    override fun resetSearchState() {
        telemetry = null
        if (dead == null) send(EngineRequest.Reset)
    }

    override fun lastSearchTelemetry(): MoveTelemetry? = telemetry

    /** Feed every message that arrives from the worker here. */
    fun onReply(reply: EngineReply) {
        when (reply) {
            is EngineReply.Started ->
                if (reply.protocol == ENGINE_PROTOCOL_VERSION) {
                    started.complete(Unit)
                } else {
                    onTransportError(
                        "it speaks protocol ${reply.protocol} and this page speaks $ENGINE_PROTOCOL_VERSION: " +
                            "the worker script and the page come from different builds",
                    )
                }
            is EngineReply.Loading -> onLoadingState(reply.state)
            EngineReply.Ready -> loading?.complete(Unit)
            is EngineReply.LoadFailed -> loading?.completeExceptionally(EngineWorkerException(reply.message))
            is EngineReply.Move -> pending.remove(reply.id)?.complete(reply)
            is EngineReply.Failed ->
                pending.remove(reply.id)?.completeExceptionally(EngineWorkerException(reply.message))
            // Still waiting on a search the worker stopped: a newer request replaced it.
            // A caller that cancelled has already left the map.
            is EngineReply.Cancelled ->
                pending.remove(reply.id)?.completeExceptionally(
                    EngineWorkerException("the search was replaced by a newer request"),
                )
        }
    }

    /**
     * The worker failed to load, threw outside a request, or was terminated. Fails every
     * call that is waiting and every call made afterwards.
     */
    fun onTransportError(message: String) {
        if (dead != null) return
        val failure = EngineWorkerException("engine worker failed: $message")
        dead = failure
        started.completeExceptionally(failure)
        loading?.completeExceptionally(failure)
        val waiting = pending.values.toList()
        pending.clear()
        waiting.forEach { it.completeExceptionally(failure) }
    }

    companion object {
        const val DEFAULT_START_TIMEOUT_MS = 30_000L
    }
}
