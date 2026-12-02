package ai.sterling

import ai.sterling.model.Board
import ai.sterling.model.Game
import ai.sterling.model.Game.GameStatus
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.TimeSource
import kotlinx.coroutines.runBlocking

/**
 * Regression guard for the speed of the network's forward pass.
 *
 * One evaluation took about 6 ms on the JVM while `matVecMul` walked each weight
 * matrix column by column, and about 0.25 ms once the loops were swapped and zero
 * inputs skipped (Apple Silicon, JDK 21). The 2 ms limit leaves room for slower
 * machines and still fails if the old loop order comes back.
 */
class ForwardPassSpeedTest {

    @Test
    fun cacheMissEvaluationAveragesUnderTwoMilliseconds() = runBlocking {
        val positions = distinctPositions(count = 500, seed = 11)

        // Warm the JIT on one engine, then measure on a fresh one: its transposition
        // table is empty and every position is new, so each call is a real forward pass.
        val warmUp = testEngine(searchDepth = 1)
        for (i in 0 until 200) warmUp.policyAndValue(positions[i].first, positions[i].second, neuralWeight = 1.0f)

        val engine = testEngine(searchDepth = 1)
        val measured = 300
        val mark = TimeSource.Monotonic.markNow()
        for (i in 200 until 200 + measured) {
            engine.policyAndValue(positions[i].first, positions[i].second, neuralWeight = 1.0f)
        }
        val msPerEvaluation = mark.elapsedNow().inWholeMicroseconds / 1000.0 / measured

        assertEquals(measured.toLong(), engine.ttSnapshot().second, "every measured call should miss the cache")
        assertTrue(
            msPerEvaluation < 2.0,
            "forward pass averaged $msPerEvaluation ms per evaluation; the limit is 2.0 ms",
        )
    }

    /** Distinct (board, playerOneToMove) pairs from seeded random playouts. */
    private fun distinctPositions(count: Int, seed: Int): List<Pair<Board, Boolean>> {
        val random = Random(seed)
        val seen = HashSet<String>()
        val out = ArrayList<Pair<Board, Boolean>>(count)
        while (out.size < count) {
            var game = Game.new()
            while (game.status !is GameStatus.Finished && out.size < count) {
                val playerOne = game.status == GameStatus.PlayerOneTurn
                val legal = game.board.legalMoves(playerOne)
                if (legal.isEmpty()) break
                if (seen.add(game.board.pockets.joinToString(",") + playerOne)) out += game.board to playerOne
                game = game.makeMove(legal[random.nextInt(legal.size)])
            }
        }
        return out
    }
}
