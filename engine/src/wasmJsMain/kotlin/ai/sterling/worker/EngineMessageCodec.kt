@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package ai.sterling.worker

import ai.sterling.AiMode
import ai.sterling.engine.MoveTelemetry
import ai.sterling.loading.WeightLoadingState
import ai.sterling.model.Board

/*
 * EngineRequest / EngineReply <-> the plain JavaScript objects that cross the Worker
 * boundary. Every message is an object with a string `type`; the rest is numbers,
 * booleans, strings, arrays of numbers and nested objects of the same kind, so
 * `postMessage` can structured-clone it and a page written in JavaScript could speak
 * the protocol too.
 *
 *   { type: 'load', weightsUrl, cacheKey }
 *   { type: 'selectMove', id, pockets: [14 numbers], playerOneToMove,
 *     mode: { kind: 'mcts', simulations, timeBudgetMs, cPuct, neuralWeight,
 *             openingTempPlies, openingTemperature }
 *         | { kind: 'alphaBeta', timeBudgetMs, maxDepth } }
 *   { type: 'cancel', id }
 *   { type: 'reset' }
 *
 *   { type: 'started', protocol }
 *   { type: 'loading', phase: 'checking' | 'downloading' | 'decompressing' | 'initializing',
 *     received, total }                      // total is -1 when the size is unknown
 *   { type: 'ready' }
 *   { type: 'loadFailed', message }
 *   { type: 'move', id, position, telemetry: null | { move, sims, timeMs, rootValue,
 *     priors: [6], visits: [6], chosenQ, cacheHits, cacheMisses, reusedRootVisits } }
 *   { type: 'cancelled', id }
 *   { type: 'failed', id, message }
 *
 * Kotlin's Long would cross as a BigInt, so every number is sent as a JS number. The
 * values here (milliseconds, counters) are far below 2^53.
 *
 * Decoding is strict: a missing field, a field of the wrong type, a number that is not
 * finite or a board that does not have 14 pockets is an IllegalArgumentException, never
 * a silently different request.
 */

internal fun EngineRequest.toJs(): JsAny = when (this) {
    is EngineRequest.Load -> jsMessage("load") {
        put("weightsUrl", weightsUrl)
        put("cacheKey", cacheKey)
    }
    is EngineRequest.SelectMove -> jsMessage("selectMove") {
        put("id", id)
        put("pockets", numbers(pockets.size) { pockets[it].toDouble() })
        put("playerOneToMove", playerOneToMove)
        put("mode", mode.toJs())
    }
    is EngineRequest.Cancel -> jsMessage("cancel") { put("id", id) }
    EngineRequest.Reset -> jsMessage("reset")
}

internal fun decodeEngineRequest(message: JsAny): EngineRequest = when (val type = messageType(message)) {
    "load" -> EngineRequest.Load(message.string("weightsUrl"), message.string("cacheKey"))
    "selectMove" -> EngineRequest.SelectMove(
        id = message.int("id"),
        pockets = message.numbers("pockets").map { it.toInt() }.also { pockets ->
            require(pockets.size == Board.TOTAL_POCKETS) { "expected ${Board.TOTAL_POCKETS} pockets, got ${pockets.size}" }
        },
        playerOneToMove = message.boolean("playerOneToMove"),
        mode = decodeMode(message.child("mode")),
    )
    "cancel" -> EngineRequest.Cancel(message.int("id"))
    "reset" -> EngineRequest.Reset
    else -> throw IllegalArgumentException("unknown engine request type '$type'")
}

internal fun EngineReply.toJs(): JsAny = when (this) {
    is EngineReply.Started -> jsMessage("started") { put("protocol", protocol) }
    is EngineReply.Loading -> jsMessage("loading") {
        val current = state
        put("phase", current.phase())
        put("received", if (current is WeightLoadingState.Downloading) current.received else 0L)
        put("total", if (current is WeightLoadingState.Downloading) current.total ?: -1L else -1L)
    }
    EngineReply.Ready -> jsMessage("ready")
    is EngineReply.LoadFailed -> jsMessage("loadFailed") { put("message", message) }
    is EngineReply.Move -> jsMessage("move") {
        put("id", id)
        put("position", position)
        put("telemetry", telemetry?.toJs())
    }
    is EngineReply.Cancelled -> jsMessage("cancelled") { put("id", id) }
    is EngineReply.Failed -> jsMessage("failed") {
        put("id", id)
        put("message", message)
    }
}

internal fun decodeEngineReply(message: JsAny): EngineReply = when (val type = messageType(message)) {
    "started" -> EngineReply.Started(message.int("protocol"))
    "loading" -> EngineReply.Loading(
        when (val phase = message.string("phase")) {
            "checking" -> WeightLoadingState.Checking
            "downloading" -> WeightLoadingState.Downloading(
                received = message.long("received"),
                total = message.long("total").takeIf { it >= 0 },
            )
            "decompressing" -> WeightLoadingState.Decompressing
            "initializing" -> WeightLoadingState.Initializing
            else -> throw IllegalArgumentException("unknown loading phase '$phase'")
        },
    )
    "ready" -> EngineReply.Ready
    "loadFailed" -> EngineReply.LoadFailed(message.string("message"))
    "move" -> EngineReply.Move(
        id = message.int("id"),
        position = message.int("position"),
        telemetry = message.childOrNull("telemetry")?.let(::decodeTelemetry),
    )
    "cancelled" -> EngineReply.Cancelled(message.int("id"))
    "failed" -> EngineReply.Failed(message.int("id"), message.string("message"))
    else -> throw IllegalArgumentException("unknown engine reply type '$type'")
}

private fun WeightLoadingState.phase(): String = when (this) {
    WeightLoadingState.Checking -> "checking"
    is WeightLoadingState.Downloading -> "downloading"
    WeightLoadingState.Decompressing -> "decompressing"
    WeightLoadingState.Initializing -> "initializing"
    WeightLoadingState.Idle, WeightLoadingState.Ready, is WeightLoadingState.Error ->
        throw IllegalArgumentException("$this is not a loading-in-progress state")
}

private fun AiMode.toJs(): JsAny = newObject().apply {
    when (val mode = this@toJs) {
        is AiMode.AlphaBeta -> {
            put("kind", "alphaBeta")
            put("timeBudgetMs", mode.timeBudgetMs)
            put("maxDepth", mode.maxDepth)
        }
        is AiMode.Mcts -> {
            put("kind", "mcts")
            put("simulations", mode.simulations)
            put("timeBudgetMs", mode.timeBudgetMs)
            put("cPuct", mode.cPuct)
            put("neuralWeight", mode.neuralWeight)
            put("openingTempPlies", mode.openingTempPlies)
            put("openingTemperature", mode.openingTemperature)
        }
    }
}

private fun decodeMode(mode: JsAny): AiMode = when (val kind = mode.string("kind")) {
    "alphaBeta" -> AiMode.AlphaBeta(
        timeBudgetMs = mode.long("timeBudgetMs"),
        maxDepth = mode.int("maxDepth"),
    )
    "mcts" -> AiMode.Mcts(
        simulations = mode.int("simulations"),
        timeBudgetMs = mode.long("timeBudgetMs"),
        cPuct = mode.float("cPuct"),
        neuralWeight = mode.float("neuralWeight"),
        openingTempPlies = mode.int("openingTempPlies"),
        openingTemperature = mode.float("openingTemperature"),
    )
    else -> throw IllegalArgumentException("unknown AI mode '$kind'")
}

private fun MoveTelemetry.toJs(): JsAny = newObject().apply {
    put("move", move)
    put("sims", sims)
    put("timeMs", timeMs)
    put("rootValue", rootValue)
    put("priors", numbers(priors.size) { priors[it].toDouble() })
    put("visits", numbers(visits.size) { visits[it].toDouble() })
    put("chosenQ", chosenQ)
    put("cacheHits", cacheHits)
    put("cacheMisses", cacheMisses)
    put("reusedRootVisits", reusedRootVisits)
}

private fun decodeTelemetry(telemetry: JsAny): MoveTelemetry {
    return MoveTelemetry(
        move = telemetry.int("move"),
        sims = telemetry.int("sims"),
        timeMs = telemetry.long("timeMs"),
        rootValue = telemetry.float("rootValue"),
        priors = telemetry.numbers("priors").map { it.toFloat() }.toFloatArray(),
        visits = telemetry.numbers("visits").map { it.toInt() }.toIntArray(),
        chosenQ = telemetry.float("chosenQ"),
        cacheHits = telemetry.long("cacheHits"),
        cacheMisses = telemetry.long("cacheMisses"),
        reusedRootVisits = telemetry.int("reusedRootVisits"),
    )
}

/* -------- Small helpers over the JS object model -------- */

private inline fun jsMessage(type: String, fill: JsAny.() -> Unit = {}): JsAny =
    newObject().apply {
        put("type", type)
        fill()
    }

private inline fun numbers(size: Int, valueAt: (Int) -> Double): JsAny {
    val array = newArray(size)
    for (index in 0 until size) setElement(array, index, valueAt(index))
    return array
}

private fun JsAny.put(key: String, value: String) = setString(this, key, value)
private fun JsAny.put(key: String, value: Boolean) = setBoolean(this, key, value)
private fun JsAny.put(key: String, value: Int) = setNumber(this, key, value.toDouble())
private fun JsAny.put(key: String, value: Long) = setNumber(this, key, value.toDouble())
private fun JsAny.put(key: String, value: Float) = setNumber(this, key, value.toDouble())
private fun JsAny.put(key: String, value: JsAny?) = setChild(this, key, value)

private fun JsAny.string(key: String): String =
    getStringOrNull(this, key) ?: throw IllegalArgumentException("message has no string '$key'")

private fun JsAny.boolean(key: String): Boolean {
    require(hasBoolean(this, key)) { "message has no boolean '$key'" }
    return getBoolean(this, key)
}

private fun JsAny.number(key: String): Double {
    require(hasFiniteNumber(this, key)) { "message has no finite number '$key'" }
    return getNumber(this, key)
}

private fun JsAny.numbers(key: String): List<Double> {
    val array = child(key)
    require(isArrayOfFiniteNumbers(array)) { "'$key' is not an array of finite numbers" }
    return List(arrayLength(array)) { getElement(array, it) }
}

private fun JsAny.int(key: String): Int = number(key).toInt()
private fun JsAny.long(key: String): Long = number(key).toLong()
private fun JsAny.float(key: String): Float = number(key).toFloat()
private fun JsAny.childOrNull(key: String): JsAny? = getChild(this, key)
private fun JsAny.child(key: String): JsAny =
    getChild(this, key) ?: throw IllegalArgumentException("message has no '$key'")

@JsFun("(message) => (message && typeof message.type === 'string') ? message.type : ''")
private external fun messageType(message: JsAny): String

@JsFun("() => ({})")
private external fun newObject(): JsAny

@JsFun("(size) => new Array(size).fill(0)")
private external fun newArray(size: Int): JsAny

@JsFun("(array) => array.length")
private external fun arrayLength(array: JsAny): Int

@JsFun("(array, index, value) => { array[index] = value; }")
private external fun setElement(array: JsAny, index: Int, value: Double)

@JsFun("(array, index) => array[index]")
private external fun getElement(array: JsAny, index: Int): Double

@JsFun("(object, key, value) => { object[key] = value; }")
private external fun setString(target: JsAny, key: String, value: String)

@JsFun("(object, key, value) => { object[key] = value; }")
private external fun setBoolean(target: JsAny, key: String, value: Boolean)

@JsFun("(object, key, value) => { object[key] = value; }")
private external fun setNumber(target: JsAny, key: String, value: Double)

@JsFun("(object, key, value) => { object[key] = value; }")
private external fun setChild(target: JsAny, key: String, value: JsAny?)

@JsFun("(object, key) => typeof object[key] === 'string' ? object[key] : null")
private external fun getStringOrNull(target: JsAny, key: String): String?

@JsFun("(object, key) => typeof object[key] === 'boolean'")
private external fun hasBoolean(target: JsAny, key: String): Boolean

@JsFun("(object, key) => object[key] === true")
private external fun getBoolean(target: JsAny, key: String): Boolean

@JsFun("(object, key) => Number.isFinite(object[key])")
private external fun hasFiniteNumber(target: JsAny, key: String): Boolean

@JsFun("(value) => Array.isArray(value) && value.every((element) => Number.isFinite(element))")
private external fun isArrayOfFiniteNumbers(value: JsAny): Boolean

@JsFun("(object, key) => object[key]")
private external fun getNumber(target: JsAny, key: String): Double

@JsFun("(object, key) => (object[key] === undefined || object[key] === null) ? null : object[key]")
private external fun getChild(target: JsAny, key: String): JsAny?
