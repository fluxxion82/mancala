package ai.sterling.engine.ml

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.yield

/**
 * How a search pauses while it runs. Kotlin/Wasm has one thread per page or Worker, so
 * these pauses are when a page can paint and answer input, and when a Worker sees a
 * cancel. Experimental: [Legacy] is what the engine has always done; the others are here
 * to be measured against it.
 */
enum class YieldStrategy(val queryValue: String) {
    /**
     * `yield()` every 16 MCTS simulations and between alpha-beta root moves. On JS and
     * Wasm the coroutine dispatcher runs up to 16 queued resumptions before it returns to
     * the event loop, so a lone search that yields mostly carries on in the same task.
     */
    Legacy("legacy"),

    /** `setTimeout(fn, 0)`. Browsers stretch a timeout set from inside another to 4 ms after a few levels. */
    Timeout("timeout"),

    /** A message through a new `MessageChannel`: a fresh task, with no timer clamp. */
    Channel("channel"),

    /** `scheduler.yield()`, which resumes ahead of other queued tasks; [Channel] where the runtime lacks it. */
    Scheduler("scheduler"),
}

/**
 * Which [YieldStrategy] a search uses and, for every strategy but [YieldStrategy.Legacy],
 * how long it may run between pauses.
 */
data class SearchPacing(
    val strategy: YieldStrategy = YieldStrategy.Legacy,
    val slice: Duration = DEFAULT_SLICE,
) {
    companion object {
        /** Half a 60 Hz frame. */
        val DEFAULT_SLICE: Duration = 8.milliseconds

        /**
         * Reads the `yield` and `slice` (whole milliseconds) query parameters; a missing or
         * empty one keeps its default. A value it does not know is an error rather than
         * the default, so that a typo is never measured as the legacy behaviour.
         */
        fun fromQuery(yieldParameter: String?, sliceParameter: String?): SearchPacing {
            val strategy = yieldParameter?.takeIf { it.isNotEmpty() }?.let { name ->
                YieldStrategy.entries.firstOrNull { it.queryValue == name }
                    ?: throw IllegalArgumentException(
                        "unknown yield strategy '$name'; use one of ${YieldStrategy.entries.joinToString { it.queryValue }}",
                    )
            } ?: YieldStrategy.Legacy
            val slice = sliceParameter?.takeIf { it.isNotEmpty() }?.let { ms ->
                ms.toLongOrNull()?.takeIf { it >= 0 }?.milliseconds
                    ?: throw IllegalArgumentException("slice must be a whole number of milliseconds, not '$ms'")
            } ?: DEFAULT_SLICE
            return SearchPacing(strategy, slice)
        }
    }
}

/**
 * Decides, at each point where a search may pause, whether it pauses there. Make one per
 * search.
 *
 * [YieldStrategy.Legacy] pauses where the engine always has and never reads the clock.
 * The other strategies pause once [SearchPacing.slice] has passed since the end of the
 * last pause, checked after every MCTS simulation (each takes a millisecond or two, so a slice
 * overruns by at most one simulation) and at the alpha-beta search's existing pause
 * points (between root moves and between depths).
 */
internal class SearchPacer(
    private val pacing: SearchPacing,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    private val pause: suspend (YieldStrategy) -> Unit = ::pauseWith,
) {
    private var lastPause = timeSource.markNow()

    /** Call after each MCTS simulation; [simulationsRun] counts them from 1. */
    suspend fun afterSimulation(simulationsRun: Int) {
        val due = if (pacing.strategy == YieldStrategy.Legacy) {
            simulationsRun % LEGACY_SIMULATIONS_PER_YIELD == 0
        } else {
            sliceUsedUp()
        }
        if (due) pauseNow()
    }

    /** Call at each alpha-beta pause point. */
    suspend fun checkpoint() {
        if (pacing.strategy == YieldStrategy.Legacy || sliceUsedUp()) pauseNow()
    }

    private fun sliceUsedUp(): Boolean = lastPause.elapsedNow() >= pacing.slice

    private suspend fun pauseNow() {
        pause(pacing.strategy)
        // The time spent paused belonged to the page, so the next slice starts now.
        lastPause = timeSource.markNow()
        // A cancel that arrived while the event loop had the thread stops the search here.
        currentCoroutineContext().ensureActive()
    }

    private companion object {
        const val LEGACY_SIMULATIONS_PER_YIELD = 16
    }
}

private suspend fun pauseWith(strategy: YieldStrategy) {
    if (strategy == YieldStrategy.Legacy) yield() else returnToEventLoop(strategy)
}

/**
 * Suspends until the runtime has returned to its event loop at least once, by way of
 * [strategy]. On the JVM, where a search has a thread of its own, this is `yield()`.
 */
internal expect suspend fun returnToEventLoop(strategy: YieldStrategy)
