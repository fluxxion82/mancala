package ai.sterling

import ai.sterling.model.Game
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class GameTest {

    @Test
    fun newGameAlwaysStartsOnPlayerOneTurn_regardlessOfHumanSideChoice() {
        // The engine has no concept of "human" — Mancala rules say P1 moves first.
        // This test locks in that Game.new() is unaffected by which side the human
        // is assigned to (which lives in the ViewModel layer).
        val game = Game.new()
        assertEquals(Game.GameStatus.PlayerOneTurn, game.status)

        // First move from P1's side stays valid regardless of who plays it.
        val after = game.makeMove(0)
        assertTrue(after.status != Game.GameStatus.PlayerOneTurn || after.board.pockets[0] == 0)
    }


    @Test
    fun makeMoveReturnsNewGameAndLeavesOriginalUntouched() {
        // Game is immutable: a move never changes the game it is called on.
        val game = Game.new()
        val after = game.makeMove(2)

        assertEquals(listOf(4, 4, 4, 4, 4, 4, 0, 4, 4, 4, 4, 4, 4, 0), game.board.pockets)
        assertEquals(Game.GameStatus.PlayerOneTurn, game.status)
        assertEquals(listOf(4, 4, 0, 5, 5, 5, 1, 4, 4, 4, 4, 4, 4, 0), after.board.pockets)
    }

    @Test
    fun simpleTurn() {
        var game = Game.new()
        game = game.makeMove(2)


        assertTrue {
            game.board.pockets[0] == 4 && game.board.pockets[1] == 4 &&
                    game.board.pockets[2] == 0 && game.board.pockets[3] == 5 &&
                    game.board.pockets[4] == 5 && game.board.pockets[5] == 5 &&
                    game.board.pockets[6] == 1 && game.board.pockets[7] == 4 &&
                    game.board.pockets[8] == 4 && game.board.pockets[9] == 4 &&
                    game.board.pockets[10] == 4 && game.board.pockets[11] == 4 &&
                    game.board.pockets[12] == 4 && game.board.pockets[13] == 0
        }

        game = game.makeMove(5)

        assertTrue {
            game.board.pockets[0] == 4 && game.board.pockets[1] == 4 &&
                    game.board.pockets[2] == 0 && game.board.pockets[3] == 5 &&
                    game.board.pockets[4] == 5 && game.board.pockets[5] == 0 &&
                    game.board.pockets[6] == 2 && game.board.pockets[7] == 5 &&
                    game.board.pockets[8] == 5 && game.board.pockets[9] == 5 &&
                    game.board.pockets[10] == 5 && game.board.pockets[11] == 4 &&
                    game.board.pockets[12] == 4 && game.board.pockets[13] == 0
        }

        assertTrue {
            game.status == Game.GameStatus.PlayerTwoTurn
        }
    }

    @Test
    fun captureTest() {
        var game = Game.new()
        game = game.makeMove(2)
        game = game.makeMove(5)

        // opponent
        game = game.makeMove(8)
        game = game.makeMove(7)

        game = game.makeMove(4)

        // opponent
        game = game.makeMove(8)

        game = game.makeMove(5)
        game = game.makeMove(3)

        // opponent
        game = game.makeMove(7)

        game = game.makeMove(5)
        game = game.makeMove(1)

        // opponent
        game = game.makeMove(8)

        game = game.makeMove(5)
        game = game.makeMove(4)
        game = game.makeMove(5)
        game = game.makeMove(0)

        // opponent
        game = game.makeMove(11)

        game = game.makeMove(3)
        game = game.makeMove(5)
        game = game.makeMove(4)
        game = game.makeMove(5)

        game.board.printBoard()

        game = game.makeMove(1)

        game.board.printBoard()

        assertTrue {
            game.board.pockets[0] == 1 && game.board.pockets[1] == 0 &&
                    game.board.pockets[2] == 4 && game.board.pockets[3] == 0 &&
                    game.board.pockets[4] == 0 && game.board.pockets[5] == 0 &&
                    game.board.pockets[6] == 25 && game.board.pockets[7] == 0 &&
                    game.board.pockets[8] == 0 && game.board.pockets[9] == 0 &&
                    game.board.pockets[10] == 9 && game.board.pockets[11] == 0 &&
                    game.board.pockets[12] == 7 && game.board.pockets[13] == 2
        }

        assertTrue {
            game.status == Game.GameStatus.PlayerTwoTurn
        }
    }

    @Test
    fun endGame() {
        val game = Game.newGameWithPosition(
            mutableListOf(
                0,0,2,1,1,0,25,0,0,0,0,0,1,18
            ),
            false
        )

        game.board.printBoard()

        assertTrue {
            game.status == Game.GameStatus.PlayerTwoTurn
        }

        val move = 12
        // opponent
        val finished = game.makeMove(move)
        finished.board.printBoard()

        println("status: ${finished.status}")
        assertTrue {
            finished.status == Game.GameStatus.Finished.PlayerOneWin
        }
    }
}
