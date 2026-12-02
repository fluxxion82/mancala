package ai.sterling

import ai.sterling.data.InMemoryGameRepository
import ai.sterling.engine.AiBackend
import ai.sterling.loading.BackendLoader
import ai.sterling.loading.MANCALA_WEIGHTS_VERSION
import ai.sterling.loading.MancalaLoadingScreen
import ai.sterling.loading.fetchWeightBytes
import ai.sterling.model.Board
import ai.sterling.model.Game
import ai.sterling.model.HumanSide
import ai.sterling.model.MoveEvent
import ai.sterling.ui.animation.MancalaBoardAnimationState
import ai.sterling.ui.board.BoardLayout
import ai.sterling.ui.board.SidePickerOverlay
import ai.sterling.ui.board.TurnIndicator
import ai.sterling.ui.theme.BoardColors
import ai.sterling.ui.theme.Dimens
import ai.sterling.util.MancalaDebug
import ai.sterling.viewmodel.MancalaBoardViewModel
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Button
import androidx.compose.material.ButtonDefaults
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

/**
 * Public root composable for the game. Embed this from anywhere on a host project.
 * Handles async model loading and shows a placeholder while weights are downloading.
 *
 * [aiMode] selects between alpha-beta search ([AiMode.AlphaBeta]) — the original
 * iterative-deepening engine — and AlphaZero-style PUCT MCTS ([AiMode.Mcts]) which
 * uses the policy + value heads inside a tree search. Defaults to alpha-beta with
 * a 600ms budget so behavior is unchanged unless callers opt in.
 *
 * Crank up [AiMode.Mcts.timeBudgetMs] (or [AiMode.Mcts.simulations]) on desktop
 * where there's a real thread pool — MCTS scales nicely with budget.
 */
@Composable
fun MancalaGame(
    modifier: Modifier = Modifier,
    aiMode: AiMode = AiMode.AlphaBeta(),
) {
    var backend by remember { mutableStateOf<AiBackend?>(null) }
    val loadingState by MancalaWeightsCache.state.collectAsState()
    var retryNonce by remember { mutableStateOf(0) }
    LaunchedEffect(retryNonce) {
        val loaded = try {
            MancalaWeightsCache.loadBackend()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            return@LaunchedEffect // the loader has published the error; the screen offers Retry
        }
        // This effect owns the backend from here until the game leaves the screen. A
        // Worker backend holds a thread and the parsed weights, so it must be closed.
        try {
            backend = loaded
            awaitCancellation()
        } finally {
            backend = null
            loaded.close()
        }
    }
    val ai = backend
    if (ai == null) {
        MancalaLoadingScreen(
            state = loadingState,
            onRetry = { retryNonce++ },
            modifier = modifier,
        )
        return
    }
    val viewModel = remember(ai, aiMode) {
        MancalaBoardViewModel(
            InMemoryGameRepository(
                aiBackend = ai,
                aiMode = aiMode,
            ),
        )
    }
    // Stop the session when this game goes away or is replaced (a new aiMode). onDispose
    // runs at once, before the effect above gets to close the backend, so a search in
    // flight ends as a cancellation and not as a failure with a fallback move.
    DisposableEffect(viewModel) {
        onDispose { viewModel.stop() }
    }
    MancalaBoardScreen(viewModel = viewModel, modifier = modifier)
}

/**
 * Eagerly fetches and caches the model weight bytes so a later [MancalaGame] mount
 * resolves quickly. Call from a [LaunchedEffect] in a parent screen the user is
 * likely to visit before the game itself (e.g. the project listing).
 */
suspend fun preloadMancalaWeights() {
    MancalaWeightsCache.warm()
}

/** One loader for the page: the weights are downloaded once however often the game is shown. */
private val MancalaWeightsCache = BackendLoader(
    fetchBytes = { onState -> fetchWeightBytes(MANCALA_WEIGHTS_VERSION, onState) },
    createBackend = { bytes -> createAiBackend(bytes) },
    selfLoading = { MancalaBackendFactory.selfLoading },
)

@Composable
private fun MancalaBoardScreen(
    viewModel: MancalaBoardViewModel,
    modifier: Modifier = Modifier,
) {
    val animationState = remember { MancalaBoardAnimationState() }
    val humanSide by viewModel.humanSide.collectAsState()
    val showSidePicker by viewModel.showSidePicker.collectAsState()

    // Glow follows what's *visible* on the board, not the live game truth — so the
    // mancala glow stays put during a player's animation and only flips once the
    // animation finishes. During the AI think-delay it sits on the AI's mancala
    // (the side that's about to move), which reads as "AI is thinking."
    var displayedStatus by remember { mutableStateOf<Game.GameStatus>(Game.GameStatus.PlayerOneTurn) }

    LaunchedEffect(viewModel, animationState) {
        // Wait for first layout pass so all 14 pit centers are populated.
        snapshotFlow { animationState.pitCenters.size == Board.TOTAL_POCKETS }.first { it }

        viewModel.events.collect { event ->
            try {
                when (event) {
                    MoveEvent.Reset -> {
                        animationState.handleReset()
                        displayedStatus = Game.GameStatus.PlayerOneTurn
                    }
                    is MoveEvent.MoveApplied -> {
                        val side = viewModel.humanSide.value
                        val isAiMove = side != null &&
                            ((event.isPlayerOne && side == HumanSide.PLAYER_TWO) ||
                                (!event.isPlayerOne && side == HumanSide.PLAYER_ONE))
                        MancalaDebug.log {
                            "[mancala] event MoveApplied pos=${event.position} isP1=${event.isPlayerOne} isAi=$isAiMove status=${event.statusAfter}"
                        }
                        if (isAiMove) delay(Dimens.ThinkDelayMs)
                        animationState.playMove(event)
                        displayedStatus = event.statusAfter
                        MancalaDebug.log { "[mancala] event MoveApplied done pos=${event.position}" }
                    }
                }
            } catch (t: Throwable) {
                println("[mancala] event handler threw: ${t::class.simpleName}: ${t.message}")
                t.printStackTrace()
                throw t
            }
        }
    }

    val activeMancala = when (displayedStatus) {
        Game.GameStatus.PlayerOneTurn -> Board.PLAYER_ONE_MANCALA
        Game.GameStatus.PlayerTwoTurn -> Board.PLAYER_TWO_MANCALA
        else -> null
    }

    Box(modifier = modifier.fillMaxSize().background(BoardColors.TableFelt)) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            BoardLayout(
                animationState = animationState,
                onPitClick = viewModel::onPitClick,
                isLegalMove = viewModel::isLegalMove,
                activeMancala = activeMancala,
                humanSide = humanSide,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(horizontal = 25.dp, vertical = 16.dp),
            )

            TurnIndicator(
                status = displayedStatus,
                humanSide = humanSide,
                modifier = Modifier.align(Alignment.CenterHorizontally),
            )

            Box(
                modifier = Modifier
                    .align(Alignment.CenterHorizontally)
                    .padding(bottom = 20.dp),
                contentAlignment = Alignment.Center,
            ) {
                when {
                    humanSide != null && displayedStatus is Game.GameStatus.Finished ->
                        NewGameButton(
                            text = "New Game",
                            onClick = viewModel::onOpenSidePicker,
                        )
                    humanSide != null ->
                        NewGameButton(
                            text = "Resign",
                            onClick = viewModel::onOpenSidePicker,
                        )
                    else ->
                        NewGameButton(
                            text = "Start",
                            onClick = viewModel::onOpenSidePicker,
                        )
                }
            }
        }

        if (showSidePicker) {
            SidePickerOverlay(
                dismissible = humanSide != null,
                onSideChosen = viewModel::onSideChosen,
                onDismiss = viewModel::onDismissSidePicker,
            )
        }
    }
}

@Composable
private fun NewGameButton(text: String, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        shape = RoundedCornerShape(50),
        colors = ButtonDefaults.buttonColors(
            backgroundColor = BoardColors.WoodLight,
            contentColor = BoardColors.Parchment,
        ),
    ) {
        Text(
            text = text,
            fontWeight = FontWeight.SemiBold,
            fontSize = 14.sp,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
        )
    }
}
