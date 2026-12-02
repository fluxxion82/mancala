package ai.sterling.worker

import ai.sterling.AiMode
import ai.sterling.engine.AiBackend
import ai.sterling.engine.MoveTelemetry
import ai.sterling.loading.WeightLoadingState
import ai.sterling.model.Game
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal val MIDGAME = listOf(2, 6, 6, 6, 1, 1, 2, 1, 1, 8, 6, 6, 0, 2)

internal fun sampleTelemetry() = MoveTelemetry(
    move = 2,
    sims = 440,
    timeMs = 602,
    rootValue = 0.125f,
    priors = floatArrayOf(0.1f, 0.2f, 0.3f, 0.15f, 0.15f, 0.1f),
    visits = intArrayOf(10, 20, 300, 50, 40, 20),
    chosenQ = -0.03125f,
    cacheHits = 4,
    cacheMisses = 438,
    reusedRootVisits = 17,
)

/**
 * Joins an [EngineWorkerClient] to an [EngineWorkerServer] the way a Worker boundary
 * does: every message is delivered later, in the order it was sent.
 *
 * @param scope delivers the messages and, unless [serverScope] is given, runs the server.
 * @param carryRequest what the boundary does to a request on its way to the worker.
 *   The Wasm tests encode, structured-clone and decode it here.
 * @param carryReply the same for a reply on its way to the page.
 */
internal class Wire(
    private val scope: CoroutineScope,
    private val serverScope: CoroutineScope = scope,
    private val carryRequest: (EngineRequest) -> EngineRequest = { it },
    private val carryReply: (EngineReply) -> EngineReply = { it },
) {
    val requests = mutableListOf<EngineRequest>()
    val replies = mutableListOf<EngineReply>()
    private var server: EngineWorkerServer? = null

    /** The next reply this accepts cannot be posted, as when `postMessage` throws. */
    var failNextReply: ((EngineReply) -> Boolean)? = null

    val client = EngineWorkerClient { request ->
        requests += request
        val posted = carryRequest(request)
        scope.launch { server?.onRequest(posted) }
    }

    fun startWorker(
        backend: AiBackend,
        loadWeights: suspend (String, String, (WeightLoadingState) -> Unit) -> ByteArray = { _, _, _ -> ByteArray(0) },
    ) {
        server = EngineWorkerServer(
            scope = serverScope,
            loadWeights = loadWeights,
            createBackend = { backend },
            send = { reply ->
                val fails = failNextReply
                if (fails != null && fails(reply)) {
                    failNextReply = null
                    throw IllegalStateException("could not post $reply")
                }
                replies += reply
                val posted = carryReply(reply)
                scope.launch { client.onReply(posted) }
            },
        ).also { it.start() }
    }
}

/** Thinks for [thinkMs] of virtual time, then plays the lowest legal pocket. */
internal class FakeBackend(
    private val thinkMs: Long = 10,
    private val ignoresCancellation: Boolean = false,
) : AiBackend {
    val events = mutableListOf<String>()
    val positions = mutableListOf<List<Int>>()
    val playerOneToMove = mutableListOf<Boolean>()
    val modes = mutableListOf<AiMode>()
    var running = 0
    var mostRunningAtOnce = 0
    var failWith: Throwable? = null
    var telemetry: MoveTelemetry? = null

    override suspend fun selectMove(game: Game, mode: AiMode): Int {
        val playerOne = game.status == Game.GameStatus.PlayerOneTurn
        positions += game.board.pockets
        playerOneToMove += playerOne
        modes += mode
        events += "search"
        running++
        mostRunningAtOnce = maxOf(mostRunningAtOnce, running)
        try {
            failWith?.let { throw it }
            if (ignoresCancellation) withContext(NonCancellable) { delay(thinkMs) } else delay(thinkMs)
            events += "finished"
            return game.board.legalMoves(playerOne).first()
        } catch (cancelled: CancellationException) {
            events += "cancelled"
            throw cancelled
        } catch (failure: Throwable) {
            events += "failed"
            throw failure
        } finally {
            running--
        }
    }

    override fun resetSearchState() {
        events += "reset"
    }

    override fun lastSearchTelemetry(): MoveTelemetry? = telemetry
}
