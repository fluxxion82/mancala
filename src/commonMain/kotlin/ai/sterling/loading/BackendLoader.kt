package ai.sterling.loading

import ai.sterling.engine.AiBackend
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Gets an [AiBackend] ready for the game screen and publishes the progress the loading
 * screen shows.
 *
 * There are two ways to get one:
 *  - The default: download the weight bytes here (once, then cached), and build a
 *    backend from them for each game.
 *  - A self-loading backend, when [selfLoading] returns a factory: the backend fetches
 *    its own weights, so nothing is downloaded here. A Web Worker engine works this way.
 *
 * @param fetchBytes downloads the uncompressed weights, reporting progress.
 * @param createBackend builds a backend from those bytes.
 * @param selfLoading the host's self-loading factory, or null. Read on every call, so a
 *   host can install it at any point before the game is shown.
 */
internal class BackendLoader(
    private val fetchBytes: suspend (onState: (WeightLoadingState) -> Unit) -> ByteArray,
    private val createBackend: suspend (weightBytes: ByteArray) -> AiBackend,
    private val selfLoading: () -> SelfLoadingFactory?,
) {
    private val mutex = Mutex()
    private var cachedBytes: ByteArray? = null

    /** A self-loading backend started by [warm] that no game has taken yet, and the factory that made it. */
    private var spare: Pair<SelfLoadingFactory, AiBackend>? = null

    private val _state = MutableStateFlow<WeightLoadingState>(WeightLoadingState.Idle)
    val state: StateFlow<WeightLoadingState> = _state.asStateFlow()

    /** Does the slow part ahead of time, so a later [loadBackend] returns quickly. */
    suspend fun warm() {
        val factory = selfLoading()
        if (factory != null) {
            mutex.withLock {
                if (spareFrom(factory) == null) spare = factory to startSelfLoading(factory)
            }
            return
        }
        mutex.withLock { spareFrom(null) }
        if (cachedBytes != null) return
        mutex.withLock {
            if (cachedBytes != null) return@withLock
            cachedBytes = loadBytesWithState()
        }
    }

    /** Returns a backend for one game. The caller owns it and closes it when the game goes away. */
    suspend fun loadBackend(): AiBackend {
        val factory = selfLoading()
        if (factory != null) {
            return mutex.withLock {
                val prepared = spareFrom(factory)
                if (prepared != null) {
                    spare = null
                    _state.value = WeightLoadingState.Ready
                    prepared
                } else {
                    startSelfLoading(factory)
                }
            }
        }
        mutex.withLock { spareFrom(null) }
        val bytes = cachedBytes ?: mutex.withLock {
            cachedBytes ?: loadBytesWithState().also { cachedBytes = it }
        }
        // The platform's weight fetcher emits Initializing; that's the right state
        // to keep showing while the engine spins up (worker construction + parse).
        _state.value = WeightLoadingState.Initializing
        try {
            val backend = createBackend(bytes)
            _state.value = WeightLoadingState.Ready
            return backend
        } catch (t: Throwable) {
            showUnlessCancelled(t)
            throw t
        }
    }

    /**
     * The spare, if [factory] is the one that made it. A spare from another factory (the
     * host replaced or removed the hook after preloading) is closed, not handed out.
     */
    private fun spareFrom(factory: SelfLoadingFactory?): AiBackend? {
        val (madeBy, backend) = spare ?: return null
        if (madeBy === factory) return backend
        spare = null
        backend.close()
        return null
    }

    private suspend fun startSelfLoading(factory: SelfLoadingFactory): AiBackend =
        try {
            factory { phase -> _state.value = phase }.also { _state.value = WeightLoadingState.Ready }
        } catch (t: Throwable) {
            showUnlessCancelled(t)
            throw t
        }

    private suspend fun loadBytesWithState(): ByteArray =
        try {
            fetchBytes { phase -> _state.value = phase }
        } catch (t: Throwable) {
            showUnlessCancelled(t)
            throw t
        }

    /** A caller that went away (the screen that asked was left) is not a loading failure. */
    private fun showUnlessCancelled(failure: Throwable) {
        if (failure !is CancellationException) _state.value = WeightLoadingState.Error(failure)
    }
}

/** Builds a backend that fetches its own weights, reporting progress as it goes. */
internal typealias SelfLoadingFactory = suspend (onState: (WeightLoadingState) -> Unit) -> AiBackend
