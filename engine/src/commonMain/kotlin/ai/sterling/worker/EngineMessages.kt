package ai.sterling.worker

import ai.sterling.AiMode
import ai.sterling.engine.MoveTelemetry
import ai.sterling.loading.WeightLoadingState

/**
 * Version of the messages below. The worker announces it in [EngineReply.Started] and
 * the page refuses a worker that speaks another one. A page and a worker script from
 * two different builds can meet when one of them comes out of an HTTP cache.
 * Raise it whenever a message changes shape or meaning.
 */
internal const val ENGINE_PROTOCOL_VERSION = 1

/**
 * What the page asks the engine worker to do. These are plain Kotlin values; on
 * Kotlin/Wasm they cross the Worker boundary as structured-clone objects (see the
 * codec in `wasmJsMain`), and in tests they are passed straight from an
 * [EngineWorkerClient] to an [EngineWorkerServer].
 */
internal sealed interface EngineRequest {
    /**
     * Download (or read from cache) and parse the weights at [weightsUrl], which must be
     * absolute: a relative URL would resolve against the worker script, not the page.
     */
    data class Load(val weightsUrl: String, val cacheKey: String) : EngineRequest

    /** Search the position and answer with [EngineReply.Move] carrying the same [id]. */
    data class SelectMove(
        val id: Int,
        val pockets: List<Int>,
        val playerOneToMove: Boolean,
        val mode: AiMode,
    ) : EngineRequest

    /** Stop the search for request [id], if it is still running. */
    data class Cancel(val id: Int) : EngineRequest

    /**
     * Drop the search tree kept between moves, once any running search has ended. It
     * does not stop that search: a caller that no longer wants its answer cancels the
     * call, which sends [Cancel].
     */
    data object Reset : EngineRequest
}

/** What the engine worker tells the page. */
internal sealed interface EngineReply {
    /**
     * The worker's code is loaded and it is listening. Nothing sent earlier is received.
     * [protocol] is the worker's [ENGINE_PROTOCOL_VERSION].
     */
    data class Started(val protocol: Int) : EngineReply

    /**
     * Progress of a [EngineRequest.Load]. Only the in-progress states are sent:
     * [WeightLoadingState.Checking], [WeightLoadingState.Downloading],
     * [WeightLoadingState.Decompressing] and [WeightLoadingState.Initializing].
     */
    data class Loading(val state: WeightLoadingState) : EngineReply

    /** The weights are parsed and the engine can search. */
    data object Ready : EngineReply

    data class LoadFailed(val message: String) : EngineReply

    data class Move(val id: Int, val position: Int, val telemetry: MoveTelemetry?) : EngineReply

    /** The search for request [id] has stopped without producing a move. */
    data class Cancelled(val id: Int) : EngineReply

    data class Failed(val id: Int, val message: String) : EngineReply
}

/** A failure reported by the engine worker, or the loss of the worker itself. */
class EngineWorkerException(message: String) : RuntimeException(message)
