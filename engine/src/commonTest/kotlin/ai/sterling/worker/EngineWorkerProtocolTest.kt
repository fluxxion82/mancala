package ai.sterling.worker

import ai.sterling.AiMode
import ai.sterling.loading.WeightLoadingState
import ai.sterling.model.Game
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * The page-side [EngineWorkerClient] and the worker-side [EngineWorkerServer], joined by
 * an in-memory wire that delivers each message later and in order, the way `postMessage`
 * does. No browser is involved, so the awkward orderings (a cancel that crosses a reply,
 * a restart in the middle of a search, a request sent before the worker is up) can be
 * replayed exactly, on the JVM and on Kotlin/Wasm.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class EngineWorkerProtocolTest {

    @Test
    fun selectMoveSendsThePositionAndModeAndReturnsTheWorkersMove() = runTest {
        val telemetry = sampleTelemetry()
        val backend = FakeBackend().apply { this.telemetry = telemetry }
        val wire = Wire(backgroundScope).apply { startWorker(backend) }
        wire.client.load("weights.gz", "v1")

        val game = Game.newGameWithPosition(MIDGAME, isPlayerOneTurn = false)
        val mode = AiMode.Mcts(timeBudgetMs = 250L, cPuct = 1.25f)
        val move = wire.client.selectMove(game, mode)

        assertEquals(7, move, "the fake plays the lowest legal pocket; player two's first pit is 7")
        assertEquals(listOf(MIDGAME), backend.positions)
        assertEquals(listOf(false), backend.playerOneToMove)
        assertEquals(listOf<AiMode>(mode), backend.modes)
        assertSame(telemetry, wire.client.lastSearchTelemetry())
    }

    @Test
    fun loadForwardsEachLoadingStateInOrder() = runTest {
        val states = listOf(
            WeightLoadingState.Checking,
            WeightLoadingState.Downloading(received = 10, total = 100),
            WeightLoadingState.Downloading(received = 100, total = null),
            WeightLoadingState.Decompressing,
            WeightLoadingState.Initializing,
        )
        val seenByLoader = mutableListOf<String>()
        val wire = Wire(backgroundScope).apply {
            startWorker(FakeBackend(), loadWeights = { url, cacheKey, onState ->
                seenByLoader += "$url $cacheKey"
                states.forEach(onState)
                ByteArray(0)
            })
        }

        val seenByPage = mutableListOf<WeightLoadingState>()
        wire.client.load("https://example.test/weights.gz", "abc123", onState = { seenByPage += it })

        assertEquals(listOf("https://example.test/weights.gz abc123"), seenByLoader)
        assertEquals(states, seenByPage)
    }

    @Test
    fun aFailedLoadThrowsOnThePageAndCanBeRetried() = runTest {
        var attempts = 0
        val wire = Wire(backgroundScope).apply {
            startWorker(FakeBackend(), loadWeights = { _, _, _ ->
                attempts++
                if (attempts == 1) throw IllegalStateException("fetch failed: http 503")
                ByteArray(0)
            })
        }

        val failure = assertFailsWith<EngineWorkerException> { wire.client.load("weights.gz", "v1") }
        assertTrue("http 503" in failure.message.orEmpty(), "message was: ${failure.message}")

        wire.client.load("weights.gz", "v1")
        assertEquals(0, wire.client.selectMove(Game.new(), AiMode.Mcts()))
    }

    @Test
    fun selectMoveBeforeLoadFails() = runTest {
        val wire = Wire(backgroundScope).apply { startWorker(FakeBackend()) }

        assertFailsWith<EngineWorkerException> { wire.client.selectMove(Game.new(), AiMode.Mcts()) }
    }

    @Test
    fun nothingIsSentUntilTheWorkerSaysItHasStarted() = runTest {
        // A module Worker starts listening only once its Wasm has been instantiated;
        // messages posted before that are dropped by the browser.
        val wire = Wire(backgroundScope)
        val loading = launch { wire.client.load("weights.gz", "v1") }
        runCurrent()
        assertEquals(emptyList(), wire.requests, "nothing may be posted to a worker that is not listening yet")

        wire.startWorker(FakeBackend())
        loading.join()
        assertEquals(listOf<EngineRequest>(EngineRequest.Load("weights.gz", "v1")), wire.requests)
    }

    @Test
    fun cancellingTheCallerCancelsTheSearchInTheWorker() = runTest {
        val backend = FakeBackend(thinkMs = 1_000)
        val wire = Wire(backgroundScope).apply { startWorker(backend) }
        wire.client.load("weights.gz", "v1")

        val call = launch { wire.client.selectMove(Game.new(), AiMode.Mcts()) }
        advanceTimeBy(100)
        assertEquals(1, backend.running)

        call.cancel()
        runCurrent()

        assertEquals(0, backend.running)
        assertEquals(listOf("search", "cancelled"), backend.events)
        assertEquals(1, wire.replies.count { it is EngineReply.Cancelled }, "the worker confirms the search stopped")
        assertFalse(wire.replies.any { it is EngineReply.Move })
    }

    @Test
    fun aSearchThatCannotBeInterruptedDoesNotReplyOnceCancelled() = runTest {
        val backend = FakeBackend(thinkMs = 1_000, ignoresCancellation = true)
        val wire = Wire(backgroundScope).apply { startWorker(backend) }
        wire.client.load("weights.gz", "v1")

        val call = launch { wire.client.selectMove(Game.new(), AiMode.Mcts()) }
        advanceTimeBy(100)
        call.cancel()
        advanceTimeBy(2_000)

        assertEquals(listOf("search", "finished"), backend.events)
        assertFalse(wire.replies.any { it is EngineReply.Move }, "replies were: ${wire.replies}")
        assertEquals(1, wire.replies.count { it is EngineReply.Cancelled })
    }

    @Test
    fun aMoveThatCrossedACancelIsDropped() = runTest {
        // The worker may have posted its move just before the cancel reached it.
        val backend = FakeBackend(thinkMs = 1_000)
        val wire = Wire(backgroundScope).apply { startWorker(backend) }
        wire.client.load("weights.gz", "v1")

        val cancelled = launch { wire.client.selectMove(Game.new(), AiMode.Mcts()) }
        advanceTimeBy(100)
        val cancelledId = wire.requests.filterIsInstance<EngineRequest.SelectMove>().single().id
        cancelled.cancel()
        runCurrent()

        val next = async { wire.client.selectMove(Game.newGameWithPosition(MIDGAME, isPlayerOneTurn = false), AiMode.Mcts()) }
        runCurrent()
        wire.client.onReply(EngineReply.Move(cancelledId, position = 5, telemetry = sampleTelemetry()))
        runCurrent()
        assertFalse(next.isCompleted, "a late reply to a cancelled request must not answer the next one")
        assertNull(wire.client.lastSearchTelemetry(), "nor leave its telemetry behind")

        assertEquals(7, next.await())
    }

    @Test
    fun twoSearchesNeverRunOnTheEngineAtOnce() = runTest {
        // The engine keeps one mutable search tree, so a new request has to wait for the
        // old search to actually stop, even when that search is slow to notice the cancel.
        val backend = FakeBackend(thinkMs = 1_000, ignoresCancellation = true)
        val wire = Wire(backgroundScope).apply { startWorker(backend) }
        wire.client.load("weights.gz", "v1")

        val first = launch { wire.client.selectMove(Game.new(), AiMode.Mcts()) }
        advanceTimeBy(100)
        first.cancel()
        val second = async { wire.client.selectMove(Game.new(), AiMode.Mcts()) }
        advanceTimeBy(500)
        assertEquals(listOf("search"), backend.events, "the second search must still be waiting")

        assertEquals(0, second.await())
        assertEquals(1, backend.mostRunningAtOnce)
        assertEquals(listOf("search", "finished", "search", "finished"), backend.events)
    }

    @Test
    fun aRestartMidSearchStopsItThenResetsBeforeTheNextSearch() = runTest {
        // What GameSession does when the user restarts while the AI is thinking: reset the
        // search state, cancel the pending call, then ask for a move in the new game.
        val backend = FakeBackend(thinkMs = 1_000)
        val wire = Wire(backgroundScope).apply { startWorker(backend) }
        wire.client.load("weights.gz", "v1")

        val stale = launch { wire.client.selectMove(Game.newGameWithPosition(MIDGAME, isPlayerOneTurn = false), AiMode.Mcts()) }
        advanceTimeBy(100)
        wire.client.resetSearchState()
        stale.cancel()
        val fresh = async { wire.client.selectMove(Game.new(), AiMode.Mcts()) }

        assertEquals(0, fresh.await())
        assertEquals(listOf("search", "cancelled", "reset", "search", "finished"), backend.events)
        assertEquals(1, backend.mostRunningAtOnce)
    }

    @Test
    fun aResetWaitsForASearchThatIsSlowToStop() = runTest {
        // Clearing the search tree while a search is still walking it would corrupt it.
        val backend = FakeBackend(thinkMs = 1_000, ignoresCancellation = true)
        val wire = Wire(backgroundScope).apply { startWorker(backend) }
        wire.client.load("weights.gz", "v1")

        val stale = launch { wire.client.selectMove(Game.new(), AiMode.Mcts()) }
        advanceTimeBy(100)
        wire.client.resetSearchState()
        stale.cancel()
        advanceTimeBy(500)
        assertEquals(listOf("search"), backend.events, "the reset must wait for the search to stop")

        advanceTimeBy(1_000)
        assertEquals(listOf("search", "finished", "reset"), backend.events)
    }

    @Test
    fun aResetAloneLeavesAWaitingCallToFinish() = runTest {
        // Stopping a search is its caller's decision. A reset only queues behind it.
        val backend = FakeBackend(thinkMs = 1_000)
        val wire = Wire(backgroundScope).apply { startWorker(backend) }
        wire.client.load("weights.gz", "v1")

        val call = async { wire.client.selectMove(Game.new(), AiMode.Mcts()) }
        advanceTimeBy(100)
        wire.client.resetSearchState()

        assertEquals(0, call.await())
        runCurrent()
        assertEquals(listOf("search", "finished", "reset"), backend.events)
    }

    @Test
    fun aResetBeforeTheWeightsAreLoadedIsHarmless() = runTest {
        val backend = FakeBackend()
        val wire = Wire(backgroundScope).apply { startWorker(backend) }

        wire.client.resetSearchState()
        runCurrent()
        wire.client.load("weights.gz", "v1")

        assertEquals(0, wire.client.selectMove(Game.new(), AiMode.Mcts()))
        assertEquals(listOf("search", "finished"), backend.events)
    }

    @Test
    fun aSecondLoadWhileOneIsInFlightIsRefused() = runTest {
        // Two waiters on one worker would leave the first waiting for ever.
        val wire = Wire(backgroundScope).apply {
            startWorker(FakeBackend(), loadWeights = { _, _, _ ->
                delay(1_000)
                ByteArray(0)
            })
        }

        val first = async { wire.client.load("weights.gz", "v1") }
        advanceTimeBy(100)
        assertFailsWith<IllegalStateException> { wire.client.load("other.gz", "v2") }

        first.await()
        assertEquals(1, wire.requests.count { it is EngineRequest.Load })
    }

    @Test
    fun loadingAgainOnceReadyReturnsWithoutLoadingTwice() = runTest {
        var loads = 0
        val wire = Wire(backgroundScope).apply {
            startWorker(FakeBackend(), loadWeights = { _, _, _ ->
                loads++
                ByteArray(0)
            })
        }

        wire.client.load("weights.gz", "v1")
        wire.client.load("weights.gz", "v1")

        assertEquals(1, loads)
    }

    @Test
    fun aWorkerThatNeverAnnouncesItselfIsGivenUpOn() = runTest {
        // A script that loads but never starts raises no error event of its own.
        val wire = Wire(backgroundScope)

        val failure = assertFailsWith<EngineWorkerException> {
            wire.client.load("weights.gz", "v1", startTimeoutMs = 30_000)
        }

        assertEquals(30_000, currentTime)
        assertTrue("did not start" in failure.message.orEmpty(), "message was: ${failure.message}")
        assertEquals(emptyList(), wire.requests)
        assertFailsWith<EngineWorkerException> { wire.client.selectMove(Game.new(), AiMode.Mcts()) }
    }

    @Test
    fun aWorkerFromAnotherBuildIsRefused() = runTest {
        val wire = Wire(backgroundScope)
        val loading = async { runCatching { wire.client.load("weights.gz", "v1") } }
        runCurrent()

        wire.client.onReply(EngineReply.Started(protocol = ENGINE_PROTOCOL_VERSION + 1))

        val failure = loading.await().exceptionOrNull()
        assertTrue(failure is EngineWorkerException, "result was: $failure")
        assertTrue("different builds" in failure.message.orEmpty(), "message was: ${failure.message}")
        assertEquals(emptyList(), wire.requests, "nothing may be sent to a worker that speaks another protocol")
    }

    @Test
    fun aMoveThatCannotBePostedStillFailsTheCall() = runTest {
        // The search job dies outside its own error handling; the caller must still hear back.
        val quiet = CoroutineExceptionHandler { _, _ -> }
        val backend = FakeBackend()
        val wire = Wire(
            scope = backgroundScope,
            serverScope = CoroutineScope(backgroundScope.coroutineContext + SupervisorJob() + quiet),
        ).apply { startWorker(backend) }
        wire.client.load("weights.gz", "v1")

        wire.failNextReply = { it is EngineReply.Move }
        val failure = assertFailsWith<EngineWorkerException> { wire.client.selectMove(Game.new(), AiMode.Mcts()) }
        assertTrue("could not post" in failure.message.orEmpty(), "message was: ${failure.message}")

        assertEquals(0, wire.client.selectMove(Game.new(), AiMode.Mcts()), "the worker keeps serving")
    }

    @Test
    fun anExceptionInTheSearchComesBackToTheCaller() = runTest {
        val backend = FakeBackend().apply { failWith = IllegalStateException("no legal moves") }
        val wire = Wire(backgroundScope).apply { startWorker(backend) }
        wire.client.load("weights.gz", "v1")

        val failure = assertFailsWith<EngineWorkerException> { wire.client.selectMove(Game.new(), AiMode.Mcts()) }
        assertTrue("no legal moves" in failure.message.orEmpty(), "message was: ${failure.message}")

        backend.failWith = null
        assertEquals(0, wire.client.selectMove(Game.new(), AiMode.Mcts()), "the worker keeps serving after a failed search")
    }

    @Test
    fun aSecondRequestSupersedesOneTheCallerNeverCancelled() = runTest {
        val backend = FakeBackend(thinkMs = 1_000)
        val wire = Wire(backgroundScope).apply { startWorker(backend) }
        wire.client.load("weights.gz", "v1")

        val first = async { runCatching { wire.client.selectMove(Game.new(), AiMode.Mcts()) } }
        advanceTimeBy(100)
        val second = async { wire.client.selectMove(Game.new(), AiMode.Mcts()) }

        assertEquals(0, second.await())
        assertTrue(first.await().exceptionOrNull() is EngineWorkerException, "result was: ${first.await()}")
        assertEquals(1, backend.mostRunningAtOnce)
    }

    @Test
    fun aDeadWorkerFailsEveryPendingAndLaterCall() = runTest {
        val backend = FakeBackend(thinkMs = 1_000)
        val wire = Wire(backgroundScope).apply { startWorker(backend) }
        wire.client.load("weights.gz", "v1")

        val pending = async { runCatching { wire.client.selectMove(Game.new(), AiMode.Mcts()) } }
        advanceTimeBy(100)
        wire.client.onTransportError("worker script failed to load")

        val failure = pending.await().exceptionOrNull()
        assertTrue(failure is EngineWorkerException, "result was: $failure")
        assertTrue("failed to load" in failure.message.orEmpty())
        assertFailsWith<EngineWorkerException> { wire.client.selectMove(Game.new(), AiMode.Mcts()) }
        assertFailsWith<EngineWorkerException> { wire.client.load("weights.gz", "v1") }
    }

    @Test
    fun aWorkerThatNeverStartsFailsTheLoad() = runTest {
        val wire = Wire(backgroundScope)
        val loading = async { runCatching { wire.client.load("weights.gz", "v1") } }
        runCurrent()

        wire.client.onTransportError("404")

        assertTrue(loading.await().exceptionOrNull() is EngineWorkerException)
    }
}
