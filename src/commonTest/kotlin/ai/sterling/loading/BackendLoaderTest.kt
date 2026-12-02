package ai.sterling.loading

import ai.sterling.AiMode
import ai.sterling.engine.AiBackend
import ai.sterling.model.Game
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class BackendLoaderTest {

    private class StubBackend : AiBackend {
        var closed = false
        override suspend fun selectMove(game: Game, mode: AiMode): Int = 0
        override fun close() {
            closed = true
        }
    }

    private val noSelfLoading: () -> SelfLoadingFactory? = { null }

    @Test
    fun downloadsTheWeightsOnceAndBuildsABackendForEachGame() = runTest {
        val weights = byteArrayOf(1, 2, 3)
        var downloads = 0
        val builtFrom = mutableListOf<ByteArray>()
        val loader = BackendLoader(
            fetchBytes = { onState ->
                downloads++
                onState(WeightLoadingState.Initializing)
                weights
            },
            createBackend = { bytes ->
                builtFrom += bytes
                StubBackend()
            },
            selfLoading = noSelfLoading,
        )

        val first = loader.loadBackend()
        val second = loader.loadBackend()

        assertEquals(1, downloads)
        assertEquals(listOf(weights, weights), builtFrom)
        assertNotSame(first, second)
        assertEquals(WeightLoadingState.Ready, loader.state.value)
    }

    @Test
    fun aFailedDownloadShowsAsAnErrorAndCanBeRetried() = runTest {
        var attempts = 0
        val loader = BackendLoader(
            fetchBytes = {
                attempts++
                if (attempts == 1) throw IllegalStateException("fetch failed: http 503")
                byteArrayOf(1)
            },
            createBackend = { StubBackend() },
            selfLoading = noSelfLoading,
        )

        assertFailsWith<IllegalStateException> { loader.loadBackend() }
        assertTrue(loader.state.value is WeightLoadingState.Error)

        loader.loadBackend()
        assertEquals(WeightLoadingState.Ready, loader.state.value)
    }

    @Test
    fun aSelfLoadingBackendIsUsedWithoutDownloadingAnythingHere() = runTest {
        // A Worker backend downloads its own weights; the page must not fetch them as well.
        val backend = StubBackend()
        val statesShown = mutableListOf<WeightLoadingState>()
        lateinit var loader: BackendLoader
        val factory: SelfLoadingFactory = { onState ->
            for (state in listOf(WeightLoadingState.Checking, WeightLoadingState.Downloading(5, 10), WeightLoadingState.Initializing)) {
                onState(state)
                statesShown += loader.state.value
            }
            backend
        }
        loader = BackendLoader(
            fetchBytes = { fail("the page must not download the weights") },
            createBackend = { fail("the page must not build an engine") },
            selfLoading = { factory },
        )

        assertSame(backend, loader.loadBackend())

        assertEquals(
            listOf(WeightLoadingState.Checking, WeightLoadingState.Downloading(5, 10), WeightLoadingState.Initializing),
            statesShown,
        )
        assertEquals(WeightLoadingState.Ready, loader.state.value)
    }

    @Test
    fun preloadingStartsOneSelfLoadingBackendAndTheFirstGameTakesIt() = runTest {
        val created = mutableListOf<AiBackend>()
        val factory: SelfLoadingFactory = { _ -> StubBackend().also { created += it } }
        val loader = BackendLoader(
            fetchBytes = { fail("the page must not download the weights") },
            createBackend = { fail("the page must not build an engine") },
            selfLoading = { factory },
        )

        loader.warm()
        loader.warm()
        assertEquals(1, created.size, "preloading twice must not start a second backend")

        assertSame(created[0], loader.loadBackend())
        assertEquals(1, created.size)

        val second = loader.loadBackend()
        assertEquals(2, created.size, "a second game gets a backend of its own")
        assertSame(created[1], second)
    }

    @Test
    fun aSelfLoadingFailureShowsAsAnErrorAndCanBeRetried() = runTest {
        var attempts = 0
        val factory: SelfLoadingFactory = { _ ->
            attempts++
            if (attempts == 1) throw IllegalStateException("engine worker failed")
            StubBackend()
        }
        val loader = BackendLoader(
            fetchBytes = { fail("the page must not download the weights") },
            createBackend = { fail("the page must not build an engine") },
            selfLoading = { factory },
        )

        assertFailsWith<IllegalStateException> { loader.loadBackend() }
        assertTrue(loader.state.value is WeightLoadingState.Error)

        loader.loadBackend()
        assertEquals(WeightLoadingState.Ready, loader.state.value)
    }

    @Test
    fun aGameShownWhileThePreloadIsRunningTakesThePreloadedBackend() = runTest {
        val created = mutableListOf<AiBackend>()
        val factory: SelfLoadingFactory = { _ ->
            delay(1_000)
            StubBackend().also { created += it }
        }
        val loader = BackendLoader(
            fetchBytes = { fail("the page must not download the weights") },
            createBackend = { fail("the page must not build an engine") },
            selfLoading = { factory },
        )

        launch { loader.warm() }
        advanceTimeBy(100)
        val shown = async { loader.loadBackend() }

        val backend = shown.await()
        assertEquals(1, created.size, "the game must not start a second backend")
        assertSame(created.single(), backend)
    }

    @Test
    fun aPreloadWhoseCallerWentAwayIsNotShownAsAnError() = runTest {
        // The listing screen that preloads is left as the game opens.
        val factory: SelfLoadingFactory = { onState ->
            onState(WeightLoadingState.Downloading(1, 10))
            delay(1_000)
            StubBackend()
        }
        val loader = BackendLoader(
            fetchBytes = { fail("the page must not download the weights") },
            createBackend = { fail("the page must not build an engine") },
            selfLoading = { factory },
        )

        val preload = launch { loader.warm() }
        advanceTimeBy(100)
        preload.cancel()
        runCurrent()

        assertEquals(WeightLoadingState.Downloading(1, 10), loader.state.value)
        loader.loadBackend()
        assertEquals(WeightLoadingState.Ready, loader.state.value)
    }

    @Test
    fun aPreloadedBackendFromAReplacedFactoryIsClosedNotHandedOut() = runTest {
        val fromOld = StubBackend()
        val fromNew = StubBackend()
        val oldFactory: SelfLoadingFactory = { _ -> fromOld }
        val newFactory: SelfLoadingFactory = { _ -> fromNew }
        var installed: SelfLoadingFactory? = oldFactory
        val loader = BackendLoader(
            fetchBytes = { byteArrayOf(1) },
            createBackend = { StubBackend() },
            selfLoading = { installed },
        )

        loader.warm()
        installed = newFactory

        assertSame(fromNew, loader.loadBackend())
        assertTrue(fromOld.closed, "the backend nobody will use must be closed")
        assertEquals(false, fromNew.closed)
    }

    @Test
    fun aPreloadedBackendIsClosedWhenTheHookIsRemoved() = runTest {
        val preloaded = StubBackend()
        val factory: SelfLoadingFactory = { _ -> preloaded }
        var installed: SelfLoadingFactory? = factory
        val loader = BackendLoader(
            fetchBytes = { byteArrayOf(1) },
            createBackend = { StubBackend() },
            selfLoading = { installed },
        )

        loader.warm()
        installed = null

        assertNotSame<AiBackend>(preloaded, loader.loadBackend())
        assertTrue(preloaded.closed)
    }
}
