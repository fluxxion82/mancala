# Four ways for a search to give the event loop a turn

This branch is an experiment. It is not merged and the website does not use it.

Kotlin/Wasm has one thread per page or Worker. A long computation has to hand control
back now and then, so that a page can paint and take input and a Worker can see a cancel.
The engine's search has always done that with `yield()`. This branch lets it pause in
three other ways and measures all four.

## Why `yield()` is not enough

`yield()` lets other coroutines run. It does not hand control to the browser. On JS and
Wasm the coroutine dispatcher runs up to 16 queued resumptions before it returns to the
event loop (`MessageQueue.yieldEvery` in kotlinx.coroutines). The search calls `yield()`
every 16 simulations, so the event loop gets a turn about once per 256 simulations, which
is about 400 ms here.

Upstream discussion: [kotlinx.coroutines#4571](https://github.com/Kotlin/kotlinx.coroutines/issues/4571)
and [#3857](https://github.com/Kotlin/kotlinx.coroutines/issues/3857).

## The four ways

| `?yield=` | What the search does when its time slice is over |
| --- | --- |
| `legacy` (default) | `yield()` every 16 simulations, with no time slice |
| `channel` | posts itself a message through a `MessageChannel` and continues when it arrives |
| `timeout` | `setTimeout(fn, 0)` |
| `scheduler` | `scheduler.yield()` |

`&slice=<ms>` sets the time slice (default 8). The code is in
[`SearchPacing.kt`](../engine/src/commonMain/kotlin/ai/sterling/engine/ml/SearchPacing.kt) and
[`SearchPacing.wasmJs.kt`](../engine/src/wasmJsMain/kotlin/ai/sterling/engine/ml/SearchPacing.wasmJs.kt).
Only the MCTS search is paced inside its loop. Alpha-beta recurses and pauses only between
root moves and depths.

## Run it

```bash
./gradlew :engine-worker-demo:demoSite
python3 -m http.server -d engine-worker-demo/build/demo 8080
```

Then open, for example:

- `http://localhost:8080/?engine=page` and `?engine=page&yield=channel`
- `http://localhost:8080/?engine=worker&yield=timeout`
- `http://localhost:8080/?engine=worker&yield=channel&cancelAfter=50,100,200,400`

Each printed line ends with the longest stretch in which the page's main thread could not
run a task since the line before. The page measures that with a `MessageChannel` that
keeps posting to itself. `cancelAfter` cancels a 10-second search after each of the given
delays and prints how long it took until the next request was answered.

## Results

Apple M1 Max, Chrome 156, kotlinx.coroutines 1.10.2, a 600 ms MCTS search, time slice 8 ms.
One to three page loads per cell, so treat these as rough.

Search on the page's own thread:

| Pause | Simulations (Kotlin 2.4.20) | Longest block (2.4.20) | Simulations (this commit, Kotlin 2.5.0) | Longest block (this commit) |
| --- | --- | --- | --- | --- |
| `yield()` | 380 to 389 | 373 to 434 ms | 381 to 384 | 365 to 434 ms |
| `MessageChannel` | 359 to 387 | 10 to 12 ms | 375 | 10 to 11 ms |
| `setTimeout(0)` | 252 to 278 | 10 to 14 ms | 261 | 10 to 11 ms |
| `scheduler.yield()` | 379 to 384 | the whole search | 379 to 389 | the whole search (602 to 607 ms) |

The 2.5.0 columns are one page load each and leave out the first search of the load: with
the engine on the page, creating it blocks the page once for 130 to 310 ms in every mode,
and the first search's line shows that stall.

With `scheduler.yield()`, a `delay(300)` in another coroutine did not fire until a
10-second search had ended.

Search in a Worker (the page stays free in every mode, 5 ms or so):

| Pause | Simulations (Kotlin 2.4.20) | Simulations (this commit, Kotlin 2.5.0) |
| --- | --- | --- |
| `yield()` | 392 to 402 | 395 to 396 |
| `MessageChannel` | 391 to 393 | 373 |
| `setTimeout(0)` | 185 to 186 | 189 to 192 |
| `scheduler.yield()` | 389 to 390 | not rerun |

Time until the Worker answered the next request after a cancel, in ms, for a cancel sent
50, 100, 150, 200, 250, 300, 350, 400, 450, 500, 550, 600, 700 and 800 ms into a search
(Kotlin 2.4.20):

| Pause | |
| --- | --- |
| `yield()`, run 1 | 280, 284, 252, 196, 136, 92, 51, 3, 325, 277, 238, 210, 148, 57 |
| `yield()`, run 2 | 265, 281, 236, 190, 130, 105, 58, 1, 331, 289, 232, 190, 134, 39 |
| `MessageChannel` | 5, 1, 7, 6, 6, 8, 3, 4, 8, 1, 8, 4, 3, 9 |

## Limits

One machine and one browser. Painting and frame rate were not measured. Alpha-beta still
blocks the page for 130 to 235 ms with the `MessageChannel` or `setTimeout` pause, for about
600 ms with `yield()`, and for the whole search with `scheduler.yield()`.
