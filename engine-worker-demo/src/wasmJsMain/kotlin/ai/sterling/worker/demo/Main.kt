@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class, kotlinx.coroutines.DelicateCoroutinesApi::class)

package ai.sterling.worker.demo

import ai.sterling.AiMode
import ai.sterling.engine.AiBackend
import ai.sterling.engine.asBackend
import ai.sterling.engine.ml.NeuralNetEngine
import ai.sterling.engine.ml.SearchPacing
import ai.sterling.loading.WeightLoadingState
import ai.sterling.loading.defaultWeightsCacheKey
import ai.sterling.loading.downloadWeightBytes
import ai.sterling.model.Game
import ai.sterling.worker.createWorkerAiBackend
import kotlin.time.TimeSource
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val DEFAULT_WORKER_URL = "worker/mancala-engine-worker.mjs"
private const val DEFAULT_WEIGHTS_URL = "mancala_weights.bin.gz"
private const val PAUSE_BETWEEN_SEARCHES_MS = 100L

private val MIDGAME = listOf(2, 6, 6, 6, 1, 1, 2, 1, 1, 8, 6, 6, 0, 2)

/**
 * Runs the same searches through the same [AiBackend] interface, with the engine either
 * in a Web Worker (`?engine=worker`, the default) or on the page's own thread
 * (`?engine=page`). The page (index.html) stamps every line reported here with the
 * longest stretch its main thread was blocked since the previous line.
 *
 * `?worker=<url>` and `?weights=<url>` point it at another build or another copy of the
 * weights. `?yield=<strategy>&slice=<ms>` chooses how searches pause (see
 * [SearchPacing.fromQuery]); the page passes the same two on to the Worker's URL.
 */
fun main() {
    val where = queryParameter("engine") ?: "worker"
    GlobalScope.launch {
        try {
            runDemo(where)
        } catch (failure: Throwable) {
            report("FAILED: ${failure::class.simpleName}: ${failure.message}")
        }
    }
}

private suspend fun runDemo(where: String) {
    val pacing = SearchPacing.fromQuery(queryParameter("yield"), queryParameter("slice"))
    // The Worker reads them from its own URL, so the protocol's messages stay as they are.
    val workerUrl = withPacing(
        url = queryParameter("worker") ?: DEFAULT_WORKER_URL,
        strategy = pacing.strategy.queryValue,
        sliceMs = pacing.slice.inWholeMilliseconds.toString(),
    )
    val weightsUrl = queryParameter("weights") ?: DEFAULT_WEIGHTS_URL
    report("engine=$where yield=${pacing.strategy.queryValue} slice=${pacing.slice.inWholeMilliseconds} ms")

    val started = TimeSource.Monotonic.markNow()
    var lastPhase = ""
    val onState: (WeightLoadingState) -> Unit = { state ->
        val phase = state::class.simpleName.orEmpty()
        if (phase != lastPhase) {
            lastPhase = phase
            report("weights: $phase")
        }
    }
    val backend: AiBackend = if (where == "page") {
        val bytes = downloadWeightBytes(url = weightsUrl, cacheKey = defaultWeightsCacheKey(weightsUrl), onState = onState)
        NeuralNetEngine.create(searchDepth = 1, weightBytes = bytes, pacing = pacing).asBackend()
    } else {
        createWorkerAiBackend(workerUrl = workerUrl, weightsUrl = weightsUrl, onState = onState)
    }
    report("engine ready after ${started.elapsedNow().inWholeMilliseconds} ms")
    try {
        runSearches(backend)
    } finally {
        backend.close()
    }
    report("DONE")
}

private suspend fun runSearches(backend: AiBackend) {
    var started: TimeSource.Monotonic.ValueTimeMark
    val opening = Game.new()
    val midgame = Game.newGameWithPosition(MIDGAME, isPlayerOneTurn = false)
    val searches = listOf(
        Triple("mcts 600 ms, opening", opening, AiMode.Mcts(timeBudgetMs = 600L)),
        // A reset drops the search tree but keeps the cache of network evaluations, so
        // the same position goes about twice as far the second time.
        Triple("mcts 600 ms, opening again (evaluation cache warm)", opening, AiMode.Mcts(timeBudgetMs = 600L)),
        Triple("mcts 600 ms, midgame", midgame, AiMode.Mcts(timeBudgetMs = 600L)),
        Triple("alpha-beta 2300 ms depth 7, opening", opening, AiMode.AlphaBeta(timeBudgetMs = 2_300L, maxDepth = 7)),
        Triple("alpha-beta 2300 ms depth 7, midgame", midgame, AiMode.AlphaBeta(timeBudgetMs = 2_300L, maxDepth = 7)),
    )
    for ((label, game, mode) in searches) {
        backend.resetSearchState()
        // Let the page's event loop turn, so the blocked time printed with each line
        // belongs to that search alone and not to the one before it as well.
        delay(PAUSE_BETWEEN_SEARCHES_MS)
        started = TimeSource.Monotonic.markNow()
        val move = backend.selectMove(game, mode)
        val took = started.elapsedNow().inWholeMilliseconds
        val simulations = backend.lastSearchTelemetry()?.takeIf { mode is AiMode.Mcts }?.let { " simulations=${it.sims}" }.orEmpty()
        report("$label: move=$move$simulations took=$took ms")
    }

    // Cancellation: give up on a long search, then see how soon the engine is free again.
    // `?cancelAfter=100,200,300` gives up after each of those delays in turn: how long the
    // engine stays busy depends on where in its pacing cycle the cancel lands.
    val delays = (queryParameter("cancelAfter") ?: "300").split(',').mapNotNull { it.trim().toLongOrNull() }
    for (cancelAfter in delays) {
        backend.resetSearchState()
        delay(PAUSE_BETWEEN_SEARCHES_MS)
        val abandoned = GlobalScope.launch { backend.selectMove(opening, AiMode.Mcts(timeBudgetMs = 10_000L)) }
        delay(cancelAfter)
        started = TimeSource.Monotonic.markNow()
        abandoned.cancelAndJoin()
        val cancelReturned = started.elapsedNow().inWholeMilliseconds
        val move = backend.selectMove(opening, AiMode.Mcts(simulations = 16, timeBudgetMs = 0L))
        report(
            "cancelled a 10 s search after $cancelAfter ms: the caller was released after $cancelReturned ms, " +
                "and the next 16-simulation search (move=$move) had answered ${started.elapsedNow().inWholeMilliseconds} ms after the cancel",
        )
    }
}


@JsFun("(name) => new URLSearchParams(globalThis.location.search).get(name)")
private external fun queryParameter(name: String): String?

@JsFun(
    """
    (url, strategy, sliceMs) => {
        const withPacing = new URL(url, document.baseURI);
        withPacing.searchParams.set('yield', strategy);
        withPacing.searchParams.set('slice', sliceMs);
        return withPacing.href;
    }
    """,
)
private external fun withPacing(url: String, strategy: String, sliceMs: String): String

@JsFun("(line) => globalThis.reportLine(line)")
private external fun report(line: String)
