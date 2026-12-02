@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package ai.sterling.worker

import ai.sterling.AiMode
import ai.sterling.engine.MoveTelemetry
import ai.sterling.loading.WeightLoadingState
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * Every message survives the trip a real one takes: encoded to a JavaScript object,
 * structured-cloned (what `postMessage` does), decoded on the other side.
 */
class EngineMessageCodecTest {

    @Test
    fun everyRequestSurvivesAStructuredClone() {
        val requests = listOf(
            EngineRequest.Load("https://example.test/files/mancala_weights.bin.gz", "0123456789abcdef"),
            EngineRequest.SelectMove(
                id = 7,
                pockets = listOf(2, 6, 6, 6, 1, 1, 2, 1, 1, 8, 6, 6, 0, 2),
                playerOneToMove = false,
                mode = AiMode.Mcts(
                    simulations = 320,
                    timeBudgetMs = 2_300L,
                    cPuct = 1.3f,
                    neuralWeight = 0.85f,
                    openingTempPlies = 4,
                    openingTemperature = 0.7f,
                ),
            ),
            EngineRequest.SelectMove(
                id = 8,
                pockets = listOf(4, 4, 4, 4, 4, 4, 0, 4, 4, 4, 4, 4, 4, 0),
                playerOneToMove = true,
                mode = AiMode.AlphaBeta(timeBudgetMs = 2_300L, maxDepth = 7),
            ),
            EngineRequest.Cancel(7),
            EngineRequest.Reset,
        )

        for (request in requests) {
            assertEquals(request, decodeEngineRequest(structuredClone(request.toJs())))
        }
    }

    @Test
    fun everyReplyWithoutTelemetrySurvivesAStructuredClone() {
        val replies = listOf(
            EngineReply.Started(protocol = 7),
            EngineReply.Loading(WeightLoadingState.Checking),
            EngineReply.Loading(WeightLoadingState.Downloading(received = 0L, total = null)),
            EngineReply.Loading(WeightLoadingState.Downloading(received = 1_048_576L, total = 19_180_479L)),
            EngineReply.Loading(WeightLoadingState.Decompressing),
            EngineReply.Loading(WeightLoadingState.Initializing),
            EngineReply.Ready,
            EngineReply.LoadFailed("RuntimeException: fetch failed: http 404"),
            EngineReply.Move(id = 3, position = 9, telemetry = null),
            EngineReply.Cancelled(3),
            EngineReply.Failed(4, "IllegalStateException: no legal moves"),
        )

        for (reply in replies) {
            assertEquals(reply, decodeEngineReply(structuredClone(reply.toJs())))
        }
    }

    @Test
    fun telemetrySurvivesAStructuredCloneExactly() {
        val sent = MoveTelemetry(
            move = 9,
            sims = 440,
            timeMs = 602L,
            rootValue = 0.1f,
            priors = floatArrayOf(0.1f, 0.2f, 0.3f, 0.15f, 0.15f, 0.1f),
            visits = intArrayOf(10, 20, 300, 50, 40, 20),
            chosenQ = -0.0421f,
            cacheHits = 4L,
            cacheMisses = 438L,
            reusedRootVisits = 17,
        )

        val reply = decodeEngineReply(structuredClone(EngineReply.Move(id = 3, position = 9, telemetry = sent).toJs()))

        val received = (reply as EngineReply.Move).telemetry!!
        assertEquals(sent.move, received.move)
        assertEquals(sent.sims, received.sims)
        assertEquals(sent.timeMs, received.timeMs)
        assertEquals(sent.rootValue.toRawBits(), received.rootValue.toRawBits())
        assertContentEquals(sent.priors.map { it.toRawBits() }, received.priors.map { it.toRawBits() })
        assertContentEquals(sent.visits, received.visits)
        assertEquals(sent.chosenQ.toRawBits(), received.chosenQ.toRawBits())
        assertEquals(sent.cacheHits, received.cacheHits)
        assertEquals(sent.cacheMisses, received.cacheMisses)
        assertEquals(sent.reusedRootVisits, received.reusedRootVisits)
    }

    @Test
    fun theWireFormatIsPlainJson() {
        // Pins the shape a JavaScript page would have to send. Change it deliberately.
        val request = EngineRequest.SelectMove(
            id = 1,
            pockets = listOf(4, 4, 4, 4, 4, 4, 0, 4, 4, 4, 4, 4, 4, 0),
            playerOneToMove = true,
            mode = AiMode.AlphaBeta(timeBudgetMs = 2_300L, maxDepth = 7),
        )

        assertEquals(
            """{"type":"selectMove","id":1,"pockets":[4,4,4,4,4,4,0,4,4,4,4,4,4,0],"playerOneToMove":true,""" +
                """"mode":{"kind":"alphaBeta","timeBudgetMs":2300,"maxDepth":7}}""",
            jsonStringify(request.toJs()),
        )
        assertEquals("""{"type":"move","id":1,"position":2,"telemetry":null}""", jsonStringify(EngineReply.Move(1, 2, null).toJs()))
    }

    @Test
    fun aMessageThatIsNotOursIsRejectedWithAClearError() {
        val unknown = assertFailsWith<IllegalArgumentException> { decodeEngineRequest(jsonParse("""{"type":"dance"}""")) }
        assertEquals("unknown engine request type 'dance'", unknown.message)

        assertFailsWith<IllegalArgumentException> { decodeEngineReply(jsonParse("""{"hello":"world"}""")) }
        assertFailsWith<IllegalArgumentException> { decodeEngineRequest(jsonParse("""{"type":"cancel"}""")) }
        assertFailsWith<IllegalArgumentException> { decodeEngineReply(jsonParse("""{"type":"started"}""")) }
        assertNull((decodeEngineReply(jsonParse("""{"type":"move","id":1,"position":2}""")) as EngineReply.Move).telemetry)
    }

    @Test
    fun aSelectMoveMustSayWhoseTurnItIs() {
        // A page written in JavaScript could leave the field out. Guessing a side would
        // search the wrong position without any sign of trouble.
        fun selectMove(turn: String) = jsonParse(
            """{"type":"selectMove","id":1,"pockets":[4,4,4,4,4,4,0,4,4,4,4,4,4,0],$turn""" +
                """"mode":{"kind":"alphaBeta","timeBudgetMs":600,"maxDepth":6}}""",
        )

        assertEquals(true, (decodeEngineRequest(selectMove(""""playerOneToMove":true,""")) as EngineRequest.SelectMove).playerOneToMove)
        assertEquals(false, (decodeEngineRequest(selectMove(""""playerOneToMove":false,""")) as EngineRequest.SelectMove).playerOneToMove)
        for (bad in listOf("", """"playerOneToMove":null,""", """"playerOneToMove":1,""", """"playerOneToMove":"true",""")) {
            val failure = assertFailsWith<IllegalArgumentException>("accepted: $bad") { decodeEngineRequest(selectMove(bad)) }
            assertEquals("message has no boolean 'playerOneToMove'", failure.message)
        }
    }

    @Test
    fun aBoardMustBeFourteenFiniteNumbers() {
        fun selectMove(pockets: String) = jsonParse(
            """{"type":"selectMove","id":1,"pockets":$pockets,"playerOneToMove":true,""" +
                """"mode":{"kind":"alphaBeta","timeBudgetMs":600,"maxDepth":6}}""",
        )

        for (bad in listOf("[4,4,4]", "[4,4,4,4,4,4,0,4,4,4,4,4,4,null]", """[4,4,4,4,4,4,0,4,4,4,4,4,4,"0"]""", """"4444440444444""" + "0\"", "{}")) {
            assertFailsWith<IllegalArgumentException>("accepted: $bad") { decodeEngineRequest(selectMove(bad)) }
        }
        assertFailsWith<IllegalArgumentException> { decodeEngineRequest(withNaN(selectMove("[4,4,4,4,4,4,0,4,4,4,4,4,4,0]"), "id")) }
    }
}

@JsFun("(message, key) => { message[key] = NaN; return message; }")
private external fun withNaN(message: JsAny, key: String): JsAny

@JsFun("(value) => structuredClone(value)")
internal external fun structuredClone(value: JsAny): JsAny

@JsFun("(value) => JSON.stringify(value)")
private external fun jsonStringify(value: JsAny): String

@JsFun("(text) => JSON.parse(text)")
private external fun jsonParse(text: String): JsAny
