package ai.sterling

import ai.sterling.engine.monte.MonteCarlo
import ai.sterling.model.Game
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MCTest {

    @Test
    fun eval() {
        // Player One plays 2 (extra turn) then 5; Player Two is to move.
        val game = Game.new().makeMove(2).makeMove(5)

        val engine = MonteCarlo(game)
        val move = engine.runBest(100)

        println("move: $move")
        assertEquals(8, move)
        game.makeMove(move).board.printBoard()
    }

    @Test
    fun picksTheMoveThatWinsForThePlayerToMove() {
        // Player One to move with two legal moves, and both hand the turn to Player Two.
        // Pit 4 lands in the empty pit 5 and captures: Player One wins on every line.
        // Pit 3 lets Player Two capture instead: Player One loses on every line.
        val game = Game.newGameWithPosition(listOf(0, 0, 0, 1, 1, 0, 22, 1, 0, 0, 0, 0, 1, 22), true)

        assertEquals(4, MonteCarlo(game).runBest(200))
    }

    @Test
    fun keepsTheTurnWhenThatWinsTheGame() {
        // Player One has one stone in pit 4 and one in pit 5. Playing 5 first lands in the
        // mancala and keeps the turn; 4 then captures and Player One wins 26-22. Playing 4
        // first passes the turn, and Player Two can win 26-22.
        val game = Game.newGameWithPosition(listOf(0, 0, 0, 0, 1, 1, 21, 3, 0, 0, 0, 1, 2, 19), true)

        assertEquals(5, MonteCarlo(game).runBest(200))
    }

    @Test
    fun testImmediateScoring() {
        // Initialize game state where an immediate scoring opportunity exists
        val initialPockets = mutableListOf(4, 4, 4, 4, 4, 4, 0, 4, 4, 4, 4, 4, 4, 0)
        val game = Game.newGameWithPosition(initialPockets, true)

        // Initialize MonteCarlo engine
        val monteCarlo = MonteCarlo(game)

        // Run Monte Carlo to get the best move
        val bestMove = monteCarlo.runBest(1000)  // Run 1000 simulations for example

        // Assert - replace `expectedBestMove` with the move that should lead to immediate scoring
        val expectedBestMoves = listOf(2, 5, 8)
        assertTrue(expectedBestMoves.contains(bestMove), "The best move,$bestMove, should lead to immediate scoring")
    }
}