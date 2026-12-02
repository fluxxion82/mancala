@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package ai.sterling.engine.ml

import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

/**
 * Counts turns of Node's event loop with a `setImmediate` that keeps rescheduling itself:
 * it runs once per loop iteration, and never while JavaScript (a task, the microtask
 * queue or `process.nextTick` callbacks) still holds the thread. A search that really
 * returns to the event loop at each pacing step therefore lets it advance between one
 * step and the next.
 */
class ReturnToEventLoopTest {

    private val timedStrategies = YieldStrategy.entries - YieldStrategy.Legacy

    @Test
    fun everyTimedStrategyLetsTheEventLoopTurnBetweenPacingSteps() = runTest {
        withContext(Dispatchers.Default) {
            for (strategy in timedStrategies) {
                val ticker = startTicker()
                try {
                    // Counted from one step to the next. Before the first step the search may
                    // sit in Node's timers phase, and a message then arrives in the poll phase
                    // of the same loop iteration, before the check phase where the ticker runs.
                    returnToEventLoop(strategy)
                    repeat(20) { step ->
                        val before = turns(ticker)
                        returnToEventLoop(strategy)
                        assertTrue(turns(ticker) > before, "$strategy, step ${step + 2}: the event loop did not turn")
                    }
                } finally {
                    stopTicker(ticker)
                }
            }
        }
    }

    /**
     * Shows the ticker can tell the difference. The dispatcher runs several queued
     * resumptions per task before it returns to the event loop, so most plain `yield()`s
     * of a lone coroutine come straight back without the loop turning.
     */
    @Test
    fun mostPlainYieldsDoNotLetTheEventLoopTurn() = runTest {
        withContext(Dispatchers.Default) {
            val ticker = startTicker()
            try {
                var turned = 0
                repeat(64) {
                    val before = turns(ticker)
                    yield()
                    if (turns(ticker) > before) turned++
                }
                assertTrue(turned < 32, "the event loop turned during $turned of 64 yields")
            } finally {
                stopTicker(ticker)
            }
        }
    }

    @Test
    fun aCancelEndsAPauseAtOnceAndTheLateWakeUpIsHarmless() = runTest {
        withContext(Dispatchers.Default) {
            for (strategy in timedStrategies) {
                val paused = launch(start = CoroutineStart.UNDISPATCHED) {
                    returnToEventLoop(strategy)
                    fail("$strategy resumed a cancelled search")
                }
                paused.cancel()
                paused.join()
                assertTrue(paused.isCancelled, "$strategy")
            }
            // Let the abandoned wake-ups fire; resuming a cancelled continuation is a no-op.
            repeat(3) { returnToEventLoop(YieldStrategy.Timeout) }
        }
    }
}

@JsFun(
    """
    () => {
        const ticker = { turns: 0, stopped: false };
        const tick = () => { if (!ticker.stopped) { ticker.turns++; setImmediate(tick); } };
        setImmediate(tick);
        return ticker;
    }
    """,
)
private external fun startTicker(): JsAny

@JsFun("(ticker) => ticker.turns")
private external fun turns(ticker: JsAny): Int

@JsFun("(ticker) => { ticker.stopped = true; }")
private external fun stopTicker(ticker: JsAny)
