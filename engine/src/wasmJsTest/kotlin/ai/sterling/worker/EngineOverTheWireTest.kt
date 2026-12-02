@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package ai.sterling.worker

import ai.sterling.AiMode
import ai.sterling.engine.asBackend
import ai.sterling.engine.ml.NeuralNetEngine
import ai.sterling.loadTestWeightBytes
import ai.sterling.model.Board
import ai.sterling.model.Game
import ai.sterling.model.HumanSide
import ai.sterling.session.GameSession
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest

/**
 * Both ends of the protocol with the real codec between them: every message is encoded,
 * structured-cloned and decoded, as it would be between a page and a Worker. Only the
 * Worker itself is missing (Node, where these tests run, has no Web Worker).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class EngineOverTheWireTest {

    private fun TestScope.codecWire() = Wire(
        scope = backgroundScope,
        carryRequest = { request -> decodeEngineRequest(structuredClone(request.toJs())) },
        carryReply = { reply -> decodeEngineReply(structuredClone(reply.toJs())) },
    )

    @Test
    fun theEngineBehindTheWirePlaysTheSameMovesAsTheEngineCalledDirectly() = runTest {
        val weights = loadTestWeightBytes()
        val direct = NeuralNetEngine.create(searchDepth = 1, weightBytes = weights).asBackend()
        val wire = codecWire().apply {
            startWorker(NeuralNetEngine.create(searchDepth = 1, weightBytes = weights).asBackend())
        }
        wire.client.load("https://example.test/weights.gz", "test")

        // A fixed number of simulations makes the search deterministic.
        val mode = AiMode.Mcts(simulations = 48, timeBudgetMs = 0L)
        var directGame = Game.new()
        var wireGame = Game.new()
        repeat(6) {
            val expected = direct.selectMove(directGame, mode)
            val actual = wire.client.selectMove(wireGame, mode)
            assertEquals(expected, actual, "move ${it + 1}")

            val sent = direct.lastSearchTelemetry()!!
            val received = wire.client.lastSearchTelemetry()!!
            assertEquals(sent.sims, received.sims)
            assertContentEquals(sent.visits, received.visits)
            assertContentEquals(sent.priors.map { p -> p.toRawBits() }, received.priors.map { p -> p.toRawBits() })

            directGame = directGame.makeMove(expected)
            wireGame = wireGame.makeMove(actual)
        }
    }

    @Test
    fun restartingWhileTheWorkerThinksLeavesTheNewGameUntouched() = runTest {
        // The real GameSession on the page side. A restart mid-think must not let the
        // old search, or a fallback for it, put a move on the new board.
        val backend = FakeBackend(thinkMs = 1_000)
        val wire = codecWire().apply { startWorker(backend) }
        wire.client.load("https://example.test/weights.gz", "test")
        val session = GameSession(wire.client, AiMode.Mcts(), backgroundScope, gameLogger = null)

        session.restart(HumanSide.PLAYER_TWO) // the AI plays first and starts thinking
        advanceTimeBy(100)
        assertTrue(session.isAiThinking.value)

        session.restart(HumanSide.PLAYER_ONE) // now it is the human's move
        advanceTimeBy(5_000)

        assertEquals(Board.new().pockets, session.game.value.board.pockets)
        assertEquals(Game.GameStatus.PlayerOneTurn, session.game.value.status)
        assertFalse(session.isAiThinking.value)
        assertEquals(listOf("reset", "search", "cancelled", "reset"), backend.events)
    }

    @Test
    fun stoppingTheSessionThenLosingTheWorkerPlaysNoMove() = runTest {
        // What the game screen does when it goes away mid-think: stop asking, then close.
        val backend = FakeBackend(thinkMs = 1_000)
        val wire = codecWire().apply { startWorker(backend) }
        wire.client.load("https://example.test/weights.gz", "test")
        val session = GameSession(wire.client, AiMode.Mcts(), backgroundScope, gameLogger = null)

        session.restart(HumanSide.PLAYER_TWO)
        advanceTimeBy(100)
        assertTrue(session.isAiThinking.value)

        session.close()
        wire.client.onTransportError("the worker was closed")
        advanceTimeBy(5_000)

        // (The fake worker here is not terminated, so its search runs on; its answer is dropped.)
        assertEquals(Board.new().pockets, session.game.value.board.pockets, "no move, real or fallback, may be played")
        assertFalse(session.isAiThinking.value)
    }
}
