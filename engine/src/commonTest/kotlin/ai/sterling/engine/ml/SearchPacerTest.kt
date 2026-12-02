package ai.sterling.engine.ml

import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.test.runTest

class SearchPacerTest {

    private val clock = TestTimeSource()
    private val pausedAfter = mutableListOf<Int>()

    private fun pacer(strategy: YieldStrategy, sliceMs: Long = 8, pause: suspend (YieldStrategy) -> Unit = {}) =
        SearchPacer(SearchPacing(strategy, sliceMs.milliseconds), clock, pause)

    @Test
    fun aTimedStrategyPausesOnlyOnceTheSliceHasPassed() = runTest {
        var sims = 0
        val pacer = pacer(YieldStrategy.Channel) { pausedAfter += sims }
        for (sim in 1..12) {
            sims = sim
            clock += 3.milliseconds
            pacer.afterSimulation(sim)
        }
        // 3 ms per simulation against an 8 ms slice: 9 ms have passed after every third.
        assertEquals(listOf(3, 6, 9, 12), pausedAfter)
    }

    @Test
    fun theSliceIsMeasuredFromTheEndOfThePause() = runTest {
        var sims = 0
        // Each pause itself takes 5 ms, as a clamped setTimeout might. That time is the
        // page's, not the search's, so it must not count towards the next slice.
        val pacer = pacer(YieldStrategy.Timeout) { pausedAfter += sims; clock += 5.milliseconds }
        for (sim in 1..8) {
            sims = sim
            clock += 4.milliseconds
            pacer.afterSimulation(sim)
        }
        assertEquals(listOf(2, 4, 6, 8), pausedAfter)
    }

    @Test
    fun aTimedStrategyPausesAtExactlyTheSlice() = runTest {
        var pauses = 0
        val pacer = pacer(YieldStrategy.Scheduler) { pauses++ }
        clock += 7.milliseconds
        pacer.checkpoint()
        assertEquals(0, pauses, "7 ms is inside an 8 ms slice")
        clock += 1.milliseconds
        pacer.checkpoint()
        assertEquals(1, pauses, "8 ms fills it")
    }

    @Test
    fun legacyYieldsEverySixteenSimulationsWhateverTheClock() = runTest {
        var sims = 0
        val strategies = mutableSetOf<YieldStrategy>()
        val pacer = pacer(YieldStrategy.Legacy) { strategy -> pausedAfter += sims; strategies += strategy }
        for (sim in 1..64) {
            sims = sim
            clock += 100.milliseconds
            pacer.afterSimulation(sim)
        }
        assertEquals(listOf(16, 32, 48, 64), pausedAfter)
        assertEquals(setOf(YieldStrategy.Legacy), strategies)
    }

    @Test
    fun legacyYieldsAtEveryAlphaBetaCheckpoint() = runTest {
        var pauses = 0
        val pacer = pacer(YieldStrategy.Legacy) { pauses++ }
        repeat(5) { pacer.checkpoint() }
        assertEquals(5, pauses)
    }

    @Test
    fun aCancelThatArrivesDuringAPauseStopsTheSearch() = runTest {
        for (strategy in YieldStrategy.entries) {
            var sims = 0
            // The cancel lands while the search is paused, the way a Worker's cancel
            // message is handled while the event loop has the thread. The fake pause
            // itself never suspends, so only the pacer's own check can notice it.
            val pacer = pacer(strategy) { currentCoroutineContext().job.cancel() }
            val search = backgroundScope.async {
                while (sims < 1_000) {
                    sims++
                    clock += 3.milliseconds
                    pacer.afterSimulation(sims)
                }
            }
            assertFailsWith<CancellationException> { search.await() }
            val expected = if (strategy == YieldStrategy.Legacy) 16 else 3
            assertEquals(expected, sims, "$strategy stops right after its first pause")
            assertFalse(search.isActive)
        }
    }

    @Test
    fun theQueryNamesAStrategyAndASliceInMilliseconds() {
        assertEquals(SearchPacing(), SearchPacing.fromQuery(null, null))
        assertEquals(YieldStrategy.Legacy, SearchPacing().strategy)
        assertEquals(8.milliseconds, SearchPacing().slice)
        assertEquals(SearchPacing(YieldStrategy.Channel, 4.milliseconds), SearchPacing.fromQuery("channel", "4"))
        assertEquals(SearchPacing(YieldStrategy.Scheduler, 8.milliseconds), SearchPacing.fromQuery("scheduler", null))
        assertEquals(SearchPacing(YieldStrategy.Timeout, 8.milliseconds), SearchPacing.fromQuery("timeout", ""))
        // A typo must not quietly measure the legacy behaviour.
        assertFailsWith<IllegalArgumentException> { SearchPacing.fromQuery("chanel", null) }
        assertFailsWith<IllegalArgumentException> { SearchPacing.fromQuery("channel", "-1") }
        assertFailsWith<IllegalArgumentException> { SearchPacing.fromQuery("channel", "8ms") }
    }
}
