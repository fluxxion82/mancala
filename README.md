# Mancala AI

A Kalah (6,4) game with an AlphaZero-style engine I trained from self-play, built in Kotlin Multiplatform with Compose. Inference is pure Kotlin float math — no ONNX, no DJL, no native ML runtime — and on the website the search runs in a Web Worker so the UI never blocks.

**Play it in the browser:** [sterlingalbury.com](https://sterlingalbury.com) → Projects → Mancala AI

## The engine

The model is a compact ResNet: four residual blocks of 768 hidden units with layer normalization, ~5.2M parameters. The board is encoded as 56 features and passed through a shared body with two heads:

- **Policy head** — a probability distribution over the six playable pits.
- **Value head** — a tanh-bounded score in [-1, 1] from the current player's point of view.

The engine ([`engine/ml/NeuralNetEngine.kt`](engine/src/commonMain/kotlin/ai/sterling/engine/ml/NeuralNetEngine.kt)) has two searches over the same network, chosen with `AiMode`:

- **Alpha-beta** (`AiMode.AlphaBeta`, the default) — iterative deepening, with the policy head ordering moves and the value head, blended with a small heuristic, scoring the leaves. The desktop app and the website use this one.
- **PUCT-MCTS** (`AiMode.Mcts`, [`engine/ml/PuctMcts.kt`](engine/src/commonMain/kotlin/ai/sterling/engine/ml/PuctMcts.kt)) — AlphaZero-style search with the policy head as priors (plus tactical shaping), the value head at the leaves, and a solver that proves forced wins and losses.

Alpha-beta is the default because the network had stopped improving under MCTS self-play, and wrapping deeper minimax around the same value head made the engine stronger at play time.

An earlier attempt used PPO with a plain three-layer MLP. It learned legal moves but hit a ceiling — no lookahead, missed tactics. Switching to the AlphaZero recipe (search-improved policy targets + value bootstrapping) is what made it play well.

## Training

Training runs offline in a separate Python pipeline; this repo consumes the exported weights.

One iteration: self-play game generation (pure self-play plus fixed opponents — greedy, minimax, neural-minimax, the old PPO model) → replay buffer of (features, MCTS visit distribution, outcome) tuples → network updates in batches of 256 → evaluation against a battery of opponents, tactical positions, and endgame-solver agreement → checkpointing, where only candidates that improve the composite score and pass a promotion gate become the deployed model.

Two details that mattered:

- **Exact endgame solver as oracle.** When the solver can prove a position, its value replaces the game-outcome label. This fixed a value head that stayed optimistic in lost endgames — solver agreement is now ~94%.
- **Root-only Dirichlet noise** (60% prior / 40% noise, α=0.5) so openings don't collapse early.

Honest caveat: Kalah (6,4) is solved — perfect play wins for Player 1. That makes the engine's raw win rate less impressive than it sounds, and second-player play the harder training problem. It also keeps the game a good self-play testbed: the unsolved larger variants are the eventual target.

## Weights pipeline

Training exports NumPy `.npz` ([`model_source/`](model_source/)). The engine does not read that file. It parses a flat little-endian f32 binary, `mancala_weights.bin`, with no zip or NumPy dependency ([`WeightsLoader.kt`](engine/src/commonMain/kotlin/ai/sterling/engine/ml/WeightsLoader.kt) documents the layout), and the converted file is checked in.

```bash
./gradlew compressWeights  # gzip the .bin for the web bundle (browser inflates via DecompressionStream)
```

The `.npz` → `.bin` converter is not in this repository yet. `./gradlew convertWeights` is declared in `build.gradle.kts`, but its main class (`ai.sterling.build.WeightsConverterKt`) is missing, so the task fails. A `.npz` reader is in [`engine/src/jvmMain/.../NpyReader.kt`](engine/src/jvmMain/kotlin/ai/sterling/engine/ml).

## Running

```bash
./gradlew run                            # Compose desktop app
./gradlew wasmJsBrowserDevelopmentRun    # browser build
./gradlew jvmTest                        # engine + UI JVM tests
./gradlew :engine:jvmTest                # engine only
./gradlew :engine:wasmJsNodeTest         # engine tests on Kotlin/Wasm (Node)
```

On wasmJs the search runs on the calling thread unless the host installs a Worker backend (see [The engine in a Web Worker](#the-engine-in-a-web-worker)). Once weights load, the game plays fully offline.

## The engine in a Web Worker

Kotlin/Wasm has no threads, so a search on the page's own thread freezes the page for its whole time budget. `:engine-worker` is the engine built as a separate Kotlin/Wasm executable. It contains no Compose and touches no DOM, so the browser loads it as a module Worker as it is: no webpack, and no `document` or `window` stubs.

```kotlin
// On the page (wasmJs). Returns once the worker has loaded its weights.
val backend = createWorkerAiBackend(
    workerUrl = "mancala-engine-worker.mjs",
    onState = { state -> /* WeightLoadingState, for a loading screen */ },
)
val move = backend.selectMove(game, AiMode.Mcts(timeBudgetMs = 600))  // suspends; the page stays responsive
backend.close()                                                       // terminates the worker
```

- **The worker loads its own weights.** It downloads, caches (IndexedDB) and parses them inside the worker, so the page never holds the 20 MB blob or copies it across the boundary.
- **`selectMove` is an ordinary suspending call.** Cancelling the caller cancels the search in the worker, and an answer that arrives for a call nobody is waiting on is dropped. The engine keeps one search tree, so the worker runs one search at a time and a restart waits for the old search to stop. One caller at a time: a second `selectMove` replaces the first.
- **Failures are exceptions, not hangs.** `createWorkerAiBackend` throws `EngineWorkerException` if the worker script does not load, does not start within 30 seconds, speaks a different protocol version than the page, or cannot fetch the weights. With the Compose UI that shows as the loading screen's error state with Retry.
- **The protocol is plain Kotlin.** [The messages](engine/src/commonMain/kotlin/ai/sterling/worker/EngineMessages.kt), the page side ([`EngineWorkerClient`](engine/src/commonMain/kotlin/ai/sterling/worker/EngineWorkerClient.kt)) and the worker side ([`EngineWorkerServer`](engine/src/commonMain/kotlin/ai/sterling/worker/EngineWorkerServer.kt)) live in `commonMain` and know nothing about Workers. The tests join the two ends directly and replay the awkward orderings (a cancel that crosses a reply, a restart mid-search, a request sent before the worker is listening) on the JVM and on Wasm. Only [a thin layer](engine/src/wasmJsMain/kotlin/ai/sterling/worker) turns messages into JavaScript objects and calls `postMessage`.
- **Kotlin's array range checks are off in the worker build.** Kotlin/Wasm checks every array index itself, so that a bad index throws `IndexOutOfBoundsException`; the Wasm VM checks too, and traps. The search is mostly array reads, and without Kotlin's check it ran about twice as many simulations in the same time: 1.8 to 2.0 times in Chrome 156, 2.2 to 2.4 in Safari 27 and 2.3 in Firefox 161 (builds with and without the check, the search on the demo page's main thread). The setting is one line in [`engine-worker/build.gradle.kts`](engine-worker/build.gradle.kts); the engine's tests still run with the checks on. See the known limits below for what it costs.

With the Compose UI, install it before `MancalaGame` is shown. The UI then downloads nothing itself, shows the worker's loading progress, and closes the worker when the game leaves the screen:

```kotlin
MancalaBackendFactory.selfLoading = { onState ->
    createWorkerAiBackend(workerUrl = "mancala-engine-worker.mjs", onState = onState)
}
```

```bash
./gradlew :engine-worker:engineWorkerDist   # engine-worker/build/engineWorker/: the .mjs loader, two helper .mjs files, the .wasm
./gradlew :engine-worker-demo:demoSite      # engine-worker-demo/build/demo/: a page that runs the engine both ways
python3 -m http.server -d engine-worker-demo/build/demo 8080   # then open http://localhost:8080/
```

Serve the worker's files from one directory. Their names carry no content hash, and a query string on the worker URL (`mancala-engine-worker.mjs?v=3`) reaches the loader only: the loader imports its two helper modules and fetches the `.wasm` by their plain names. So when you deploy a new build, either put it in a new directory (`v3/mancala-engine-worker.mjs`) or serve the directory with a short cache lifetime, so that the browser revalidates all four files. The worker announces its protocol version when it starts, and a page that meets a worker speaking another version refuses it with a clear error. That check does not catch a new loader running beside a cached older `.wasm`. The worker is about 165 KB of Wasm (63 KB gzipped) plus 18 KB of JavaScript.

The demo page runs the same searches in a Worker (`?engine=worker`) or on the page's thread (`?engine=page`) and prints how long the main thread was blocked. A few runs on one machine (Apple Silicon, Chrome 156, page visible, Kotlin 2.5.0), so treat these as rough:

| | In a Worker | On the main thread |
|---|---|---|
| Simulations in a 600 ms MCTS search | 732 to 821 | 792 to 802 |
| Longest main-thread block per AI move | 5 to 15 ms | 190 to 1,390 ms |
| Longest main-thread block while loading cached weights | 25 ms at most | 130 to 300 ms |

Measure with the tab in view. In a background tab the browser throttles the Worker as well, and the same search completed 40 to 250 simulations.

Known limits:

- After a cancel the caller is released at once, but the worker only notices at the search's next return to the event loop, up to 0.2 s later in these runs.
- There is no deadline on the weight download itself; a stalled connection shows as a loading screen that does not finish.
- If the worker dies in the middle of a game, the game keeps going with the repository's fallback (the first legal move), as it does for any engine failure.
- With Kotlin's range checks off, an out-of-range array index in the worker is a WebAssembly trap that Kotlin code cannot catch. Such a bug would stop the worker (the page treats an uncaught worker error as fatal), where with the checks on it would fail one search with an exception. This path has not been exercised.
- The Worker was tried in Chrome only. That includes the website, which runs this module behind both of its pages. Safari and Firefox ran the engine on the demo page's main thread only.

## Structure

Four Gradle modules:

| Module | Coordinates | Contents | Depends on |
|---|---|---|---|
| `:engine` (`engine/`) | `ai.sterling:engine` | rules and model, alpha-beta + PUCT-MCTS, NN inference, weight parsing, `GameSession`, the Worker protocol and both of its ends | stdlib, kotlinx-coroutines, kotlinx-io. **No Compose, no lifecycle** |
| `:engine-worker` (`engine-worker/`) | `ai.sterling:engine-worker` | wasmJs executable: a `main()` that turns a module Worker into the engine | `:engine` |
| `:engine-worker-demo` (`engine-worker-demo/`) | not published | a page that runs the engine in a Worker or on the main thread and measures main-thread blocking (build it with `demoSite`) | `:engine` |
| root | `ai.sterling:mancala` | Compose UI (`MancalaGame`, board, sowing animation, loading screen), `MancalaBoardViewModel`, the weights as Compose Resources | `api(project(":engine"))` |

Because of the `api` dependency, anything that depends on `ai.sterling:mancala` still sees every engine class under its original package. A front end that isn't Compose UI (e.g. a [Mosaic](https://github.com/JakeWharton/mosaic) terminal UI) depends on `:engine` only.

```
engine/src/commonMain/kotlin/ai/sterling/
  AiMode.kt, AiBackendFactory.kt   AiMode, createAiBackend(), MancalaBackendFactory
  model/          Board, Game, Player, HumanSide, MoveEvent
  engine/         AiBackend, MoveTelemetry
  engine/ml/      NeuralNetEngine, PuctMcts, TacticalPriors, WeightsLoader
  engine/monte/   plain MCTS baseline + position evaluator
  data/, repository/  GameRepository + InMemoryGameRepository
  session/        GameSession (UI-agnostic game flow)
  loading/        WeightLoadingState; jvm: readWeightBytes(); wasm: downloadWeightBytes()
  worker/         the Worker protocol: messages, EngineWorkerClient (page side), EngineWorkerServer (worker side)
  util/           GameLogger (jvm: ~/mancala_games.jsonl, wasm: remote log), MancalaDebug
engine/src/jvmMain/     NpyReader, AiBackend.jvm (single-thread AI dispatcher)
engine/src/wasmJsMain/  AiBackend.wasmJs (MancalaBackendFactory hook), weight downloader,
                        worker/: createWorkerAiBackend(), runEngineWorker(), message codec
engine-worker/          main() for the Worker
engine-worker-demo/     demo page (site/index.html) and its Kotlin entry
src/commonMain/kotlin/ai/sterling/
  MancalaGame.kt  root composable, preloadMancalaWeights()
  ui/             Compose board, sowing animation system
  viewmodel/      MancalaBoardViewModel (wraps GameSession)
  loading/        loading screen, BackendLoader, fetchWeightBytes() per platform
src/commonMain/composeResources/files/  mancala_weights.bin (+ .bin.gz)
src/jvmMain/      desktop entry
model_source/     trained weights (.npz)
```

## Using the engine from another UI

Board indices: pits `0..5` are Player One's, `6` is P1's store, pits `7..12` are Player Two's, `13` is P2's store. P1 always moves first; landing in your own store gives you another turn, so check `status` after every move rather than assuming turns alternate.

**1. Load weights.** You need the uncompressed `mancala_weights.bin` (~20.7 MB, or ~19.2 MB gzipped). The engine does not bundle it.
- JVM: `ai.sterling.loading.readWeightBytes(File(...))` takes `.bin` or `.bin.gz` (gzip is detected from the bytes). Copies live in `src/commonMain/composeResources/files/`, and the site serves the gzipped one at `https://sterlingalbury.com/composeResources/ai.sterling.mancala.resources/files/mancala_weights.bin.gz` (`gunzipIfNeeded(bytes)` handles a download).
- wasmJs: `ai.sterling.loading.downloadWeightBytes(url = MANCALA_WEIGHTS_GZ_PATH, cacheKey = "...", onState = { ... })`. It checks the IndexedDB cache, then does `fetch`, then inflates with `DecompressionStream`, reporting progress as `WeightLoadingState`s.
- Compose UI only: `fetchWeightBytes` / `preloadMancalaWeights()` read the Compose Resource.

**2. Create a backend.** `ai.sterling.createAiBackend(bytes)` gives you an `AiBackend`. You can also call `NeuralNetEngine.create(searchDepth = 1, weightBytes = bytes).asBackend()`. On JVM the backend always runs in-process. On wasm, `createAiBackend` runs the search on the calling thread, which blocks the event loop for the whole time budget; use `createWorkerAiBackend` to run it in a Web Worker instead (it loads its own weights, so skip step 1). `createAiBackend` also honours `MancalaBackendFactory.override` when the host set one. The website does not set it: both of its pages use `createWorkerAiBackend`.

**3a. Let `GameSession` drive the game.** This is the easiest option, and the Compose ViewModel uses it too.

```kotlin
val session = GameSession(backend, AiMode.AlphaBeta(timeBudgetMs = 2300, maxDepth = 7), scope, gameLogger = null)
session.restart(HumanSide.PLAYER_ONE)          // starts a game; AI moves by itself when it's its turn
session.playHumanMove(2)                       // false if illegal (wrong side, empty pit, not your turn)
session.game.collect { g ->                    // StateFlow<Game>: g.board.pockets, g.status
    if (g.status is Game.GameStatus.Finished) println("game over: ${g.status}")
}
// also: session.events (MoveEvent.MoveApplied/Reset), session.isAiThinking, session.isLegalMove(pos)
```

**3b. Or drive it yourself.** `Game` is immutable, so each move returns a new one.

```kotlin
var game = Game.new()
game = game.makeMove(2)                                       // throws IllegalArgumentException if illegal
val legal = game.board.legalMoves(isPlayerOneTurn = game.status == Game.GameStatus.PlayerOneTurn)
val ai = runBlocking { backend.selectMove(game, AiMode.AlphaBeta()) }   // JVM: synchronous call
game = game.makeMove(ai)
val over = game.status is Game.GameStatus.Finished            // PlayerOneWin / PlayerTwoWin / Draw
```

`NeuralNetEngine` keeps a search tree and a transposition table between calls, so it isn't thread-safe. Make one call at a time, and call `backend.resetSearchState()` when you start a new game (`GameSession.restart` does this for you).

## Rules (Kalah 6,4)

Six pits per side, four stones each, one scoring store (mancala) per player. Sow counter-clockwise; landing in your own mancala grants another turn; landing in an empty pit on your side captures the stones opposite. Most stones when one side empties wins.
